package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Mail, calendar and files straight from Microsoft Graph, for work and personal
 * accounts. It's kept like any other [ToolServer], but Swarm brings the tools
 * itself, as there's no MCP server at this address. This is what reads; what
 * the person lets it do besides is in [MicrosoftActs].
 */
internal class Microsoft365(http: OkHttpClient, base: HttpUrl = URL.toHttpUrl(), private val pdf: PdfTools? = null, internal val zone: () -> ZoneId = ZoneId::systemDefault) : BuiltIn {
    private val graph = Graph(http, base)
    private val acts = MicrosoftActs(graph, this)

    /** Checks the sign-in works, and returns the tools, which say whose account it is. */
    override suspend fun open(access: String?, server: ToolServer): List<ServerTool> {
        val me = get(access, url("me") { addQueryParameter("\$select", "displayName,mail,userPrincipalName") })
        val who = visible(me.text("mail") ?: me.text("userPrincipalName") ?: me.text("displayName").orEmpty()).take(200)
        val tools = TOOLS + tools(server.microsoft)
        return if (who.isEmpty()) tools else tools.map { it.copy(description = "${it.description} Account: $who.") }
    }

    override fun offer(tools: List<ServerTool>, server: ToolServer): List<ServerTool> {
        val parts = server.microsoft
        val all = (TOOLS + tools(parts)).associateBy { it.name }
        // What's kept may be from an older Swarm, or from before the person turned something off.
        return tools.mapNotNull { kept -> all[kept.name]?.let { now -> kept.copy(title = now.title, schema = now.schema, reads = now.reads) } }.map { tool ->
            when {
                tool.name in MAIL_TOOLS && server.mailboxes.isNotEmpty() -> tool.copy(description = "${tool.description} Can also read these shared mailboxes, one at a time: ${server.mailboxes.joinToString()}.", schema = withMailbox(tool.schema, server.mailboxes))
                tool.name in DRIVE_TOOLS && MicrosoftPart.SITES in parts -> tool.copy(schema = tool.schema.with(Triple("drive_id?", "string", "A SharePoint library, from list_libraries. Leave out for the person's own OneDrive. An id only works with the drive it came from.")))
                else -> tool
            }
        }
    }

    override suspend fun doubt(access: String?, server: ToolServer, tool: String, args: JsonObject): Doubt? = acts.doubt(access, server.id, tool, args)

    override suspend fun check(access: String?, server: ToolServer) = server.mailboxes.forEach { box ->
        try {
            get(access, url("users", box, "mailFolders", "inbox") { addQueryParameter("\$select", "id") })
        } catch (e: Graph.Refused) {
            if (e.code != 403 && e.code != 404) throw e
            throw ChatException("Microsoft didn't let Swarm read $box. Check the address, and that you can open that mailbox in Outlook with this account. Your workplace's admin may also need to approve Swarm for shared mailboxes.", e)
        }
    }

    override suspend fun call(access: String?, tool: String, args: JsonObject, server: ToolServer, files: ChatFiles): ToolResult {
        if (args.optional("drive_id") != null && MicrosoftPart.SITES !in server.microsoft) throw ChatException("The person hasn't turned on SharePoint for ${server.name}. They can in Settings.")
        val mailboxes = server.mailboxes
        val part = MicrosoftPart.entries.firstOrNull { p -> tools(setOf(p)).any { it.name == tool } }
        if (part != null) {
            if (part !in server.microsoft) throw ChatException("The person hasn't turned on \"${part.title}\" for ${server.name}. They can in Settings.")
            return acts.call(access, tool, args, files)
        }
        val asked = args.optional("mailbox")?.takeIf { tool in MAIL_TOOLS }
        // Only ones the person named, whatever else their account could open.
        val box = asked?.let { a -> mailboxes.firstOrNull { it.equals(a, ignoreCase = true) } ?: throw ChatException(if (mailboxes.isEmpty()) "No shared mailboxes are set up. The person can add them to Microsoft 365 in Settings." else "The mailbox has to be one of ${mailboxes.joinToString()}. Leave it out for the person's own mail. They can add others to Microsoft 365 in Settings.") }
        return try {
            call(access, tool, args, box, MicrosoftPart.CALENDAR in server.microsoft)
        } catch (e: Graph.Refused) {
            if (box == null || e.code != 403) throw e
            throw ChatException("Microsoft refused to open $box. The person may need to choose \"Sign in again\" for Microsoft 365 in Settings, or may not have access to that mailbox any more.", e)
        }
    }

