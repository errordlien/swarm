package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/** The tools Swarm brings itself, against made-up answers in the shape each service documents. */
class BuiltInTest {
    private val seen = CopyOnWriteArrayList<RecordedRequest>()
    private val answers = HashMap<String, MockResponse>()
    private fun serve() = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                return answers[request.url.encodedPath] ?: MockResponse(code = 404, body = """{"error":{"code":"itemNotFound","message":"Nope"}}""")
            }
        }
        start()
    }
    private val service = serve()
    private val other = serve()
    private val office = Microsoft365(OkHttpClient(), service.url("/v1.0")) { ZoneId.of("Australia/Brisbane") }
    private val registry = TerraformRegistry(OkHttpClient(), service.url("/"))

    @After fun stop() { service.close(); other.close() }

    private val plain = ToolServer(name = "M", url = Microsoft365.URL)
    private val none = ChatFiles(emptyList()) { null }
    private fun args(json: String) = parse(json) as JsonObject
    private fun ask(tool: String, json: String) = runBlocking { office.call("tok", tool, args(json), plain, none).text }
    private fun fails(work: suspend () -> Unit): String {
        try { runBlocking { work() } } catch (e: ChatException) { return e.message!! }
        fail("It should have refused")
        return ""
    }
    private fun zip(vararg parts: Pair<String, String>) = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { z -> parts.forEach { (name, text) -> z.putNextEntry(ZipEntry(name)); z.write(text.encodeToByteArray()) } } }.toByteArray()

    @Test fun `says whose account it is, and needs one`() = runBlocking {
        answers["/v1.0/me"] = MockResponse(body = """{"displayName":"Sam","mail":null,"userPrincipalName":"sam@outlook.com"}""")
        assertTrue(office.open("tok", plain).all { "sam@outlook.com" in it.description })
        assertEquals("Bearer tok", seen.single().headers["Authorization"])
        assertTrue("sign in" in fails { office.open(null, plain) })
        answers["/v1.0/me"] = MockResponse(code = 401)
        try { office.open("old", plain); fail() } catch (_: SignInNeeded) { }
    }

    @Test fun `searches, lists and reads mail`() {
        val mail = """{"id":"AA=","subject":"Lunch","from":{"emailAddress":{"name":"Kim","address":"kim@x.org"}},"toRecipients":[],"receivedDateTime":"2026-12-30T22:30:00Z","isRead":false,"hasAttachments":true,"bodyPreview":"Noon?\r\n "}"""
        answers["/v1.0/me/messages"] = MockResponse(body = """{"value":[$mail],"@odata.nextLink":"x"}""")
        val found = ask("search_mail", """{"query":"from:kim \"lunch\"","count":500}""")
        // Brisbane is ten hours ahead, so it's already the next day there.
        listOf("Lunch [unread] [attachments]", "Kim <kim@x.org>", "Thu 2026-12-31 08:30 +10:00", "id: AA=", "more than these").forEach { assertTrue(it, it in found) }
        assertEquals("\"from:kim \\\"lunch\\\"\"" to "50", seen.last().url.queryParameter("\$search") to seen.last().url.queryParameter("\$top"))

        answers["/v1.0/me/mailFolders/sentitems/messages"] = MockResponse(body = """{"value":[]}""")
        assertEquals("No mail found.", ask("list_mail", """{"folder":"Sent","unread_only":true,"before":"2026-12-31"}"""))
        assertEquals("receivedDateTime lt 2026-12-30T14:00:00Z and isRead eq false", seen.last().url.queryParameter("\$filter"))
        assertTrue("one of" in fails { office.call("tok", "list_mail", args("""{"folder":"../users"}"""), plain, none) })

        answers["/v1.0/me/messages/AA="] = MockResponse(body = mail.dropLast(1) + ""","body":{"contentType":"html","content":"<p>See you</p><script>x</script>"}}""")
        answers["/v1.0/me/messages/AA=/attachments"] = MockResponse(body = """{"value":[{"id":"T1","name":"menu.txt","size":2048,"isInline":false},{"id":"T2","name":"logo.png","isInline":true}]}""")
        val read = ask("read_mail", """{"id":"AA="}""")
        assertTrue(read, "See you" in read && "menu.txt (2 KB), attachment_id: T1" in read && "logo" !in read && "x</" !in read)
        answers["/v1.0/me/messages/AA=/attachments/T1"] = MockResponse(body = """{"name":"menu.txt","size":4}""")
        answers["/v1.0/me/messages/AA=/attachments/T1/\$value"] = MockResponse(body = "Soup")
        assertEquals("Soup", ask("read_mail_attachment", """{"mail_id":"AA=","attachment_id":"T1"}"""))
        listOf("../../users/kim", "a?b", "..", "a%2Fb", "").forEach { id -> fails { office.call("tok", "read_mail", args("""{"id":"$id"}"""), plain, none) } }
    }

    @Test fun `reads only the shared mailboxes the person named`() {
        val boxed = plain.copy(mailboxes = listOf("support@x.org"))
        fun shared(tool: String, json: String) = runBlocking { office.call("tok", tool, args(json), boxed, none).text }
        answers["/v1.0/me"] = MockResponse(body = """{"mail":"sam@x.org"}""")
        val tools = office.offer(runBlocking { office.open("tok", plain) }, boxed).associateBy { it.name }
        assertTrue("support@x.org" in tools.getValue("search_mail").description && "support@x.org" in tools.getValue("read_mail_attachment").schema.toString())
        assertFalse("mailbox" in tools.getValue("list_events").schema.toString() || "mailbox" in office.offer(Microsoft365.TOOLS, plain).joinToString { it.schema.toString() })

        val at = "/v1.0/users/support@x.org"
        val mail = """{"id":"BB=","subject":"Help","receivedDateTime":"2026-12-30T22:30:00Z","hasAttachments":true,"body":{"contentType":"text","content":"Printer"}}"""
        answers["$at/messages"] = MockResponse(body = """{"value":[$mail]}""")
        answers["$at/mailFolders/inbox/messages"] = answers.getValue("$at/messages")
        answers["$at/messages/BB="] = MockResponse(body = mail)
        answers["$at/messages/BB=/attachments"] = MockResponse(body = """{"value":[{"id":"T1","name":"a.txt","size":3}]}""")
        answers["$at/messages/BB=/attachments/T1"] = MockResponse(body = """{"name":"a.txt","size":3}""")
        answers["$at/messages/BB=/attachments/T1/\$value"] = MockResponse(body = "Ink")
        assertTrue("id: BB=\nmailbox: support@x.org" in shared("search_mail", """{"query":"help","mailbox":"Support@x.org"}"""))
        assertTrue("Help" in shared("list_mail", """{"mailbox":"support@x.org"}"""))
        assertTrue(shared("read_mail", """{"id":"BB=","mailbox":"support@x.org"}""").let { "Printer" in it && "T1" in it })
        assertEquals("Ink", shared("read_mail_attachment", """{"mail_id":"BB=","attachment_id":"T1","mailbox":"support@x.org"}"""))
        val before = seen.size
        listOf("boss@x.org", "../me", "support@x.org/messages").forEach { assertTrue("has to be one of" in fails { office.call("tok", "search_mail", args("""{"query":"a","mailbox":"$it"}"""), boxed, none) }) }
        assertTrue("No shared mailboxes" in fails { office.call("tok", "list_mail", args("""{"mailbox":"support@x.org"}"""), plain, none) })
        assertEquals(before, seen.size)

        fails { office.check("tok", boxed) }.let { assertTrue(it, "support@x.org" in it && "Outlook" in it) }
        answers["$at/mailFolders/inbox"] = MockResponse(body = """{"id":"I"}""")
        runBlocking { office.check("tok", boxed) }
        answers["$at/messages"] = MockResponse(code = 403, body = """{"error":{"message":"Access is denied."}}""")
        assertTrue("Sign in again" in fails { office.call("tok", "search_mail", args("""{"query":"a","mailbox":"support@x.org"}"""), boxed, none) })
    }

    @Test fun `asks for shared mail only when there's a shared mailbox`() {
        assertEquals(listOf("support@x.org", "o'neil@x.org"), mailboxes(" Support@X.org,\no'neil@x.org; support@x.org"))
        listOf("support", "a@b", "a/b@x.org", "a@x.org/../me").forEach { fails { mailboxes(it) } }
        assertFalse(Microsoft365.scopes(plain).any { "Shared" in it })
        assertTrue("https://graph.microsoft.com/Mail.Read.Shared" in Microsoft365.scopes(plain.copy(mailboxes = listOf("a@x.org"))))
        val preset = serverPresets.first { it.id == "microsoft-graph" }.copy(app = OwnClient("app1", "common"))
        assertTrue("Mail.Read.Shared" in approvalPage(preset, true)!! && "Shared" !in approvalPage(preset)!!)
        val shared = plain.copy(mailboxes = listOf("a@x.org"))
        fun signIn(scope: String?) = SignIn(OkHttpClient(), { Tokens(Microsoft365.URL, "i", "t", clientId = "c", access = "a", scope = scope) }, { _, _ -> })
        assertTrue(signIn("https://graph.microsoft.com/Mail.Read offline_access").lacks(shared))
        assertFalse(signIn("https://graph.microsoft.com/Mail.Read").lacks(plain))
        assertFalse(signIn("Mail.Read Mail.Read.Shared").lacks(shared))
        assertFalse(SignIn(OkHttpClient(), { null }, { _, _ -> }).lacks(shared))
    }

    @Test fun `shows the calendar in the person's own time`() {
        answers["/v1.0/me/calendarView"] = MockResponse(body = """{"value":[
            {"subject":"Dentist","start":{"dateTime":"2026-12-30T23:00:00.0000000","timeZone":"UTC"},"end":{"dateTime":"2026-12-31T00:00:00.0000000","timeZone":"UTC"},"isAllDay":false,"location":{"displayName":"Ann St"}},
            {"subject":"Holiday","start":{"dateTime":"2027-01-01T00:00:00.0000000"},"end":{"dateTime":"2027-01-02T00:00:00.0000000"},"isAllDay":true}]}""")
        val shown = ask("list_events", """{"from":"2026-12-31","to":"2027-01-01"}""")
        assertTrue(shown, "Thu 2026-12-31 09:00 +10:00 to Thu 2026-12-31 10:00 +10:00" in shown && "Ann St" in shown && "All day: 2027-01-01, until the start of 2027-01-02" in shown)
        assertEquals("2026-12-30T14:00:00Z" to "2027-01-01T14:00:00Z", seen.last().url.queryParameter("startDateTime") to seen.last().url.queryParameter("endDateTime"))
        assertTrue("isn't a date" in fails { office.call("tok", "list_events", args("""{"from":"tomorrow"}"""), plain, none) })
    }

    @Test fun `reads files without passing the sign-in on`() {
        answers["/v1.0/me/drive/root/search(q='it''s')"] = MockResponse(body = """{"value":[{"id":"9!1","name":"it's.docx","size":10,"lastModifiedDateTime":"2026-12-30T00:00:00Z"},{"id":"9!2","name":"Old","folder":{"childCount":3}}]}""")
        val found = ask("search_files", """{"query":"it's"}""")
        assertTrue(found, "id: 9!1" in found && "[folder, 3 items]" in found)
        answers["/v1.0/me/drive/items/9!1"] = MockResponse(body = """{"name":"it's.docx","size":10}""")
        answers["/v1.0/me/drive/items/9!1/content"] = MockResponse.Builder().code(302).setHeader("Location", other.url("/blob").toString()).build()
        answers["/blob"] = MockResponse.Builder().body(Buffer().write(zip("word/document.xml" to "<w:p><w:r><w:t>Tea &amp; cake</w:t></w:r></w:p><w:p><w:t xml:space=\"preserve\">Two</w:t></w:p>"))).build()
        assertEquals("Tea & cake\n\nTwo", ask("read_file", """{"id":"9!1"}"""))
        assertNull(seen.last().headers["Authorization"])
        answers["/v1.0/me/drive/items/9!2"] = MockResponse(body = """{"name":"Big","size":999999999}""")
        assertTrue("too big" in ask("read_file", """{"id":"9!2"}"""))
        answers["/v1.0/me"] = MockResponse(code = 403, body = """{"error":{"message":"Consent needed"}}""")
        fails { office.open("tok", plain) }.let { assertTrue(it, "admin" in it && "Consent needed" in it) }
    }

    @Test fun `won't fetch a file from the home network`() {
        // Only somewhere real shows this, so stand in for it.
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            val at = chain.request().url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("x").apply {
                if (at.encodedPath.endsWith("/content")) code(302).header("Location", if ("lan" in at.encodedPath) "https://192.168.1.1/admin" else "http://files.example.com/a").body("".toResponseBody())
                else code(200).body("""{"name":"a.txt","size":1}""".toResponseBody())
            }.build()
        }.build()
        val real = Microsoft365(fake)
        listOf("lan", "plain").forEach { id -> assertTrue("isn't safe" in fails { real.call("tok", "read_file", args("""{"id":"$id"}"""), plain, none) }) }
    }

    @Test fun `reads long things a part at a time`() {
        val long = (1..9000).joinToString(" ")
        val first = piece(long, args("{}")).text
        assertTrue(first.endsWith("Use start = 29000 for the next part.]") && shorten(first) == first)
        val second = piece(long, args("""{"start":29000}""")).text
        assertEquals(long, first.take(29000) + second.substringBefore("\n\n[Characters 29000"))
        assertTrue(piece(long, args("""{"start":99999}""")).failed)
    }

    @Test fun `reads Terraform's registry`() = runBlocking {
        fun ask(tool: String, json: String) = runBlocking { registry.call(null, tool, args(json), plain, none).text }
        answers["/v1/modules"] = MockResponse(body = """{"modules":[]}""")
        assertEquals(6, registry.open(null, plain).size)
        answers["/v1/providers/hashicorp/azurerm"] = MockResponse(body = """{"version":"5.0.0"}""")
        answers["/v1/providers/hashicorp/azurerm/5.0.0"] = MockResponse(body = """{"docs":[{"id":"1","title":"key_vault_key","slug":"key_vault_key","category":"resources","language":"hcl"},{"id":"2","title":"key_vault","slug":"key_vault","category":"resources","language":"hcl"},{"id":"3","title":"key_vault","slug":"key_vault","category":"data-sources","language":"hcl"},{"id":"4","title":"key_vault","slug":"key_vault","category":"resources","language":"python"}]}""")
        assertEquals("hashicorp/azurerm version 5.0.0\n\nkey_vault (resources), id: 2\nkey_vault_key (resources), id: 1", ask("search_provider_docs", """{"provider":"azurerm","query":"azurerm_key_vault","type":"resources"}"""))
        answers["/v2/provider-docs/2"] = MockResponse(body = """{"data":{"attributes":{"content":"# Key Vault"}}}""")
        assertEquals("# Key Vault", ask("read_provider_doc", """{"id":"2"}"""))
        answers["/v1/modules/search"] = MockResponse(body = """{"meta":{"next_offset":15},"modules":[{"id":"a/vpc/aws/1.0.0","verified":true,"description":"Net","downloads":5,"published_at":"2026-01-01T00:00:00Z"}]}""")
        ask("search_modules", """{"query":"vpc"}""").let { assertTrue(it, "a/vpc/aws/1.0.0 [verified]" in it && "offset 15" in it) }
        answers["/v1/modules/a/vpc/aws"] = MockResponse(body = """{"namespace":"a","name":"vpc","provider":"aws","version":"1.0.0","root":{"readme":"Read","inputs":[{"name":"cidr","type":"string","required":true,"description":"Range"}],"outputs":[{"name":"id"}]}}""")
        ask("read_module", """{"id":"a/vpc/aws"}""").let { assertTrue(it, "cidr (string, required): Range" in it && "- id" in it && "Read" in it) }
        listOf("../../v2", "a/../aws", "a/b", "a/b/c?x").forEach { id -> assertTrue("isn't an id" in fails { registry.call(null, "read_module", args("""{"id":"$id"}"""), plain, none) }) }
        assertTrue(seen.all { it.headers["Authorization"] == null })
        answers["/v2/policies"] = MockResponse(body = """{"data":[{"attributes":{"title":"CIS for AWS","downloads":2},"relationships":{"latest-version":{"links":{"related":"/v2/policies/h/cis/1.0.1"}}}}]}""")
        assertTrue("id: h/cis/1.0.1" in ask("search_policies", """{"query":"aws cis"}"""))
        answers["/v2/policies/h/cis/1.0.1"] = MockResponse(body = """{"data":{"attributes":{"readme":"Rules"}},"included":[{"type":"policies","attributes":{"name":"p1","shasum":"ab"}}]}""")
        ask("read_policy", """{"id":"h/cis/1.0.1"}""").let { assertTrue(it, "Rules" in it && "policies: p1, sha256:ab" in it) }
    }

    @Test fun `signs in to Microsoft for any account`() = runBlocking {
        val asked = CopyOnWriteArrayList<Request>()
        var tokens: Tokens? = null
        // login.microsoftonline.com, as it answers for "common".
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request().also { asked += it }
            val body = when {
                request.method == "POST" -> """{"access_token":"a1","refresh_token":"r1","expires_in":3600,"scope":"User.Read"}"""
                request.url.encodedPath == "/common/v2.0/.well-known/openid-configuration" -> """{"issuer":"https://login.microsoftonline.com/{tenantid}/v2.0","authorization_endpoint":"https://login.microsoftonline.com/common/oauth2/v2.0/authorize","token_endpoint":"https://login.microsoftonline.com/common/oauth2/v2.0/token","scopes_supported":["openid"]}"""
                else -> null
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("x").code(if (body == null) 404 else 200).body(body.orEmpty().toResponseBody()).build()
        }.build()
        val signIn = SignIn(fake, { tokens }, { _, t -> tokens = t })
        val server = ToolServer(name = "Mine", url = Microsoft365.URL, preset = "microsoft-graph", client = OwnClient("app1"))
        var page: HttpUrl? = null
        fun answer(iss: String?): (String) -> Boolean = { url ->
            page = url.toHttpUrl()
            val back = page!!.queryParameter("redirect_uri")!!.toHttpUrl().newBuilder().addQueryParameter("code", "c").addQueryParameter("state", page!!.queryParameter("state")).apply { if (iss != null) addQueryParameter("iss", iss) }.build()
            thread { OkHttpClient().newCall(Request.Builder().url(back).build()).execute().close() }
            true
        }
        assertEquals("a1", signIn.start(server, SignInNeeded(null), null, answer(null)).access)
        assertEquals("select_account", page!!.queryParameter("prompt"))
        assertEquals("http://localhost", page!!.queryParameter("redirect_uri")!!.substringBeforeLast(':'))
        assertEquals("https://graph.microsoft.com/User.Read https://graph.microsoft.com/Mail.Read https://graph.microsoft.com/Calendars.Read https://graph.microsoft.com/Files.Read offline_access", page!!.queryParameter("scope"))
        assertTrue(asked.all { it.url.host == "login.microsoftonline.com" })
        signIn.start(server, SignInNeeded(null), null, answer("https://login.microsoftonline.com/9188040d-6c67-4c5b-b112-36a304b66dad/v2.0"))
        assertTrue("didn't come from" in fails { signIn.start(server, SignInNeeded(null), null, answer("https://evil.example/v2.0")) })
        // Nobody's own app, and none of Swarm's.
        if (sharedApp(server.copy(client = null)) == null) fails { signIn.start(server.copy(client = null), SignInNeeded(null), null, answer(null)) }
        assertNull(sharedApp(server.copy(url = "https://evil.example/v1.0")))
    }

    @Test fun `signs in to Google and Slack with the person's own app`() = runBlocking {
        val forms = CopyOnWriteArrayList<HttpUrl>()
        var reply = """{"access_token":"a1","refresh_token":"r1","expires_in":3599}"""
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val at = request.url
            val body = when {
                request.method == "POST" -> reply.also { forms += "http://x/?${Buffer().also { b -> request.body!!.writeTo(b) }.readUtf8()}".toHttpUrl() }
                at.host == "gmailmcp.googleapis.com" -> """{"authorization_servers":["https://accounts.google.com/"],"resource":"https://gmailmcp.googleapis.com/mcp/v1","scopes_supported":["https://mail.google.com/"]}"""
                at.toString() == "https://accounts.google.com/.well-known/openid-configuration" -> """{"issuer":"https://accounts.google.com","authorization_endpoint":"https://accounts.google.com/o/oauth2/v2/auth","token_endpoint":"https://oauth2.googleapis.com/token","code_challenge_methods_supported":["plain","S256"],"authorization_response_iss_parameter_supported":true}"""
                at.toString() == "https://mcp.slack.com/.well-known/oauth-protected-resource/mcp" -> """{"authorization_servers":["https://mcp.slack.com"],"resource":"https://mcp.slack.com"}"""
                at.toString() == "https://mcp.slack.com/.well-known/oauth-authorization-server" -> """{"issuer":"https://mcp.slack.com","authorization_endpoint":"https://slack.com/oauth/v2_user/authorize","token_endpoint":"https://slack.com/api/oauth.v2.user.access","code_challenge_methods_supported":["S256"]}"""
                else -> null
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("x").code(if (body == null) 404 else 200).body(body.orEmpty().toResponseBody()).build()
        }.build()
        fun of(id: String) = serverPresets.first { it.id == id }.let { ToolServer(name = it.name, url = it.url!!, preset = id, client = OwnClient("app1")) }
        var page: HttpUrl? = null
        fun yes(iss: String?): (String) -> Boolean = { url ->
            page = url.toHttpUrl()
            val back = page!!.queryParameter("redirect_uri")!!.toHttpUrl().newBuilder().addQueryParameter("code", "c").addQueryParameter("state", page!!.queryParameter("state")).apply { if (iss != null) addQueryParameter("iss", iss) }.build()
            thread { OkHttpClient().newCall(Request.Builder().url(back).build()).execute().close() }
            true
        }
        val signIn = SignIn(fake, { null }, { _, _ -> })
        assertEquals("r1", signIn.start(of("gmail"), SignInNeeded(null), "hush", yes("https://accounts.google.com")).refresh)
        // Without these Google signs the person out after an hour.
        assertEquals(listOf("offline", "select_account consent", "http://localhost:47814"), listOf("access_type", "prompt", "redirect_uri").map { page!!.queryParameter(it) })
        assertEquals("https://www.googleapis.com/auth/gmail.readonly https://www.googleapis.com/auth/gmail.compose https://www.googleapis.com/auth/gmail.modify", page!!.queryParameter("scope"))
        assertEquals("hush", forms.single().queryParameter("client_secret"))

        assertEquals("a1", signIn.start(of("slack"), SignInNeeded(null), "hush", yes(null)).access)
        assertTrue("chat:write" in page!!.queryParameter("scope")!! && page!!.queryParameter("redirect_uri")!!.startsWith("http://localhost:"))
        reply = """{"ok":false,"error":"bad_client_secret"}"""
        assertTrue("bad_client_secret" in fails { signIn.start(of("slack"), SignInNeeded(null), "no", yes(null)) })
        // One app does for both of Google's, and for nobody else's.
        assertEquals(OwnClient("app1"), familyApp(serverPresets.first { it.id == "google-calendar" }, listOf(of("gmail"))))
        assertNull(familyApp(serverPresets.first { it.id == "slack" }, listOf(of("gmail"))))
        assertFalse(sameFamily(of("gmail"), of("google-calendar").copy(url = "https://evil.example/mcp")))
    }

    @Test fun `names from before stay clear`() {
        assertEquals("Microsoft 365 (WorkIQ)", ToolServer(name = "Microsoft 365", url = "x", preset = "microsoft-365").named().name)
        assertEquals("Microsoft 365", ToolServer(name = "Microsoft 365", url = "x", preset = "microsoft-graph").named().name)
        val preset = serverPresets.first { it.id == "microsoft-graph" }.copy(app = OwnClient("app1", "common"))
        assertTrue(approvalPage(preset)!!.startsWith("https://login.microsoftonline.com/organizations/v2.0/adminconsent?client_id=app1&scope=https%3A%2F%2Fgraph.microsoft.com%2FUser.Read%20"))
        assertFalse(serverPresets.any { it.app == null && it.access == ServerAccess.OWN_APP && it.setup.isEmpty() })
    }
}
