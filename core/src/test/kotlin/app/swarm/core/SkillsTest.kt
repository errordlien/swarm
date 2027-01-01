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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

class SkillsTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secrets = object : SecretStore { @Volatile var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }
    private val answers = ConcurrentLinkedQueue<MockResponse>()
    private val asked = ConcurrentLinkedQueue<JsonObject>()
    @Volatile private var room = 32_000

    @After fun end() { scope.cancel(); server.close() }

    private fun says(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private fun uses(name: String, vararg args: Pair<String, String>): MockResponse {
        val said = buildJsonObject { args.forEach { (k, v) -> put(k, v) } }.toString()
        return MockResponse(body = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c0\",\"function\":{\"name\":\"$name\",\"arguments\":${JsonPrimitive(said)}}}]}}]}\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")
    }

    private suspend fun open(): SwarmController {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "GET") return if (request.url.encodedPath == "/api/ps") MockResponse(body = """{"models":[{"model":"m1:latest","context_length":$room}]}""") else MockResponse(code = 404)
                asked += parse(request.body!!.utf8()) as JsonObject
                return answers.poll() ?: says("ok")
            }
        }
        server.start()
        ChatStore(folder.root).saveSettings(Settings(providers = listOf(Provider("p", "Home", server.url("/v1").toString())), model = ModelRef("p", "m1"), webPages = false, memory = false, localCode = false, noImages = true))
        return SwarmController(ChatStore(folder.root), secrets, scope).also { s -> withTimeout(15_000) { s.state.first { it.loaded } } }
    }
    private suspend fun SwarmController.ask(text: String, vararg with: MockResponse, skill: String? = null): Message {
        answers += with
        assertTrue(send(text, skill = skill))
        return withTimeout(15_000) { state.first { s -> s.open?.busy == false && s.open!!.path().any { it.text == text } } }.open!!.path().last()
    }
    private fun system(request: JsonObject = asked.last()) = ((request["messages"] as JsonArray).first() as JsonObject).text("content").orEmpty()
    private fun tools(request: JsonObject = asked.last()) = (request["tools"] as? JsonArray).orEmpty().mapNotNull { ((it as JsonObject)["function"] as JsonObject).text("name") }
    private val code = builtInSkills.first { it.id == "code-change" }
    private val step = "Read every file you'll change from its first line to its last."

    @Test fun `a model takes a skill into use and keeps it`() = runBlocking {
        val swarm = open()
        // A small model won't get the name quite right.
        val reply = swarm.ask("Fix the login", uses("use_skill", "name" to "make_a_code-change"), says("Done."))
        assertEquals(CallState.DONE, reply.steps.single().calls.single().state)
        val (before, after) = asked.toList()
        assertTrue("- Make a code change: For changing code" in system(before) && step !in system(before) && "use_skill" in tools(before))
        assertTrue(step in system(after))
        // Once, and in the next turn too.
        swarm.ask("And the logout")
        assertEquals(1, Regex.fromLiteral(step).findAll(asked.last().toString()).count())
        // Off, it's gone from the chat as well.
        swarm.switchSkill(code.id, false)
        swarm.ask("And now?")
        assertTrue("code change" !in system() && "use_skill" !in tools())
        swarm.switchSkill(code.id, true)

        val wrong = swarm.ask("Hm", uses("use_skill", "name" to "Nope"), says("Sorry."))
        assertEquals(CallState.FAILED, wrong.steps.single().calls.single().state)
        assertTrue("Make a code change" in wrong.steps.single().calls.single().result!!)
    }

    @Test fun `a skill stays whole when a long job has to be shortened`() = runBlocking {
        room = 12_000
        val swarm = open()
        val text = "First do this.\n" + "Then think it over. ".repeat(150) + "\nLast do that."
        swarm.saveSkill("Long job", "For long jobs", text)
        swarm.saveProject(Project("p1", "P"))
        swarm.openProject("p1")
        swarm.goSolo(true)
        val doc = "word ".repeat(4_000)
        swarm.saveDoc("p1", "big.md", doc, new = true)
        swarm.ask("Go", uses("use_skill", "name" to "Long job"), *Array(6) { uses("read_project_doc", "name" to "big.md") }, says("Done."))
        val last = asked.last()
        assertTrue("characters left out" in last.toString())
        assertTrue(text in system(last))
        assertTrue(tokensIn((last["messages"] as JsonArray).map { it as JsonObject }) < 12_000)
    }

    @Test fun `a picked skill reaches a model without tools`() = runBlocking {
        val swarm = open()
        answers += MockResponse(code = 400, body = """{"error":{"message":"m1 does not support tools"}}""")
        val reply = swarm.ask("Fix it", says("No tools here."), skill = code.id)
        assertEquals("No tools here.", reply.text)
        assertTrue(step in system() && tools().isEmpty() && "call use_skill" !in system())
        assertEquals(code.id, swarm.state.value.open!!.path().first().skill)
        assertEquals(code.id, ChatStore(folder.root).loadChats().single().messages.first { it.role == Role.USER }.skill)
    }

    @Test fun `the person's own skills`() = runBlocking {
        val swarm = open()
        fun names() = swarm.state.value.skills.map { it.name }
        fun refused(name: String, about: String = "a", text: String = "t") = assertTrue(name, runCatching { swarm.saveSkill(name, about, text) }.exceptionOrNull() is ChatException)
        val mine = swarm.saveSkill(" Weekly \n report ", "On Fridays", "Be brief")
        assertEquals(listOf("Make a code change", "Weekly report"), names())
        refused("weekly-report"); refused("Make a code change"); refused("X", ""); refused("X", "a", "t".repeat(Skill.MAX_TEXT + 1))
        swarm.switchSkill(mine.id, false)
        val changed = swarm.saveSkill("Report", "On Mondays", "Be long", mine.id)
        assertEquals(mine.id to false, changed.id to changed.on)
        swarm.deleteSkill(mine.id)
        swarm.switchSkill(mine.id, true)
        swarm.deleteSkill(code.id)
        assertEquals(listOf("Make a code change"), names())
        // Only whether it's on is kept of Swarm's own.
        swarm.switchSkill(code.id, false)
        val kept = swarm.state.value.settings.skills.first { it.id == code.id }
        assertEquals("" to false, kept.text to kept.on)
        assertFalse(swarm.state.value.skills.single().on)
        assertEquals(code.text, swarm.state.value.skills.single().text)
    }

    @Test fun `devices come to the same skills`() = runBlocking {
        val old = Skill("a-1", "Old", "a", "t", changedAt = 5)
        val new = old.copy(name = "New", on = false, changedAt = 6)
        val gone = Skill("a-1", "", "", "", changedAt = 1, deleted = true)
        assertEquals(new, old.join(new)); assertEquals(new, new.join(old))
        assertEquals(gone, new.join(gone)); assertEquals(gone, gone.join(new))
        val state = MutableStateFlow(SwarmState(settings = Settings(skills = listOf(old))))
        val sync = ChatSync(state, ChatStore(folder.root)) {}
        sync.adopt(emptyList(), emptyList(), listOf(new, old.copy(id = "b-1")))
        assertEquals(setOf(new, old.copy(id = "b-1")), state.value.settings.skills.toSet())
    }

    @Test fun `reads a SKILL md`() {
        fun read(text: String, name: String = "SKILL.md") = skillIn(name, text.encodeToByteArray())
        val skill = read("\uFEFF---\r\nname: pdf-forms\r\ndescription: >\r\n  Fill in forms.\r\n  Use for \"PDF\".\r\nlicense: MIT\r\n---\r\n\r\n# Steps\r\n---\r\nGo\u200B on\r\n")
        assertEquals(listOf("pdf-forms", "Fill in forms. Use for \"PDF\".", "# Steps\n---\nGo⟨U+200B⟩ on"), listOf(skill.name, skill.about, skill.text))
        assertEquals("It's: this", read("---\nname: a\ndescription: 'It''s: this'\n---\nx").about)
        // No head, or one that never ends.
        assertEquals(Triple("notes", "", "Do it"), read("Do it", "notes.md").let { Triple(it.name, it.about, it.text) })
        assertEquals("---\nname: a", read("---\nname: a").text)
        listOf("---\nname: a\n---\n", "a\u0000b", "x".repeat(Skill.MAX_TEXT + 1)).forEach { assertTrue(runCatching { read(it) }.exceptionOrNull() is ChatException) }
    }

    @Test fun `Swarm's own skills suit a small model`() {
        builtInSkills.forEach { assertTrue("${it.name} ${tokensIn(it.text)}", tokensIn(it.text) < 1_700 && it.about.length <= Skill.MAX_ABOUT && it.name.length <= Skill.MAX_NAME) }
        // The tools it names are there.
        val names = GitHub(baseHttp).tools("t") { false }.map { it.name }
        Regex("\\w+_github_file").findAll(code.text).forEach { assertTrue(it.value, it.value in names) }
        // However many there are, the list stays short.
        assertTrue(List(Skill.MOST) { code.copy(id = "s$it", name = "n$it", about = "word ".repeat(100)) }.listed().length < 8_000)
    }
}