    private suspend fun call(access: String?, tool: String, args: JsonObject, box: String?, ids: Boolean): ToolResult {
        val owner = if (box == null) arrayOf("me") else arrayOf("users", box)
        fun count() = (args.text("count")?.toDoubleOrNull()?.toInt() ?: 20).coerceIn(1, 50).toString()
        return when (tool) {
            "search_mail" -> mail(box, get(access, url(*owner, "messages") {
                addQueryParameter("\$search", "\"${args.need("query").replace("\\", "\\\\").replace("\"", "\\\"")}\"")
                addQueryParameter("\$select", MAIL_FIELDS)
                addQueryParameter("\$top", count())
            }))
            "list_mail" -> {
                val folder = FOLDERS[args.optional("folder")?.lowercase() ?: "inbox"] ?: throw ChatException("The folder has to be one of ${FOLDERS.keys.joinToString()}.")
                val before = args.optional("before")?.let(::moment)
                val unread = args.text("unread_only") == "true"
                // Outlook refuses to sort by a date the filter doesn't start with.
                val filter = listOfNotNull(if (before != null) "receivedDateTime lt $before" else if (unread) "receivedDateTime ge 1990-01-01T00:00:00Z" else null, "isRead eq false".takeIf { unread })
                mail(box, get(access, url(*owner, "mailFolders", folder, "messages") {
                    if (filter.isNotEmpty()) addQueryParameter("\$filter", filter.joinToString(" and "))
                    addQueryParameter("\$orderby", "receivedDateTime desc")
                    addQueryParameter("\$select", MAIL_FIELDS)
                    addQueryParameter("\$top", count())
                }))
            }
            "read_mail" -> readMail(access, owner, id(args.need("id")), args)
            "read_mail_attachment" -> {
                val at = arrayOf(*owner, "messages", id(args.need("mail_id")), "attachments", id(args.need("attachment_id")))
                val about = get(access, url(*at) { addQueryParameter("\$select", "name,contentType,size") })
                if (about.text("@odata.type") == LINK) throw ChatException("That's a link to a file kept online. If it's in the person's OneDrive, search_files finds it.")
                read(access, url(*at, "\$value"), about.text("name").orEmpty(), about.text("size"), args)
            }
            "list_events" -> {
                val from = moment(args.need("from"))
                val to = args.optional("to")?.let { moment(it, end = true) } 
                    // Not always 24 hours: some days the clocks change.
                    ?: if ('T' in args.need("from")) from.plusSeconds(24 * 3600) else moment(args.need("from"), end = true)
                if (to <= from) throw ChatException("\"to\" has to be after \"from\".")
                events(get(access, url("me", "calendarView") {
                    addQueryParameter("startDateTime", from.toString())
                    addQueryParameter("endDateTime", to.toString())
                    addQueryParameter("\$orderby", "start/dateTime")
                    addQueryParameter("\$select", "id,subject,start,end,isAllDay,location,organizer,attendees,bodyPreview,isCancelled,showAs,onlineMeeting")
                    addQueryParameter("\$top", "100")
                }), ids)
            }
            "search_files" -> files(get(access, drive(args, "root", "search(q='${args.need("query").replace("'", "''")}')") { addQueryParameter("\$top", count()) }))
            "list_files" -> {
                val folder = args.optional("folder_id")
                files(get(access, (if (folder == null) drive(args, "root", "children") else drive(args, "items", id(folder), "children")).newBuilder().addQueryParameter("\$top", "200").build()))
            }
            "read_file" -> {
                val id = id(args.need("id"))
                val about = get(access, drive(args, "items", id) { addQueryParameter("\$select", "name,size,folder") })
                if ("folder" in about) throw ChatException("That's a folder. Use list_files with its id.")
                read(access, drive(args, "items", id, "content"), about.text("name").orEmpty(), about.text("size"), args)
            }
            else -> ToolResult("There's no tool called $tool.", failed = true)
        }
    }

    // Mail

