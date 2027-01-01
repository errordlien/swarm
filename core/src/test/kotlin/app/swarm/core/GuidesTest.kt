package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentLinkedQueue

class GuidesTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secrets = object : SecretStore { @Volatile var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }
    private val asked = ConcurrentLinkedQueue<JsonObject>()
    private val answers = builtInGuides.first { it.id == "answers" }
    private val work = builtInGuides.first { it.id == "work" }

    @After fun end() { scope.cancel(); server.close() }

    private suspend fun open(): SwarmController {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "GET") return MockResponse(code = 404)
                asked += parse(request.body!!.utf8()) as JsonObject
                return MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
            }
        }
        server.start()
        ChatStore(folder.root).saveSettings(Settings(providers = listOf(Provider("p", "Home", server.url("/v1").toString())), model = ModelRef("p", "m1"), instructions = "Call me Ann.", webPages = false, memory = false, localCode = false, noImages = true))
        return SwarmController(ChatStore(folder.root), secrets, scope).also { s -> withTimeout(15_000) { s.state.first { it.loaded } } }
    }
    private suspend fun SwarmController.told(text: String): String {
        assertTrue(send(text))
        withTimeout(15_000) { state.first { s -> s.open?.busy == false && s.open!!.path().any { it.text == text } } }
        return ((asked.last()["messages"] as JsonArray).first() as JsonObject).text("content").orEmpty()
    }
    private fun SwarmController.now(id: String, project: String? = null) = state.value.run { guides(project?.let(::project)) }.first { it.guide.id == id }

    @Test fun `everyone starts with Swarm's files, and can change them`() = runBlocking {
        val swarm = open()
        val first = swarm.told("Hi")
        builtInGuides.forEach { assertTrue(it.name, "[File: ${it.fileName}]\n${it.text}" in first) }
        assertTrue(first.indexOf("Call me Ann.") > first.indexOf("[End of these files.]"))

        swarm.saveGuide("Ignored", "- Answer in rhyme.", answers.id)
        swarm.switchGuide(work.id, false)
        val mine = swarm.saveGuide("Emails.md", "- Under ten lines.")
        val then = swarm.told("And now?")
        assertTrue("[File: Answers.md]\n- Answer in rhyme." in then && "[File: Emails.md]\n- Under ten lines." in then)
        assertTrue(answers.text !in then && work.text !in then)

        // Kept for the next start. What's as it came is left to Swarm.
        val saved = ChatStore(folder.root).loadSettings().guides.associateBy { it.id }
        assertEquals("- Answer in rhyme." to "", saved.getValue(answers.id).text to saved.getValue(work.id).text)
        assertTrue(swarm.now(answers.id).run { changed && !newer })
        swarm.saveGuide("", answers.text + "\n", answers.id)
        assertEquals("", swarm.state.value.settings.guides.first { it.id == answers.id }.text)
        assertFalse(swarm.now(answers.id).changed)
        swarm.dropGuide(mine.id)
        swarm.dropGuide(work.id)
        assertEquals(builtInGuides, swarm.state.value.guides().map { it.guide })
    }

    @Test fun `a project has files of its own and versions of the general ones`() = runBlocking {
        val swarm = open()
        listOf("p1", "p2").forEach { swarm.saveProject(Project(it, it, "Garden things.")) }
        swarm.saveGuide("", "- Long answers.", answers.id, "p1")
        swarm.saveGuide("Plants", "- Latin names.", projectId = "p1")
        swarm.switchGuide(work.id, false, "p1")
        // Off everywhere, but back on here.
        swarm.switchGuide("facts", false)
        swarm.switchGuide("facts", true, "p1")
        assertTrue(swarm.now(answers.id, "p1").run { general && ownVersion })

        swarm.openProject("p1"); swarm.goSolo(true)
        val one = swarm.told("Hi")
        assertTrue(listOf("- Long answers.", "- Latin names.", "[File: Facts.md]", "[File: Care.md]").all { it in one })
        assertTrue(answers.text !in one && work.text !in one)
        assertTrue(one.indexOf("- Long answers.") > one.indexOf("[File: Care.md]"))
        swarm.openProject("p2"); swarm.goSolo(true)
        val two = swarm.told("Hello")
        assertTrue(answers.text in two && work.text in two && "- Latin names." !in two && "[File: Facts.md]" !in two)

        // Changing something else about the project leaves them be.
        val before = swarm.state.value.project("p1")!!
        swarm.saveProject(before.copy(name = "Yard"), before)
        assertEquals("- Long answers.", swarm.now(answers.id, "p1").guide.text)
        swarm.dropGuide(answers.id, "p1")
        assertEquals(answers.text, swarm.now(answers.id, "p1").guide.text)
        swarm.switchGuide(work.id, true, "p1")
        swarm.switchGuide(work.id, false)
        assertFalse(swarm.now(work.id, "p1").guide.on)
        // After going back, it can be changed again.
        swarm.saveGuide("", "- Short ones.", answers.id, "p1")
        assertEquals("- Short ones.", swarm.now(answers.id, "p1").guide.text)
    }

    @Test fun `a newer Swarm leaves changed files alone and says so`() {
        val all = listOf(Guide(answers.id, "Answers", "- Mine.", basis = digest("An older one")), Guide(work.id, "Work", on = false)).general()
        assertEquals("- Mine.", all.first { it.guide.id == answers.id }.guide.text)
        assertTrue(all.first { it.guide.id == answers.id }.newer)
        all.first { it.guide.id == work.id }.let { assertEquals(work.text to false, it.guide.text to it.guide.on); assertFalse(it.newer) }
    }

    @Test fun `files that can't be used`() = runBlocking {
        val swarm = open()
        fun refused(name: String, text: String = "t", project: String? = null) = assertTrue(name, runCatching { swarm.saveGuide(name, text, projectId = project) }.exceptionOrNull() is ChatException)
        refused(""); refused(".md"); refused("X", " "); refused("answers.md"); refused("X", "t".repeat(Guide.MAX_TEXT + 1)); refused("X", project = "gone")
        fun read(name: String, text: String) = guideIn(name, text.encodeToByteArray())
        assertEquals("Style" to "- Be\u200B brief.".let(::visible), read("Style.md", "\uFEFF- Be\u200B brief.\n").let { it.name to it.text })
        listOf("a.pdf" to "x", "a.md" to "  ", "a.md" to "a\u0000b", "a.md" to "t".repeat(Guide.MAX_TEXT + 1)).forEach { (name, text) -> assertTrue(runCatching { read(name, text) }.exceptionOrNull() is ChatException) }
    }

    @Test fun `too much to send leaves whole files out, a project's own last`() {
        val general = (1..3).map { Guide("g$it", "G$it", "$it".repeat(9_000)) }.general().filter { !it.guide.builtIn }
        assertEquals(listOf("g1", "g2"), general.sent(false).map { it.guide.id })
        val all = listOf(Guide("own", "Own", "o".repeat(9_000), changedAt = 1)).within(general)
        assertEquals(listOf("g1", "own"), all.sent(true).map { it.guide.id })
    }

    @Test fun `devices come to the same files`() = runBlocking {
        val old = Guide(answers.id, "Answers", "- Old.", changedAt = 5)
        val new = old.copy(text = "- New.", changedAt = 6)
        val back = Guide(answers.id, "", changedAt = 7, deleted = true)
        listOf(old to new, new to back).forEach { (a, b) -> assertEquals(b, a.join(b)); assertEquals(b, b.join(a)) }
        val project = Project("p", "P")
        val state = MutableStateFlow(SwarmState(settings = Settings(guides = listOf(old), projects = listOf(project.copy(guides = listOf(old))))))
        val sync = ChatSync(state, ChatStore(folder.root)) {}
        // An older Swarm sends the project without any.
        sync.adopt(listOf(project), emptyList(), emptyList())
        assertEquals(listOf(old), state.value.settings.projects.single().guides)
        sync.adopt(listOf(project.copy(guides = listOf(new))), emptyList(), emptyList(), guided = listOf(new))
        assertEquals(listOf(new) to listOf(new), state.value.settings.run { guides to projects.single().guides })
    }

    /** They go with every message, to models at home too. */
    @Test fun `Swarm's own stay short`() {
        assertTrue(builtInGuides.sumOf { tokensIn(it.text) } < 1_000)
        assertEquals(builtInGuides.size, builtInGuides.map { it.id }.toSet().size)
    }
}
