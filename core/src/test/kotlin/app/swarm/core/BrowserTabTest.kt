package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

/** A tab in a real browser, if there's one here: Edge on Windows, or whatever SWARM_BROWSER names. */
class BrowserTabTest {
    private suspend fun tab(atHome: (suspend (String) -> Boolean)? = null): BrowserTab {
        val cdp = cdp!!
        val target = cdp.call("Target.createTarget", "url" to "about:blank").text("targetId")!!
        return BrowserTab(cdp, scope, target, "this PC", atHome, keepsFiles = true).attach()
    }
    private fun at(path: String, host: String = "shop.test") = "http://$host/$path".toHttpUrl()
    private fun ref(page: String, text: String) = Regex("\\[(\\d+)] [^\\[\n]*${Regex.escape(text)}").find(page)?.groupValues?.get(1) ?: throw AssertionError("No \"$text\" in:\n$page")

    @Test fun `reads a page as text`() = runBlocking {
        val page = tab().go(at("read"))
        assertTrue(page, "Page: A shop\nAddress: http://shop.test/read" in page)
        assertTrue(page, "# Today's deals" in page)
        assertTrue(page, Regex("""See the \[\d+] link "terms" before you order\.""").containsMatchIn(page))
        assertTrue(page, "- Apples" in page)
        assertTrue(page, "Size | Price" in page && "Large | \$5" in page)
        assertTrue(page, Regex("""\[\d+] email field "Email" = "me@example.com" \(required\)""").containsMatchIn(page))
        assertTrue(page, Regex("""\[\d+] dropdown "State" = "NSW"""").containsMatchIn(page))
        assertTrue(page, Regex("""\[\d+] checkbox "Remember me" \(on\)""").containsMatchIn(page))
        assertTrue(page, Regex("""\[\d+] button "Fancy"""").containsMatchIn(page))
        assertTrue(page, "Inside the frame" in page)
        assertFalse("Labels are said once:\n$page", "\nEmail\n" in page || "\nRemember me\n" in page)
        assertFalse(page, "Elsewhere" in page)
        assertFalse(page, "not shown" in page)
    }

    @Test fun `never says what private fields hold, nor fills them in`() = runBlocking {
        val tab = tab()
        val page = tab.go(at("private"))
        listOf("hunter2", "4111", "123456", "987").forEach { assertFalse(page, it in page) }
        assertTrue(page, Regex("""\[\d+] private field "Password" \(for the person to fill in\)""").containsMatchIn(page))
        for (name in listOf("Password", "Card number", "Code we sent")) {
            val no = runCatching { tab.type(tab.spot(ref(page, name)), "x", false) }.exceptionOrNull()
            assertTrue("$name: $no", no is ChatException && "only the person" in no.message!!)
        }
        // A button that shows the password doesn't show it to the model, nor in a picture.
        val shown = tab.click(tab.spot(ref(page, "Show it")))
        assertFalse(shown, "hunter2" in shown)
        assertFalse("hunter2" in tab.read(1))
        assertTrue("private" in runCatching { tab.look() }.exceptionOrNull()!!.message!!)
        Unit
    }

    @Test fun `fills in a form and sends it`() = runBlocking {
        val tab = tab()
        var page = tab.go(at("form"))
        page = tab.type(tab.spot(ref(page, "Name")), "Ada \"L\"", false)
        assertTrue(page, "The rest of the page is the same." in page && "Hello Ada \"L\"" in page)
        // Numbers stay while the page does.
        val whole = tab.read(1)
        tab.type(tab.spot(ref(whole, "State")), "queensland", false)
        tab.type(tab.spot(ref(whole, "When")), "2027-02-03", false)
        tab.type(tab.spot(ref(whole, "Note")), "one\ntwo", false)
        tab.click(tab.spot(ref(whole, "Agree")))
        val no = runCatching { tab.type(tab.spot(ref(whole, "State")), "Mars", false) }.exceptionOrNull()
        assertTrue("$no", "New South Wales; Queensland" in no!!.message!!)
        page = tab.click(tab.spot(ref(whole, "Save")))
        assertTrue(page, "Address: http://shop.test/sent" in page)
        assertTrue(page, "name=Ada+%22L%22&state=qld&when=2027-02-03&agree=on&memo=one%0D%0Atwo" in page)
        page = tab.back()
        assertTrue(page, "Page: A form" in page)
        assertTrue(runCatching { tab.spot(ref(whole, "Save")) }.exceptionOrNull() is ChatException)
    }

    @Test fun `waits for what a page does after a click`() = runBlocking {
        val tab = tab()
        var page = tab.go(at("busy"))
        page = tab.click(tab.spot(ref(page, "Load")))
        assertTrue(page, "It arrived" in page)
        // Words work where the page doesn't say that something can be clicked.
        page = tab.click(tab.spot("Plain words"))
        assertTrue(page, "Words clicked" in page)
        page = tab.click(tab.spot("Ask"))
        assertTrue(page, "The page asked \"Sure?\" and Swarm said no" in page && "Answer false" in page)
        val covered = runCatching { tab.click(tab.spot("Under")) }.exceptionOrNull()
        assertTrue("$covered", "Something is in front of it, which says \"We use cookies\"" in covered!!.message!!)
        page = tab.click(tab.spot("New tab"))
        assertEquals(1, listOfNotNull(tab.followed()).size)
    }

    @Test fun `stays off the network at home`() = runBlocking {
        val asked = mutableListOf<String>()
        val tab = tab { host -> asked += host; host == "router.test" }
        var page = tab.go(at("away"))
        page = tab.click(tab.spot("To the router"))
        assertTrue(page, "router.test, which is on the person's own network, so Swarm stopped it" in page)
        assertFalse(page, "Admin" in page)
        tab.allowed += "router.test"
        page = tab.go(at("home", "router.test"))
        assertTrue(page, "Admin" in page)
        assertTrue("$asked", "shop.test" in asked)
    }

    @Test fun `fills in a saved password only on its own site`() = runBlocking {
        val tab = tab()
        val page = tab.go(at("private"))
        val field = ref(page, "Password")
        assertEquals("http://shop.test", tab.originOf(field))
        assertTrue("another site" in runCatching { tab.fillSecret(field, "s3cret", "http://evil.test") }.exceptionOrNull()!!.message!!)
        tab.fillSecret(field, "s3cret", "http://shop.test")
        assertEquals("s3cret", tab.click(tab.spot(ref(page, "Count"))).let { if ("6 letters" in it) "s3cret" else it })
        assertFalse("s3cret" in tab.read(1))
        // In a frame, it's the frame's site that counts.
        Unit
    }

    @Test fun `long pages come in parts, and can be searched`() = runBlocking {
        val tab = tab()
        val page = tab.go(at("long"))
        assertTrue(page.takeLast(200), "(Part 1 of " in page)
        assertTrue("Line 1 " in page && "Line 900 " !in page)
        assertTrue("Line 400 " in tab.read(2))
        val found = tab.find("line 777 ")
        assertTrue(found, "Line 776 " in found && "Line 777 " in found && "Line 700 " !in found)
    }

    @Test fun `secrets are told by what fields are called`() {
        fun field(vararg a: Pair<String, String>, tag: String = "input") = FieldFacts(tag, a.toMap())
        for (yes in listOf(field("type" to "password"), field("autocomplete" to "section-a cc-number"), field("autocomplete" to "one-time-code"), field("name" to "cardNumber"), field("id" to "user_pin"), field("name" to "cvv"), field("placeholder" to "6-digit verification code"))) assertTrue("${yes.attributes}", yes.secret(""))
        for (no in listOf(field("name" to "shipping"), field("name" to "q"), field("type" to "email", "autocomplete" to "username"), field("name" to "postcode"), field("name" to "promoCode"), field("name" to "opinion"), field("type" to "submit", "name" to "password"))) assertFalse("${no.attributes}", no.secret(""))
        assertTrue(field().secret("Enter your PIN"))
    }

    @Test fun `addresses don't give away what would let someone in`() {
        assertEquals("https://a.example/x?code=...&page=2", BrowserTab.spoken("https://u:p@a.example/x?code=abc&page=2#access_token=1"))
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private var browser: PcBrowser? = null
        private var cdp: Cdp? = null
        private val server = MockWebServer()
        private val profile: File = Files.createTempDirectory("browser").toFile()

        @JvmStatic @BeforeClass fun start() {
            val named = System.getenv("SWARM_BROWSER")?.let(::File)
            val places = named?.let(::listOf) ?: usualBrowsers()
            server.dispatcher = Pages
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            browser = PcBrowser.find(File(profile, "p"), places, listOf("--headless=new", "--host-resolver-rules=MAP *.test 127.0.0.1:${server.port}", "--no-proxy-server") + if (named != null) listOf("--no-sandbox") else emptyList())
            assumeTrue("No browser here", browser != null)
            runBlocking { cdp = Cdp(scope, browser!!.connect()).also { it.call("Target.setDiscoverTargets", "discover" to true) } }
        }

        @JvmStatic @AfterClass fun end() {
            runBlocking { browser?.close() }
            cdp?.close()
            scope.cancel()
            server.close()
            profile.deleteRecursively()
        }
    }

    private object Pages : Dispatcher() {
        private val pages = mapOf(
            "/read" to """<title>A shop</title><h1>Today's deals</h1><p>See the <a href="/terms">terms</a> before you order.</p><ul><li>Apples<li>Pears</ul><table><tr><th>Size<th>Price<tr><td>Large<td>$5</table>
                <label>Email <input type=email value="me@example.com" required></label><label>State <select><option>QLD<option selected>NSW</select></label><label><input type=checkbox checked>Remember me</label>
                <div tabindex=0 aria-label="Fancy" onclick="1">x</div><div style="display:none">not shown</div><iframe src="/framed"></iframe><iframe title="Advert" src="http://other.test/advert"></iframe>""",
            "/framed" to "<p>Inside the frame</p>",
            "/advert" to "<p>Elsewhere</p>",
            "/private" to """<title>Sign in</title><label>Password <input id=p type=password value=hunter2></label><label>Card number <input name=cardnumber value=4111></label><label>Code we sent <input autocomplete=one-time-code value=123456></label><label>CVV <input name=x value=987></label>
                <button onclick="p.type='text'">Show it</button><button onclick="o.textContent=p.value.length+' letters'">Count</button><p id=o></p>""",
            "/form" to """<title>A form</title><form action=/sent><p>Fill this in</p><label>Name <input name=name oninput="hi.textContent='Hello '+this.value"></label><p id=hi></p>
                <label>State <select name=state><option value="">Pick<option value=nsw>New South Wales<option value=qld>Queensland</select></label><label>When <input type=date name=when></label>
                <label><input type=checkbox name=agree style="opacity:0;width:0;height:0;position:absolute"><span>Agree</span></label><label>Note <textarea name=memo></textarea></label>
                <p>One</p><p>Two</p><p>Three</p><p>Four</p><button>Save</button></form>""",
            "/busy" to """<title>Busy</title><button onclick="setTimeout(()=>fetch('/framed').then(()=>setTimeout(()=>a.textContent='It arrived',200)),100)">Load</button><p id=a></p><div onclick="b.textContent='Words clicked'"><span>Plain words</span></div><p id=b></p>
                <button onclick="c.textContent='Answer '+confirm('Sure?')">Ask</button><p id=c></p><a href="/framed" target=_blank>New tab</a>
                <div style="position:relative;width:300px;height:60px"><button>Under</button><div style="position:absolute;inset:0;background:#fff">We use cookies</div></div>""",
            "/away" to """<title>Away</title><a href="http://shop.test/redirect">To the router</a>""",
            "/home" to "<title>Router</title><p>Admin</p>",
            "/long" to "<title>Long</title>" + (1..1000).joinToString("") { "<p>Line $it of a page that goes on</p>" },
        )
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.url.encodedPath
            if (path == "/redirect") return MockResponse(code = 302, headers = headersOf("Location", "http://router.test/home"))
            val body = if (path == "/sent") "<title>Sent</title><p>Got ${request.url.encodedQuery}</p>" else pages[path] ?: return MockResponse(code = 404)
            return MockResponse(headers = headersOf("Content-Type", "text/html; charset=utf-8"), body = "<!doctype html>$body")
        }
    }
}
