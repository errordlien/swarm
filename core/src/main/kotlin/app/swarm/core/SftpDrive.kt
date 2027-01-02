package app.swarm.core

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.UserInfo
import java.io.IOException
import java.util.Base64

/** The first time, nothing shows it's the right server except its key, which the person can compare. */
class NewServerException(val key: String, val fingerprint: String) : ChatException("This is the first time Swarm has seen this server. Check that its fingerprint is right: $fingerprint")

/** A folder reached over SSH, on a server whose key is [hostKey]. */
internal class SftpDrive(private val place: RemotePlace, user: String?, password: String?, privateKey: String?, private val hostKey: String?) : Drive {
    private val session: Session
    private val files: ChannelSftp
    private val top: String

    /** Knows one key: the one the person said yes to. */
    internal class Known(val key: String?) : HostKeyRepository {
        var shown: ByteArray? = null
        override fun check(host: String, key: ByteArray): Int {
            shown = key
            return if (this.key == null) HostKeyRepository.NOT_INCLUDED else if (Base64.getEncoder().encodeToString(key) == this.key) HostKeyRepository.OK else HostKeyRepository.CHANGED
        }
        override fun add(hostkey: HostKey, ui: UserInfo?) = Unit
        override fun remove(host: String, type: String?) = Unit
        override fun remove(host: String, type: String?, key: ByteArray?) = Unit
        override fun getKnownHostsRepositoryID() = "Swarm"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    init {
        if (user.isNullOrBlank()) throw ChatException("Enter the name you sign in to that server with.")
        val known = Known(hostKey)
        val jsch = JSch()
        jsch.hostKeyRepository = known
        if (!privateKey.isNullOrBlank()) try {
            jsch.addIdentity("swarm", privateKey.trim().plus("\n").encodeToByteArray(), null, password?.ifEmpty { null }?.encodeToByteArray())
        } catch (e: JSchException) {
            throw ChatException("That private key couldn't be read. If it has a passphrase, enter that as the password.", e)
        }
        session = jsch.getSession(user, place.host, place.port ?: 22)
        if (privateKey.isNullOrBlank()) session.setPassword(password.orEmpty().encodeToByteArray())
        session.setConfig("StrictHostKeyChecking", "yes")
        quantumSafe(session)
        session.setConfig("PreferredAuthentications", if (privateKey.isNullOrBlank()) "password,keyboard-interactive" else "publickey")
        // For servers that only ask for the password as a question.
        session.userInfo = Answers(password.orEmpty())
        prefer(session, hostKey)
        session.setDaemonThread(true)
        try {
            session.connect(20_000)
            session.timeout = 30_000
            files = session.openChannel("sftp") as ChannelSftp
            files.connect(20_000)
            // From the server's own top, or with ~, from where the person starts there.
            top = files.realpath(if (place.path.firstOrNull() == "~") (listOf(".") + place.path.drop(1)).joinToString("/") else "/" + place.path.joinToString("/"))
            if (!files.stat(top).isDir) throw ChatException("That isn't a folder.")
        } catch (e: Exception) {
            close()
            val shown = known.shown
            throw when {
                e is ChatException -> e
                e is SftpException -> ChatException("There's no folder \"${place.path.joinToString("/")}\" on that server, or this account can't open it.", e)
                hostKey == null && shown != null && "HostKey" in e::class.simpleName.orEmpty() -> NewServerException(Base64.getEncoder().encodeToString(shown), fingerprint(shown))
                hostKey != null && shown != null && Base64.getEncoder().encodeToString(shown) != hostKey ->
                    ChatException("That server's key has changed since you linked this folder, so Swarm didn't sign in. It may have been reinstalled, or someone may be pretending to be it. If you expected this, link the folder again.", e)
                e is JSchException && "auth" in e.message.orEmpty().lowercase() -> ChatException("The server didn't accept that name and ${if (privateKey.isNullOrBlank()) "password" else "key"}.", e)
                else -> (e.cause as? IOException)?.let { explain(it, "The server") } ?: ChatException("Couldn't connect to that server. ${e.message.orEmpty()}".trim(), e)
            }
        }
    }

    internal class Answers(private val password: String) : UserInfo, com.jcraft.jsch.UIKeyboardInteractive {
        override fun getPassphrase(): String? = null
        override fun getPassword() = password
        override fun promptPassword(message: String?) = true
        override fun promptPassphrase(message: String?) = false
        override fun promptYesNo(message: String?) = false
        override fun showMessage(message: String?) = Unit
        override fun promptKeyboardInteractive(destination: String?, name: String?, instruction: String?, prompt: Array<out String>, echo: BooleanArray): Array<String>? =
            // Anything else, like a code from a phone, can't be answered each time.
            if (prompt.isEmpty()) emptyArray() else if (prompt.size == 1 && !echo[0]) arrayOf(password) else null
    }

