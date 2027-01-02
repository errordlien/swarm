package app.swarm.core

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.auth.NtlmAuthenticator
import com.hierynomus.smbj.share.DiskShare
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * A folder shared by Windows, a NAS or Samba. Everything is encrypted when the
 * server can, and otherwise signed, so it can at least not be changed on the
 * way. Unencrypted is only allowed inside the person's own network.
 */
internal class SmbDrive(private val place: RemotePlace, user: String?, password: String?) : Drive {
    private val client: SMBClient
    private val share: DiskShare
    private val top = place.path
    val encrypted: Boolean

    init {
        val guest = user.isNullOrBlank()
        val config = SmbConfig.builder().withEncryptData(true).withSigningRequired(!guest)
            // Not Kerberos: it would try the PC's own sign-in, and Android doesn't have it.
            .withAuthenticators(NtlmAuthenticator.Factory())
            .withTimeout(30, TimeUnit.SECONDS).withSoTimeout(35, TimeUnit.SECONDS).build()
        client = SMBClient(config)
        try {
            val session = said(null) {
                val connection = client.connect(place.host, place.port ?: SMBClient.DEFAULT_PORT)
                val (domain, name) = user.orEmpty().split('\\', limit = 2).let { if (it.size == 2) it[0] to it[1] else null to it[0] }
                connection.authenticate(if (guest) AuthenticationContext.guest() else AuthenticationContext(name, password.orEmpty().toCharArray(), domain))
            }
            encrypted = session.shouldEncryptData()
            if (!isLocalHost(place.host) && !encrypted) throw ChatException("That server can't encrypt what's sent, and it isn't in your own network, so Swarm didn't use it.")
            val name = top.firstOrNull() ?: throw ChatException("Add the name of the share, like ${place.host}/photos.")
            share = said(null) { session.connectShare(name) } as? DiskShare ?: throw ChatException("\"$name\" isn't a shared folder.")
            if (find(emptyList())?.folder != true) throw ChatException("There's no such folder on that share.")
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    /** Puts SMB's own errors in words. */
    private fun <T> said(path: List<String>?, work: () -> T): T = try {
        work()
    } catch (e: ChatException) {
        throw e
    } catch (e: SMBApiException) {
        val it = path?.lastOrNull()?.let { name -> "\"$name\"" } ?: "that share"
        throw ChatException(when (e.status) {
            NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCOUNT_DISABLED, NtStatus.STATUS_PASSWORD_EXPIRED -> "The server didn't accept that name and password."
            NtStatus.STATUS_ACCESS_DENIED -> "The server doesn't allow this account to do that with $it."
            NtStatus.STATUS_BAD_NETWORK_NAME -> "There's no share with that name on the server."
            NtStatus.STATUS_SHARING_VIOLATION -> "$it is open in another program."
            NtStatus.STATUS_DISK_FULL -> "That share is full."
            else -> "The server refused (${e.status})."
        }, e)
    } catch (e: IOException) {
        throw if (path == null) explain(e, "The server") else e
    } catch (e: RuntimeException) {
        // The library wraps what went wrong in its own.
        if ("Guest" in e::class.simpleName.orEmpty()) throw ChatException("The server let you in only as a guest, which usually means the name or password is wrong.", e)
        generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is SMBApiException }?.let { throw ChatException("The server refused (${(it as SMBApiException).status}).", e) }
        throw IOException(e.message, e)
    }

    private fun full(path: List<String>): String {
        // The last would open a hidden stream of the file.
        path.firstOrNull { name -> name.any { it in "\"*<>?|:" } }?.let { throw ChatException("\"$it\" can't be a name there.") }
        return (top.drop(1) + path).joinToString("\\")
    }

    override fun check() { said(emptyList()) { share.folderExists("") || throw IOException("Gone") } }

    override fun find(path: List<String>): DriveEntry? = said(path) {
        val name = path.lastOrNull().orEmpty()
        val at = full(path)
        // The top of a share can't be opened by name.
        if (at.isEmpty()) return@said DriveEntry(name, true, 0, "")
        try {
            val about: FileAllInformation = share.getFileInformation(at)
            DriveEntry(name, about.standardInformation.isDirectory, about.standardInformation.endOfFile, "${about.basicInformation.lastWriteTime.windowsTimeStamp}/${about.standardInformation.endOfFile}")
        } catch (e: SMBApiException) {
            if (e.status in missing) null else throw e
        }
    }

    override fun list(path: List<String>): List<DriveEntry> {
        val about = find(path)
        if (about?.folder != true) throw missingFolder(path.joinToString("/"))
        return said(path) {
            share.list(full(path)).filter { it.fileName != "." && it.fileName != ".." }.map {
                DriveEntry(it.fileName, it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L, it.endOfFile, "")
            }
        }
    }

    override fun read(path: List<String>, limit: Long): ByteArray = said(path) {
        share.openFile(full(path), EnumSet.of(AccessMask.GENERIC_READ), null, everyone, SMB2CreateDisposition.FILE_OPEN, plain).use { file -> file.inputStream.use { it.upTo(limit, path) } }
    }

    override fun makeFolder(path: List<String>) = said(path) { share.mkdir(full(path)) }

    override fun remove(path: List<String>) = said(path) { share.rm(full(path)) }

    override fun put(path: List<String>, bytes: ByteArray) = said(path) {
        val waiting = full(path.dropLast(1) + waitingName(path.last()))
        try {
            share.openFile(waiting, EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE), null, everyone, SMB2CreateDisposition.FILE_CREATE, plain).use { file ->
                file.outputStream.use { it.write(bytes) }
                file.rename(full(path), true)
            }
        } catch (e: Exception) {
            runCatching { share.rm(waiting) }
            throw e
        }
    }

    override fun close() { runCatching { client.close() } }

    private companion object {
        val missing = setOf(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_NO_SUCH_FILE)
        val everyone: EnumSet<SMB2ShareAccess> = EnumSet.allOf(SMB2ShareAccess::class.java)
        val plain: EnumSet<SMB2CreateOptions> = EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
    }
}
