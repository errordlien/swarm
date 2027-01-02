package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files

/** Against real servers, which scripts/test-folder-servers.sh starts. Skipped without them. */
class NetworkFoldersTest {
    private val dir = System.getenv("SWARM_TEST_FOLDERS")?.let(::File)
    private val scope = CoroutineScope(Dispatchers.Default)
    /** Each run gets a folder of its own there. */
    private val run = newId().take(8)
    private val linked = LinkedFolders(FolderPlaces(null, network = true), { SwarmState() }, scope, { null }, { error("Not here") }) { _, _, _ -> error("Nobody to ask") }

    private fun open(kind: FolderKind, address: String, user: String? = "swarmtest", password: String? = "folder-pass", key: String? = null, hostKey: String? = null) =
        linked.connect(HeldFolder(kind, networkAddress(kind, address), user = user, hostKey = hostKey), password, key)

    private suspend fun problem(files: FolderFiles) = runCatching { files.list("") }.exceptionOrNull().let { assertTrue("$it", it is ChatException); it as ChatException }
    private suspend fun hostKey() = (problem(open(FolderKind.SFTP, "127.0.0.1:2220/")) as NewServerException).key

    /** What every kind of folder has to do. [share] is the same folder on this disk. */
    private suspend fun works(files: FolderFiles, share: File, name: String) {
        File(share, "$name/sub").mkdirs()
        File(share, "$name/a [1]*?#%20 é.txt").writeText("one\nTwo")
        share.walk().forEach { it.setReadable(true, false); it.setWritable(true, false); it.setExecutable(it.isDirectory, false) }
        assertEquals(setOf("a [1]*?#%20 é.txt" to false, "sub" to true), files.list(name).map { it.name to it.folder }.toSet())
        assertEquals("one\nTwo", files.read("$name/a [1]*?#%20 é.txt", 100).bytes.decodeToString())
        assertEquals(listOf("$name/a [1]*?#%20 é.txt:2: Two"), files.search(name, "two").lines)
        checks(files, share, name)
    }

    private suspend fun checks(files: FolderFiles, share: File, name: String) {
        assertNull(files.version("$name/new/b.txt"))
        assertTrue(runCatching { files.read("$name/none", 9) }.exceptionOrNull()!!.message!!.startsWith("There's no file"))
        assertTrue(runCatching { files.list("$name/none") }.exceptionOrNull()!!.message!!.startsWith("There's no folder"))
        val first = files.write("$name/new/deep [x]/b.txt", "hello".encodeToByteArray(), null)
        assertEquals("hello", File(share, "$name/new/deep [x]/b.txt").readText())
        assertEquals(first, files.version("$name/new/deep [x]/b.txt"))
        assertTrue(runCatching { files.write("$name/new/deep [x]/b.txt", "x".encodeToByteArray(), null) }.exceptionOrNull() is ChangedException)
        val second = files.write("$name/new/deep [x]/b.txt", "longer text".encodeToByteArray(), first)
        assertEquals("longer text", files.read("$name/new/deep [x]/b.txt", 100).bytes.decodeToString())
        assertFalse(first == second)
        assertTrue(runCatching { files.write("$name/new/deep [x]/b.txt", "x".encodeToByteArray(), first) }.exceptionOrNull() is ChangedException)
        assertTrue(runCatching { files.read("$name/new/deep [x]/b.txt", 3) }.isFailure)
        val extra = files.write("$name/new/deep [x]/extra.txt", ByteArray(3), null)
        assertTrue(runCatching { files.delete("$name/new/deep [x]/extra.txt", "other") }.exceptionOrNull() is ChangedException)
        files.delete("$name/new/deep [x]/extra.txt", extra)
        // Nothing half written stays behind.
        assertEquals(listOf("b.txt"), File(share, "$name/new/deep [x]").list()!!.toList())
        val big = ByteArray(3_000_000) { (it * 31).toByte() }
        files.write("$name/big.bin", big, null)
        assertTrue(big.contentEquals(files.read("$name/big.bin", 5_000_000).bytes))
        assertTrue(runCatching { files.list("../") }.isFailure)
        (files as? Closeable)?.close()
        // Closed after a while, it opens again by itself.
        assertTrue(files.list(name).isNotEmpty())
        (files as? Closeable)?.close()
    }

