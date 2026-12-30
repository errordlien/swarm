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
        assertEquals(listOf("Budget.html", "Read me.md", "Drawing", "tools/run.py"), found.map { it.name })
        assertEquals(listOf(ArtifactKind.PAGE, ArtifactKind.DOCUMENT, ArtifactKind.DRAWING, ArtifactKind.CODE), found.map { it.kind })
        assertEquals(listOf(spot("a", 0, 0), spot("b", 0, 0)), found[0].versions.map { it.spot })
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
        assertTrue("<p title=&quot;a&quot;>&amp;amp;</p></iframe><script>x</script>\"" in page)
        assertTrue("srcdoc=\"<!-- hi --><!DOCTYPE html><script>" in boxedPage("<!-- hi --><!DOCTYPE html><title>x</title>"))
        assertFalse("allow-same-origin" in page)
    }

    @Test fun `keeps different things apart`() {
        val stock = "```html\n<!doctype html><title>Document</title>\n```"
        assertEquals(2, artifacts(listOf(reply("a", stock), reply("b", stock))).size)
        val notes = "```html\n<!doctype html><title>Notes</title>\n```"
        assertEquals(3, artifacts(listOf(reply("a", "$notes\n\n$notes\n\n```md\n# Notes\n```"))).size)
    }

    @Test fun `saves under sensible names`() {
        fun name(fence: String, code: String = "x") = artifacts(listOf(reply("a", "```$fence\n$code\n```"))).single().fileName()
        assertEquals("Dockerfile", name("dockerfile name=Dockerfile"))
        assertEquals(".gitignore", name("text name=.gitignore"))
        assertEquals("Load data.py", name("python title=\"Load data\""))
        assertEquals("Release notes v1.2.html", name("html", "<!doctype html><title>Release notes v1.2</title>"))
    }

    /** What's open is found by its spot, so that can't move as more arrives. */
    @Test fun `stays put while it's being written`() {
        val whole = "Sure.\n\n```html\n<!doctype html><html><title>Budget</title><p>1\n```\n\nDone."
        val spots = (whole.indexOf("<html>") + 6..whole.length).map { artifacts(listOf(reply("a", whole.take(it), MessageState.STREAMING))).single().versions.single().spot }
        assertEquals(setOf(spot("a", 0, 0)), spots.toSet())
    }
}
