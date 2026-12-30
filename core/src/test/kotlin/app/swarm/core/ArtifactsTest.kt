package app.swarm.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactsTest {
    private fun reply(id: String, text: String, state: MessageState = MessageState.DONE) = Message(id, null, Role.ASSISTANT, text, createdAt = 1, state = state)

    @Test fun `finds what was made, and its versions`() {
        val page = "<!doctype html><title>Budget</title><p>1"
        val found = artifacts(listOf(
            reply("a", "Here:\n\n```html name=budget.html\n$page\n```\n\nand\n\n```kotlin\nval x = 1\n```"),
            reply("b", "Changed:\n\n```html title=\"Budget.html\"\n${page}2\n```\n\n````markdown file=\"Read me.md\"\n# Hi\n```\ncode\n```\n````"),
            reply("c", "```svg\n<svg/>\n```\n\n```python:tools/run.py\nprint()", MessageState.STREAMING),
        ))
        assertEquals(listOf("budget.html", "read me.md", "c/0", "tools/run.py"), found.map { it.key })
        assertEquals(listOf(ArtifactKind.PAGE, ArtifactKind.DOCUMENT, ArtifactKind.DRAWING, ArtifactKind.CODE), found.map { it.kind })
        assertEquals(listOf("a", "b"), found[0].versions.map { it.messageId })
        assertEquals("# Hi\n```\ncode\n```", found[1].versions.single().code)
        assertEquals(listOf(true, false), found.takeLast(2).map { it.versions.single().finished })
        assertEquals(listOf("Budget.html", "Read me.md", "Drawing.svg", "run.py"), found.map { it.fileName() })
    }

    @Test fun `goes by its own title when it has no name`() {
        val found = artifacts(listOf("One", "Two").map { reply(it, "```html\n<html><title>My page</title>$it\n```") })
        assertEquals("My page" to 2, found.single().name to found.single().versions.size)
        assertEquals("My page.html", found.single().fileName())
    }

    @Test fun `leaves snippets alone`() {
        assertTrue(artifacts(listOf(reply("a", "```html\n<b>hi</b>\n```\n\n```bash\nls\n```"))).isEmpty())
        val code = parseMarkdown("```js\nx\n```").single() as Block.Code
        assertEquals("js", code.language)
        assertNull(code.name)
    }

    @Test fun `boxes a page in`() {
        val page = boxedPage("<p title=\"a\">&amp;</p></iframe><script>x</script>")
        assertTrue("srcdoc=\"<p title=&quot;a&quot;>&amp;amp;</p></iframe><script>x</script>\"" in page)
        assertFalse("allow-same-origin" in page)
    }
}