    @Test fun `SMB`() = runBlocking {
        assumeTrue(dir != null)
        val share = File(dir, "share")
        val files = open(FolderKind.SMB, "\\\\127.0.0.1:4450\\files")
        // Windows doesn't allow these in names, so nor does SMB.
        File(share, "$run/sub").mkdirs()
        File(share, "$run/a é.txt").writeText("one\nTwo")
        share.walk().forEach { it.setReadable(true, false); it.setWritable(true, false); it.setExecutable(it.isDirectory, false) }
        assertEquals(setOf("a é.txt" to false, "sub" to true), files.list(run).map { it.name to it.folder }.toSet())
        assertEquals(listOf("$run/a é.txt:2: Two"), files.search(run, "two").lines)
        checks(files, share, run)
        assertTrue(runCatching { files.read("$run/a é.txt:stream", 9) }.exceptionOrNull()!!.message!!.contains("can't be a name"))
        assertTrue(open(FolderKind.SMB, "127.0.0.1:4450/files/$run").list("").any { it.name == "sub" })
        assertTrue(problem(open(FolderKind.SMB, "127.0.0.1:4450/files", password = "wrong")).message!!.contains("name and password"))
        assertTrue(problem(open(FolderKind.SMB, "127.0.0.1:4450/files", user = "nobody-here")).message!!.contains("guest"))
        assertTrue(problem(open(FolderKind.SMB, "127.0.0.1:4450/none")).message!!.contains("no share"))
        problem(open(FolderKind.SMB, "127.0.0.1:4450/files/none")).message!!.let { assertTrue(it, "no such folder" in it) }
        assertTrue(problem(open(FolderKind.SMB, "127.0.0.1:4450")).message!!.contains("name of the share"))
        // An open share, without an account.
        val guest = open(FolderKind.SMB, "127.0.0.1:4450/open", user = null, password = null)
        assertTrue(guest.list("").isNotEmpty())
        assertTrue(runCatching { guest.write("x", ByteArray(1), null) }.exceptionOrNull() is ChatException)
        SmbDrive(place("smb://127.0.0.1:4450/files"), "swarmtest", "folder-pass").use { assertTrue(it.encrypted) }
    }

    @Test fun `SFTP`() = runBlocking {
        assumeTrue(dir != null)
        val share = File(dir, "share")
        val key = hostKey()
        assertEquals(key, File(dir, "host_key.pub").readText().split(' ')[1])
        works(open(FolderKind.SFTP, "sftp://127.0.0.1:2220$share", hostKey = key), share, run)
        assertTrue("Post-quantum key exchange", Regex("kex: algorithm: (mlkem768x25519|sntrup761x25519)").containsMatchIn(File(dir, "sshd.log").readText()))
        val files = open(FolderKind.SFTP, "127.0.0.1:2220/$share/$run", password = "key-pass", key = File(dir, "user_key").readText(), hostKey = key)
        assertTrue(files.list("").any { it.name == "sub" })
        val link = File(share, "$run/link").toPath()
        Files.deleteIfExists(link)
        Files.createSymbolicLink(link, File(dir, "outside").toPath())
        assertTrue(runCatching { files.read("link/secret.txt", 99) }.exceptionOrNull()!!.message!!.contains("outside"))
        assertTrue(runCatching { files.write("link/x", ByteArray(1), null) }.exceptionOrNull()!!.message!!.contains("outside"))
        assertTrue(files.search("", "hidden").lines.isEmpty())
        assertTrue(open(FolderKind.SFTP, "127.0.0.1:2220/~", hostKey = key).list("").none { it.name == run })
        assertTrue(problem(open(FolderKind.SFTP, "127.0.0.1:2220/", password = "wrong", hostKey = key)).message!!.contains("didn't accept"))
        assertTrue(problem(open(FolderKind.SFTP, "127.0.0.1:2220/nowhere", hostKey = key)).message!!.contains("no folder"))
        val other = File(dir, "user_key.pub").readText().split(' ')[1]
        assertTrue(problem(open(FolderKind.SFTP, "127.0.0.1:2220/", hostKey = other)).message!!.contains("has changed"))
    }

