package app.swarm.core

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * What [Microsoft365] can do besides read, one [MicrosoftPart] at a time. The
 * person is told who a mail, invitation or message reaches as Microsoft has it,
 * and not as the model puts it.
 */
internal class MicrosoftActs(private val graph: Graph, private val office: Microsoft365) {
    /** How a draft was when the person was asked about it, so they never say yes to one and send another. */
    private val shown = ConcurrentHashMap<String, String>()

    suspend fun call(access: String?, tool: String, args: JsonObject, files: ChatFiles): ToolResult = when (tool) {
        "draft_mail" -> draft(access, args, files)
        "send_mail" -> {
            val letter = letter(access, args)
            if (letter.everyone.isEmpty()) throw ChatException("It needs someone to send it to.")
            val id = write(access, letter, files)
            send(access, id)
            ToolResult("Sent to ${letter.everyone.joinToString()}.")
        }
        "send_draft" -> {
            val id = graph.id(args.need("id"))
            val draft = mail(access, id)
            if (draft.text("isDraft") != "true") throw ChatException("That mail isn't a draft.")
            if (shown.remove(id)?.let { it != draft.text("changeKey") } == true) throw ChatException("The draft was changed after the person was asked about it, so it wasn't sent. Ask again.")
            val to = reached(draft)
            if (to.isEmpty()) throw ChatException("The draft isn't addressed to anyone yet.")
            send(access, id)
            ToolResult("Sent to ${to.joinToString()}.")
        }
        "move_mail" -> moveMail(access, args)
        "create_event" -> createEvent(access, args)
        "change_event" -> changeEvent(access, args)
        "cancel_event" -> cancelEvent(access, args)
        "answer_invitation" -> answer(access, args)
        "save_file" -> saveFile(access, args, files)
        "make_folder" -> {
            val made = graph.send(access, office.drive(args, *spot(folder(args)), "children"), buildJsonObject {
                put("name", fileName(args.need("name"))); put("folder", JsonObject(emptyMap())); put(CONFLICT, "fail")
            })
            ToolResult("Made the folder. id: ${made?.text("id")}")
        }
        "move_file" -> moveFile(access, args)
        "delete_file" -> {
            graph.send(access, office.drive(args, "items", graph.id(args.need("id"))), method = "DELETE")
            ToolResult("Moved to the recycle bin, where it can be restored for a while.")
        }
        "list_chats" -> office.list(graph.get(access, graph.url("me", "chats") {
            addQueryParameter("\$expand", "members,lastMessagePreview")
            addQueryParameter("\$orderby", "lastMessagePreview/createdDateTime desc")
            addQueryParameter("\$top", count(args, 25))
        }), "No chats found.") { c ->
            val last = c.obj("lastMessagePreview")
            listOfNotNull(
                c.text("topic")?.ifBlank { null } ?: "(no name)", "With: ${members(c)}",
                last?.obj("body")?.let(::words)?.ifEmpty { null }?.let { "Last, ${office.local(last.text("createdDateTime"))}: ${it.take(200)}" }, "chat_id: ${c.text("id")}",
            ).joinToString("\n")
        }
        "read_chat" -> posts(graph.get(access, graph.url("me", "chats", graph.id(args.need("chat_id")), "messages") { addQueryParameter("\$top", count(args, 50)) }))
        "send_chat_message" -> {
            val chat = args.optional("chat_id")?.let(graph::id) ?: startChat(access, people(args, "to"))
            graph.send(access, graph.url("chats", chat, "messages"), post(args))
            ToolResult("Sent. chat_id: $chat")
        }
        "list_channels" -> {
            val team = args.optional("team_id")
            if (team == null) office.list(graph.get(access, graph.url("me", "joinedTeams")), "The person isn't in any teams.") { "${it.text("displayName")}\nteam_id: ${it.text("id")}" }
            else office.list(graph.get(access, graph.url("teams", graph.id(team), "channels")), "No channels found.") { c ->
                listOfNotNull(c.text("displayName"), c.text("description")?.ifBlank { null }, "channel_id: ${c.text("id")}").joinToString("\n")
            }
        }
        "send_channel_message" -> {
            val at = channel(args)
            val under = args.optional("reply_to")?.let { arrayOf(graph.id(it), "replies") } ?: emptyArray()
            graph.send(access, graph.url(*at, "messages", *under), post(args))
            ToolResult("Posted.")
        }
        "read_channel" -> posts(graph.get(access, graph.url(*channel(args), "messages") { addQueryParameter("\$top", count(args, 50)); addQueryParameter("\$expand", "replies") }))
        "search_teams" -> search(access, args)
        "find_sites" -> office.list(graph.get(access, graph.url("sites") { addQueryParameter("search", args.need("query")) }), "No sites found.") { s ->
            listOfNotNull(s.text("displayName") ?: s.text("name"), s.text("description")?.ifBlank { null }, s.text("webUrl")?.let { "Link: $it" }, "site_id: ${s.text("id")}").joinToString("\n")
        }
        "list_libraries" -> office.list(graph.get(access, graph.url("sites", graph.id(args.need("site_id")), "drives")), "No libraries found.") { d ->
            listOfNotNull(d.text("name"), d.text("webUrl")?.let { "Link: $it" }, "drive_id: ${d.text("id")}").joinToString("\n")
        }
        else -> ToolResult("There's no tool called $tool.", failed = true)
    }

