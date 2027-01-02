package app.swarm.core

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/** A folder on a WebDAV server, like Nextcloud. */
internal class WebDavFiles(address: String, user: String?, password: String?, http: OkHttpClient) : FolderFiles {
    private val top: HttpUrl = address.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() } ?: throw ChatException("That address isn't valid.")
    private val sign = if (user.isNullOrBlank()) null else Credentials.basic(user, password.orEmpty(), Charsets.UTF_8)
    private val http = http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).stayPut().build()

    init { if (isExposed(address)) throw ChatException("That address isn't encrypted, and it isn't in your own network, so Swarm didn't use it. Start it with https://.") }

    private class Item(val name: String, val folder: Boolean, val size: Long?, val version: String, val tag: String?, val url: List<String>)

    private fun at(path: String, folder: Boolean = false): HttpUrl = top.newBuilder().apply {
        // An address can end in / already, which leaves an empty name.
        if (top.pathSegments.last().isEmpty()) removePathSegment(top.pathSize - 1)
        pathParts(path).forEach(::addPathSegment)
        if (folder) addPathSegment("")
    }.build()

    private suspend fun <T> send(method: String, url: HttpUrl, path: String, body: RequestBody? = null, headers: Map<String, String> = emptyMap(), read: (Response) -> T): T {
        val request = Request.Builder().url(url).method(method, body)
        sign?.let { request.header("Authorization", it) }
        headers.forEach { (name, value) -> request.header(name, value) }
        return http.fetch(request.build(), "The server") { answer ->
            when (answer.code) {
                401 -> throw ChatException("The server didn't accept that name and password. Some, like Nextcloud, want an app password.")
                403 -> throw ChatException("The server doesn't allow this account to do that with \"$path\".")
                412 -> throw ChangedException(path)
                423 -> throw ChatException("\"$path\" is locked by someone else.")
                507 -> throw ChatException("That server is full.")
            }
            read(answer)
        }
    }

    private fun Response.need() { if (!isSuccessful) throw ChatException("The server answered with error $code.") }

    /** What's at [path], and with [inside], in it. Null if there's nothing. */
    private suspend fun look(path: String, inside: Boolean): List<Item>? {
        val body = """<?xml version="1.0"?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/><getetag/></prop></propfind>"""
        val url = at(path, folder = inside)
        return send("PROPFIND", url, path, body.toRequestBody("application/xml".toMediaType()), mapOf("Depth" to if (inside) "1" else "0")) { answer ->
            if (answer.code == 404) return@send null
            if (answer.code == 405 || answer.code == 501) throw ChatException("That address isn't a WebDAV folder.")
            answer.need()
            if (answer.code != 207) throw ChatException("That address isn't a WebDAV folder.")
            items(answer.source(MAX_LISTING).readUtf8())
        }
    }

    private fun items(xml: String): List<Item> {
        // Nothing here needs one, and it's how XML gets told to open other files.
        if ("<!DOCTYPE" in xml || "<!ENTITY" in xml) throw ChatException("The server gave an odd answer.")
        val root = try {
            DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
        } catch (e: Exception) {
            throw ChatException("The server gave an odd answer.", e)
        }
        fun Element.all(name: String): List<Element> = getElementsByTagNameNS("DAV:", name).let { found -> List(found.length) { found.item(it) as Element } }
        return root.all("response").mapNotNull { response ->
            val url = response.all("href").firstOrNull()?.textContent?.trim()?.let(top::resolve)?.pathSegments?.filter { it.isNotEmpty() } ?: return@mapNotNull null
            // What it doesn't have, it lists with an error, and empty.
            fun text(name: String) = response.all(name).firstOrNull()?.textContent?.trim()?.ifEmpty { null }
            val tag = text("getetag")
            val size = text("getcontentlength")?.toLongOrNull()
            Item(url.lastOrNull().orEmpty(), response.all("collection").isNotEmpty(), size, tag ?: "${text("getlastmodified")}/$size", tag, url)
        }
    }

    private suspend fun file(path: String): Item? {
        if (pathParts(path).isEmpty()) throw ChatException("That's a folder.")
        return look(path, inside = false)?.firstOrNull()?.also { if (it.folder) throw ChatException("\"$path\" is a folder.") }
    }

    override suspend fun list(path: String): List<FolderEntry> {
        val self = at(path).pathSegments.filter { it.isNotEmpty() }
        val found = look(path, inside = true) ?: throw missingFolder(path)
        if (found.firstOrNull { it.url == self }?.folder == false) throw missingFolder(path)
        return found.filter { it.url.size == self.size + 1 && it.url.dropLast(1) == self }.map { FolderEntry(it.name, it.folder) }
    }

    override suspend fun read(path: String, limit: Long): FileContent {
        val file = file(path) ?: throw missingFile(path)
        if (file.size != null && file.size > limit) throw tooBig(path, limit)
        return send("GET", at(path), path) { answer ->
            if (answer.code == 404) throw missingFile(path)
            answer.need()
            FileContent(answer.body.byteStream().upTo(limit, pathParts(path)), file.version)
        }
    }

    override suspend fun version(path: String): String? = file(path)?.version

    override suspend fun write(path: String, bytes: ByteArray, over: String?): String {
        val before = file(path)
        if (before?.version != over) throw ChangedException(path)
        val parts = pathParts(path)
        if (before == null) for (depth in 1 until parts.size) {
            val folder = parts.take(depth).joinToString("/")
            // 405 means it's there already.
            send("MKCOL", at(folder, folder = true), folder) { if (it.code != 405) it.need() }
        }
        // The server checks again as it saves. A weak tag never counts as the same, so those can't be used.
        val still = if (before == null) mapOf("If-None-Match" to "*") else before.tag?.takeIf { it.startsWith('"') }?.let { mapOf("If-Match" to it) }.orEmpty()
        send("PUT", at(path), path, bytes.toRequestBody(), still) { it.need() }
        return version(path) ?: throw missingFile(path)
    }

    override suspend fun delete(path: String, over: String) {
        val there = file(path)
        if (there?.version != over) throw ChangedException(path)
        send("DELETE", at(path), path, null, there.tag?.takeIf { it.startsWith('"') }?.let { mapOf("If-Match" to it) }.orEmpty()) { it.need() }
    }

    private companion object { const val MAX_LISTING = 20L * 1024 * 1024 }
}
