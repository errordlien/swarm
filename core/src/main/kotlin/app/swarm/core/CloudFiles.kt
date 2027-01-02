package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** A sign-in to a cloud drive, which several linked folders can share. Its tokens are kept with the API keys. */
@Serializable
data class CloudAccount(
    val id: String = PREFIX + newId(),
    /** The app the person signed in through, for when they have to again. */
    val client: String,
    /** Whose it is, like an email address. */
    val who: String = "",
    /** Whether it may change files. */
    val writes: Boolean = false,
) {
    internal companion object {
        const val PREFIX = "cloud-"
        /** After its id: Google gives each app a secret, which it says isn't one, and wants it back. */
        const val SECRET = "#cloud-secret"
    }
}

/** How to sign in to a cloud drive. */
enum class CloudService(
    val kind: FolderKind,
    val title: String,
    internal val authorize: String,
    internal val token: String,
    /** Its tokens are only for here. */
    internal val api: String,
    private val always: String,
    private val reads: String,
    private val writes: String,
    internal val extras: Map<String, String>,
    /** The host the browser comes back to, and the port if the service has to know it beforehand. */
    internal val back: String,
    internal val port: Int = 0,
    /** Google's apps for computers come with a secret. */
    val secret: Boolean = false,
    val registerAt: String,
    val steps: String,
    /** Swarm's own app there, once there is one. */
    val app: String? = null,
) {
    ONEDRIVE(
        FolderKind.ONEDRIVE, "OneDrive", "https://login.microsoftonline.com/common/oauth2/v2.0/authorize", "https://login.microsoftonline.com/common/oauth2/v2.0/token", "https://graph.microsoft.com/v1.0",
        "https://graph.microsoft.com/User.Read offline_access ", "https://graph.microsoft.com/Files.Read", "https://graph.microsoft.com/Files.ReadWrite", mapOf("prompt" to "select_account"), "localhost",
        registerAt = "https://entra.microsoft.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade",
        steps = "Register an app in Microsoft Entra for any organisation and personal accounts, and add http://localhost under \"Mobile and desktop applications\". At work, an admin may have to approve it.",
        app = MicrosoftApps.FILES_AND_MAIL.ifEmpty { null },
    ),
    GOOGLE_DRIVE(
        FolderKind.GOOGLE_DRIVE, "Google Drive", "https://accounts.google.com/o/oauth2/v2/auth", "https://oauth2.googleapis.com/token", "https://www.googleapis.com",
        "", "https://www.googleapis.com/auth/drive.readonly", "https://www.googleapis.com/auth/drive", mapOf("access_type" to "offline", "prompt" to "consent select_account"), "127.0.0.1",
        secret = true, registerAt = "https://console.cloud.google.com/auth/clients",
        steps = "In Google Cloud, make a project, turn on the Google Drive API, and make an OAuth client of the type \"Desktop app\". Choose Personal as its audience if it's only for your own account. An app left in Testing makes you sign in again every seven days.",
    ),
    DROPBOX(
        FolderKind.DROPBOX, "Dropbox", "https://www.dropbox.com/oauth2/authorize", "https://api.dropboxapi.com/oauth2/token", "https://api.dropboxapi.com",
        "account_info.read files.metadata.read ", "files.content.read", "files.content.read files.content.write", mapOf("token_access_type" to "offline"), "localhost", port = 47823,
        registerAt = "https://www.dropbox.com/developers/apps",
        steps = "In Dropbox's App Console, make an app with access to Full Dropbox. Add http://localhost:47823 as a redirect URI. Under Permissions, tick files.metadata.read, files.content.read and files.content.write.",
    );

    internal fun scope(write: Boolean) = always + if (write) writes else reads

    companion object { fun of(kind: FolderKind) = entries.firstOrNull { it.kind == kind } }
}