    private fun mail(box: String?, answer: JsonObject): ToolResult = list(answer, "No mail found.") { m ->
        listOfNotNull(
            "${m.text("subject")?.ifBlank { null } ?: "(no subject)"}${if (m.text("isRead") == "false") " [unread]" else ""}${if (m.text("hasAttachments") == "true") " [attachments]" else ""}",
            "From: ${person(m.obj("from"))}", "To: ${people(m, "toRecipients")}".takeIf { it != "To: " }, "Received: ${local(m.text("receivedDateTime"))}",
            m.text("bodyPreview")?.replace(SPACES, " ")?.trim()?.ifEmpty { null }, "id: ${m.text("id")}", box?.let { "mailbox: $it" },
        ).joinToString("\n")
    }

    private suspend fun readMail(access: String?, owner: Array<String>, id: String, args: JsonObject): ToolResult {
        val m = get(access, url(*owner, "messages", id) { addQueryParameter("\$select", "subject,from,toRecipients,ccRecipients,receivedDateTime,body,hasAttachments") }, "outlook.body-content-type=\"text\"")
        // Pictures inside the text don't count as attachments there.
        val attached = if (m.text("hasAttachments") != "true") emptyList() else get(access, url(*owner, "messages", id, "attachments") { addQueryParameter("\$select", "id,name,contentType,size,isInline") }).all("value").filter { it.text("isInline") != "true" }
        val body = m.obj("body")?.let { b -> b.text("content").orEmpty().let { if (b.text("contentType").equals("html", ignoreCase = true)) htmlToText(it) else it } }.orEmpty()
        return piece(buildString {
            appendLine("Subject: ${m.text("subject").orEmpty()}")
            appendLine("From: ${person(m.obj("from"))}")
            appendLine("To: ${people(m, "toRecipients")}")
            people(m, "ccRecipients").let { if (it.isNotEmpty()) appendLine("Cc: $it") }
            appendLine("Received: ${local(m.text("receivedDateTime"))}")
            attached.forEach { appendLine("Attachment: ${it.text("name")}" + if (it.text("@odata.type") == LINK) ", a link to a file kept online, so look for it with search_files" else " (${size(it.text("size"))}), attachment_id: ${it.text("id")}") }
            append("\n").append(body.trim())
        }, args)
    }

    internal fun person(at: JsonObject?): String {
        val who = at?.obj("emailAddress") ?: return ""
        val (name, address) = who.text("name").orEmpty() to who.text("address").orEmpty()
        return if (name.isEmpty() || name == address) address else if (address.isEmpty()) name else "$name <$address>"
    }

    internal fun people(of: JsonObject, name: String): String {
        val all = of.all(name)
        return all.take(30).joinToString { person(it) } + if (all.size > 30) " and ${all.size - 30} more" else ""
    }

    // Calendar

    private fun events(answer: JsonObject, ids: Boolean): ToolResult = list(answer, "Nothing in the calendar then.") { e ->
        val allDay = e.text("isAllDay") == "true"
        fun time(name: String) = e.obj(name)?.text("dateTime").let { if (allDay) it?.take(10).orEmpty() else local(it?.plus("Z")) }
        listOfNotNull(
            (e.text("subject")?.ifBlank { null } ?: "(no title)") + if (e.text("isCancelled") == "true") " [cancelled]" else "",
            // It ends at midnight after the last day.
            if (allDay) "All day: ${time("start")}, until the start of ${time("end")}" else "${time("start")} to ${time("end")}",
            e.obj("location")?.text("displayName")?.ifBlank { null }?.let { "Where: $it" },
            e.obj("onlineMeeting")?.text("joinUrl")?.let { "Online: $it" },
            person(e.obj("organizer")).ifEmpty { null }?.let { "Organiser: $it" },
            people(e, "attendees").ifEmpty { null }?.let { "Invited: $it" },
            e.text("showAs")?.let { "Shows as: $it" },
            e.text("bodyPreview")?.replace(SPACES, " ")?.trim()?.ifEmpty { null }, if (ids) "id: ${e.text("id")}" else null,
        ).joinToString("\n")
    }

    /** A day or a time, in the person's own time zone unless it says otherwise. The [end] of a day is when the next one starts. */
    internal fun moment(text: String, end: Boolean = false): Instant {
        fun <T> attempt(read: () -> T): T? = try { read() } catch (_: DateTimeException) { null }
        val time = attempt { LocalDate.parse(text).plusDays(if (end) 1 else 0).atStartOfDay(zone()).toInstant() }
            ?: attempt { LocalDateTime.parse(text).atZone(zone()).toInstant() }
            ?: attempt { DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(text, Instant::from) }
        return time?.takeIf { it.atOffset(ZoneOffset.UTC).year in 1900..2200 } ?: throw ChatException("\"$text\" isn't a date like 2026-12-31 or a time like 2026-12-31T09:00.")
    }

