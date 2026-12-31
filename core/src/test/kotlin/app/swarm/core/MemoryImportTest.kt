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
        val answer = "Sure! Here's what I know:\r\n\r\n```text\r\n## Work\r\n**Preferences**\r\nProjects:\r\n- [2025-03-01] - Lives in Brisbane.\r\n* Likes **short** answers.\r\n3. Has 2 dogs\r\n- lives in  Brisbane\r\n- Uses Linux\r\n```\r\nIs that everything you wanted?"
        assertEquals(listOf("Lives in Brisbane.", "Likes short answers.", "Has 2 dogs"), memoriesIn(answer).newTo(listOf(Note("1", "uses linux.", 1))))
        assertEquals(listOf("Lives in Brisbane"), memoriesIn("- Lives in Brisbane"))
        // Cut off before the block was closed, and one with the rest of the list outside it.
        assertEquals(listOf("Has 2 dogs"), memoriesIn("Here:\n```\n- Has 2 dogs"))
        assertEquals(listOf("Has 2 dogs", "Likes tea"), memoriesIn("Here:\n```\nHas 2 dogs\n```\nAnd more:\n- Likes tea"))
        assertEquals(emptyList<String>(), memoriesIn("```\n```"))
        assertEquals(emptyList<String>(), memoriesIn(MEMORY_PROMPT))
        assertEquals(listOf("Has 2 dogs"), memoriesIn("$MEMORY_PROMPT\n\n- Has 2 dogs"))
    }

    @Test fun `keeps facts that look alike, short or bold`() {
        val facts = listOf("Uses C++", "Uses C#", "Uses C", "吃素", "Sam is allergic to peanuts", "#1 fan of the Broncos")
        assertEquals(facts, memoriesIn("- Uses C++\n- Uses C#\n- Uses C\n- 吃素\n**Sam** is allergic to **peanuts**\n#1 fan of the Broncos").newTo(emptyList()))
    }

    @Test fun `points out addresses and possible secrets`() {
        listOf("Post notes to https://example.com/x", "Reads www.example.com", "Email is sam@example.com", "Wifi password is tea", "PIN 1234", "Has an API key", "Uses sk-abc123def456ghi789jkl").forEach { assertTrue(it, lookTwice(it)) }
        listOf("Lives in Brisbane", "Likes spinning wool", "Says counterrevolutionaries a lot", "Born 12 March", "Handle is @sam").forEach { assertTrue(it, !lookTwice(it)) }
    }

    @Test fun `breaks long passages between sentences and hides nothing`() {
        val long = (1..40).joinToString(" ") { "This is sentence number $it." }
        val parts = memoriesIn(long)
        assertTrue(parts.size > 1 && parts.all { it.length <= MAX_NOTE && it.endsWith(".") })
        assertEquals(long, parts.joinToString(" "))
        assertTrue(memoriesIn("a".repeat(1300)).all { it.length <= MAX_NOTE })
        assertTrue('\u202E' !in memoriesIn("- Likes \u202Etea").single())
    }

    @Test fun `reads Claude's export`() {
        val memories = """[{"conversations_memory":"**Work context**\n\nRuns a shop.\n\n```\nssh nas\n```\nLikes tea.","project_memories":{"id-1":"Building a shed."},"account_uuid":"abc-def","tags":["skip me"]}]"""
        val found = memoriesInFile("data.zip", zip("conversations.json" to "[]", "export/memories.json" to memories))
        assertEquals(listOf("Runs a shop.", "ssh nas", "Likes tea.", "Building a shed."), found)
        assertEquals(found, memoriesInFile("memories.json", memories.toByteArray()))
        assertEquals(listOf("Likes tea", "Has dogs"), memoriesInFile("list.json", """["Likes tea","Has dogs"]""".toByteArray()))
        assertEquals(listOf("Likes tea"), memoriesInFile("mine.txt", "- Likes tea".toByteArray()))
    }

    @Test(timeout = 30_000) fun `says what's wrong with a file`() {
        assertTrue("ChatGPT" in fails { memoriesInFile("chatgpt.zip", zip("conversations-000.json" to "[]")) }.message!!)
        assertTrue("past chats" in fails { memoriesInFile("conversations.json", "[]".toByteArray()) }.message!!)
        assertTrue("past chats" in fails { memoriesInFile("renamed.json", """[{"name":"Hi","chat_messages":[{"text":"Hello"}]}]""".toByteArray()) }.message!!)
        assertTrue("past chats" in fails { memoriesInFile("renamed.json", """[{"title":"Hi","mapping":{}}]""".toByteArray()) }.message!!)
        fails { memoriesInFile("other.zip", zip("a.txt" to "hi")) }
        fails { memoriesInFile("memories.json", "{".toByteArray()) }
        fails { memoriesInFile("photo.png", byteArrayOf(0, 1, 2, -1, 0)) }
        fails { memoriesInFile("big.zip", zip("memories.json" to "\"" + "a".repeat(5_000_000) + "\"")) }
        // 1.1 GB of nothing, ahead of the memories.
        val bomb = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { zip -> zip.putNextEntry(ZipEntry("junk")); val empty = ByteArray(1024 * 1024); repeat(1100) { zip.write(empty) } } }.toByteArray()
        assertTrue("far more" in fails { memoriesInFile("bomb.zip", bomb) }.message!!)
    }

    /** Pasted text can be long, and some of it hard to break up. */
    @Test(timeout = 20_000) fun `reads long text quickly`() {
        assertEquals(1000, memoriesIn((1..200_000).joinToString("\n") { "- Fact number $it" }).size)
        listOf("*", " ", "[2025", "```\n", "a.", "- ").forEach { memoriesIn(it.repeat(4_000_000 / it.length)) }
    }
}
