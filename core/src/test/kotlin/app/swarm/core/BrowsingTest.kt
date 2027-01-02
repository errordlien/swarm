package app.swarm.core

import com.sun.net.httpserver.HttpServer
import computer.iroh.presetMinimal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/** Chats that use a real browser, here or on another device. */
class BrowsingTest {
    @get:Rule val folder = TemporaryFolder()
    private val sites = MockWebServer()
    private val model = MockWebServer()
    /** What the model does next, given what its last tool said. */
    private val script = ConcurrentLinkedQueue<(String) -> Pair<String, JsonObject>?>()
    private val heard = ConcurrentLinkedQueue<JsonObject>()
    private val made = mutableListOf<Node>()
    private var places = emptyList<File>()

    @Before fun start() {
        places = System.getenv("SWARM_BROWSER")?.let { listOf(File(it)) } ?: usualBrowsers()
        assumeTrue("No browser here", places.any { it.isFile })
        sites.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse(headers = headersOf("Content-Type", "text/html"), body = """<!doctype html><title>Shop</title><style>body{margin:0}</style>
                <button style="position:absolute;left:0;top:0;width:200px;height:100px" onclick="o.textContent='Saved '+n.value">Save</button><div style="padding-top:120px"><label>Name <input id=n></label><label>Password <input id=p type=password></label><p id=o></p><button>Delete all</button><button onclick="o.textContent='It is '+p.value">Show</button></div>""")
        }
        sites.start(InetAddress.getByName("127.0.0.1"), 0)
        model.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath.endsWith("/models")) return MockResponse(body = """{"data":[{"id":"m1"}]}""")
                val asked = parse(request.body!!.utf8()) as JsonObject
                heard += asked
                val last = (asked.list("messages").last() as JsonObject).let { if (it.text("role") == "tool") it.text("content").orEmpty() else "" }
                val next = script.poll()?.invoke(last)
                val delta = if (next == null) """{"content":"Done"}""" else """{"tool_calls":[{"index":0,"id":"c${heard.size}","function":{"name":"${next.first}","arguments":${JsonPrimitive(next.second.toString())}}}]}"""
                return MockResponse(body = "data: {\"choices\":[{\"delta\":$delta,\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
            }
        }
        model.start()
    }

    @After fun stop() { runBlocking { made.forEach { it.swarm.close(); it.scope.cancel() } }; model.close(); sites.close() }

    private fun browser(name: String) = PcBrowser.find(File(folder.newFolder("$name browser"), "p"), places, listOf("--headless=new", "--host-resolver-rules=MAP *.test 127.0.0.1:${sites.port}", "--no-proxy-server") + if (System.getenv("SWARM_BROWSER") != null) listOf("--no-sandbox") else emptyList())

    private inner class Node(name: String, browser: PcBrowser?, helper: (suspend () -> Helper?)? = null, passwords: PasswordManager? = null) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val swarm = SwarmController(ChatStore(folder.newFolder(name)), object : SecretStore { var text: String? = null; override fun read() = text; override fun write(text: String) { this.text = text } }, scope, asksRoom = false, usualName = name, network = Network(::presetMinimal, relayed = false), pcBrowser = browser, browses = true, helper = helper, passwords = passwords)
        init { made += this; runBlocking { until { it.loaded }; swarm.saveProvider(Provider(id = "p", name = "Cloud", baseUrl = model.url("/v1").toString()), "k"); swarm.pickModel(ModelRef("p", "m1")); swarm.goSolo(true) } }
        suspend fun until(test: (SwarmState) -> Boolean): SwarmState = withTimeout(40_000) { swarm.state.first(test) }
        /** The next question, for the person to answer. */
        suspend fun question(): Triple<Message, Int, ToolCall> = until { s -> s.open?.messages.orEmpty().any { m -> m.steps.any { it.calls.any(ToolCall::asking) } } }.open!!.messages.last().let { m -> Triple(m, m.steps.lastIndex, m.steps.last().calls.single()) }
        suspend fun answer(answer: Answer): ToolCall { val (message, step, call) = question(); swarm.answer(message, step, 0, answer); until { s -> s.open!!.messages.last().let { m -> m.steps.getOrNull(step)?.calls?.single()?.asking == false } }; return call }
        suspend fun settled() = until { it.open != null && !it.replying }.open!!.path().last()
    }

    private fun args(vararg all: Pair<String, Any>) = JsonObject(all.associate { (k, v) -> k to if (v is Boolean) JsonPrimitive(v) else JsonPrimitive(v.toString()) })
    private fun ref(page: String, text: String) = Regex("\\[(\\d+)] [^\\[\\n]*${Regex.escape(text)}").find(page)?.groupValues?.get(1) ?: throw AssertionError("No \"$text\" in:\n$page")

    private suspend fun useIt(node: Node, place: String) {
        var first = ""
        script += { _ -> OPEN to args("url" to "http://shop.test/") }
        script += { page -> first = page; TYPE to args("ref" to ref(page, "Name"), "text" to "Ada") }
        script += { _ -> CLICK to args("ref" to ref(first, "Save")) }
        // A yes for this site is no yes for going somewhere else.
        script += { _ -> OPEN to args("url" to "http://other.test/") }
        script += { _ -> CLICK to args("ref" to ref(first, "Delete all")) }
        script += { _ -> HAND_OVER to args("reason" to "Type your password") }
        node.swarm.send("Go")
        assertTrue(node.answer(Answer.ONCE).why!!.contains("your own network"))
        val typing = node.answer(Answer.ALWAYS)
        assertEquals("Allow on shop.test in this chat", typing.always)
        assertEquals("Into \"Name\" on shop.test", typing.about)
        assertEquals(place, typing.browser)
        // Saving is covered by that, and deleting never is.
        assertEquals(OPEN, node.answer(Answer.NO).name)
        val deleting = node.answer(Answer.NO)
        assertTrue("$deleting", deleting.once && "Delete all" in deleting.about!!)
        val over = node.answer(Answer.ONCE)
        assertEquals("Type your password", over.why)
        val reply = node.settled()
        assertEquals("${reply.notice}", "Done", reply.text)
        assertTrue(reply.steps.toString(), "Saved Ada" in reply.steps[2].calls.single().result!!)
        assertTrue("The person says it's done" in reply.steps.last().calls.single().result!!)
    }

    @Test fun `uses the browser on this PC`() = runBlocking {
        val pc = Node("pc", browser("pc"))
        assertEquals(listOf(HERE), pc.swarm.browserPlaces(pc.swarm.state.value).map { it.id })
        useIt(pc, HERE)
        val tools = heard.first().list("tools").map { (it as JsonObject).inner("function").text("name") }
        assertTrue("$tools", tools.containsAll(listOf(OPEN, CLICK, TYPE, READ, LOOK, HAND_OVER)))
        pc.swarm.pickBrowser(BrowserPlace.OFF)
        pc.swarm.send("Again")
        pc.settled()
        assertFalse(heard.last().list("tools").any { OPEN in "$it" })
        pc.swarm.emptyBrowser(HERE)
    }

    @Test fun `a site nobody named is asked about once something else is in the chat`() = runBlocking {
        val tools = browserTools(Browsing(CoroutineScope(Dispatchers.Default), object : BrowserPlaces {
            override suspend fun chosen() = null
            override fun name(place: String) = place
            override suspend fun line(place: String) = throw ChatException("none")
            override fun atHome(place: String) = null
        }), "c", BrowserPlace(HERE, "this PC"), FoundPages(), sees = false) { it == "github.com" }
        suspend fun why(url: String, outside: Boolean) = tools.first { it.name == OPEN }.doubt!!(args("url" to url), outside)
        assertNull(why("https://github.com/", true))
        assertNull(why("https://www.npmjs.com/", false))
        assertEquals(listOf("www.npmjs.com"), why("https://www.npmjs.com/", true)!!.covers)
    }

    @Test fun `with nobody there, it only goes where the person said`() = runBlocking {
        val pc = Node("pc", browser("pc"))
        suspend fun go(vararg sites: String) = pc.swarm.work("Check the shop", "", "task", Alone({ null }, {}), sites.toList()) { m ->
            // What's on this computer asks, wherever it is.
            m.asking().forEach { (step, call) -> pc.swarm.answer(m, step, call, Answer.ONCE) }
        }
        script += { _ -> OPEN to args("url" to "http://other.test/") }
        script += { _ -> OPEN to args("url" to "http://shop.test/") }
        val calls = go("shop.test").steps.map { it.calls.single() }
        assertEquals(listOf(CallState.FAILED, CallState.DONE), calls.map { it.state })
        assertTrue(calls[0].result!!, "isn't one of the sites" in calls[0].result!!)
        assertTrue(calls[1].result!!, "button \"Save\"" in calls[1].result!!)
        go()
        assertFalse(heard.last().list("tools").any { OPEN in "$it" })
    }

    /** One login, saved for [site]. */
    private class Passwords(val site: String) : PasswordManager {
        private val item = VaultItem("0123456789", "The shop", "For Swarm", true, "ada", listOf(site))
        override val name = "Proton Pass"
        override val scheme = "pass://"
        override suspend fun check(token: String, say: (String) -> Unit) = 1
        override suspend fun items(token: String, fresh: Boolean) = listOf(item)
        override suspend fun login(token: String, item: VaultItem, why: String) = OpenLogin(item.title, "ada", SECRET, listOf(site), false)
        override suspend fun code(token: String, item: VaultItem, why: String): String? = null
        override suspend fun field(token: String, item: VaultItem, field: String, why: String) = SECRET
        override suspend fun read(token: String, address: String, why: String) = SECRET
        override suspend fun close() = Unit
    }

    @Test fun `signs in with a saved login, which the model never sees`() = runBlocking {
        val site = "http://127.0.0.1:${sites.port}"
        val pc = Node("pc", browser("pc"), passwords = Passwords(site))
        pc.swarm.connectVault("pst_abcdefgh12345::KEYkey12345=")
        pc.until { it.settings.vault == 1 }
        var first = ""
        fun fill() = FILL_LOGIN to args("login" to "0123456789", "username" to ref(first, "Name"), "password" to ref(first, "Password"))
        script += { _ -> OPEN to args("url" to "$site/") }
        script += { page -> first = page; Vault.FIND to args("search" to "shop") }
        script += { _ -> fill() }
        script += { _ -> CLICK to args("ref" to ref(first, "Save")) }
        script += { _ -> CLICK to args("ref" to ref(first, "Show")) }
        script += { _ -> LOOK to args() }
        // The same page, but not where the login belongs.
        script += { _ -> OPEN to args("url" to "http://shop.test/") }
        script += { page -> first = page; fill() }
        pc.swarm.send("Sign in")
        pc.answer(Answer.ONCE)
        val filling = pc.answer(Answer.ALWAYS)
        assertEquals(FILL_LOGIN to "The shop", filling.name to filling.about)
        assertTrue("${filling.why}", "filled in at $site." in filling.why!!)
        // Signing in is one yes, and pressing the button another.
        assertEquals(CLICK, pc.answer(Answer.ALWAYS).name)
        assertEquals(OPEN, pc.answer(Answer.ONCE).name)
        val elsewhere = pc.answer(Answer.ONCE)
        assertTrue("${elsewhere.why}", "filled in at http://shop.test." in elsewhere.why!!)
        val calls = pc.settled().steps.map { it.calls.single() }
        val said = calls.map { it.result!! }
        assertEquals("Filled in the username and password at $site.", said[2])
        assertTrue(said[3], "Saved ada" in said[3])
        assertTrue(said[4], "It is ${Veil.MARK}" in said[4])
        assertTrue(said[5], "took no picture" in said[5])
        assertTrue(said[7], calls[7].state == CallState.FAILED && "is saved for" in said[7])
        assertFalse(heard.any { SECRET in "$it" } || SECRET in "$said")
    }

    @Test fun `a phone uses the browser on a linked PC, and shows it`() = runBlocking {
        val pc = Node("pc", browser("pc"))
        val phone = Node("phone", null)
        assertNull(phone.swarm.browserPlace())
        pc.swarm.invite()
        phone.swarm.offered(pc.until { it.code != null }.code!!)
        phone.swarm.acceptInvitation()
        val id = phone.until { s -> s.settings.devices.singleOrNull()?.browser == true && s.reached.values.singleOrNull() == true }.settings.devices.single().id
        assertEquals(BrowserPlace(id, "pc"), phone.swarm.browserPlace())
        useIt(phone, id)

        val chat = phone.swarm.state.value.openId!!
        val view = phone.swarm.watchBrowser(id, chat)
        suspend fun until(test: (BrowserViewState) -> Boolean) = withTimeout(20_000) { view.state.first(test) }
        val shown = until { it.frame != null }
        assertEquals("Shop", shown.tabs.first { it.id == shown.tab }.title)
        // The AI waits while the person uses it.
        phone.swarm.holdBrowser(phone.swarm.state.value.open!!.path().last(), chat, true)
        script += { _ -> READ to args() }
        phone.swarm.goSolo(true); phone.swarm.open(chat)
        phone.swarm.send("Look again")
        phone.until { s -> s.open!!.path().last().steps.lastOrNull()?.calls?.singleOrNull()?.state == CallState.RUNNING }
        // Into the name, then a tap on Save, which is in the top left corner.
        view.tap(100.0, 130.0); repeat(5) { view.key("Backspace") }; view.write("Grace"); view.tap(100.0, 50.0)
        kotlinx.coroutines.delay(1_500)
        assertTrue(phone.swarm.state.value.replying)
        phone.swarm.holdBrowser(phone.swarm.state.value.open!!.path().last(), chat, false)
        val page = phone.settled().steps.last().calls.single().result!!
        assertTrue(page, Regex("Saved (Ada)?Grace").containsMatchIn(page))
        view.close()

        // Once the PC no longer trusts it, that's over.
        pc.swarm.allowFolders(pc.swarm.state.value.settings.devices.single().id, false)
        phone.swarm.refreshDevices()
        phone.until { s -> !s.settings.devices.single().browser }
        assertNull(phone.swarm.browserPlace())
    }

    @Test fun `uses the one on the server over plain requests`() = runBlocking {
        val lines = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val there = browser("server")!!
        var line: BrowserLine? = null
        var deleted = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/c/info") { it.sendResponseHeaders(200, 0); it.responseBody.use { out -> out.write("""{"name":"honeycomb","browser":1}""".encodeToByteArray()) } }
        server.createContext("/c/browser") { asked ->
            assertEquals("Bearer me", asked.requestHeaders.getFirst("Authorization"))
            when {
                asked.requestMethod == "DELETE" -> { deleted = true; asked.sendResponseHeaders(200, 2); asked.responseBody.use { it.write("{}".encodeToByteArray()) } }
                asked.requestURI.path == "/c/browser" -> runBlocking {
                    line = there.connect()
                    asked.sendResponseHeaders(200, 0)
                    fun say(text: String) { asked.responseBody.write("$text\n".encodeToByteArray()); asked.responseBody.flush() }
                    say("""{"line":"abcdefghijklmnop"}"""); say("")
                    line!!.listen { say(it) }
                    asked.close()
                }
                else -> { runBlocking { asked.requestBody.readBytes().decodeToString().lines().filter { it.isNotBlank() }.forEach { line!!.send(it) } }; asked.sendResponseHeaders(200, 2); asked.responseBody.use { it.write("{}".encodeToByteArray()) } }
            }
        }
        server.start()
        try {
            val phone = Node("phone", null, helper = { Helper("http://127.0.0.1:${server.address.port}/c") { it.header("Authorization", "Bearer me") } })
            phone.until { it.offers.browser }
            // It's there to choose, but sign-ins aren't kept on a server until the person says so.
            assertEquals(listOf(BrowserPlace.HONEYCOMB), phone.swarm.browserPlaces(phone.swarm.state.value).map { it.id })
            assertNull(phone.swarm.browserPlace())
            phone.swarm.pickBrowser(BrowserPlace.HONEYCOMB)
            useIt(phone, BrowserPlace.HONEYCOMB)
            phone.swarm.emptyBrowser(BrowserPlace.HONEYCOMB)
            assertTrue(deleted)
        } finally { there.close(); server.stop(0); lines.cancel() }
    }

    @Test fun `linked devices can only ask for what they need`() {
        fun may(text: String) = mayAsk(parse(text) as JsonObject)
        assertTrue(may("""{"id":1,"method":"Page.navigate","params":{"url":"https://a.example/"}}"""))
        assertTrue(may("""{"id":1,"method":"Target.createTarget","params":{"url":"about:blank"}}"""))
        for (no in listOf(
            """{"id":1,"method":"Page.navigate","params":{"url":"file:///etc/passwd"}}""", """{"id":1,"method":"Target.createTarget","params":{"url":"chrome://settings"}}""", """{"id":1,"method":"Target.createTarget"}""",
            """{"id":1,"method":"Storage.getCookies"}""", """{"id":1,"method":"Network.getAllCookies"}""", """{"id":1,"method":"DOM.setFileInputFiles"}""", """{"id":1,"method":"Browser.close"}""",
            """{"id":1,"method":"Page.setDownloadBehavior","params":{"behavior":"allow","downloadPath":"C:\\x"}}""", """{"id":1,"method":"Fetch.continueRequest","params":{"requestId":"1","url":"http://b/"}}""", """{"id":1}""",
        )) assertFalse(no, may(no))
    }

    @Test fun `asks about clicks by what they'd do`() {
        fun doubt(role: String, name: String, folds: Boolean = false, submits: Boolean = false) = Clicks.doubt(PageSpot(1, 1, "", role, name, folds), submits) { Doubt("site") }.let { if (it == null) "no" else if (it.once) "always" else "site" }
        for (name in listOf("Search", "Next", "Accept all cookies", "Accept all", "Show more", "Sort by price", "Order by: date", "Close", "2")) assertEquals(name, "no", doubt("button", name))
        for (name in listOf("Close account", "Next: pay", "View and confirm", "Buy now", "Place order", "Place your order", "Send", "Post", "Delete", "Submit application", "Pay $20", "Cancel subscription", "I agree", "Checkout")) assertEquals(name, "always", doubt("button", name))
        for (name in listOf("Save", "Add to cart", "", "Continue", "Cancel", "Sign in")) assertEquals(name, "site", doubt("button", name))
        assertEquals("no", doubt("link", "How to delete your account and what happens to what you posted in it"))
        assertEquals("no", doubt("link", "Order history")); assertEquals("always", doubt("link", "Unsubscribe")); assertEquals("no", doubt("button", "Account", folds = true)); assertEquals("always", doubt("StaticText", "Delete"))
    }

    private companion object { const val SECRET = "correct-horse-9" }
}
