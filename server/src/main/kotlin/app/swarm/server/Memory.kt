package app.swarm.server

import app.swarm.core.MAX_NOTE
import app.swarm.core.MAX_NOTES
import app.swarm.core.Note
import app.swarm.core.Tool
import app.swarm.core.ToolResult
import app.swarm.core.moment
import app.swarm.core.schema
import kotlinx.serialization.json.JsonObject

/**
 * The memory the assistant shares with the person's Swarm app.
 *
 * Both the app on the person's devices and the assistant on this server keep
 * notes about the person, and both keep them the same way: [app.swarm.core.Note]s
 * in their own Swarm settings, which is encrypted with whichever key the
 * person picked (on their devices or on the server). A device linked to the
 * assistant already sends its notes over the device link and joins them in
 * ([app.swarm.core.ChatSync.adopt]). So the assistant's notes are the account's
 * memory: whatever is here, the app has, and the other way round.
 *
 * These helpers are the parts that have to be the same on both sides: the rules
 * about what a note is, and how two copies are joined.
 */
internal object SharedMemory {
    /**
     * Every note either side has, as one list. Deleted notes stay deleted, and
     * the newest version of a note wins, the same whichever way round.
     */
    fun join(mine: List<Note>, theirs: List<Note>): List<Note> =
        (mine + theirs).groupBy { it.id }.values.map { it.reduce(Note::join) }.toList()

    /** Whether two lists hold the same notes, in whatever order. */
    fun same(a: List<Note>, b: List<Note>): Boolean =
        a.filter { !it.deleted }.sortedBy { it.id } == b.filter { !it.deleted }.sortedBy { it.id }

    /**
     * What to tell the model when it has been told about the notes. Memory is
     * about the person, and project docs are about the project: a note that
     * reads like a document has no business here.
     */
    const val REMINDER =
        "Memory is about the person: short facts about them. It isn't where project documents go; those are project docs, in the Swarm app's projects."

    /**
     * Trims a note to what [Note] allows. Null if there's nothing worth keeping,
     * or it's too long to be one note. The same limits apply here as in the app.
     */
    fun clean(text: String): String? {
        val trimmed = text.trim().replace(Regex("\\s+"), " ")
        return when {
            trimmed.isEmpty() -> null
            trimmed.length > MAX_NOTE -> null
            else -> trimmed
        }
    }

    /** Whether another note fits. */
    fun room(notes: List<Note>): Boolean = notes.count { !it.deleted } < MAX_NOTES
}

/**
 * Tools the assistant uses to change the person's memory from the Matrix chat.
 *
 * These are the same tools Swarm gives a model in an ordinary chat
 * ([app.swarm.core.memoryTools]): [remember] and [forget]. They're added here so
 * that a change made in the Matrix chat lands in the same notes the app has,
 * rather than somewhere else. They never ask first, as in the app, because a
 * note is easy to remove again.
 */