/** What cloud drives have in common. [path] is the linked folder's own, and [token] gives a working token in place of one that was refused. */
internal abstract class CloudFiles(http: OkHttpClient, private val who: String, path: String, private val token: suspend (refused: String?) -> String) : FolderFiles {
    protected val top = pathParts(path)
    // Never followed by themselves, as they'd take the token along.
    private val http = http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()

    private class Refused : ChatException("The sign-in ran out.")

    abstract suspend fun owner(): String

    protected suspend fun <T> send(request: Request.Builder, read: (Response) -> T): T {
        var key = token(null)
        repeat(2) {
            try {
                return http.fetch(request.header("Authorization", "Bearer $key").build(), who) { if (it.code == 401) throw Refused() else read(it) }
            } catch (_: Refused) {
                key = token(key)
            }
        }
        throw ChatException("$who doesn't accept the sign-in any more. The person has to sign in again, in the project's settings.")
    }

    protected fun Response.json(): JsonObject {
        if (!isSuccessful) throw refused(this)
        return parse(source(MAX_ANSWER).readUtf8()) as? JsonObject ?: throw ChatException("$who's answer didn't make sense.")
    }

    protected fun refused(answer: Response): ChatException {
        val said = parse(runCatching { answer.source(MAX_ANSWER).readUtf8() }.getOrDefault("")) as? JsonObject
        val why = (said?.obj("error")?.text("message") ?: said?.text("error_summary"))?.let { " It said: ${visible(it).take(300)}" }.orEmpty()
        return ChatException(when (answer.code) {
            403 -> "$who doesn't allow that with this sign-in.$why"
            429, 503 -> "$who is asking Swarm to slow down. Try again in ${answer.header("Retry-After")?.toIntOrNull()?.let { "$it seconds" } ?: "a minute"}."
            507 -> "$who is full."
            else -> "$who answered with error ${answer.code}.$why"
        })
    }

    /** A file from an address that needs no sign-in, and mustn't be given it. */
    protected suspend fun plain(url: HttpUrl, near: Boolean, limit: Long, path: String): ByteArray {
        if (!near && (!url.isHttps || isLocalHost(url.host))) throw ChatException("$who sent the file from an address that isn't safe, so Swarm stopped.")
        return http.fetch(Request.Builder().url(url).build(), who) { if (!it.isSuccessful) throw refused(it) else it.body.byteStream().upTo(limit, pathParts(path)) }
    }

    protected fun file(path: String) = pathParts(path).ifEmpty { throw ChatException("That's a folder.") }

    protected companion object {
        const val MAX_ANSWER = 16L * 1024 * 1024
        val JSON = "application/json".toMediaType()
        val BYTES = "application/octet-stream".toMediaType()
        fun JsonObject.body(): RequestBody = toString().toRequestBody(JSON)
    }
}

internal class OneDriveFiles(http: OkHttpClient, path: String, token: suspend (String?) -> String, base: String = CloudService.ONEDRIVE.api) : CloudFiles(http, "OneDrive", path, token) {
    private val base = base.toHttpUrl()

    private fun url(vararg path: String, more: HttpUrl.Builder.() -> Unit = {}): Request.Builder =
        Request.Builder().url(base.newBuilder().apply { path.forEach(::addPathSegment) }.apply(more).build())

    /** By path: Graph marks one off with colons, so none can be in a name. */
    private fun at(parts: List<String>, vararg then: String, more: HttpUrl.Builder.() -> Unit = {}): Request.Builder {
        val all = top + parts
        all.firstOrNull { name -> name.any { it in "\"*:<>?|" } }?.let { throw ChatException("\"$it\" can't be a name in OneDrive.") }
        if (all.isEmpty()) return url("me", "drive", "root", *then, more = more)
        return url("me", "drive", "root:", *all.dropLast(1).toTypedArray(), all.last() + ":", *then, more = more)
    }

    private suspend fun item(parts: List<String>): JsonObject? =
        send(at(parts) { addQueryParameter("\$select", "id,name,size,folder,package,eTag,cTag") }) { if (it.code == 404) null else it.json() }

