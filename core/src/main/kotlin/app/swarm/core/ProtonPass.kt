package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * Proton Pass, through Proton's own command-line tool, as only that can decrypt
 * what Proton keeps. Swarm downloads it from Proton into [folder], which several
 * people on a server can share. Each has their own sign-in: it's encrypted
 * with a key that's only in memory, and goes when Swarm closes.
 */
class ProtonPass(private val folder: File, http: OkHttpClient = baseHttp, private val program: File? = null, private val versions: String = VERSIONS, private val now: () -> Long = System::currentTimeMillis) : PasswordManager {
    override val name = "Proton Pass"
    override val scheme = "pass://"
    private val http = http.newBuilder().stayPut().callTimeout(10, TimeUnit.MINUTES).build()
    /** One thing at a time, as they all share the sign-in. */
    private val turn = Mutex()

    private class Session(val token: String, val dir: File, val key: String, val until: Long)
    private var session: Session? = null
    private var listed: Triple<String, List<Entry>, Long>? = null

    private class Entry(val item: VaultItem, val share: String, val id: String)

    override suspend fun check(token: String, say: (String) -> Unit): Int = turn.withLock {
        end()
        install(say)
        say("Signing in to Proton Pass.")
        entries(token, fresh = true).size
    }

    override suspend fun items(token: String, fresh: Boolean) = turn.withLock { entries(token, fresh).map { it.item } }

    override suspend fun login(token: String, item: VaultItem, why: String): OpenLogin = turn.withLock {
        val said = ask(token, why, "item", "view", *spot(token, item), "--output", "json")
        openLogin(parse(said) ?: throw odd()) ?: throw ChatException("\"${visible(item.title).take(100)}\" isn't a login.")
    }

    override suspend fun code(token: String, item: VaultItem, why: String): String? = turn.withLock {
        val said = parse(ask(token, why, "item", "totp", *spot(token, item), "--output", "json")) as? JsonObject ?: throw odd()
        // The login's own one goes by this name, and others by whatever the person called them.
        (said["totp"].string() ?: said.values.singleOrNull().string())?.filter { it != ' ' }?.takeIf { it.length in 4..12 }
    }

    override suspend fun field(token: String, item: VaultItem, field: String, why: String): String = turn.withLock {
        ask(token, why, "item", "view", *spot(token, item), "--field=$field").trimEnd('\r', '\n')
    }

    override suspend fun read(token: String, address: String, why: String): String = turn.withLock {
        // Proton's tool only takes ids in these, which people don't know.
        val parts = address.removePrefix(scheme).split('/')
        if (address.any { it.isISOControl() } || parts.size < 3 || parts.any(String::isBlank)) throw ChatException("\"${visible(address).take(200)}\" should look like pass://Vault/Item/field.")
        val vault = parts.first()
        val title = parts.drop(1).dropLast(1).joinToString("/")
        fun among(all: List<Entry>) = all.filter { (it.item.vault.equals(vault, ignoreCase = true) || it.share == vault) && (it.item.title.equals(title, ignoreCase = true) || it.id == title) }
            .let { found -> found.filter { it.item.title == title || it.id == title }.ifEmpty { found } }
        val found = among(entries(token, fresh = false)).ifEmpty { among(entries(token, fresh = true)) }
        val one = found.singleOrNull() ?: throw ChatException("There's ${if (found.isEmpty()) "nothing" else "more than one entry"} called \"${visible(title).take(100)}\" in the vault \"${visible(vault).take(100)}\", among what Swarm may see in Proton Pass.")
        ask(token, why, "item", "view", "--share-id=${one.share}", "--item-id=${one.id}", "--field=${parts.last()}").trimEnd('\r', '\n')
    }

    override suspend fun close() = turn.withLock { end() }

    /** Written with "=", because an id can start with a dash. */
    private suspend fun spot(token: String, item: VaultItem): Array<String> {
        val entry = entries(token, fresh = false).firstOrNull { it.item.id == item.id } ?: throw ChatException("\"${visible(item.title).take(100)}\" isn't in Proton Pass any more.")
        return arrayOf("--share-id=${entry.share}", "--item-id=${entry.id}")
    }

