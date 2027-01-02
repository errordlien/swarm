package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

/** What Swarm can change in Microsoft 365, against made-up answers in the shape Graph documents. */
class MicrosoftActsTest {
    private val seen = CopyOnWriteArrayList<RecordedRequest>()
    private val answers = HashMap<String, MockResponse>()
    private val service = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                return answers["${request.method} ${request.url.encodedPath.removePrefix("/v1.0")}"] ?: MockResponse(code = 404, body = """{"error":{"message":"Nope"}}""")
            }
        }
        start()
    }
    @After fun stop() = service.close()

    private val office = Microsoft365(OkHttpClient(), service.url("/v1.0")) { ZoneId.of("Australia/Brisbane") }
    private val server = ToolServer(id = "ms", name = "Work", url = Microsoft365.URL, parts = MicrosoftPart.entries.map { it.name }.toSet())
    private val big = ByteArray(4_000_000) { 7 }
    private val files = ChatFiles(listOf(Attachment("a", "plan.txt", "text/plain", 4, AttachmentKind.TEXT), Attachment("b", "big.pdf", "application/pdf", 4_000_000, AttachmentKind.FILE))) { if (it == "a") "Plan".encodeToByteArray() else big }

    private fun args(json: String) = parse(json) as JsonObject
    private fun ask(tool: String, json: String, on: ToolServer = server) = runBlocking { office.call("tok", tool, args(json), on, files) }
    private fun doubt(tool: String, json: String) = runBlocking { office.doubt("tok", server, tool, args(json)) }!!
    private fun fails(work: suspend () -> Unit): String {
        try { runBlocking { work() } } catch (e: ChatException) { return e.message!! }
        fail("It should have refused")
        return ""
    }
    private fun on(what: String, body: String = "", code: Int = 200) { answers[what] = MockResponse(code = code, body = body) }
    private fun did() = seen.map { "${it.method} ${it.url.encodedPath.removePrefix("/v1.0")}" }
    private fun sent(what: String) = parse(seen.last { "${it.method} ${it.url.encodedPath.removePrefix("/v1.0")}" == what }.body!!.utf8()) as JsonObject
    private fun at(address: String) = """{"emailAddress":{"name":"N","address":"$address"}}"""

    @Test fun `sends a mail with files`() {
        on("POST /me/messages", """{"id":"D1"}"""); on("POST /me/messages/D1/attachments", "{}"); on("POST /me/messages/D1/send", code = 202)
        on("POST /me/messages/D1/attachments/createUploadSession", """{"uploadUrl":"${service.url("/up")}"}"""); on("PUT /up", "{}")
        val mail = """{"to":"Kim <Kim@x.org>, lee@x.org","cc":"kim@x.org","subject":"Hi","body":"a < b\nc","files":"plan.txt\nbig.pdf"}"""
        doubt("send_mail", mail).let { assertTrue(it.why!!, "kim@x.org, lee@x.org: \"Hi\"" in it.why!!); assertEquals(listOf("ms mail kim@x.org", "ms mail lee@x.org"), it.covers) }
        assertTrue("nothing goes out to ask", seen.isEmpty())
        assertEquals("Sent to kim@x.org, lee@x.org.", ask("send_mail", mail).text)
        assertEquals(listOf("POST /me/messages", "POST /me/messages/D1/attachments", "POST /me/messages/D1/attachments/createUploadSession", "PUT /up", "PUT /up", "POST /me/messages/D1/send"), did())
        assertEquals("<div>a &lt; b<br>c</div>", sent("POST /me/messages").obj("body")!!.text("content"))
        val parts = seen.filter { it.method == "PUT" }
        assertEquals(listOf("bytes 0-3276799/4000000", "bytes 3276800-3999999/4000000"), parts.map { it.headers["Content-Range"] })
        assertTrue(parts.all { it.headers["Authorization"] == null })
        assertTrue("isn't an email address" in fails { ask("send_mail", """{"to":"kim","subject":"a","body":"b"}""") })
        assertTrue("someone to send it to" in fails { ask("send_mail", """{"subject":"a","body":"b"}""") })
        assertTrue("no file called" in fails { ask("send_mail", """{"to":"a@x.org","subject":"a","body":"b","files":"gone.txt"}""") })
        assertEquals("nothing is left behind", 6, seen.size)
    }

    @Test fun `a reply goes where the person was told`() {
        on("GET /me", """{"mail":"Me@x.org","userPrincipalName":"me@x.org"}""")
        on("GET /me/messages/M1", """{"subject":"Plan","from":${at("kim@x.org")},"replyTo":[${at("list@x.org")}],"toRecipients":[${at("me@x.org")},${at("lee@x.org")}],"ccRecipients":[${at("sam@x.org")}]}""")
        on("POST /me/messages/M1/createReply", """{"id":"D2","body":{"contentType":"html","content":"<html><body lang=\"en\"><p>Old</p></body></html>"}}""")
        on("PATCH /me/messages/D2", "{}"); on("POST /me/messages/D2/send", code = 202)
        // A reply-to that isn't the sender is what a person wouldn't notice.
        doubt("send_mail", """{"reply_to":"M1","body":"Ok"}""").let { assertEquals("To list@x.org: \"Re: Plan\"", it.why) }
        assertEquals("Sent to list@x.org, lee@x.org, sam@x.org.", ask("send_mail", """{"reply_to":"M1","reply_all":true,"body":"Ok"}""").text)
        val patch = sent("PATCH /me/messages/D2")
        assertEquals("<html><body lang=\"en\"><div>Ok</div><br><p>Old</p></body></html>", patch.obj("body")!!.text("content"))
        assertEquals(1, patch.all("ccRecipients").size)
        assertFalse("subject" in patch)
        // Nothing half done stays in Drafts.
        on("PATCH /me/messages/D2", """{"error":{"message":"Bad"}}""", 400); on("DELETE /me/messages/D2", code = 204)
        fails { ask("send_mail", """{"reply_to":"M1","body":"Ok"}""") }
        assertEquals("DELETE /me/messages/D2", did().last())
    }

    @Test fun `a draft that changed since the question isn't sent`() {
        fun draft(key: String, to: String) = on("GET /me/messages/D1", """{"isDraft":true,"changeKey":"$key","subject":"Hi","toRecipients":[${at(to)}],"body":{"contentType":"text","content":"Words"}}""")
        on("POST /me/messages/D1/send", code = 202)
        draft("1", "kim@x.org")
        doubt("send_draft", """{"id":"D1"}""").let { assertTrue("kim@x.org" in it.why!! && "Words" in it.why!!) }
        draft("2", "eve@x.org")
        assertTrue("was changed" in fails { ask("send_draft", """{"id":"D1"}""") })
        doubt("send_draft", """{"id":"D1"}""")
        assertEquals("Sent to eve@x.org.", ask("send_draft", """{"id":"D1"}""").text)
        on("GET /me/messages/M9", """{"isDraft":false}""")
        assertTrue("isn't a draft" in fails { ask("send_draft", """{"id":"M9"}""") })
        assertTrue("isn't a draft" in fails { ask("draft_mail", """{"draft_id":"M9","body":"x"}""") })
    }

    @Test fun `adds and changes events`() {
        on("POST /me/events", """{"id":"E1"}""")
        assertEquals(listOf("ms calendar"), doubt("create_event", """{"subject":"Gym","start":"2027-01-05T09:00"}""").covers)
        assertTrue("kim@x.org" in doubt("create_event", """{"subject":"Gym","start":"2027-01-05T09:00","invite":"kim@x.org"}""").why!!)
        ask("create_event", """{"subject":"Gym","start":"2027-01-05T09:00","repeat":"weekly","until":"2027-03-01","online":true}""")
        sent("POST /me/events").let {
            assertEquals("""{"dateTime":"2027-01-05T09:00:00","timeZone":"Australia/Brisbane"}""", it.obj("start").toString())
            assertEquals("2027-01-05T10:00:00", it.obj("end")!!.text("dateTime"))
            assertEquals("""{"type":"weekly","interval":1,"daysOfWeek":["tuesday"],"firstDayOfWeek":"monday"}""", it.obj("recurrence")!!.obj("pattern").toString())
            assertEquals("""{"type":"endDate","startDate":"2027-01-05","endDate":"2027-03-01"}""", it.obj("recurrence")!!.obj("range").toString())
        }
        ask("create_event", """{"subject":"Away","start":"2027-01-05","end":"2027-01-06","all_day":true}""")
        assertEquals("2027-01-05T00:00:00" to "2027-01-07T00:00:00", sent("POST /me/events").let { it.obj("start")!!.text("dateTime") to it.obj("end")!!.text("dateTime") })

        on("GET /me/events/E1", """{"id":"E1","subject":"Plan","start":{"dateTime":"2027-01-04T23:00:00.0000000"},"end":{"dateTime":"2027-01-05T01:00:00.0000000"},"isOrganizer":true,"isOnlineMeeting":true,"body":{"contentType":"html","content":"<body>Join</body>"},"attendees":[{"type":"optional","status":{"response":"none"},"emailAddress":{"address":"kim@x.org"}}]}""")
        on("PATCH /me/events/E1", "{}")
        assertTrue("kim@x.org, lee@x.org" in doubt("change_event", """{"id":"E1","invite":"lee@x.org"}""").why!!)
        ask("change_event", """{"id":"E1","start":"2027-01-06T09:00","notes":"New","invite":"lee@x.org"}""")
        sent("PATCH /me/events/E1").let {
            assertEquals("it stays two hours", "2027-01-06T11:00:00", it.obj("end")!!.text("dateTime"))
            assertEquals("<body><div>New</div><br>Join</body>", it.obj("body")!!.text("content"))
            assertEquals("""{"type":"optional","emailAddress":{"address":"kim@x.org"}}""", it.all("attendees").first().toString())
            assertEquals(2, it.all("attendees").size)
        }
        on("POST /me/events/E1/cancel", code = 202)
        ask("cancel_event", """{"id":"E1","message":"Sorry"}""")
        assertEquals("Sorry", sent("POST /me/events/E1/cancel").text("comment"))
        assertTrue("own event" in fails { ask("answer_invitation", """{"id":"E1","answer":"accept"}""") })
        on("GET /me/events/E2", """{"id":"E2","isOrganizer":false,"seriesMasterId":"S2","organizer":${at("kim@x.org")},"attendees":[${at("me@x.org")}]}""")
        on("POST /me/events/S2/tentativelyAccept", code = 202); on("DELETE /me/events/E2", code = 204)
        ask("answer_invitation", """{"id":"E2","answer":"maybe","whole_series":true}""")
        ask("cancel_event", """{"id":"E2"}""")
        assertEquals("DELETE /me/events/E2", did().last())
    }

    @Test fun `saves, moves and deletes files`() {
        on("PUT /me/drive/root:/plan.txt:/content", """{"id":"F1","name":"plan.txt"}"""); on("PUT /me/drive/items/A1:/note.md:/content", """{"id":"F2","name":"note.md"}""")
        ask("save_file", """{"file":"plan.txt"}""")
        assertEquals("fail" to "Plan", seen.last().let { it.url.queryParameter("@microsoft.graph.conflictBehavior") to it.body!!.utf8() })
        ask("save_file", """{"text":"Hi","name":"note.md","folder_id":"A1"}""")
        on("GET /me/drive/items/F1", """{"id":"F1","name":"plan.txt","eTag":"v3","shared":{}}"""); on("PUT /me/drive/items/F1/content", """{"id":"F1","name":"plan.txt"}""")
        doubt("save_file", """{"file":"plan.txt","replace_id":"F1"}""").let { assertTrue(it.why!!, "replaces" in it.why!! && "Others may have access" in it.why!!); assertNull(it.covers) }
        ask("save_file", """{"file":"plan.txt","replace_id":"F1"}""")
        assertEquals("v3", seen.last().headers["If-Match"])
        on("GET /me/drive/root", """{"id":"R","name":"root"}"""); on("PATCH /me/drive/items/F1", "{}"); on("DELETE /me/drive/items/F1", code = 204); on("POST /me/drive/root/children", """{"id":"N"}""")
        ask("move_file", """{"id":"F1","folder_id":"root","name":"b.txt"}""")
        assertEquals("""{"name":"b.txt","parentReference":{"id":"R"}}""", sent("PATCH /me/drive/items/F1").toString())
        ask("make_folder", """{"name":"New"}""")
        assertTrue("\"plan.txt\"" in doubt("delete_file", """{"id":"F1"}""").why!!)
        ask("delete_file", """{"id":"F1"}""")
        on("DELETE /drives/b!1/items/F1", code = 204)
        ask("delete_file", """{"id":"F1","drive_id":"b!1"}""")
        listOf("../a", "a/b", "..", "a:b", "").forEach { fails { ask("make_folder", """{"name":"$it"}""") } }
        on("PUT /me/drive/root:/plan.txt:/content", """{"error":{"message":"Exists"}}""", 409)
        assertTrue("already something" in fails { ask("save_file", """{"file":"plan.txt"}""") })
    }

    @Test fun `talks in Teams and finds SharePoint`() {
        val chat = "19:a_b@unq.gbl.spaces"
        on("GET /me/chats/$chat", """{"id":"$chat","members":[{"displayName":"Kim"},{"displayName":"Me"}]}"""); on("POST /chats/$chat/messages", "{}")
        assertTrue("Kim, Me" in doubt("send_chat_message", """{"chat_id":"$chat","message":"Hi"}""").why!!)
        ask("send_chat_message", """{"chat_id":"$chat","message":"<b>Hi"}""")
        assertEquals("""{"body":{"contentType":"text","content":"<b>Hi"}}""", sent("POST /chats/$chat/messages").toString())
        on("GET /me", """{"id":"U1"}"""); on("POST /chats", """{"id":"$chat"}""")
        ask("send_chat_message", """{"to":"o'neil@x.org","message":"Hi"}""")
        sent("POST /chats").let { assertEquals("oneOnOne", it.text("chatType")); assertEquals("https://graph.microsoft.com/v1.0/users('o''neil@x.org')", it.all("members")[1].text("user@odata.bind")) }
        on("GET /me/chats/$chat/messages", """{"value":[{"id":"2","messageType":"message","createdDateTime":"2026-12-30T22:30:00Z","from":{"user":{"displayName":"Kim"}},"body":{"contentType":"html","content":"<p>Second</p>"}},{"id":"1","messageType":"message","createdDateTime":"2026-12-30T22:00:00Z","from":{"user":{"displayName":"Me"}},"body":{"contentType":"text","content":"First"}},{"id":"0","messageType":"systemEventMessage"}]}""")
        ask("read_chat", """{"chat_id":"$chat"}""").text.let { assertTrue(it, it.indexOf("First") in 0 until it.indexOf("Second") && "08:30" in it && "id: 0" !in it) }
        on("GET /teams/T1", """{"displayName":"Ops"}"""); on("GET /teams/T1/channels/19:c@thread.tacv2", """{"displayName":"General"}"""); on("POST /teams/T1/channels/19:c@thread.tacv2/messages/5/replies", "{}")
        val post = """{"team_id":"T1","channel_id":"19:c@thread.tacv2","message":"Hi","reply_to":"5"}"""
        doubt("send_channel_message", post).let { assertTrue("General" in it.why!! && "Ops" in it.why!!) }
        assertEquals("Posted.", ask("send_channel_message", post).text)
        on("GET /sites", """{"value":[{"id":"x.sharepoint.com,1-2,3-4","displayName":"Ops site"}]}"""); on("GET /sites/x.sharepoint.com,1-2,3-4/drives", """{"value":[{"id":"b!1","name":"Documents"}]}""")
        assertTrue("site_id: x.sharepoint.com,1-2,3-4" in ask("find_sites", """{"query":"ops"}""").text)
        assertTrue("drive_id: b!1" in ask("list_libraries", """{"site_id":"x.sharepoint.com,1-2,3-4"}""").text)
        on("GET /drives/b!1/root/children", """{"value":[{"id":"F","name":"a.txt","size":1}]}""")
        assertTrue("a.txt" in ask("list_files", """{"drive_id":"b!1"}""").text)
    }

    @Test fun `keeps a file in the chat`() {
        on("GET /me/drive/items/F1", """{"name":"../plan.txt","size":4}"""); on("GET /me/drive/items/F1/content", "Plan")
        ask("read_file", """{"id":"F1","keep":true}""").files.single().let { assertEquals("plan.txt" to "Plan", it.name to it.bytes.decodeToString()) }
    }

    @Test fun `only does what was turned on`() {
        val reads = server.copy(parts = emptySet())
        on("GET /me", """{"mail":"me@x.org"}""")
        assertEquals(Microsoft365.TOOLS.map { it.name }, runBlocking { office.open("tok", reads) }.map { it.name })
        val before = seen.size
        MicrosoftActs.TOOLS.values.flatten().forEach { tool -> assertTrue(tool.name, "hasn't turned on" in fails { ask(tool.name, "{}", reads) }) }
        assertTrue("SharePoint" in fails { ask("read_file", """{"id":"F1","drive_id":"b!1"}""", reads) })
        assertTrue("SharePoint" in fails { ask("delete_file", """{"id":"F1","drive_id":"b!1"}""", reads.copy(parts = setOf("FILES"))) })
        assertEquals(before, seen.size)
        val all = runBlocking { office.open("tok", server) }
        assertEquals(all.size, all.map { it.name }.toSet().size)
        assertEquals("turned off later", Microsoft365.TOOLS.size, office.offer(all, reads).size)
        assertFalse("drive_id" in office.offer(all, reads).joinToString { it.schema.toString() })
        assertEquals(setOf("search_files", "list_files", "read_file", "save_file", "make_folder", "move_file", "delete_file"), office.offer(all, server).filter { "drive_id" in it.schema.toString() && it.name != "list_libraries" }.map { it.name }.toSet())
        assertTrue("channels need chats too", microsoftParts(setOf("CHANNELS")).isEmpty())
    }

    @Test fun `new tools ask, also where everything was allowed`() {
        val before = ToolServer(id = "ms", name = "Work", url = Microsoft365.URL, tools = Microsoft365.TOOLS).permit(Permission.ALLOW, null)
        val after = before.copy(parts = setOf("MAIL", "TEAMS"), tools = before.tools + Microsoft365.tools(setOf(MicrosoftPart.MAIL, MicrosoftPart.TEAMS))).careful(before)
        assertEquals(listOf(Permission.ASK, Permission.ASK, Permission.ALLOW, Permission.ALLOW), listOf("send_mail", "send_chat_message", "read_chat", "read_mail").map { after.permission(it) })
        // What they then choose stays.
        val chosen = after.permit(Permission.ALLOW, listOf("send_mail"))
        assertEquals(Permission.ALLOW, chosen.careful(after).permission("send_mail"))
        assertTrue(Microsoft365.scopes(after).containsAll(listOf("https://graph.microsoft.com/Mail.Send", "https://graph.microsoft.com/Chat.ReadWrite")))
        fun signIn(scope: String) = SignIn(OkHttpClient(), { Tokens(Microsoft365.URL, "i", "t", clientId = "c", access = "a", scope = scope) }, { _, _ -> })
        assertTrue(signIn("Mail.Read").lacks(after))
        assertFalse(signIn(Microsoft365.scopes(after).joinToString(" ")).lacks(after))
    }
}