    private suspend fun fileAt(path: String): JsonObject? = item(file(path))?.also { if ("folder" in it || "package" in it) throw ChatException("\"$path\" is a folder.") }

    // It changes with what's in the file, not with its name or who it's shared with.
    private fun version(item: JsonObject) = item.text("cTag") ?: item.text("eTag") ?: throw ChatException("OneDrive's answer didn't make sense.")

    override suspend fun owner() = send(url("me") { addQueryParameter("\$select", "displayName,mail,userPrincipalName") }) { it.json() }.let { it.text("mail") ?: it.text("userPrincipalName") ?: it.text("displayName").orEmpty() }

    override suspend fun list(path: String): List<FolderEntry> {
        var next: Request.Builder? = at(pathParts(path), "children") { addQueryParameter("\$select", "name,folder,package"); addQueryParameter("\$top", "500") }
        if (item(pathParts(path))?.contains("folder") != true) throw missingFolder(path)
        return buildList {
            while (next != null && size < MOST) {
                val answer = send(next) { it.json() }
                answer.all("value").forEach { add(FolderEntry(it.text("name").orEmpty(), "folder" in it)) }
                next = answer.text("@odata.nextLink")?.let { link ->
                    val to = link.toHttpUrl()
                    if (to.host != base.host || to.scheme != base.scheme || to.port != base.port) throw ChatException("OneDrive's answer didn't make sense.")
                    Request.Builder().url(to)
                }
            }
        }
    }

    override suspend fun read(path: String, limit: Long): FileContent {
        val item = fileAt(path) ?: throw missingFile(path)
        if ((item.text("size")?.toLongOrNull() ?: 0) > limit) throw tooBig(path, limit)
        // It answers with another address to fetch the file from.
        val moved = send(url("me", "drive", "items", item.need("id"), "content")) { answer ->
            answer.header("Location")?.takeIf { answer.code in 300..399 }?.let(answer.request.url::resolve) ?: if (answer.isSuccessful) answer.body.byteStream().upTo(limit, pathParts(path)) else throw refused(answer)
        }
        return FileContent(moved as? ByteArray ?: plain(moved as HttpUrl, isLocalHost(base.host), limit, path), version(item))
    }

    override suspend fun version(path: String) = fileAt(path)?.let(::version)

    /** It goes to the recycle bin. */
    override suspend fun delete(path: String, over: String) {
        val there = fileAt(path)
        if (there?.let(::version) != over) throw ChangedException(path)
        val request = url("me", "drive", "items", there!!.need("id"))
        there.text("eTag")?.let { request.header("If-Match", it) }
        send(request.delete()) { if (it.code == 412) throw ChangedException(path) else if (!it.isSuccessful) throw refused(it) }
    }

    override suspend fun write(path: String, bytes: ByteArray, over: String?): String {
        val parts = file(path)
        val before = fileAt(path)
        if (before?.let(::version) != over) throw ChangedException(path)
        val request = if (before != null) url("me", "drive", "items", before.need("id"), "content").apply { before.text("eTag")?.let { header("If-Match", it) } }
        else {
            for (depth in 1 until parts.size) makeFolder(parts.take(depth))
            at(parts, "content") { addQueryParameter("@microsoft.graph.conflictBehavior", "fail") }
        }
        return version(send(request.put(bytes.toRequestBody(BYTES))) { if (it.code == 409 || it.code == 412) throw ChangedException(path) else it.json() })
    }

    private suspend fun makeFolder(parts: List<String>) {
        item(parts)?.let { if ("folder" in it) return else throw ChatException("\"${parts.joinToString("/")}\" is a file, not a folder.") }
        val body = buildJsonObject { put("name", parts.last()); putJsonObject("folder") {}; put("@microsoft.graph.conflictBehavior", "fail") }
        send(at(parts.dropLast(1), "children").post(body.body())) { if (it.code != 409) it.json() }
    }
}

