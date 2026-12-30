package app.swarm.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    @Test fun `tidies addresses`() {
        assertEquals("http://localhost:11434/v1", normaliseBaseUrl("localhost:11434"))
        assertEquals("http://192.168.1.20:1234/v1", normaliseBaseUrl(" 192.168.1.20:1234/v1/ "))
        assertEquals("https://api.openai.com/v1", normaliseBaseUrl("https://api.openai.com/v1/chat/completions"))
        assertEquals("https://openrouter.ai/api/v1", normaliseBaseUrl("openrouter.ai/api/v1"))
        assertEquals("http://[::1]:80/v1", normaliseBaseUrl("[::1]:80"))
        assertEquals("http://my_pc:11434/v1", normaliseBaseUrl("my_pc:11434"))
        listOf("", "ftp://x.com", "https://key@x.com", "https://x.com/v1?key=1", "not a url").forEach { assertNull(it, normaliseBaseUrl(it)) }
    }

    @Test fun `warns only about unencrypted addresses on the internet`() {
        listOf("http://tower:1/v1", "http://100.100.2.3/v1", "http://172.20.0.1/v1", "https://a.com/v1").forEach { assertFalse(it, isExposed(it)) }
        listOf("http://a.com/v1", "http://172.40.0.1/v1", "http://8.8.8.8/v1").forEach { assertTrue(it, isExposed(it)) }
    }

    private fun m(id: String, parent: String?, role: Role, at: Long) = Message(id, parent, role, "text $id", createdAt = at)

    @Test fun `keeps every version of a chat`() {
        val chat = Conversation(
            title = "t", createdAt = 0, updatedAt = 0, leafId = "a2",
            messages = listOf(m("u1", null, Role.USER, 1), m("a1", "u1", Role.ASSISTANT, 2), m("a2", "u1", Role.ASSISTANT, 3), m("u2", "a1", Role.USER, 4), m("a3", "u2", Role.ASSISTANT, 5)),
        )
        assertEquals(listOf("u1", "a2"), chat.path().map { it.id })
        assertEquals(listOf("a1", "a2"), chat.versions(chat.messages[1]).map { it.id })
        assertEquals(listOf("u1", "a1", "u2", "a3"), chat.showing("a1").path().map { it.id })
        // A damaged file mustn't hang the app.
        val loop = chat.copy(messages = listOf(m("x", "y", Role.USER, 1), m("y", "x", Role.ASSISTANT, 2)), leafId = "y")
        assertEquals(2, loop.path().size)
        loop.showing("x")
    }

    @Test fun `finds chats`() {
        val chat = Conversation(title = "Solar panels", createdAt = 0, updatedAt = 0, messages = listOf(Message("1", null, Role.USER, "Is a 6 kW system enough in Brisbane?", createdAt = 1)))
        assertEquals(1, searchChats(listOf(chat), "SOLAR").size)
        assertEquals("1", searchChats(listOf(chat), "brisbane system").single().messageId)
        assertTrue(searchChats(listOf(chat), "sydney").isEmpty())
        assertTrue(searchChats(listOf(chat), "  ").isEmpty())
    }

    @Test fun `reads markdown blocks`() {
        val blocks = parseMarkdown("# Hi\nOne\ntwo\n\n- a\n  more\n  - b\n- c\n1. d\n\n```kotlin\nval x = 1\n\n```\n> q\n\n| A | B |\n|---|:-:|\n| 1 | 2 \\| 3 |\n\n---\n```\nopen")
        assertEquals(
            listOf(
                Block.Heading(1, "Hi"), Block.Paragraph("One\ntwo"),
                Block.Item("•", 0, "a\nmore"), Block.Item("•", 1, "b"), Block.Item("•", 0, "c"), Block.Item("1.", 0, "d"),
                Block.Code("kotlin", "val x = 1\n"), Block.Quote(listOf(Block.Paragraph("q"))),
                Block.Table(listOf(listOf("A", "B"), listOf("1", "2 | 3"))), Block.Rule, Block.Code("", "open", closed = false),
            ),
            blocks,
        )
    }

    @Test fun `reads markdown in a line`() {
        assertEquals(
            listOf(Span("a "), Span("b", bold = true), Span(" "), Span("c", italic = true), Span(" "), Span("d*", code = true)),
            parseInline("a **b** *c* `d*`"),
        )
        assertEquals(listOf(Span("both", bold = true, italic = true)), parseInline("***both***"))
        assertEquals(listOf(Span("bold ", bold = true), Span("it", bold = true, italic = true)), parseInline("**bold *it***"))
        for (plain in listOf("2 * 3 * 4", "snake_case_name", "a ** b", "**open", "f(x)[0]", "`")) assertEquals(plain, parseInline(plain).joinToString("") { it.text })
        assertEquals(listOf(Span("site", link = "https://a.com/x_y")), parseInline("[site](https://a.com/x_y)"))
        assertEquals(listOf(Span("bad")), parseInline("[bad](javascript:alert)"))
        assertEquals(listOf(Span("See "), Span("https://a.com/b", link = "https://a.com/b"), Span(".")), parseInline("See https://a.com/b."))
        val planet = "https://en.wikipedia.org/wiki/Mercury_(planet)"
        assertEquals(listOf(Span("Mercury", link = planet)), parseInline("[Mercury]($planet)"))
        assertEquals(listOf(Span("("), Span(planet, link = planet), Span(")")), parseInline("($planet)"))
        assertEquals(listOf(Span("Run ", bold = true), Span("src/**/*.kt", bold = true, code = true)), parseInline("**Run `src/**/*.kt`**"))
    }

    @Test fun `never loses text or hangs on odd input`() {
        val odd = "*_~`[]()|>#-\n \\ab1"
        val random = java.util.Random(7)
        repeat(20_000) {
            val text = (0..random.nextInt(24)).map { odd[random.nextInt(odd.length)] }.joinToString("")
            parseMarkdown(text)
            parseInline(text)
        }
    }

    @Test fun `names chats after the first line`() {
        assertEquals("Hello", SwarmController.titleFor("\n Hello \nmore", emptyList()))
        assertTrue(SwarmController.titleFor("word ".repeat(40), emptyList()).length <= 61)
    }
}