    /** What the person should know before they say yes. [home] is the service asked about, as a yes counts only there. */
    suspend fun doubt(access: String?, home: String, tool: String, args: JsonObject): Doubt? = when (tool) {
        "send_mail" -> letter(access, args).let { to(home, it.everyone, it.about) }
        "send_draft" -> {
            val id = graph.id(args.need("id"))
            val draft = mail(access, id)
            shown[id] = draft.text("changeKey").orEmpty()
            val text = draft.obj("body")?.let(::words).orEmpty()
            val attached = if (draft.text("hasAttachments") == "true") "\nIt has files attached." else ""
            to(home, reached(draft), subject(draft), "$attached\n\n${text.take(1500)}${if (text.length > 1500) "…" else ""}")
        }
        "draft_mail" -> Doubt("This only saves a draft in Outlook. Nothing is sent.", covers = listOf("$home drafts"), always = "Allow drafts in this chat")
        "move_mail" -> Doubt("The mail is ${quoted(mail(access, graph.id(args.need("id"))))}.")
        "create_event" -> people(args, "invite").let { if (it.isEmpty()) alone(home, null) else Doubt("This sends an invitation to ${it.joinToString()}.", covers = it.map { who -> "$home invites $who" }, always = "Allow inviting these people in this chat") }
        "change_event", "cancel_event", "answer_invitation" -> event(access, args).let { e ->
            val about = "The event is ${quoted(e)}, ${office.local(e.obj("start")?.text("dateTime")?.plus("Z"))}." + if (series(args)) " This is for every time it repeats." else ""
            val invited = (e.all("attendees").mapNotNull(::address) + people(args, "invite")).distinct()
            if (tool == "answer_invitation") Doubt("$about The organiser, ${visible(office.person(e.obj("organizer")))}, is told.")
            else if (invited.isEmpty()) { if (tool == "change_event") alone(home, about) else Doubt(about) }
            else if (tool == "cancel_event" && e.text("isOrganizer") != "true") Doubt("$about It's only taken out of your calendar, and the organiser isn't told.")
            else Doubt("$about Outlook tells everyone invited: ${some(invited)}.")
        }
        "save_file" -> {
            val old = args.optional("replace_id")
            if (old != null) item(access, args, old).let { Doubt("This replaces what's in ${quoted(it)}. OneDrive usually keeps the earlier version.${shared(it)}") }
            else folder(args).let { at -> item(access, args, at).let { Doubt("This adds a file to ${if (at == "root") "the top folder" else quoted(it)}.${shared(it)}", covers = listOf("$home save ${args.optional("drive_id").orEmpty()} $at"), always = "Allow new files in this folder in this chat") } }
        }
        "make_folder" -> item(access, args, folder(args)).let { Doubt(shared(it).trim().ifEmpty { null }) }
        "move_file" -> item(access, args, args.need("id")).let { from ->
            val to = args.optional("folder_id")?.let { item(access, args, it) }
            Doubt("This is ${quoted(from)}.${shared(from)}" + if (to == null) "" else " It goes to ${quoted(to)}.${shared(to)}")
        }
        "delete_file" -> item(access, args, args.need("id")).let { Doubt("This deletes ${quoted(it)}${it.obj("folder")?.let { f -> ", a folder with ${f.text("childCount")} items in it" }.orEmpty()}. It can be restored from the recycle bin for a while.${shared(it)}") }
        "send_chat_message" -> {
            val chat = args.optional("chat_id")
            if (chat == null) people(args, "to").let { Doubt("This goes to ${it.joinToString()}.", covers = it.map { who -> "$home chats $who" }, always = "Allow messages to these people in this chat") }
            else graph.get(access, graph.url("me", "chats", graph.id(chat)) { addQueryParameter("\$expand", "members") }).let { c ->
                Doubt("This goes to ${c.text("topic")?.ifBlank { null }?.let { "\"${visible(it).take(100)}\", with " }.orEmpty()}${visible(members(c))}.", covers = listOf("$home chat $chat"), always = "Allow messages in this Teams chat")
            }
        }
        "send_channel_message" -> {
            val at = channel(args)
            val team = graph.get(access, graph.url("teams", at[1]) { addQueryParameter("\$select", "displayName") }).text("displayName")
            val name = graph.get(access, graph.url(*at) { addQueryParameter("\$select", "displayName") }).text("displayName")
            Doubt("Everyone in the channel \"${visible(name.orEmpty()).take(100)}\" of the team \"${visible(team.orEmpty()).take(100)}\" can read this.", covers = listOf("$home channel ${at[1]} ${at[3]}"), always = "Allow posts in this channel")
        }
        else -> null
    }

    private fun to(home: String, everyone: List<String>, about: String, more: String = "") =
        Doubt("To ${some(everyone).ifEmpty { "nobody yet" }}: \"${visible(about).take(200)}\"${visible(more)}", covers = everyone.map { "$home mail $it" }.ifEmpty { null }, always = "Allow mail to these people in this chat".takeIf { everyone.isNotEmpty() })
    private fun alone(home: String, about: String?) = Doubt(about ?: "Nobody else is invited.", covers = listOf("$home calendar"), always = "Allow events that nobody else is invited to")
    private fun some(all: List<String>) = all.take(30).joinToString { visible(it) } + if (all.size > 30) " and ${all.size - 30} more" else ""
    private fun subject(of: JsonObject) = of.text("subject")?.ifBlank { null } ?: "(no subject)"
    private fun quoted(of: JsonObject) = "\"${visible(of.text("name") ?: subject(of)).take(200)}\""
    private fun shared(item: JsonObject) = if ("shared" in item || item.obj("parentReference")?.text("driveType") == "documentLibrary") " Others may have access to it." else ""

    // Mail

    private class Letter(val to: List<String>, val cc: List<String>, val bcc: List<String>, val about: String, val subject: String?, val body: String, val files: List<String>, val source: String?, val way: String) {
        val everyone get() = (to + cc + bcc).distinct()
    }

    /** Worked out the same way for the question and for the mail itself, so who the person sees is who gets it. */
    private suspend fun letter(access: String?, args: JsonObject): Letter {
        val reply = args.optional("reply_to")?.let(graph::id)
        val forward = args.optional("forward")?.let(graph::id)
        if (reply != null && forward != null) throw ChatException("A mail can't be a reply and a forward at once.")
        val (to, cc, bcc) = listOf("to", "cc", "bcc").map { people(args, it) }
        val source = (reply ?: forward)?.let { mail(access, it) }
        var (first, second) = emptyList<String>() to emptyList<String>()
        if (reply != null) {
            val me = graph.get(access, graph.url("me") { addQueryParameter("\$select", "mail,userPrincipalName") }).let { setOfNotNull(it.text("mail")?.lowercase(), it.text("userPrincipalName")?.lowercase()) }
            val from = listOfNotNull(source!!.obj("from")?.let(::address))
            val others = source.all("toRecipients").mapNotNull(::address)
            first = if (from.any { it in me }) others else source.all("replyTo").mapNotNull(::address).ifEmpty { from }
            if (args.text("reply_all") == "true") {
                first = (first + others.filter { it !in me }).distinct()
                second = source.all("ccRecipients").mapNotNull(::address).filter { it !in me && it !in first }
            }
        }
        val title = args.optional("subject")?.take(250)
        val about = title ?: source?.let { (if (reply != null) "Re: " else "Fwd: ") + subject(it) } ?: throw ChatException("It needs \"subject\".")
        return Letter((first + to).distinct(), (second + cc).distinct(), bcc, about, title, args.need("body"), names(args), reply ?: forward, if (forward != null) "createForward" else "createReply")
    }

    private suspend fun draft(access: String?, args: JsonObject, files: ChatFiles): ToolResult {
        val old = args.optional("draft_id")?.let(graph::id)
        if (old == null) return letter(access, args).let { ToolResult("Saved in Drafts, and not sent. To: ${it.everyone.joinToString().ifEmpty { "nobody yet" }}. id: ${write(access, it, files)}") }
        if (args.optional("reply_to") != null || args.optional("forward") != null) throw ChatException("An existing draft can't be turned into a reply or a forward.")
        if (mail(access, old).text("isDraft") != "true") throw ChatException("That mail isn't a draft.")
        val add = read(names(args), files)
        val change = JsonObject(buildMap {
            listOf("to", "cc", "bcc").forEach { if (args.optional(it) != null) put("${it}Recipients", recipients(people(args, it))) }
            args.optional("subject")?.let { put("subject", JsonPrimitive(it.take(250))) }
            args.optional("body")?.let { put("body", html(page(it))) }
        })
        if (change.isNotEmpty()) graph.send(access, graph.url("me", "messages", old), change, "PATCH")
        add.forEach { (name, bytes) -> attach(access, old, name, bytes) }
        return ToolResult("Changed the draft, and didn't send it. id: $old")
    }

    /** Leaves [letter] in Drafts, whole or not at all, and returns its id. */
    private suspend fun write(access: String?, letter: Letter, files: ChatFiles): String {
        val add = read(letter.files, files)
        val who = mapOf("toRecipients" to recipients(letter.to), "ccRecipients" to recipients(letter.cc), "bccRecipients" to recipients(letter.bcc))
        val title = letter.subject?.let { mapOf("subject" to JsonPrimitive(it)) }.orEmpty()
        val made = if (letter.source == null) graph.send(access, graph.url("me", "messages"), JsonObject(who + title + ("body" to html(page(letter.body))))) else graph.send(access, graph.url("me", "messages", letter.source, letter.way))
        val id = made?.text("id") ?: throw ChatException("Microsoft didn't say where it put the draft. Look in Drafts.")
        try {
            // The reply as Outlook begins it has the other mail below.
            if (letter.source != null) graph.send(access, graph.url("me", "messages", id), JsonObject(who + title + ("body" to html(above(letter.body, made.obj("body"))))), "PATCH")
            add.forEach { (name, bytes) -> attach(access, id, name, bytes) }
        } catch (e: Exception) {
            withContext(NonCancellable) { runCatching { graph.send(access, graph.url("me", "messages", id), method = "DELETE") } }
            throw e
        }
        return id
    }

    private suspend fun send(access: String?, id: String) {
        try {
            graph.send(access, graph.url("me", "messages", id, "send"))
        } catch (e: Graph.Refused) {
            throw ChatException("It wasn't sent, and is still in Drafts (id: $id). ${e.message}", e)
        } catch (e: SignInNeeded) {
            throw e
        } catch (e: ChatException) {
            throw ChatException("It isn't certain whether it was sent. Check Sent before trying again, so nobody gets it twice. ${e.message}", e)
        }
    }

    private suspend fun attach(access: String?, mail: String, name: String, bytes: ByteArray) {
        if (bytes.size < AT_ONCE) {
            graph.send(access, graph.url("me", "messages", mail, "attachments"), buildJsonObject {
                put("@odata.type", "#microsoft.graph.fileAttachment"); put("name", name); put("contentType", mimeOf(name)); put("contentBytes", Base64.getEncoder().encodeToString(bytes))
            })
        } else {
            val to = graph.send(access, graph.url("me", "messages", mail, "attachments", "createUploadSession"), buildJsonObject {
                put("AttachmentItem", buildJsonObject { put("attachmentType", "file"); put("name", name); put("size", bytes.size) })
            })
            graph.upload(to?.text("uploadUrl"), bytes)
        }
    }

    private suspend fun moveMail(access: String?, args: JsonObject): ToolResult {
        val id = graph.id(args.need("id"))
        val read = args.optional("read")?.lowercase()
        val folder = args.optional("folder")?.let { Microsoft365.FOLDERS[it.lowercase()] ?: throw ChatException("The folder has to be one of ${Microsoft365.FOLDERS.keys.joinToString()}.") }
        if (read == null && folder == null) throw ChatException("Say which folder it goes to, or whether it's read.")
        if (read != null) graph.send(access, graph.url("me", "messages", id), buildJsonObject { put("isRead", read == "true") }, "PATCH")
        // It gets another id in the other folder.
        val now = if (folder == null) id else graph.send(access, graph.url("me", "messages", id, "move"), buildJsonObject { put("destinationId", folder) })?.text("id")
        return ToolResult("Done. id: $now")
    }

    private suspend fun mail(access: String?, id: String) = graph.get(access, graph.url("me", "messages", id) { addQueryParameter("\$select", "subject,from,replyTo,toRecipients,ccRecipients,bccRecipients,isDraft,changeKey,hasAttachments,body") }, "outlook.body-content-type=\"text\"")
    private fun reached(mail: JsonObject) = listOf("toRecipients", "ccRecipients", "bccRecipients").flatMap { mail.all(it) }.mapNotNull(::address).distinct()
    private fun address(of: JsonObject): String? = of.obj("emailAddress")?.text("address")?.trim()?.lowercase()?.ifEmpty { null }
    private fun recipients(all: List<String>) = JsonArray(all.map { buildJsonObject { put("emailAddress", buildJsonObject { put("address", it) }) } })
    private fun html(text: String) = buildJsonObject { put("contentType", "html"); put("content", text) }
    /** What the model wrote goes in as words, never as a page of its own. */
    private fun page(text: String) = "<div>" + text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("\r\n", "\n").replace("\n", "<br>") + "</div>"
    private fun above(text: String, body: JsonObject?): String {
        val old = body?.text("content").orEmpty().let { if (body?.text("contentType").equals("html", ignoreCase = true)) it else page(it) }
        val at = old.indexOf("<body", ignoreCase = true).let { if (it < 0) 0 else old.indexOf('>', it) + 1 }
        return old.substring(0, at) + page(text) + "<br>" + old.substring(at)
    }

    /** Addresses in [args], each one checked. */
    private fun people(args: JsonObject, name: String): List<String> {
        val typed = args.list(name).mapNotNull { (it as? JsonPrimitive)?.content }.ifEmpty { args.optional(name)?.split(',', ';', '\n').orEmpty() }
        val all = typed.map { it.trim().let { one -> if (one.endsWith(">")) one.substringAfterLast('<').dropLast(1) else one }.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        all.firstOrNull { !MAILBOX.matches(it) }?.let { throw ChatException("\"${it.take(100)}\" isn't an email address.") }
        if (all.size > MAX_PEOPLE) throw ChatException("That's more than $MAX_PEOPLE people at once.")
        return all
    }

    private fun names(args: JsonObject) = args.list("files").mapNotNull { (it as? JsonPrimitive)?.content }.ifEmpty { args.optional("files")?.lines().orEmpty() }.map { it.trim() }.filter { it.isNotEmpty() }

    private fun read(names: List<String>, files: ChatFiles): List<Pair<String, ByteArray>> {
        val all = names.map { one(it, files) }
        if (all.sumOf { it.second.size.toLong() } > Graph.MAX_FILE) throw ChatException("The files are more than ${sizeOf(Graph.MAX_FILE)} together, which is too much for a mail.")
        return all
    }

    private fun one(name: String, files: ChatFiles): Pair<String, ByteArray> {
        val file = files.find(name) ?: throw ChatException("There's no file called \"${name.take(100)}\" in this chat." + files.list().takeLast(20).joinToString { it.name }.let { if (it.isEmpty()) "" else " There's: $it." })
        return file.name to (files.bytes(name) ?: throw ChatException("\"${file.name}\" isn't on this device any more."))
    }

    // Calendar

    private suspend fun createEvent(access: String?, args: JsonObject): ToolResult {
        val allDay = args.text("all_day") == "true"
        val (start, end) = span(args, allDay, Duration.ofHours(1))
        val day = start.atZone(office.zone()).toLocalDate()
        val repeat = args.optional("repeat")?.let { repeats(it.lowercase(), day, args.optional("until")) }
        val invite = people(args, "invite")
        fun event(zoned: Boolean) = JsonObject(buildMap {
            put("subject", JsonPrimitive(args.need("subject").take(250)))
            put("start", time(start, zoned, allDay)); put("end", time(end, zoned, allDay))
            if (allDay) put("isAllDay", JsonPrimitive(true))
            args.optional("location")?.let { put("location", buildJsonObject { put("displayName", it) }) }
            args.optional("notes")?.let { put("body", html(page(it))) }
            if (invite.isNotEmpty()) put("attendees", attendees(invite))
            if (args.text("online") == "true") put("isOnlineMeeting", JsonPrimitive(true))
            repeat?.let { put("recurrence", it) }
        })
        val at = graph.url("me", "events")
        val made = zoned(repeat != null) { graph.send(access, at, event(it)) }
        return ToolResult(listOfNotNull("It's in the calendar, ${office.local(start.toString())}.", if (invite.isEmpty()) null else "Invited: ${invite.joinToString()}.", made?.obj("onlineMeeting")?.text("joinUrl")?.let { "Online: $it" }, "id: ${made?.text("id")}").joinToString("\n"))
    }

    /** Outlook doesn't know every time zone by name. Without one it's as right, unless it repeats while the clocks change. */
    private suspend fun <T> zoned(must: Boolean, work: suspend (Boolean) -> T): T {
        if (office.zone() is ZoneOffset) return work(false)
        return try { work(true) } catch (e: Graph.Refused) { if (e.code != 400 || must) throw e else work(false) }
    }

    private fun time(at: Instant, zoned: Boolean, allDay: Boolean) = buildJsonObject {
        // Whole days have to begin at midnight, wherever that is.
        val local = if (zoned || allDay) at.atZone(office.zone()).toLocalDateTime() else at.atOffset(ZoneOffset.UTC).toLocalDateTime()
        put("dateTime", local.withNano(0).toString().let { if (it.length == 16) "$it:00" else it }); put("timeZone", if (zoned) office.zone().id else "UTC")
    }

    private fun span(args: JsonObject, allDay: Boolean, usual: Duration): Pair<Instant, Instant> {
        val start = office.moment(args.need("start").let { if (allDay) it.take(10) else it })
        val last = args.optional("end")
        val end = if (allDay) (if (last != null) office.moment(last.take(10), end = true) else start.atZone(office.zone()).plusDays(usual.toDays().coerceAtLeast(1)).toInstant()) else last?.let { office.moment(it) } ?: start.plus(usual)
        if (end <= start) throw ChatException("\"end\" has to be after \"start\".")
        return start to end
    }

    private fun repeats(how: String, from: LocalDate, until: String?): JsonObject {
        val day = JsonPrimitive(from.dayOfWeek.name.lowercase())
        fun weekly(every: Int, days: List<JsonPrimitive>) = mapOf("type" to JsonPrimitive("weekly"), "interval" to JsonPrimitive(every), "daysOfWeek" to JsonArray(days), "firstDayOfWeek" to JsonPrimitive("monday"))
        val pattern = when (how) {
            "daily" -> mapOf("type" to JsonPrimitive("daily"), "interval" to JsonPrimitive(1))
            "weekdays" -> weekly(1, listOf("monday", "tuesday", "wednesday", "thursday", "friday").map(::JsonPrimitive))
            "weekly" -> weekly(1, listOf(day))
            "fortnightly" -> weekly(2, listOf(day))
            "monthly" -> mapOf("type" to JsonPrimitive("absoluteMonthly"), "interval" to JsonPrimitive(1), "dayOfMonth" to JsonPrimitive(from.dayOfMonth))
            "yearly" -> mapOf("type" to JsonPrimitive("absoluteYearly"), "interval" to JsonPrimitive(1), "dayOfMonth" to JsonPrimitive(from.dayOfMonth), "month" to JsonPrimitive(from.monthValue))
            else -> throw ChatException("It can repeat daily, weekdays, weekly, fortnightly, monthly or yearly.")
        }
        val last = until?.let { office.moment(it.take(10)).atZone(office.zone()).toLocalDate() }
        if (last != null && last < from) throw ChatException("\"until\" has to be after \"start\".")
        return buildJsonObject {
            put("pattern", JsonObject(pattern))
            put("range", buildJsonObject { put("type", if (last == null) "noEnd" else "endDate"); put("startDate", from.toString()); if (last != null) put("endDate", last.toString()) })
        }
    }

    private suspend fun changeEvent(access: String?, args: JsonObject): ToolResult {
        val e = event(access, args)
        val moves = args.optional("start") != null || args.optional("end") != null
        if (moves && series(args)) throw ChatException("The time can only be changed for one event, not for all the times it repeats. For that, cancel it and make a new one.")
        val allDay = args.optional("all_day")?.let { it == "true" } ?: (e.text("isAllDay") == "true")
        if (!moves && args.optional("all_day") != null) throw ChatException("It needs \"start\" as well.")
        val times = if (!moves) null else {
            val (was, till) = listOf("start", "end").map { e.obj(it)?.text("dateTime")?.let { t -> runCatching { Instant.parse(t + "Z") }.getOrNull() } }
            val begins = if (args.optional("start") != null) args else JsonObject(args + ("start" to JsonPrimitive(was?.let { if (allDay) it.toString().take(10) else it.toString() } ?: throw ChatException("It needs \"start\"."))))
            span(begins, allDay, if (was != null && till != null && (e.text("isAllDay") == "true") == allDay) Duration.between(was, till) else Duration.ofHours(1))
        }
        val (more, fewer) = people(args, "invite") to people(args, "uninvite")
        fun change(zoned: Boolean) = JsonObject(buildMap {
            args.optional("subject")?.let { put("subject", JsonPrimitive(it.take(250))) }
            times?.let { (from, to) -> put("start", time(from, zoned, allDay)); put("end", time(to, zoned, allDay)); put("isAllDay", JsonPrimitive(allDay)) }
            args.optional("location")?.let { put("location", buildJsonObject { put("displayName", it) }) }
            // How to join an online meeting is in the notes, and Outlook drops the meeting if that goes.
            args.optional("notes")?.let { put("body", html(if (e.text("isOnlineMeeting") == "true") above(it, e.obj("body")) else page(it))) }
            // Outlook takes the whole list, so the others go along as they were.
            if (more.isNotEmpty() || fewer.isNotEmpty()) e.all("attendees").filter { address(it) !in fewer }.let { kept ->
                put("attendees", JsonArray(kept.map { JsonObject(it.filterKeys { k -> k == "emailAddress" || k == "type" }) } + attendees(more.filter { m -> kept.none { address(it) == m } })))
            }
        })
        if (change(false).isEmpty()) throw ChatException("Say what to change.")
        zoned(false) { graph.send(access, graph.url("me", "events", target(e, args)), change(it), "PATCH") }
        return ToolResult("Changed.")
    }

    private suspend fun cancelEvent(access: String?, args: JsonObject): ToolResult {
        val e = event(access, args)
        val at = target(e, args)
        if (e.text("isOrganizer") == "true" && e.all("attendees").isNotEmpty()) {
            graph.send(access, graph.url("me", "events", at, "cancel"), buildJsonObject { put("comment", args.optional("message").orEmpty()) })
            return ToolResult("Cancelled, and everyone invited was told.")
        }
        graph.send(access, graph.url("me", "events", at), method = "DELETE")
        return ToolResult("Taken out of the calendar.")
    }

    private suspend fun answer(access: String?, args: JsonObject): ToolResult {
        val way = mapOf("accept" to "accept", "maybe" to "tentativelyAccept", "decline" to "decline")[args.need("answer").lowercase()] ?: throw ChatException("The answer has to be accept, maybe or decline.")
        val e = event(access, args)
        if (e.text("isOrganizer") == "true") throw ChatException("That's the person's own event, so there's nothing to answer.")
        graph.send(access, graph.url("me", "events", target(e, args), way), buildJsonObject { put("comment", args.optional("message").orEmpty()); put("sendResponse", true) })
        return ToolResult("Answered, and the organiser was told.")
    }

    private suspend fun event(access: String?, args: JsonObject) = graph.get(access, graph.url("me", "events", graph.id(args.need("id"))) { addQueryParameter("\$select", "id,subject,start,end,isAllDay,isOrganizer,organizer,attendees,isOnlineMeeting,body,seriesMasterId,type") })
    private fun series(args: JsonObject) = args.text("whole_series") == "true"
    private fun target(event: JsonObject, args: JsonObject) = graph.id((if (series(args)) event.text("seriesMasterId") else null) ?: event.text("id") ?: args.need("id"))
    private fun attendees(all: List<String>) = JsonArray(all.map { buildJsonObject { put("emailAddress", buildJsonObject { put("address", it) }); put("type", "required") } })

    // Files

    private fun folder(args: JsonObject) = args.optional("folder_id")?.let(graph::id) ?: "root"
    private fun spot(id: String) = if (id == "root") arrayOf("root") else arrayOf("items", id)
    private suspend fun item(access: String?, args: JsonObject, id: String) = graph.get(access, office.drive(args, *spot(graph.id(id))) { addQueryParameter("\$select", "id,name,size,folder,shared,eTag,parentReference") })

    private suspend fun saveFile(access: String?, args: JsonObject, files: ChatFiles): ToolResult {
        val (from, text) = args.optional("file") to args.text("text")
        if ((from == null) == text.isNullOrEmpty()) throw ChatException("It needs either \"file\", a file in this chat, or \"text\".")
        val (own, bytes) = if (from != null) one(from, files) else null to text!!.encodeToByteArray()
        if (bytes.size > Graph.MAX_FILE) throw ChatException("That's more than ${sizeOf(Graph.MAX_FILE)}, which is too big to save from here.")
        val old = args.optional("replace_id")
        val saved = if (old != null) {
            val now = item(access, args, old)
            if ("folder" in now) throw ChatException("That's a folder, so it can't be replaced with a file.")
            graph.put(access, office.drive(args, "items", graph.id(old), "content"), bytes, mimeOf(now.text("name").orEmpty()), now.text("eTag"))
        } else {
            val name = fileName(args.optional("name") ?: own ?: throw ChatException("It needs \"name\"."))
            graph.put(access, office.drive(args, *spot(folder(args)).let { it.copyOf(it.size - 1).requireNoNulls() + "${it.last()}:" }, "$name:", "content") { addQueryParameter(CONFLICT, "fail") }, bytes, mimeOf(name))
        }
        return ToolResult(listOfNotNull("Saved \"${saved.text("name")}\", ${sizeOf(bytes.size.toLong())}.", saved.text("webUrl")?.let { "Link: $it" }, "id: ${saved.text("id")}").joinToString("\n"))
    }

    private suspend fun moveFile(access: String?, args: JsonObject): ToolResult {
        val change = JsonObject(buildMap {
            args.optional("name")?.let { put("name", JsonPrimitive(fileName(it))) }
            args.optional("folder_id")?.let { put("parentReference", buildJsonObject { put("id", if (it == "root") item(access, args, it).need("id") else graph.id(it)) }) }
        })
        if (change.isEmpty()) throw ChatException("It needs a new \"name\", a \"folder_id\" to move it to, or both.")
        graph.send(access, office.drive(args, "items", graph.id(args.need("id"))), change, "PATCH")
        return ToolResult("Done.")
    }

    private fun fileName(typed: String): String {
        val name = typed.trim().trimEnd('.')
        if (name.isEmpty() || name.length > 200 || name.any { it in "\"*:<>?/\\|" || it.isISOControl() } || visible(name) != name) throw ChatException("OneDrive doesn't take \"${visible(typed).take(100)}\" as a name. Leave out \" * : < > ? / \\ and |.")
        return name
    }

    // Teams

    private fun count(args: JsonObject, most: Int) = (args.text("count")?.toDoubleOrNull()?.toInt() ?: 20).coerceIn(1, most).toString()
    private fun channel(args: JsonObject) = arrayOf("teams", graph.id(args.need("team_id")), "channels", graph.id(args.need("channel_id")))
    private fun members(chat: JsonObject) = chat.all("members").let { all -> all.take(20).joinToString { it.text("displayName") ?: it.text("email") ?: "someone" } + if (all.size > 20) " and ${all.size - 20} more" else "" }
    private fun words(body: JsonObject) = body.text("content").orEmpty().let { if (body.text("contentType").equals("html", ignoreCase = true)) htmlToText(it) else it }.trim()
    private fun post(args: JsonObject) = buildJsonObject { put("body", buildJsonObject { put("contentType", "text"); put("content", args.need("message").take(20_000)) }) }

    private suspend fun startChat(access: String?, others: List<String>): String {
        if (others.isEmpty()) throw ChatException("It needs \"chat_id\", or \"to\" with the people's addresses.")
        val me = graph.get(access, graph.url("me") { addQueryParameter("\$select", "id") }).need("id")
        // For one other person Teams hands back the chat there already is.
        val made = graph.send(access, graph.url("chats"), buildJsonObject {
            put("chatType", if (others.size == 1) "oneOnOne" else "group")
            put("members", JsonArray((listOf(me) + others).map { who ->
                buildJsonObject {
                    put("@odata.type", "#microsoft.graph.aadUserConversationMember"); put("roles", JsonArray(listOf(JsonPrimitive("owner"))))
                    put("user@odata.bind", "${Microsoft365.URL}/users('${who.replace("'", "''")}')")
                }
            }))
        })
        return graph.id(made?.text("id") ?: throw ChatException("Teams didn't start the chat."))
    }

    /** Oldest first, as people read them. */
    private fun posts(answer: JsonObject): ToolResult {
        fun show(m: JsonObject): String? {
            if (m.text("messageType") != "message") return null
            val text = if (m.text("deletedDateTime") != null) "[deleted]" else m.obj("body")?.let(::words).orEmpty()
            val files = m.all("attachments").mapNotNull { it.text("name") }
            val who = m.obj("from")?.let { (it.obj("user") ?: it.obj("application"))?.text("displayName") } ?: "Someone"
            return listOfNotNull("$who, ${office.local(m.text("createdDateTime"))} (id: ${m.text("id")}): $text", files.joinToString().ifEmpty { null }?.let { "Files: $it" }).joinToString("\n")
        }
        val all = answer.all("value").reversed().mapNotNull { m -> show(m)?.let { top -> (listOf(top) + m.all("replies").sortedBy { it.text("createdDateTime") }.mapNotNull(::show).map { "  Reply from $it" }).joinToString("\n") } }
        return ToolResult(if (all.isEmpty()) "No messages." else shorten(all.joinToString("\n\n")))
    }

    private suspend fun search(access: String?, args: JsonObject): ToolResult {
        val answer = graph.send(access, graph.url("search", "query"), buildJsonObject {
            put("requests", JsonArray(listOf(buildJsonObject {
                put("entityTypes", JsonArray(listOf(JsonPrimitive("chatMessage")))); put("query", buildJsonObject { put("queryString", args.need("query")) })
                put("from", 0); put("size", count(args, 25).toInt())
            })))
        })
        val hits = answer?.all("value").orEmpty().flatMap { it.all("hitsContainers") }.flatMap { it.all("hits") }
        return ToolResult(if (hits.isEmpty()) "Nothing found." else shorten(hits.joinToString("\n\n") { h ->
            val m = h.obj("resource")
            val at = m?.obj("channelIdentity")
            listOfNotNull(
                "${m?.obj("from")?.obj("emailAddress")?.text("name") ?: "Someone"}, ${office.local(m?.text("createdDateTime"))}: ${h.text("summary")?.let { htmlToText(it) }.orEmpty()}",
                at?.text("teamId")?.let { "team_id: $it, channel_id: ${at.text("channelId")}" } ?: m?.text("chatId")?.let { "chat_id: $it" }, m?.text("webLink")?.let { "Link: $it" },
            ).joinToString("\n")
        }))
    }

    internal companion object {
        private const val CONFLICT = "@microsoft.graph.conflictBehavior"
        private const val AT_ONCE = 3_000_000
        private const val MAX_PEOPLE = 100

        private val FILES = Triple("files?", "string", "Names of files in this chat to attach, one to a line")
        private val MAIL = arrayOf(
            Triple("to?", "string", "Addresses, separated by commas. A reply goes to the right people without this."), Triple("cc?", "string", "Addresses"), Triple("bcc?", "string", "Addresses"),
            Triple("subject?", "string", "Leave out for a reply or forward"), Triple("body", "string", "Plain text. In a reply or forward, the other mail is put below it."),
            Triple("reply_to?", "string", "The id of the mail this answers"), Triple("reply_all?", "boolean", "Answer everyone on it"), Triple("forward?", "string", "The id of a mail to forward"), FILES,
        )
        private val SERIES = Triple("whole_series?", "boolean", "For all the times it repeats, not only this one")
        private val EVENT = arrayOf(Triple("end?", "string", "The same way. The last day, if it's all day."), Triple("all_day?", "boolean", "Whole days"), Triple("location?", "string", "Where"), Triple("notes?", "string", "Plain text"), Triple("invite?", "string", "Addresses of people to invite, separated by commas"))
        private val FOLDER = Triple("folder_id?", "string", "The folder's id. Leave out for the top folder.")
        private val COUNT = Triple("count?", "integer", "How many. Usually 20.")
        private val CHANNEL = arrayOf(Triple("team_id", "string", "From list_channels"), Triple("channel_id", "string", "From list_channels"))

        val TOOLS: Map<MicrosoftPart, List<ServerTool>> = mapOf(
            MicrosoftPart.MAIL to listOf(
                ServerTool("draft_mail", "Draft a mail", "Saves a mail, reply or forward in the person's Drafts without sending it, or changes a draft.", schema(Triple("draft_id?", "string", "A draft to change. Only what you give is changed."), *MAIL.map { if (it.first == "body") it.copy(first = "body?") else it }.toTypedArray())),
                ServerTool("send_mail", "Send a mail", "Sends a mail, reply or forward as the person. Only when they want it sent, not just written.", schema(*MAIL)),
                ServerTool("send_draft", "Send a draft", "Sends a mail from Drafts.", schema(Triple("id", "string", "The draft's id"))),
                ServerTool("move_mail", "Move a mail", "Moves a mail to another folder, or marks it read or unread.", schema(Triple("id", "string", "The mail's id"), Triple("folder?", "string", "One of inbox, archive, junk, deleted"), Triple("read?", "boolean", "Mark it read, or unread"))),
            ),
            MicrosoftPart.CALENDAR to listOf(
                ServerTool("create_event", "Add to the calendar", "Adds an event to the person's calendar. Anyone invited gets an invitation at once.", schema(
                    Triple("subject", "string", "What it's called"), Triple("start", "string", "Like 2026-12-31T09:00, in the person's time zone, or a day if it's all day"), *EVENT,
                    Triple("online?", "boolean", "Add an online meeting"), Triple("repeat?", "string", "daily, weekdays, weekly, fortnightly, monthly or yearly"), Triple("until?", "string", "The last day it can repeat"),
                )),
                ServerTool("change_event", "Change an event", "Changes only what you give. Anyone invited is told.", schema(Triple("id", "string", "From list_events"), Triple("subject?", "string", "What it's called"), Triple("start?", "string", "Like 2026-12-31T09:00. It stays as long as it was."), *EVENT, Triple("uninvite?", "string", "Addresses to take off"), SERIES)),
                ServerTool("cancel_event", "Cancel an event", "Takes an event out of the calendar. If it's the person's own, everyone invited is told.", schema(Triple("id", "string", "From list_events"), Triple("message?", "string", "For those invited"), SERIES)),
                ServerTool("answer_invitation", "Answer an invitation", "Tells the organiser whether the person is coming.", schema(Triple("id", "string", "From list_events"), Triple("answer", "string", "accept, maybe or decline"), Triple("message?", "string", "For the organiser"), SERIES)),
            ),
            MicrosoftPart.FILES to listOf(
                ServerTool("save_file", "Save a file", "Saves a file from this chat, or text, as a new OneDrive file or in place of one.", schema(Triple("file?", "string", "The name of a file in this chat"), Triple("text?", "string", "Or the text to save"), Triple("name?", "string", "What to call it, with its ending"), FOLDER, Triple("replace_id?", "string", "The id of a file to replace"))),
                ServerTool("make_folder", "Make a folder", "Makes a folder.", schema(Triple("name", "string", "What to call it"), FOLDER)),
                ServerTool("move_file", "Move or rename", "Moves or renames a file or folder.", schema(Triple("id", "string", "Its id"), Triple("name?", "string", "A new name, with its ending"), Triple("folder_id?", "string", "The folder to move it to, or root for the top folder"))),
                ServerTool("delete_file", "Delete a file", "Moves a file or folder to the recycle bin.", schema(Triple("id", "string", "Its id"))),
            ),
            MicrosoftPart.TEAMS to listOf(
                ServerTool("list_chats", "List Teams chats", "Lists the person's newest Teams chats.", schema(COUNT), reads = true),
                ServerTool("read_chat", "Read a Teams chat", "Returns the newest messages in a chat.", schema(Triple("chat_id", "string", "From list_chats"), COUNT), reads = true),
                ServerTool("send_chat_message", "Send a Teams message", "Sends a message as the person, in a chat or to people.", schema(Triple("message", "string", "Plain text"), Triple("chat_id?", "string", "From list_chats"), Triple("to?", "string", "Or people's addresses, separated by commas. Several make a new group chat."))),
                ServerTool("list_channels", "List teams and channels", "Lists the person's teams, or one team's channels.", schema(Triple("team_id?", "string", "Leave out to list the teams")), reads = true),
                ServerTool("send_channel_message", "Post in a channel", "Posts in a Teams channel as the person.", schema(*CHANNEL, Triple("message", "string", "Plain text"), Triple("reply_to?", "string", "The id of a post to answer"))),
            ),
            MicrosoftPart.CHANNELS to listOf(
                ServerTool("read_channel", "Read a channel", "Returns the newest posts in a Teams channel, with replies.", schema(*CHANNEL, COUNT), reads = true),
                ServerTool("search_teams", "Search Teams", "Searches messages in Teams chats and channels.", schema(Triple("query", "string", "Words to look for, or terms like from:sam sent>2026-12-01"), COUNT), reads = true),
            ),
            MicrosoftPart.SITES to listOf(
                ServerTool("find_sites", "Find SharePoint sites", "Searches the SharePoint sites the person can open.", schema(Triple("query", "string", "Words in the site's name")), reads = true),
                ServerTool("list_libraries", "List a site's libraries", "Lists a site's document libraries. Give a drive_id to the file tools to work there.", schema(Triple("site_id", "string", "From find_sites")), reads = true),
            ),
        )
    }
}