internal class GoogleDriveFiles(http: OkHttpClient, path: String, token: suspend (String?) -> String, base: String = CloudService.GOOGLE_DRIVE.api) : CloudFiles(http, "Google Drive", path, token) {
    private val base = base.toHttpUrl()
    /** Drive goes by ids, so a path is looked up name by name. Folders are remembered for a minute, for searches. */
    private val folders = ConcurrentHashMap<List<String>, Pair<String, Long>>()

    private fun url(path: String, more: HttpUrl.Builder.() -> Unit = {}): Request.Builder = Request.Builder().url(base.newBuilder().addPathSegments(path).addQueryParameter("supportsAllDrives", "true").apply(more).build())

    private fun quoted(text: String) = "'" + text.replace("\\", "\\\\").replace("'", "\\'") + "'"

    private suspend fun find(query: String): List<JsonObject> = buildList {
        var page: String? = null
        do {
            val answer = send(url("drive/v3/files") {
                addQueryParameter("q", "$query and trashed = false")
                addQueryParameter("fields", "nextPageToken,files($FIELDS)")
                addQueryParameter("pageSize", "1000")
                addQueryParameter("includeItemsFromAllDrives", "true")
                page?.let { addQueryParameter("pageToken", it) }
            }) { it.json() }
            addAll(answer.all("files"))
            page = answer.text("nextPageToken")
        } while (page != null && size < MOST)
    }

    private suspend fun child(parent: String, name: String, parts: List<String>): JsonObject? {
        // The search ignores case, and its idea of the same name is loose.
        val same = find("${quoted(parent)} in parents and name = ${quoted(name)}").filter { it.text("name") == name }
        if (same.size > 1) throw ChatException("There are ${same.size} things called \"${parts.joinToString("/")}\" in Google Drive, so Swarm can't tell which one is meant. Rename one of them.")
        return same.firstOrNull()
    }

    private val JsonObject.folder get() = text("mimeType") == FOLDER

    /** Null if it isn't there. */
    private suspend fun folder(parts: List<String>): String? {
        if (parts.isEmpty()) return "root"
        folders[parts]?.let { (id, at) -> if (System.nanoTime() - at < KEEP_NS) return id }
        val parent = folder(parts.dropLast(1)) ?: return null
        val found = child(parent, parts.last(), parts)?.takeIf { it.folder } ?: return null
        return found.need("id").also { folders[parts] = it to System.nanoTime() }
    }

    private suspend fun fileAt(path: String): JsonObject? {
        val parts = top + file(path)
        return folder(parts.dropLast(1))?.let { child(it, parts.last(), parts) }?.also { if (it.folder) throw ChatException("\"$path\" is a folder.") }
    }

    // Google's own documents have no fingerprint.
    private fun version(item: JsonObject) = item.text("md5Checksum") ?: item.text("modifiedTime") ?: throw ChatException("Google Drive's answer didn't make sense.")

    override suspend fun owner() = send(url("drive/v3/about") { addQueryParameter("fields", "user(emailAddress,displayName)") }) { it.json() }.obj("user")?.let { it.text("emailAddress") ?: it.text("displayName") }.orEmpty()

    override suspend fun list(path: String): List<FolderEntry> {
        val id = folder(top + pathParts(path)) ?: throw missingFolder(path)
        return find("${quoted(id)} in parents").map { FolderEntry(it.text("name").orEmpty(), it.folder) }
    }

    override suspend fun read(path: String, limit: Long): FileContent {
        val item = fileAt(path) ?: throw missingFile(path)
        if ((item.text("size")?.toLongOrNull() ?: 0) > limit) throw tooBig(path, limit)
        val type = item.text("mimeType").orEmpty()
        val id = item.need("id")
        val request = if (!type.startsWith(GOOGLE)) url("drive/v3/files/$id") { addQueryParameter("alt", "media") }
        else url("drive/v3/files/$id/export") { addQueryParameter("mimeType", EXPORTS[type.removePrefix(GOOGLE)] ?: throw ChatException("\"$path\" is a kind of Google file that Swarm can't read.")) }
        return FileContent(send(request) { if (it.isSuccessful) it.body.byteStream().upTo(limit, pathParts(path)) else throw refused(it) }, version(item))
    }

