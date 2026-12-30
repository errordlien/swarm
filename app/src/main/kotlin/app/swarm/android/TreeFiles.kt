package app.swarm.android

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import app.swarm.core.ChangedException
import app.swarm.core.ChatException
import app.swarm.core.FileContent
import app.swarm.core.FolderEntry
import app.swarm.core.FolderFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream

/**
 * A folder the person picked in Android's own picker, on the phone or in
 * another app that offers its files there. Android finds things by id, not by
 * path, and only gives out what's inside [tree], so nothing can lead out of it.
 */
class TreeFiles(private val resolver: ContentResolver, private val tree: Uri) : FolderFiles {
    private class Found(val id: String, val name: String, val folder: Boolean, val size: Long, val changed: Long) {
        val version get() = "$changed/$size"
    }

    private suspend fun <T> android(work: () -> T): T = runInterruptible(Dispatchers.IO) {
        try {
            work()
        } catch (e: ChatException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            throw ChatException("Swarm no longer has access to this folder. Link it again.", e)
        } catch (e: Exception) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            // Other apps' folders throw all sorts.
            throw ChatException("That didn't work: ${e.message ?: e::class.simpleName}", e)
        }
    }

    private fun parts(path: String) = path.split('/').filter { it.isNotEmpty() && it != "." }.also { if (".." in it) throw ChatException("\"$path\" is outside the linked folder.") }

    private val top = DocumentsContract.getTreeDocumentId(tree)
    private fun uri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private fun inside(id: String): List<Found> {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val rows = resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null) ?: throw ChatException("That folder isn't there any more.")
        return rows.use { row ->
            buildList {
                while (row.moveToNext()) {
                    add(Found(row.getString(0), row.getString(1) ?: continue, row.getString(2) == Document.MIME_TYPE_DIR, if (row.isNull(3)) -1 else row.getLong(3), if (row.isNull(4)) 0 else row.getLong(4)))
                }
            }
        }
    }

    /** The folder's id, or null if it isn't there. With [make], it's made. */
    private fun folder(parts: List<String>, make: Boolean = false): String? = parts.fold(top) { at, name ->
        val found = inside(at).firstOrNull { it.name == name }
        when {
            found?.folder == true -> found.id
            found != null || !make -> return null
            else -> DocumentsContract.createDocument(resolver, uri(at), Document.MIME_TYPE_DIR, name)?.let(DocumentsContract::getDocumentId) ?: return null
        }
    }

    private fun find(path: String): Found? {
        val parts = parts(path)
        if (parts.isEmpty()) throw ChatException("That's a folder.")
        val found = folder(parts.dropLast(1))?.let { at -> inside(at).firstOrNull { it.name == parts.last() } }
        if (found?.folder == true) throw ChatException("\"$path\" is a folder.")
        return found
    }

    private fun bytes(file: Found, path: String, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        (resolver.openInputStream(uri(file.id)) ?: throw ChatException("Couldn't open \"$path\".")).use { from ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = from.read(buffer)
                if (count < 0) break
                out.write(buffer, 0, count)
                // The size it gave may be missing or wrong.
                if (out.size() > limit) throw ChatException("\"$path\" is over ${limit / (1024 * 1024)} MB.")
            }
        }
        return out.toByteArray()
    }

    override suspend fun list(path: String): List<FolderEntry> = android {
        inside(folder(parts(path)) ?: throw ChatException("There's no folder \"$path\".")).map { FolderEntry(it.name, it.folder) }
    }

    override suspend fun read(path: String, limit: Long): FileContent = android {
        val file = find(path) ?: throw ChatException("There's no file \"$path\".")
        if (file.size > limit) throw ChatException("\"$path\" is over ${limit / (1024 * 1024)} MB.")
        FileContent(bytes(file, path, limit), file.version)
    }

    override suspend fun version(path: String): String? = android { find(path)?.version }

    override suspend fun write(path: String, bytes: ByteArray, over: String?): String = android {
        val before = find(path)
        if (before?.version != over) throw ChangedException(path)
        val parts = parts(path)
        val target = before?.let { uri(it.id) } ?: run {
            val folder = folder(parts.dropLast(1), make = true) ?: throw ChatException("Couldn't make the folder for \"$path\".")
            // A type that doesn't go with the name would get an ending of its own added.
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(parts.last().substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
            DocumentsContract.createDocument(resolver, uri(folder), type, parts.last()) ?: throw ChatException("Couldn't make \"$path\". This folder may only allow reading.")
        }
        val old = before?.let { bytes(it, path, MAX_OLD) }
        fun put(content: ByteArray) = (resolver.openOutputStream(target, "wt") ?: throw ChatException("Couldn't write \"$path\".")).use { it.write(content) }
        try {
            put(bytes)
        } catch (e: Exception) {
            // Half a file is worse than none, or than the one that was there.
            runCatching { if (old != null) put(old) else DocumentsContract.deleteDocument(resolver, target) }
            throw e
        }
        find(path)?.version ?: throw ChatException("\"$path\" was saved under another name, because Android didn't allow that one.")
    }

    private companion object { const val MAX_OLD = 50L * 1024 * 1024 }
}