    internal fun local(utc: String?): String {
        val at = try { Instant.parse(utc.orEmpty()) } catch (_: DateTimeException) { return utc.orEmpty() }
        return SHOWN.format(at.atZone(zone()))
    }

    // Files

    private fun files(answer: JsonObject): ToolResult = list(answer, "No files found.") { f ->
        val folder = f.obj("folder")
        listOfNotNull(
            f.text("name").orEmpty() + if (folder != null) " [folder, ${folder.text("childCount") ?: "?"} items]" else " (${size(f.text("size"))})",
            "Changed: ${local(f.text("lastModifiedDateTime"))}",
            f.text("webUrl")?.let { "Link: $it" }, "id: ${f.text("id")}",
        ).joinToString("\n")
    }

    private fun size(bytes: String?): String = sizeOf(bytes?.toLongOrNull() ?: return "size unknown")

    private suspend fun read(access: String?, from: HttpUrl, name: String, size: String?, args: JsonObject): ToolResult {
        if ((size?.toLongOrNull() ?: 0) > Graph.MAX_FILE) return ToolResult("\"$name\" is ${size(size)}, which is too big to get here.", failed = true)
        val bytes = graph.file(access, from)
        if (args.text("keep") == "true") {
            val kept = keptName(name)
            return ToolResult("The file is in the chat now, as \"$kept\". Other tools can use it by that name.", files = listOf(MadeFile(kept, mimeOf(kept), bytes)))
        }
        // It goes to the model a piece at a time, so there can be more of it than usual.
        val text = wordsIn(name, bytes, pdf, limit = 2_000_000)
        return if (text == null) ToolResult("Swarm can't read \"$name\". It can read text, ${if (pdf != null) "PDF, " else ""}Word, Excel and PowerPoint files. With keep it can still put the file in the chat.", failed = true) else piece(text.ifBlank { "The file has no text in it." }, args)
    }

    // Talking to Graph

    private fun url(vararg path: String, more: HttpUrl.Builder.() -> Unit = {}) = graph.url(*path, more = more)
    private fun id(text: String) = graph.id(text)
    private suspend fun get(access: String?, url: HttpUrl, prefer: String? = null) = graph.get(access, url, prefer)

    /** The person's OneDrive, or the library the call names. */
    internal fun drive(args: JsonObject, vararg path: String, more: HttpUrl.Builder.() -> Unit = {}): HttpUrl =
        args.optional("drive_id").let { at -> if (at == null) url("me", "drive", *path, more = more) else url("drives", id(at), *path, more = more) }

    internal fun list(answer: JsonObject, none: String, show: (JsonObject) -> String): ToolResult {
        val all = answer.all("value")
        if (all.isEmpty()) return ToolResult(none)
        return ToolResult(shorten(all.joinToString("\n\n", transform = show) + if ("@odata.nextLink" in answer) "\n\n[There are more than these.]" else ""))
    }

