package app.swarm.core

import app.swarm.core.ChatSync.Companion.join
import app.swarm.core.ChatSync.Companion.local
import app.swarm.core.ChatSync.Companion.shared
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatSyncTest {
    private fun message(id: String, parent: String?, at: Long, device: String? = null) =
        Message(id, parent, if (parent == null) Role.USER else Role.ASSISTANT, id, model = ModelRef("p", "m", device), createdAt = at)

    @Test fun `joins the same way round whichever goes first`() {
        val base = Conversation("c", "Old", 1, 5, listOf(message("a", null, 1), message("b", "a", 2)), "b", ModelRef("p", "m"))
        val phone = base.copy(title = "Renamed", titledAt = 7).shared("phone")
        val pc = base.copy(messages = base.messages.map { it.copy(model = it.model!!.copy(device = "phone")) } + message("c", "b", 3), leafId = "c", updatedAt = 10).shared("pc")
        val joined = join(phone, pc)
        assertEquals(joined, join(pc, phone))
        assertEquals(joined, join(joined, pc))
        assertEquals("Renamed", joined.title)
        assertEquals(listOf("a", "b", "c"), joined.messages.map { it.id })
        assertEquals(listOf("phone", "phone", "pc"), joined.messages.map { it.model!!.device })
        assertEquals(joined, joined.local("pc").shared("pc"))
        assertEquals(null, joined.local("pc").messages.last().model!!.device)
    }

    @Test fun `settles changes made in the same moment`() {
        val a = Conversation("c", "One", 1, 5, listOf(message("a", null, 1, "x").copy(text = "1")), "a")
        val b = a.copy(title = "Two", messages = listOf(message("a", null, 1, "x").copy(text = "2")))
        assertEquals(join(a.shared("x"), b.shared("y")), join(b.shared("y"), a.shared("x")))
    }

    @Test fun `joins changes to a project made on two devices`() {
        fun file(name: String) = Attachment(name, name, "text/plain", 1, AttachmentKind.TEXT)
        val start = Project("p", "").changed(null, Project("p", "Garden", "Old", listOf(file("a"), file("b"))), 1)
        val phone = start.changed(start, start.copy(files = listOf(file("b"), file("c"))), 5)
        // Opened before the other's changes came in, so only its own count.
        val pc = start.changed(start, start.copy(name = "Yard", instructions = "New", files = start.files + file("d")), 3)
        val joined = phone.join(pc)
        assertEquals(joined, pc.join(phone))
        assertEquals(joined, joined.join(phone))
        assertEquals(listOf("Yard", "New", "b", "c", "d"), listOf(joined.name, joined.instructions) + joined.files.map { it.id })
        assertEquals(true, joined.join(Project("p", "", deleted = true)).deleted)
    }

    @Test fun `joins a project's icon, colour and group`() {
        val start = Project("p", "").changed(null, Project("p", "Garden", icon = "garden"), 1)
        assertEquals(0L, start.groupAt)
        val here = start.changed(start, start.copy(icon = "🌱"), 5)
        val there = start.changed(start, start.copy(group = " Personal ", color = "green"), 3)
        val joined = here.join(there)
        assertEquals(joined, there.join(here))
        assertEquals(listOf("🌱", "green", "Personal", "Garden"), listOf(joined.icon, joined.color, joined.group, joined.name))
        // A copy from before projects had these doesn't take them away.
        assertEquals(joined, joined.join(Project("p", "Garden", namedAt = 1)))
    }

    @Test fun `takes one emoji as an icon`() {
        assertEquals("🌱", emojiIn(" 🌱🌻"))
        assertEquals("👩‍🌾", emojiIn("👩‍🌾 farm"))
        assertEquals("🇦🇺", emojiIn("🇦🇺"))
        assertEquals("1️⃣", emojiIn("1️⃣"))
        listOf("", "home", "é", "日本", "1").forEach { assertEquals(null, emojiIn(it)) }
    }

    @Test fun `keeps a chat in its project`() {
        val base = Conversation("c", "T", 1, 5, listOf(message("a", null, 1, "x")), "a")
        val moved = base.copy(projectId = "p", projectAt = 6)
        val later = base.copy(updatedAt = 10)
        assertEquals("p", join(moved, later).projectId)
        assertEquals("p", join(later, moved).projectId)
    }
}
