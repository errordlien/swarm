package app.swarm.core

import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue

class MemoryImportTest {
    private fun fails(block: () -> Unit): ChatException = assertThrows(ChatException::class.java) { block() }

    private fun zip(vararg files: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip -> files.forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() } }
    }.toByteArray()

    @Test fun `takes the facts out of an answer`() {
        val answer = "Sure! Here's what I know:\r\n\r\n```text\r\n## Work\r\n**Preferences:**\r\n- [2025-03-01] - Lives in Brisbane.\r\n* Likes **short** answers.\r\n3. Has 2 dogs\r\n- lives in Brisbane\r\n- Uses Linux\r\n```\r\nIs that everything you wanted?"
        assertEquals(listOf("Lives in Brisbane.", "Likes short answers.", "Has 2 dogs"), findMemories(answer, listOf(Note("1", "uses linux.", 1))))
        assertEquals(listOf("Lives in Brisbane"), findMemories("- Lives in Brisbane", emptyList()))
        // Cut off before the block was closed.
        assertEquals(listOf("Has 2 dogs"), findMemories("Here:\n```\n- Has 2 dogs", emptyList()))
        assertEquals(emptyList<String>(), findMemories("```\n```", emptyList()))
    }

    @Test fun `breaks long passages between sentences and hides nothing`() {
        val long = (1..40).joinToString(" ") { "This is sentence number $it." }
        val parts = findMemories(long, emptyList())
        assertTrue(parts.size > 1 && parts.all { it.length <= MAX_NOTE && it.endsWith(".") })
        assertEquals(long, parts.joinToString(" "))
        assertTrue(findMemories("a".repeat(1300), emptyList()).all { it.length <= MAX_NOTE })
        assertTrue('\u202E' !in findMemories("- Likes \u202Etea", emptyList()).single())
    }

    @Test fun `reads Claude's export`() {
        val memories = """[{"conversations_memory":"**Work context**\n\nRuns a shop.\n\nLikes tea.","project_memories":{"id-1":"Building a shed."},"account_uuid":"abc-def"}]"""
        val text = memoryFileText("data.zip", zip("conversations.json" to "[]", "export/memories.json" to memories))
        assertEquals(listOf("Runs a shop.", "Likes tea.", "Building a shed."), findMemories(text, emptyList()))
        assertEquals(text, memoryFileText("memories.json", memories.toByteArray()))
        assertEquals("- Likes tea", memoryFileText("mine.txt", "- Likes tea".toByteArray()))
    }

    @Test fun `says what's wrong with a file`() {
        assertTrue("ChatGPT" in fails { memoryFileText("chatgpt.zip", zip("conversations-000.json" to "[]")) }.message!!)
        fails { memoryFileText("other.zip", zip("a.txt" to "hi")) }
        fails { memoryFileText("memories.json", "{".toByteArray()) }
        fails { memoryFileText("photo.png", byteArrayOf(0, 1, 2, -1, 0)) }
        fails { memoryFileText("big.zip", zip("memories.json" to "\"" + "a".repeat(5_000_000) + "\"")) }
    }
}
