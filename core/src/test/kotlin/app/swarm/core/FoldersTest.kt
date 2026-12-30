package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

/** A folder in memory, which searches the way network folders do. */
internal class FakeFiles(vararg files: Pair<String, String>) : FolderFiles {
    val files = files.toMap().toMutableMap()
    var reads = 0
    override suspend fun list(path: String): List<FolderEntry> {
        val top = if (path.isEmpty()) "" else "$path/"
        val inside = files.keys.filter { it.startsWith(top) }.map { it.removePrefix(top) }
        if (inside.isEmpty()) throw missingFolder(path)
        return inside.map { FolderEntry(it.substringBefore('/'), '/' in it) }.distinct()
    }
    override suspend fun read(path: String, limit: Long) = files[path]?.let { reads++; FileContent(it.encodeToByteArray(), version(path)!!) } ?: throw missingFile(path)
    override suspend fun version(path: String) = files[path]?.hashCode()?.toString()
    override suspend fun write(path: String, bytes: ByteArray, over: String?): String {
        if (version(path) != over) throw ChangedException(path)
        files[path] = bytes.decodeToString()
        return version(path)!!
    }
}

class FoldersTest {
    @get:Rule val folder = TemporaryFolder()
    private val notes = FakeFiles("a.md" to "one\ntwo", "sub/b.md" to "Two more", "build/c.md" to "two")
    private val old = FakeFiles("x.txt" to "two")
    private val tools = fileTools(listOf(Mount("Notes", "Here", "1", false, notes), Mount("Old", "There", "2", true, old)))
    private fun run(name: String, vararg args: Pair<String, String>) = runBlocking { tools.first { it.name == name }.run(JsonObject(args.associate { it.first to JsonPrimitive(it.second) })) }

    @Test fun `finds the right folder by name`() {
        assertEquals("Notes/ (Here)\nOld/ (There, read only)", run("list_folder").text)
        assertEquals("a.md\nbuild/\nsub/", run("list_folder", "path" to "/notes/").text)
        assertEquals("one\ntwo\n", run("read_file", "path" to "Notes/a.md").text)
        assertEquals("Notes/a.md:2: two\nNotes/sub/b.md:1: Two more\nOld/x.txt:1: two", run("search_files", "text" to "two").text)
        assertEquals("Notes/sub/b.md:1: Two more", run("search_files", "text" to "two", "path" to "Notes/sub").text)
        assertEquals("Notes/a.md:2: two", run("search_files", "text" to "two", "path" to "Notes/a.md").text)
        listOf("a.md", "Notes/../Old/x.txt", "Notes\\..\\x", "C:\\x", "../x").forEach { assertTrue(it, run("read_file", "path" to it).failed) }
        assertTrue(run("write_file", "path" to "Old/x.txt", "content" to "").text.contains("reading only"))
        assertTrue(run("write_file", "path" to "Notes", "content" to "").failed)
    }

    @Test fun `doesn't undo someone else's change`() {
        run("read_file", "path" to "Notes/a.md")
        notes.files["a.md"] = "theirs"
        assertTrue(run("write_file", "path" to "Notes/a.md", "content" to "mine").text.contains("has changed since"))
        assertEquals("theirs", notes.files["a.md"])
        run("read_file", "path" to "Notes/a.md")
        assertEquals("Replaced Notes/a.md.", run("write_file", "path" to "Notes/a.md", "content" to "mine").text)
        assertEquals("Changed Notes/a.md.", run("edit_file", "path" to "Notes/a.md", "old_text" to "mine", "new_text" to "ours").text)
        assertEquals("Replaced Notes/a.md.", run("write_file", "path" to "Notes/a.md", "content" to "again").text)
        // The same on a disk, where the time and size tell.
        val files = LocalFiles(folder.root)
        runBlocking {
            val first = files.write("a", "1".encodeToByteArray(), null)
            File(folder.root, "a").writeText("22")
            assertTrue(runCatching { files.write("a", "3".encodeToByteArray(), first) }.exceptionOrNull() is ChangedException)
            assertTrue(runCatching { files.write("a", "3".encodeToByteArray(), null) }.exceptionOrNull() is ChangedException)
        }
    }

    @Test fun `asks per folder, and offers no changes where there can't be any`() {
        val write = tools.first { it.name == "write_file" }
        fun args(path: String) = JsonObject(mapOf("path" to JsonPrimitive(path)))
        assertEquals("1" to "Here", write.covers(args("Notes/x")) to write.about(args("Notes/x")))
        assertFalse(write.covers(args("Notes/x")) == write.covers(args("Old/x")))
        assertEquals(listOf("list_folder", "read_file", "search_files"), fileTools(listOf(Mount("Old", "", "2", true, old))).map { it.name })
    }

    @Test fun `links made on two devices are joined`() {
        val base = Project("p", "Garden")
        val a = ProjectFolder("a", "A", FolderKind.DEVICE)
        val b = ProjectFolder("b", "B", FolderKind.DEVICE)
        val one = base.changed(base, base.linking(a), 5)
        val two = base.changed(base, base.linking(b), 6)
        val joined = one.join(two)
        assertEquals(joined, two.join(one))
        assertEquals(listOf("A", "B"), joined.links.map { it.name })
        val without = joined.changed(joined, joined.unlinking("a"), 1)
        assertEquals(listOf("B"), without.join(joined).links.map { it.name })
        assertEquals(without, joined.join(without))
        assertTrue(without.folders.first { it.gone }.where.isEmpty())
    }
}