internal fun memoryTools(assistant: Assistant): List<Tool> = listOf(
    Tool(
        "remember", "Remember this",
        "Keeps a short fact about the person for every future chat, in the same memory their Swarm app uses. Use it when they ask you to remember something, or tell you something lasting that will clearly help later, like a preference or what they work on. " +
            "Not for things that only matter in this chat, passwords or keys, or anything private they didn't ask you to keep. " + SharedMemory.REMINDER,
        schema(
            Triple("text", "string", "One fact, in a short sentence"),
            Triple("id?", "string", "Only to correct a note you already have: its id"),
            Triple("always?", "boolean", "True only for what matters in nearly every chat, like their name, where they live or how they want answers"),
        ),
        asks = false, extra = true, wary = true,
        about = { args -> args.text("id")?.trim('[', ']')?.let { id -> assistant.swarm.state.value.notes.firstOrNull { it.id == id }?.text } },
    ) { args ->
        val text = SharedMemory.clean(args.text("text").orEmpty())
            ?: return@Tool ToolResult("There was nothing to remember that fits in a short note. Keep it under $MAX_NOTE characters.", failed = true)
        val id = args.text("id")?.trim(' ', '[', ']')?.ifEmpty { null }
        val core = args.text("always")?.toBooleanStrictOrNull()
        val notes = assistant.swarm.state.value.notes
        val same = notes.firstOrNull { it.text == text }?.id
        when {
            id != null && notes.none { it.id == id } -> ToolResult("There's no note $id.", failed = true)
            id == null && same != null -> ToolResult("Already noted, as $same.")
            id == null && !SharedMemory.room(notes) -> ToolResult("Memory is full. The person can clear some of it in the Swarm app, under Memory.", failed = true)
            else -> {
                // Into the same notes the app has: whatever the app syncs here, and back.
                assistant.swarm.saveNote(text, id, core)
                val saved = assistant.swarm.state.value.notes.firstOrNull { id != null && it.id == id || id == null && it.text == text }
                ToolResult("Saved as ${saved?.id ?: "a new note"}. Their Swarm app has it too.")
            }
        }
    },
    Tool(
        "forget", "Forget this", "Deletes a note about the person from their memory, when they ask or it's no longer true.",
        schema(Triple("id", "string", "The note's id")),
        asks = false, extra = true, wary = true,
        about = { args -> args.text("id")?.trim(' ', '[', ']')?.let { id -> assistant.swarm.state.value.notes.firstOrNull { it.id == id }?.text } },
    ) { args ->
        val id = args.text("id")?.trim(' ', '[', ']')?.ifEmpty { null }
            ?: return@Tool ToolResult("Say which note.", failed = true)
        if (assistant.swarm.state.value.notes.none { it.id == id }) return@Tool ToolResult("There's no note $id.", failed = true)
        assistant.swarm.deleteNotes(listOf(id))
        ToolResult("Deleted.")
    },
)

/**
 * The [propose] tool: the assistant offers to do something, and does none of it.
 *
 * The owner was unsure about the assistant acting on its own, so the
 * cautious shape of it is: say what you would do and why, and wait. The offer
 * is sent as an ordinary message in the chat, so the person answers it the way
 * they answer anything else. Only their reply, reaching the model in the next
 * turn, leads to [schedule_task] being used. Nothing is created here, and
 * there is no "always": each offer is agreed to on its own.
 */
internal fun proposeTool(assistant: Assistant): Tool = Tool(
    "propose", "Suggest something to do",
    "Offers the person something you could do for them, without doing any of it. Use it when you notice they might want a reminder or a next step. " +
        "Tell them plainly what you would do and why, then stop and wait: they reply yes or no, and nothing happens unless they say yes. " +
        "When they say yes, use schedule_task then. Never claim to have done something you only proposed.",
    schema(
        Triple("title", "string", "A few words for what you're suggesting"),
        Triple("about", "string", "What you would do and why, in one or two sentences they'll read before deciding"),
        Triple("when", "string", "For the reminder: when, as a date and time like 2027-01-01T09:00"),
        Triple("repeat", "string?", "For the reminder: once, daily, weekly or minutes"),
    ),
    asks = false, wary = true,
    about = { args -> args.text("about") },
) { args ->
    val title = args.text("title").orEmpty().trim().ifEmpty { "Something I could do" }.take(80)
    val about = args.text("about").orEmpty().trim().take(1_000).ifEmpty { return@Tool ToolResult("Say what you're suggesting.", failed = true) }
    val whenText = args.text("when").orEmpty().trim()
    val repeat = when (args.text("repeat")?.trim()?.lowercase()) {
        "daily", "day", "every day", "everyday" -> "every day"
        "weekly", "week", "every week" -> "every week"
        "minutes", "hourly", "every hour", "hour" -> "regularly"
        else -> "once"
    }
    val offer = buildString {
        append("**").append(Assistant.plain(title)).append("**\n\n")
        append(about).append("\n\n")
        append(if (whenText.isEmpty()) "Shall I set that up?" else "Shall I set that up for $whenText, $repeat?")
        append("\n\nReply yes or no.")
    }
    // Posted as an ordinary message. The person's answer is what sets anything going.
    assistant.say(offer)
    ToolResult("Offered to them and nothing has been done. Wait for their reply. If they say yes, use schedule_task with what you offered; if they say no, carry on without it.")
}
