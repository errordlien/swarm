package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException

/** What a server says about one thing. */
internal class DriveEntry(val name: String, val folder: Boolean, val size: Long, val version: String)

/** An open, blocking connection to a folder on another computer. Used by one thread at a time. */
internal interface Drive : Closeable {
    /** Quick, and fails if the connection has died. */
    fun check()
    /** Null if there's nothing there. */
    fun find(path: List<String>): DriveEntry?
    /** Fails if it isn't a folder. */
    fun list(path: List<String>): List<DriveEntry>
    fun read(path: List<String>, limit: Long): ByteArray
    fun makeFolder(path: List<String>)
    /** Puts all of it there or none of it, over what's there already. */
    fun put(path: List<String>, bytes: ByteArray)
    fun remove(path: List<String>)
}

/** A folder behind a connection that's opened when it's needed, kept for the next question, and closed after a quiet minute. */
internal class DriveFiles(private val scope: CoroutineScope, private val connect: () -> Drive) : FolderFiles, Closeable {
    private val turn = Mutex()
    @Volatile private var open: Drive? = null
    @Volatile private var usedAt = 0L

    private suspend fun <T> use(work: (Drive) -> T): T = turn.withLock {
        try {
            coroutineScope {
                // These libraries don't notice being told to stop, but they do notice their connection going.
                val job = async(Dispatchers.IO) {
                    open?.let { old -> if (System.nanoTime() - usedAt > FRESH_NS && runCatching { old.check() }.isFailure) drop() }
                    work(open ?: connected().also { open = it })
                }
                try {
                    job.await()
                } catch (e: Exception) {
                    if (stopped(e)) withContext(NonCancellable) { drop() }
                    throw e
                }
            }
        } catch (e: ChatException) {
            throw e
        } catch (e: IOException) {
            withContext(NonCancellable) { drop() }
            throw ChatException("Lost the connection to that folder. Try again.", e)
        } finally {
            usedAt = System.nanoTime()
            if (open != null) scope.launch {
                delay(QUIET_MS)
                turn.withLock { if (System.nanoTime() - usedAt >= QUIET_MS * 1_000_000) drop() }
            }
        }
    }

    /** There's nothing to close until it's connected, so if nobody wants it any more, it's left to finish on its own. */
    private suspend fun connected(): Drive {
        val coming = scope.async(Dispatchers.IO) { runCatching(connect) }
        try {
            return coming.await().getOrThrow()
        } catch (e: CancellationException) {
            scope.launch { coming.await().getOrNull()?.let { late -> withContext(Dispatchers.IO) { late.close() } } }
            throw e
        }
    }

    private suspend fun drop() = withContext(Dispatchers.IO) { close() }

    override fun close() {
        val old = open
        open = null
        runCatching { old?.close() }
    }

    private fun Drive.file(path: String): DriveEntry? = pathParts(path).let { parts ->
        if (parts.isEmpty()) throw ChatException("That's a folder.")
        find(parts)?.also { if (it.folder) throw ChatException("\"$path\" is a folder.") }
    }

    override suspend fun list(path: String) = use { drive -> drive.list(pathParts(path)).map { FolderEntry(it.name, it.folder) } }

    override suspend fun read(path: String, limit: Long) = use { drive ->
        val file = drive.file(path) ?: throw missingFile(path)
        if (file.size > limit) throw tooBig(path, limit)
        FileContent(drive.read(pathParts(path), limit), file.version)
    }

    override suspend fun version(path: String) = use { it.file(path)?.version }

    override suspend fun write(path: String, bytes: ByteArray, over: String?) = use { drive ->
        if (drive.file(path)?.version != over) throw ChangedException(path)
        val parts = pathParts(path)
        for (depth in 1 until parts.size) {
            val folder = parts.take(depth)
            val there = drive.find(folder)
            if (there == null) drive.makeFolder(folder) else if (!there.folder) throw ChatException("\"${folder.joinToString("/")}\" is a file, not a folder.")
        }
        drive.put(parts, bytes)
        drive.file(path)?.version ?: throw missingFile(path)
    }

    override suspend fun delete(path: String, over: String) = use { drive ->
        if (drive.file(path)?.version != over) throw ChangedException(path)
        drive.remove(pathParts(path))
    }

    private companion object {
        const val FRESH_NS = 5_000_000_000L
        const val QUIET_MS = 60_000L
    }
}

/** The name a new version waits under until all of it has arrived. */
internal fun waitingName(name: String) = ".${name.take(100)}.${randomBytes(4).joinToString("") { "%02x".format(it) }}.swarm"