    private fun <T> said(path: List<String>, work: () -> T): T = try {
        work()
    } catch (e: SftpException) {
        when (e.id) {
            ChannelSftp.SSH_FX_PERMISSION_DENIED -> throw ChatException("The server doesn't allow this account to do that with \"${path.joinToString("/")}\".", e)
            ChannelSftp.SSH_FX_NO_SUCH_FILE -> throw ChatException("\"${path.joinToString("/")}\" isn't there any more.", e)
        }
        throw if (!session.isConnected || files.isClosed || e.cause is IOException) IOException(e.message, e) else ChatException("The server refused: ${e.message}", e)
    }

    /** The real place of [path], or of the nearest folder above it that exists. A link inside the folder can't lead out of it. */
    private fun real(path: List<String>): String {
        val wanted = (listOf(top.trimEnd('/')) + path).joinToString("/").ifEmpty { "/" }
        for (depth in path.size downTo 0) {
            val at = (listOf(top.trimEnd('/')) + path.take(depth)).joinToString("/").ifEmpty { "/" }
            val attrs = try { files.lstat(plain(at)) } catch (e: SftpException) { if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) continue else throw e }
            val real = try { files.realpath(at) } catch (e: SftpException) { if (attrs.isLink) throw ChatException("\"${path.joinToString("/")}\" is a broken link.", e) else throw e }
            if (real != top && !real.startsWith(top.trimEnd('/') + "/")) throw ChatException("\"${path.joinToString("/")}\" is outside the linked folder.")
            return if (depth == path.size) real else wanted
        }
        return wanted
    }

    /** JSch reads these as patterns unless they're marked, except in `realpath` and `mkdir`. */
    private fun plain(path: String) = path.replace(Regex("([\\\\*?])"), "\\\\$1")

    override fun check() { files.stat(plain(top)) }

    override fun find(path: List<String>): DriveEntry? = said(path) {
        try {
            val about = files.stat(plain(real(path)))
            DriveEntry(path.lastOrNull().orEmpty(), about.isDir, about.size, "${about.mTime}/${about.size}")
        } catch (e: SftpException) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
        }
    }

    override fun list(path: List<String>): List<DriveEntry> {
        if (find(path)?.folder != true) throw missingFolder(path.joinToString("/"))
        return said(path) {
            buildList {
                files.ls(plain(real(path))) { entry ->
                    // A link to a folder lists as a file. Opening it by name still works if it stays inside.
                    if (entry.filename != "." && entry.filename != "..") add(DriveEntry(entry.filename, entry.attrs.isDir, entry.attrs.size, ""))
                    ChannelSftp.LsEntrySelector.CONTINUE
                }
            }
        }
    }

    override fun read(path: List<String>, limit: Long): ByteArray = said(path) { files.get(plain(real(path))).use { it.upTo(limit, path) } }

    override fun makeFolder(path: List<String>) = said(path) { files.mkdir(real(path)) }

    override fun remove(path: List<String>) = said(path) { files.rm(plain(real(path))) }

    override fun put(path: List<String>, bytes: ByteArray) = said(path) {
        val target = real(path)
        val waiting = target.substringBeforeLast('/') + "/" + waitingName(target.substringAfterLast('/'))
        val before = try { files.stat(plain(target)) } catch (e: SftpException) { if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e }
        try {
            files.put(bytes.inputStream(), plain(waiting))
            before?.let { files.chmod(it.permissions and 0xFFF, plain(waiting)) }
            try {
                files.rename(plain(waiting), plain(target))
            } catch (e: SftpException) {
                // Older servers won't replace a file this way. Writing over it is second best.
                if (before == null) throw e
                files.put(bytes.inputStream(), plain(target))
                files.rm(plain(waiting))
            }
        } catch (e: Exception) {
            runCatching { files.rm(plain(waiting)) }
            throw e
        }
    }

    override fun close() { runCatching { session.disconnect() } }

    companion object {
        /** The post-quantum kinds first. The middle two are for OpenSSH before 9.9. */
        fun quantumSafe(session: Session) = session.setConfig("kex", (listOf("mlkem768x25519-sha256", "sntrup761x25519-sha512", "sntrup761x25519-sha512@openssh.com") + session.getConfig("kex").split(',')).distinct().joinToString(","))

        /** Asks for the kind of key already known, as a server can have several. [old]: also the way of old devices. */
        fun prefer(session: Session, hostKey: String?, old: Boolean = false) {
            hostKey?.let { kind(Base64.getDecoder().decode(it)) }?.let { session.setConfig("server_host_key", if (it == "ssh-rsa") "rsa-sha2-512,rsa-sha2-256" + (if (old) ",ssh-rsa" else "") else it) }
        }

        /** Its name for the kind of key, from the start of the key itself. */
        private fun kind(key: ByteArray): String? = runCatching { String(key, 4, java.nio.ByteBuffer.wrap(key).int, Charsets.US_ASCII) }.getOrNull()
        /** As `ssh-keygen -l` shows it. */
        fun fingerprint(key: ByteArray) = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(sha256(key))
    }
}