    override suspend fun version(path: String) = fileAt(path)?.let(::version)

    /** It goes to the bin. */
    override suspend fun delete(path: String, over: String) {
        val there = fileAt(path)
        if (there?.let(::version) != over) throw ChangedException(path)
        send(url("drive/v3/files/${there!!.need("id")}").patch(buildJsonObject { put("trashed", true) }.body())) { it.json() }
    }

    override suspend fun write(path: String, bytes: ByteArray, over: String?): String {
        // Google can't be told to save only if nobody else has since, so this is the last look.
        val before = fileAt(path)
        if (before?.let(::version) != over) throw ChangedException(path)
        if (before?.text("mimeType")?.startsWith(GOOGLE) == true) throw ChatException("\"$path\" is a Google document, which Swarm can read but not change. Save a new file instead.")
        val request = if (before != null) url("upload/drive/v3/files/${before.need("id")}") { addQueryParameter("uploadType", "media"); addQueryParameter("fields", FIELDS) }.patch(bytes.toRequestBody(BYTES))
        else {
            val parts = top + file(path)
            val parent = makeFolder(parts.dropLast(1))
            val about = buildJsonObject { put("name", parts.last()); putJsonArray("parents") { add(parent) } }
            url("upload/drive/v3/files") { addQueryParameter("uploadType", "multipart"); addQueryParameter("fields", FIELDS) }
                .post(MultipartBody.Builder().setType("multipart/related".toMediaType()).addPart(about.body()).addPart(bytes.toRequestBody(BYTES)).build())
        }
        return version(send(request) { it.json() })
    }

    private suspend fun makeFolder(parts: List<String>): String {
        folder(parts)?.let { return it }
        // The linked folder itself is never made again: it was moved or deleted.
        if (parts.size <= top.size) throw ChatException("The linked folder isn't in Google Drive any more.")
        val parent = makeFolder(parts.dropLast(1))
        if (child(parent, parts.last(), parts) != null) throw ChatException("\"${parts.last()}\" is a file, not a folder.")
        val about = buildJsonObject { put("name", parts.last()); put("mimeType", FOLDER); putJsonArray("parents") { add(parent) } }
        return send(url("drive/v3/files") { addQueryParameter("fields", FIELDS) }.post(about.body())) { it.json() }.need("id").also { folders[parts] = it to System.nanoTime() }
    }

    private companion object {
        const val GOOGLE = "application/vnd.google-apps."
        const val FOLDER = GOOGLE + "folder"
        const val FIELDS = "id,name,mimeType,size,md5Checksum,modifiedTime"
        const val KEEP_NS = 60_000_000_000L
        val EXPORTS = mapOf("document" to "text/markdown", "spreadsheet" to "text/csv", "presentation" to "text/plain")
    }
}

internal class DropboxFiles(http: OkHttpClient, path: String, token: suspend (String?) -> String, base: String = CloudService.DROPBOX.api, content: String = "https://content.dropboxapi.com") : CloudFiles(http, "Dropbox", path, token) {
    private val base = base.toHttpUrl()
    private val content = content.toHttpUrl()

    private fun at(parts: List<String>) = (top + parts).joinToString("") { "/$it" }

    private fun ask(what: String, args: JsonObject?): Request.Builder =
        Request.Builder().url(base.newBuilder().addPathSegments("2/$what").build()).post(args?.body() ?: "null".toRequestBody(JSON))