    @Test fun `WebDAV`() = runBlocking {
        assumeTrue(dir != null)
        works(open(FolderKind.WEBDAV, "http://127.0.0.1:8089/dav files/"), File(dir, "share"), run)
        assertTrue(open(FolderKind.WEBDAV, "http://127.0.0.1:8089/dav files/$run").list("").any { it.name == "sub" })
        assertTrue(problem(open(FolderKind.WEBDAV, "http://127.0.0.1:8089/dav files/", password = "wrong")).message!!.contains("name and password"))
        assertTrue(problem(open(FolderKind.WEBDAV, "http://127.0.0.1:8089/dav files/none")).message!!.contains("no folder"))
    }

    @Test fun `WebDAV doesn't trust what a server says`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val files = open(FolderKind.WEBDAV, server.url("/x").toString())
            fun answer(body: String) = server.enqueue(MockResponse(207, body = body))
            answer("""<!DOCTYPE a [<!ENTITY e SYSTEM "file:///etc/hostname">]><multistatus xmlns="DAV:"><response><href>/x/&e;</href></response></multistatus>""")
            assertTrue(problem(files).message!!.contains("odd answer"))
            // Things that aren't in the folder that was asked about.
            answer("""<multistatus xmlns="DAV:"><response><href>/x/</href><propstat><prop><resourcetype><collection/></resourcetype></prop></propstat></response><response><href>/y/a</href></response><response><href>/x/b%2F..%2Fc</href></response><response><href>/x/ok</href></response></multistatus>""")
            assertEquals(listOf("b/../c", "ok"), files.list("").map { it.name })
            server.enqueue(MockResponse(302, headers = okhttp3.Headers.headersOf("Location", "http://127.0.0.1:1/")))
            assertTrue(problem(files).message!!.contains("has moved"))
        }
    }

    @Test fun `tidies addresses`() {
        assertEquals("smb://tower/photos/2024", networkAddress(FolderKind.SMB, " \\\\tower\\photos\\2024\\ "))
        assertEquals("smb://tower/photos", networkAddress(FolderKind.SMB, "smb://tower/photos"))
        assertEquals("sftp://nas.lan:22/mnt/user", networkAddress(FolderKind.SFTP, "nas.lan:22/mnt/user/"))
        assertEquals("https://cloud.example/remote.php", networkAddress(FolderKind.WEBDAV, "cloud.example/remote.php"))
        assertEquals(RemotePlace("fd00::1", 445, listOf("a")), place("smb://[fd00::1]:445/a"))
        listOf("", "http://x/y", "me@tower/x", "tower/../x", "a b/c", "tower:99999/x").forEach { assertTrue(it, runCatching { networkAddress(FolderKind.SMB, it) }.exceptionOrNull() is ChatException) }
        assertTrue(runCatching { open(FolderKind.WEBDAV, "http://example.com/dav") }.exceptionOrNull()!!.message!!.contains("isn't encrypted"))
    }

    @Test fun `gives up straight away when told to`() = runBlocking {
        // Answers the phone, and says nothing.
        ServerSocket(0).use { silent ->
            for (kind in listOf(FolderKind.SMB, FolderKind.SFTP)) {
                val began = System.nanoTime()
                assertNull(withTimeoutOrNull(500) { open(kind, "127.0.0.1:${silent.localPort}/x", hostKey = null).list("") })
                assertTrue("$kind took ${(System.nanoTime() - began) / 1_000_000} ms", System.nanoTime() - began < 5_000_000_000)
            }
        }
    }
}
