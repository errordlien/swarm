package app.swarm.core

/**
 * What a person lets Swarm do with a Microsoft account besides reading their
 * own mail, calendar and files. Each is asked of Microsoft only once it's
 * turned on, so an account that's only read can't be used for more.
 */
enum class MicrosoftPart(
    val title: String,
    val about: String,
    internal val scopes: List<String>,
    /** Personal accounts don't have it. */
    val work: Boolean = false,
) {
    MAIL("Write mail", "Draft, send, reply, forward and file mail in Outlook.", listOf("Mail.ReadWrite", "Mail.Send")),
    CALENDAR("Change the calendar", "Make, change and cancel events, and answer invitations.", listOf("Calendars.ReadWrite")),
    FILES("Change OneDrive files", "Save, replace, rename, move and delete files.", listOf("Files.ReadWrite")),
    TEAMS("Teams chats", "Read and write chats, and post in channels. Work and school accounts only.", listOf("Chat.ReadWrite", "Team.ReadBasic.All", "Channel.ReadBasic.All", "ChannelMessage.Send"), work = true),
    CHANNELS("Read Teams channels", "Read and search what's posted in channels. Microsoft always wants an admin to approve this one.", listOf("ChannelMessage.Read.All"), work = true),
    SITES("SharePoint", "Find sites and work with the files on them, as far as you can yourself. Work and school accounts only.", listOf("Sites.Read.All", "Files.ReadWrite.All"), work = true);

    companion object {
        /** What's turned on for a new account, as personal ones have it too. */
        val USUAL: Set<String> = setOf(MAIL.name, CALENDAR.name, FILES.name)
    }
}

internal val ToolServer.microsoft: Set<MicrosoftPart> get() = if (url != Microsoft365.URL) emptySet() else microsoftParts(parts)

/**
 * With more turned on than [before], tools that change something ask, also if
 * the person once let every tool go ahead: there were only ones that read then.
 */
internal fun ToolServer.careful(before: ToolServer?): ToolServer {
    val fresh = microsoft - before?.microsoft.orEmpty()
    val names = Microsoft365.tools(fresh).filter { !it.reads && permission(it.name) == Permission.ALLOW }.map { it.name }
    return if (names.isEmpty()) this else permit(Permission.ASK, names)
}

/** Those of [names] that work: channels are found with what Teams chats bring, so they need that too. */
fun microsoftParts(names: Set<String>): Set<MicrosoftPart> = MicrosoftPart.entries.filterTo(LinkedHashSet()) { it.name in names && (it != MicrosoftPart.CHANNELS || MicrosoftPart.TEAMS.name in names) }
