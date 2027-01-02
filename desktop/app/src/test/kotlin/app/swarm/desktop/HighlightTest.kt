package app.swarm.desktop

import app.swarm.core.Ink
import app.swarm.core.inks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HighlightTest {
    private fun found(code: String, language: String) = inks(code, language).map { code.substring(it.start, it.end) to it.ink }

    @Test fun `finds words, text, numbers, notes and names`() {
        assertEquals(
            listOf("val" to Ink.WORD, "sum" to Ink.NAME, "12" to Ink.NUMBER, "\"a // b\"" to Ink.TEXT, "// done" to Ink.NOTE),
            found("val x = sum(12, \"a // b\") // done", "kotlin"),
        )
    }

    @Test fun `a hash only starts a note where it does`() {
        assertEquals(listOf("# hi" to Ink.NOTE), found("x # hi", "python"))
        assertEquals(emptyList<Any>(), found("a#b", "bash"))
        assertEquals(emptyList<Any>(), found("#b", "kotlin"))
    }

    @Test fun `an address isn't a note`() = assertEquals(emptyList<Any>(), found("https://example.com", "kotlin"))

    @Test fun `an apostrophe in a page isn't text`() = assertEquals(listOf("p" to Ink.WORD, "p" to Ink.WORD), found("<p>it's</p>", "html"))

    /** Replies arrive a piece at a time, so any code can stop anywhere. */
    @Test fun `half-written code is fine`() {
        val code = "fun a() = \"\"\"x\\\" 'q\n\"\"\" /* n */ + \"b\\\\\" + 'c\n`d\\\n` <!-- e --> 1.5 # f \"\\"
        listOf("kotlin", "python", "html", "sql", "js", "rust", "sh").forEach { language ->
            for (end in 0..code.length) {
                val some = inks(code.take(end), language)
                assertTrue(some.all { it.start < it.end && it.end <= end })
                assertTrue(some.zipWithNext().all { (a, b) -> a.end <= b.start })
            }
        }
    }

    @Test fun `plain text is left alone`() = assertEquals(emptyList<Any>(), found("for 12 things", "text"))
}