    /** Files travel as they are, with the question in a header, which only takes plain letters. */
    private fun move(what: String, args: JsonObject, bytes: ByteArray?): Request.Builder =
        Request.Builder().url(content.newBuilder().addPathSegments("2/files/$what").build()).post((bytes ?: ByteArray(0)).toRequestBody(BYTES.takeIf { bytes != null }))
            .header("Dropbox-API-Arg", args.toString().map { if (it in ' '..'~') it.toString() else "\\u%04x".format(it.code) }.joinToString(""))

    /** Dropbox's own word for what went wrong, like path/not_found. Null if nothing did. */
    private fun Response.trouble(): String? = if (code != 409) null else (parse(peekBody(64 * 1024).string()) as? JsonObject)?.text("error_summary").orEmpty()

    private suspend fun fileAt(path: String): JsonObject? =
        send(ask("files/get_metadata", buildJsonObject { put("path", at(file(path))) })) { if (it.trouble()?.startsWith("path/not_found") == true) null else it.json() }
            ?.also { if (it.text(".tag") == "folder") throw ChatException("\"$path\" is a folder.") }

    private fun version(item: JsonObject) = item.text("rev") ?: throw ChatException("Dropbox's answer didn't make sense.")

    override suspend fun owner() = send(ask("users/get_current_account", null)) { it.json() }.let { it.text("email") ?: it.obj("name")?.text("display_name").orEmpty() }

    override suspend fun list(path: String): List<FolderEntry> = buildList {
        var request = ask("files/list_folder", buildJsonObject { put("path", at(pathParts(path))); put("limit", 2000) })
        while (true) {
            val answer = send(request) { if (it.trouble()?.startsWith("path/not_fo") == true) throw missingFolder(path) else it.json() }
            answer.all("entries").forEach { add(FolderEntry(it.text("name").orEmpty(), it.text(".tag") == "folder")) }
            if (answer.text("has_more") != "true" || size >= MOST) break
            request = ask("files/list_folder/continue", buildJsonObject { put("cursor", answer.need("cursor")) })
        }
    }

    override suspend fun read(path: String, limit: Long): FileContent {
        val item = fileAt(path) ?: throw missingFile(path)
        if (item.text("is_downloadable") == "false") throw ChatException("\"$path\" is a kind of Dropbox file that Swarm can't read.")
        if ((item.text("size")?.toLongOrNull() ?: 0) > limit) throw tooBig(path, limit)
        val rev = version(item)
        // That very version, so what's read and its mark belong together.
        return FileContent(send(move("download", buildJsonObject { put("path", "rev:$rev") }, null)) { if (it.isSuccessful) it.body.byteStream().upTo(limit, pathParts(path)) else throw refused(it) }, rev)
    }

    override suspend fun version(path: String) = fileAt(path)?.let(::version)

    /** It can be had back on Dropbox's site for a month. */
    override suspend fun delete(path: String, over: String) {
        val there = fileAt(path)
        if (there?.let(::version) != over) throw ChangedException(path)
        val args = buildJsonObject { put("path", there!!.text("path_display") ?: at(file(path))); put("parent_rev", over) }
        send(ask("files/delete_v2", args)) { if (it.trouble()?.startsWith("path_write/conflict") == true) throw ChangedException(path) else it.json() }
    }

    override suspend fun write(path: String, bytes: ByteArray, over: String?): String {
        // It ignores capitals, and refuses if anyone else has saved since. Folders on the way are made by themselves.
        val before = fileAt(path)
        if (before?.let(::version) != over) throw ChangedException(path)
        val args = buildJsonObject {
            put("path", before?.text("path_display") ?: at(file(path)))
            if (over == null) put("mode", "add") else putJsonObject("mode") { put(".tag", "update"); put("update", over) }
            put("autorename", false)
            put("strict_conflict", true)
        }
        return version(send(move("upload", args, bytes)) { if (it.trouble()?.startsWith("path/conflict") == true) throw ChangedException(path) else it.json() })
    }
}

/** More than this in one folder is never shown, so there's no use asking for it. */
private const val MOST = 10_000