    internal companion object {
        const val URL = "https://graph.microsoft.com/v1.0"
        /** Reading only, for every account. Asking for less means less for a workplace to approve, and less to lose. */
        val SCOPES = listOf("User.Read", "Mail.Read", "Calendars.Read", "Files.Read")
        /** Asked for only when there are shared mailboxes, as personal accounts can't have it. */
        const val SHARED_MAIL = "Mail.Read.Shared"
        /** What [server] needs besides [SCOPES]. */
        fun extras(server: ToolServer): List<String> = (listOfNotNull(SHARED_MAIL.takeIf { server.mailboxes.isNotEmpty() }) + server.microsoft.flatMap { it.scopes }).distinct()
        fun scopes(server: ToolServer): List<String> = (SCOPES + extras(server)).map { "https://graph.microsoft.com/$it" }
        /** The tools that come with [parts]. */
        fun tools(parts: Set<MicrosoftPart>): List<ServerTool> = parts.flatMap { MicrosoftActs.TOOLS.getValue(it) }

        /** Those that work in a SharePoint library as well. */
        private val DRIVE_TOOLS = setOf("search_files", "list_files", "read_file", "save_file", "make_folder", "move_file", "delete_file")
        private val MAIL_TOOLS = setOf("search_mail", "list_mail", "read_mail", "read_mail_attachment")
        private fun withMailbox(schema: JsonObject, mailboxes: List<String>): JsonObject {
            val mailbox = buildJsonObject {
                put("type", "string")
                put("description", "A shared mailbox. Leave out for the person's own mail. An id only works with the mailbox it came from.")
                put("enum", JsonArray(mailboxes.map(::JsonPrimitive)))
            }
            return JsonObject(schema + ("properties" to JsonObject(schema.obj("properties").orEmpty() + ("mailbox" to mailbox))))
        }
        private const val LINK = "#microsoft.graph.referenceAttachment"
        private const val MAIL_FIELDS = "id,subject,from,toRecipients,receivedDateTime,isRead,hasAttachments,bodyPreview"
        internal val FOLDERS = mapOf("inbox" to "inbox", "sent" to "sentitems", "drafts" to "drafts", "archive" to "archive", "junk" to "junkemail", "deleted" to "deleteditems")
        private val SPACES = Regex("\\s+")
        private val SHOWN = DateTimeFormatter.ofPattern("EEE yyyy-MM-dd HH:mm xxx", java.util.Locale.ENGLISH)
        private val COUNT = Triple("count?", "integer", "How many, up to 50. Usually 20.")

        val TOOLS = listOf(
            ServerTool("search_mail", "Search mail", "Searches all of the person's Outlook mail. Returns short previews and ids.", schema(Triple("query", "string", "Words to look for, or Outlook search terms like from:sam subject:invoice received>=2026-01-01"), COUNT)),
            ServerTool("list_mail", "List mail", "Lists the newest mail in a folder. Returns short previews and ids.", schema(
                Triple("folder?", "string", "One of ${FOLDERS.keys.joinToString()}. Usually inbox."), Triple("unread_only?", "boolean", "Only unread mail."),
                Triple("before?", "string", "Only mail from before this date or time, to go further back."), COUNT,
            )),
            ServerTool("read_mail", "Read a mail", "Returns one mail in full, and what's attached.", schema(Triple("id", "string", "The mail's id, from search_mail or list_mail"), START)),
            ServerTool("read_mail_attachment", "Read an attachment", "Returns the text of a file attached to a mail: text, PDF, Word, Excel or PowerPoint.", schema(Triple("mail_id", "string", "The mail's id"), Triple("attachment_id", "string", "From read_mail"), KEEP, START)),
            ServerTool("list_events", "Look at the calendar", "Lists what's in the person's main calendar between two dates, in their own time zone.", schema(
                Triple("from", "string", "First day, like 2026-12-31, or a time, like 2026-12-31T09:00"), Triple("to?", "string", "Last day, or a time. Leave out for one day."),
            )),
            ServerTool("search_files", "Search files", "Searches the names and contents of the person's OneDrive files. Returns ids.", schema(Triple("query", "string", "Words to look for"), COUNT)),
            ServerTool("list_files", "List files", "Lists a folder in the person's OneDrive.", schema(Triple("folder_id?", "string", "The folder's id. Leave out for the top folder."))),
            ServerTool("read_file", "Read a file", "Returns the text of a OneDrive file: text, PDF, Word, Excel or PowerPoint.", schema(Triple("id", "string", "The file's id, from search_files or list_files"), KEEP, START)),
        ).map { it.copy(reads = true) }
    }
}

internal val MAILBOX = Regex("[a-z0-9][a-z0-9._+'-]{0,127}@[a-z0-9][a-z0-9.-]{0,253}\\.[a-z]{2,63}")
private const val MAX_MAILBOXES = 20

/** The shared mailboxes in what someone typed, tidied. Throws at one that isn't an address. */
fun mailboxes(typed: String): List<String> {
    val all = typed.lowercase().split(Regex("[\\s,;]+")).filter { it.isNotEmpty() }.distinct()
    all.firstOrNull { !MAILBOX.matches(it) }?.let { throw ChatException("\"${visible(it).take(100)}\" isn't an email address.") }
    if (all.size > MAX_MAILBOXES) throw ChatException("That's more than $MAX_MAILBOXES shared mailboxes.")
    return all
}