    private suspend fun entries(token: String, fresh: Boolean): List<Entry> {
        listed?.let { (whose, all, until) -> if (!fresh && whose == token && now() < until) return all }
        val vaults = shares(parse(ask(token, LOOKING, "vault", "list", "--output", "json")) ?: throw odd())
        fun entry(one: JsonObject, share: String, vault: String): Entry {
            val id = one["id"].string() ?: one["item_id"].string()!!
            val login = login(one)
            return Entry(VaultItem(shortId("$share/$id"), title(one), vault, login != null || (one["type"] ?: one["item_type"]).string().equals("login", ignoreCase = true), login?.let(::user), login?.let(::sites).orEmpty()), share, id)
        }
        // Without --show-secrets, passwords aren't in here at all.
        val whole = vaults.flatMap { (share, name) ->
            val said = parse(ask(token, LOOKING, "item", "list", "--share-id=$share", "--filter-state", "active", "--output", "json")) ?: throw odd()
            items(said).map { entry(it, share, name) }
        }
        // Entries can be shared one by one too. Those are in no vault the token can see, and only in the list of everything.
        val single = try {
            val known = vaults.map { it.first }.toSet()
            items(parse(ask(token, LOOKING, "item", "list", "--filter-state", "active", "--output", "json")) ?: throw odd())
                .mapNotNull { one -> one["share_id"].string()?.takeIf { it !in known }?.let { entry(one, it, SINGLE) } }
        } catch (e: ChatException) {
            // What's in the vaults is still of use.
            if (vaults.isEmpty()) throw e
            emptyList()
        }
        val all = (whole + single).distinctBy { it.item.id }
        listed = Triple(token, all, now() + LIST_MS)
        return all
    }

    /** Runs the tool, signing in first if need be, and once more if that turned out to have ended. */
    private suspend fun ask(token: String, why: String, vararg arguments: String): String {
        val tool = install {}
        val before = session?.takeIf { it.token == token && now() < it.until }
        val first = run(tool, before ?: signIn(tool, token), why, 90, *arguments)
        if (first.exit == 0) return first.text
        if (before != null && ENDED.containsMatchIn(first.errors)) {
            val again = run(tool, signIn(tool, token), why, 90, *arguments)
            if (again.exit == 0) return again.text
            throw problem(again, token)
        }
        throw problem(first, token)
    }

