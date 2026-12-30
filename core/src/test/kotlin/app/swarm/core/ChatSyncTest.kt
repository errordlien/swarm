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
        val phone = base.copy(title = "Renamed", changedAt = 20).shared("phone")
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
}