    private suspend fun signIn(tool: File, token: String): Session {
        end()
        if (token.isBlank()) throw ChatException("Proton Pass isn't connected.")
        val made = withContext(Dispatchers.IO) { Files.createTempDirectory(SESSION).toFile() }
        val new = Session(token, made, ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }, now() + SESSION_MS)
        session = new
        val said = run(tool, new, LOOKING, 90, "login", secret = token)
        if (said.exit != 0) {
            end()
            val told = clean(said, token)
            throw ChatException(if (OFFLINE.containsMatchIn(told)) "Couldn't reach Proton. Check your connection." else "Proton Pass didn't accept the access token. It may have run out or been deleted. Make a new one in Proton Pass and enter it in Settings." + if (told.isEmpty()) "" else " It said: $told")
        }
        return new
    }

    private suspend fun end() = withContext(Dispatchers.IO) {
        listed = null
        session?.dir?.deleteRecursively()
        session = null
    }

    private class Said(val exit: Int, val text: String, val errors: String)

    private fun clean(said: Said, token: String) = visible(said.errors.replace(token, "…")).lines().filter { it.isNotBlank() }.takeLast(3).joinToString(" ").trim().take(300)
    /** Only from what it says went wrong, never from what it gave. */
    private fun problem(said: Said, token: String) = ChatException("Proton Pass couldn't do that" + clean(said, token).let { if (it.isEmpty()) "." else ": $it" })
    private fun odd() = ChatException("Proton Pass answered in a way this Swarm doesn't know. Its tool may have changed, so look for a new Swarm.")

    private suspend fun run(tool: File, session: Session, why: String, seconds: Long, vararg arguments: String, secret: String? = null): Said {
        val builder = ProcessBuilder(listOf(tool.path) + arguments).directory(session.dir)
        // It gets nothing of Swarm's own, which on a server has keys in it.
        val kept = builder.environment().filterKeys { it.uppercase() in KEPT }
        builder.environment().apply {
            clear(); putAll(kept)
            put("PROTON_PASS_SESSION_DIR", session.dir.path)
            put("PROTON_PASS_KEY_PROVIDER", "env")
            put("PROTON_PASS_ENCRYPTION_KEY", session.key)
            put("PROTON_PASS_AGENT_REASON", why)
            put("PROTON_PASS_DISABLE_TELEMETRY", "1")
            put("PROTON_PASS_NO_UPDATE_CHECK", "1")
            put("PASS_LOG_LEVEL", "error")
            if (secret != null) put("PROTON_PASS_PERSONAL_ACCESS_TOKEN", secret)
        }
        val process = try { withContext(Dispatchers.IO) { builder.start() } } catch (e: IOException) { throw ChatException("Proton's tool couldn't be started on this device.", e) }
        try {
            process.outputStream.close()
            val out = ByteArrayOutputStream()
            val errors = ByteArrayOutputStream()
            fun drain(from: java.io.InputStream, into: ByteArrayOutputStream, most: Int) = thread(isDaemon = true) {
                val part = ByteArray(65536)
                runCatching { while (true) { val n = from.read(part); if (n < 0) break; into.write(part, 0, n.coerceAtMost(most - into.size())) } }
            }
            val readers = listOf(drain(process.inputStream, out, MOST), drain(process.errorStream, errors, 20_000))
            withTimeoutOrNull(seconds * 1000) { runInterruptible(Dispatchers.IO) { process.waitFor(); readers.forEach { it.join(5_000) } }; true } ?: throw ChatException("Proton Pass took too long.")
            if (out.size() >= MOST) throw ChatException("There's more in Proton Pass than Swarm can read at once. Give it a smaller vault.")
            return Said(process.exitValue(), out.toString("UTF-8"), errors.toString("UTF-8"))
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    /** Proton's tool, downloaded if it isn't here or there's been a newer one for a while. */
    private suspend fun install(say: (String) -> Unit): File {
        program?.let { return it }
        // Several people on a server share it.
        return installing.withLock {
            val tool = File(folder, if (WINDOWS) "pass-cli.exe" else "pass-cli")
            if (tool.isFile && now() - tool.lastModified() < RENEW_MS) return@withLock tool
            try {
                download(tool, say)
            } catch (e: ChatException) {
                // The one that's here still works.
                if (!tool.isFile) throw e
                tool.setLastModified(now() - RENEW_MS + AGAIN_MS)
            }
            tool
        }
    }

    private suspend fun download(tool: File, say: (String) -> Unit) {
        val os = if (WINDOWS) "windows" else if (System.getProperty("os.name").startsWith("Mac")) "macos" else "linux"
        val arch = when (System.getProperty("os.arch")) { "amd64", "x86_64" -> "x86_64"; "aarch64", "arm64" -> "aarch64"; else -> "" }
        say("Downloading Proton's own tool for this.")
        val list = http.fetch(Request.Builder().url(versions).build(), "Proton") { r -> if (r.isSuccessful) parse(r.source(1_000_000).readUtf8()) as? JsonObject else null }
        // Windows on ARM runs the other one.
        val urls = list?.obj("passCliVersions")?.obj("urls")?.obj(os)
        val about = urls?.obj(arch) ?: urls?.takeIf { WINDOWS }?.obj("x86_64")
        val url = about?.get("url").string()?.takeIf { it.startsWith(versions.substringBeforeLast('/') + "/") }
        val hash = about?.get("hash").string()?.lowercase()?.takeIf { HASH.matches(it) }
        if (url == null || hash == null) throw ChatException(if (list == null) "Proton's download page didn't answer. Try again later." else "Proton has no tool for this kind of device.")
        withContext(Dispatchers.IO) { if (!folder.isDirectory && !folder.mkdirs()) throw ChatException("Couldn't make a folder for Proton's tool.") }
        val note = File(folder, "pass-cli.sha256")
        if (withContext(Dispatchers.IO) { tool.isFile && note.isFile && note.readText() == hash }) { tool.setLastModified(now()); return }
        val next = File(folder, "pass-cli.next")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            http.fetch(Request.Builder().url(url).build(), "Proton") { r ->
                if (!r.isSuccessful) throw ChatException("Proton's tool couldn't be downloaded (error ${r.code}).")
                r.source(MOST_TOOL).inputStream().use { from -> next.outputStream().use { to ->
                    val part = ByteArray(65536)
                    while (true) { val n = from.read(part); if (n < 0) break; digest.update(part, 0, n); to.write(part, 0, n) }
                } }
            }
            if (digest.digest().joinToString("") { "%02x".format(it) } != hash) throw ChatException("Proton's tool was damaged on the way, so it wasn't used. Try again.")
            withContext(Dispatchers.IO) {
                if (url.endsWith(".zip")) unpack(next)
                next.setExecutable(true, false)
                Files.move(next.toPath(), tool.toPath(), StandardCopyOption.REPLACE_EXISTING)
                tool.setLastModified(now())
                note.writeText(hash)
            }
        } catch (e: IOException) {
            throw e as? ChatException ?: ChatException("Couldn't save Proton's tool on this device.", e)
        } finally {
            withContext(Dispatchers.IO) { next.delete() }
        }
    }

    /** Only the program in it, whatever else there is. */
    private fun unpack(zip: File) {
        val out = File(folder, "pass-cli.out")
        ZipInputStream(zip.inputStream().buffered()).use { from ->
            generateSequence { from.nextEntry }.firstOrNull { it.name.substringAfterLast('/').substringAfterLast('\\').let { n -> n.startsWith("pass-cli") && n.endsWith(".exe") } } ?: throw ChatException("Proton's download didn't have the tool in it.")
            out.outputStream().use { from.copyTo(it) }
        }
        Files.move(out.toPath(), zip.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        private const val VERSIONS = "https://proton.me/download/pass-cli/versions.json"
        private val WINDOWS = System.getProperty("os.name").orEmpty().startsWith("Windows")
        private val installing = Mutex()
        private val HASH = Regex("[0-9a-f]{64}")
        private const val LOOKING = "Swarm: see which logins there are"
        private const val SESSION = "swarm-pass-"
        /** In place of a vault's name, also in pass:// addresses. */
        private const val SINGLE = "Shared"
        /** Theirs last two hours. */
        private const val SESSION_MS = 110 * 60_000L
        private const val LIST_MS = 5 * 60_000L
        private const val RENEW_MS = 7 * 24 * 60 * 60_000L
        private const val AGAIN_MS = 60 * 60_000L
        private const val MOST = 32 * 1024 * 1024
        private const val MOST_TOOL = 300L * 1024 * 1024
        private val ENDED = Regex("session|log ?in|logged|unauthori|authenticat|\\b401\\b", RegexOption.IGNORE_CASE)
        private val OFFLINE = Regex("dns|connect|network|timed? ?out|resolve", RegexOption.IGNORE_CASE)
        private val KEPT = setOf("PATH", "HOME", "USERPROFILE", "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR", "TEMP", "TMP", "TMPDIR", "APPDATA", "LOCALAPPDATA", "PROGRAMDATA", "USERNAME", "LANG", "LC_ALL", "HTTPS_PROXY", "NO_PROXY", "SSL_CERT_FILE", "SSL_CERT_DIR")

        /** The token in what the person pasted, which may be the whole note Proton gives for an AI agent. */
        fun tokenIn(text: String): String? = TOKEN.findAll(text).map { it.value }.distinct().singleOrNull()
        private val TOKEN = Regex("pst_[A-Za-z0-9_-]{8,}::[A-Za-z0-9_+/=-]{8,}")

        /** Sign-ins a Swarm that wasn't closed properly left behind. Nobody has the key to them any more. */
        fun clearOld() { File(System.getProperty("java.io.tmpdir")).listFiles { f -> f.name.startsWith(SESSION) }?.forEach { it.deleteRecursively() } }
    }
}

private fun inside(value: JsonElement): Sequence<JsonObject> = when (value) {
    is JsonArray -> value.asSequence().flatMap(::inside)
    is JsonObject -> sequenceOf(value) + value.values.asSequence().flatMap(::inside)
    else -> emptySequence()
}

// Proton documents the commands but not what their answers look like, so these take what they can find.

/** Vaults in what `vault list` says: the id each is shared under, and its name. */
internal fun shares(said: JsonElement): List<Pair<String, String>> = inside(said).mapNotNull { o -> o["share_id"].string()?.let { it to (o["name"].string() ?: o["vault_name"].string() ?: "a vault") } }.distinctBy { it.first }.toList()

private fun items(said: JsonElement): List<JsonObject> = ((said as? JsonObject)?.get("items") as? JsonArray ?: said as? JsonArray).orEmpty().filterIsInstance<JsonObject>().filter { it["id"].string() != null || it["item_id"].string() != null }

private fun title(item: JsonObject) = (item.obj("content")?.get("title") ?: item["title"]).string() ?: "Untitled"

private fun login(item: JsonElement): JsonObject? = inside(item).flatMap { o -> o.entries.asSequence().filter { it.key.equals("login", ignoreCase = true) }.map { it.value } }.filterIsInstance<JsonObject>().firstOrNull()
private fun user(login: JsonObject) = login["username"].string() ?: login["item_username"].string() ?: login["email"].string() ?: login["item_email"].string()
private fun sites(login: JsonObject) = (login["urls"] as? JsonArray).orEmpty().mapNotNull { it.string() }.take(50)

internal fun openLogin(said: JsonElement): OpenLogin? {
    val item = (said as? JsonObject)?.let { it.obj("item") ?: it } ?: return null
    // Some versions give the fields by themselves.
    val login = login(item) ?: item.takeIf { "password" in it } ?: return null
    return OpenLogin(title(item), user(login), login["password"].string(), sites(login), (login["totp_uri"] ?: login["totp"]).string() != null)
}
