package app.swarm.server

import app.swarm.core.MAX_NOTE
import app.swarm.core.MAX_NOTES
import app.swarm.core.Note
import app.swarm.core.Tool
import app.swarm.core.ToolResult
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
            ?: return@Tool ToolResult("There was nothing to remember that fits in a short note. Keep it under ${MAX_NOTE} characters.", failed = true)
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
 * Something the assistant suggests doing, which waits for the person to say yes.
 *
 * The owner was unsure about the assistant acting on its own, so this is the
 * cautious shape of it: the assistant says what it would do and why, and does
 * nothing until the person agrees. A yes only carries out that one suggestion.
 * There is no "always" for these, and no suggestion is carried out silently.
 */
internal data class Proposal(
    /** What the suggestion is, in a few words. */
    val title: String,
    /** What the assistant would do. Shown to the person before they agree. */
    val about: String,
    /** What to do once the person says yes. Runs only then. */
    val doIt: suspend () -> Unit,
)

/**
 * The [propose] tool. The model calls it with what it wants to suggest; the
 * person is asked in the chat, and nothing happens until they answer yes.
 *
 * It reuses the assistant's own question machinery ([Assistant.questions]): the
 * same message the tool questions use, the same yes/no/emoji answers and reply
 * threading, and the same 12-hour patience, after which no answer means no.
 */
internal fun proposeTool(assistant: Assistant): Tool = Tool(
    "propose", "Suggest something to do",
    "Offers the person something you could do for them, without doing it. Use it when you notice they might want a reminder or a next step. " +
        "Tell them plainly what you would do and why; they say yes or no in the chat, and nothing happens unless they say yes. " +
        "For a reminder to send later, suggest that they ask for one, then use schedule_task once they agree. " +
        "Never claim to have done something you only proposed.",
    schema(
        Triple("title", "string", "A few words for what you're suggesting"),
        Triple("about", "string", "What you would do and why, in one or two sentences they'll read before deciding"),
        Triple("do", "string", "What to carry out once they say yes. One of: schedule_task"),
        Triple("when", "string?", "For schedule_task: when, as date and time like 2027-01-01T09:00"),
        Triple("repeat", "string?", "For schedule_task: once, daily, weekly or minutes"),
        Triple("instructions", "string?", "For schedule_task: what to do when it runs"),
    ),
    asks = false, wary = true,
    about = { args -> args.text("about") },
) { args ->
    val title = args.text("title").orEmpty().trim().ifEmpty { "Something I could do" }.take(80)
    val about = args.text("about").orEmpty().trim().take(1_000).ifEmpty { return@Tool ToolResult("Say what you're suggesting.", failed = true) }
    val what = args.text("do").orEmpty().trim().lowercase()
    when (what) {
        "schedule_task" -> {
            val whenText = args.text("when").orEmpty().trim()
            val instructions = args.text("instructions").orEmpty().trim()
            if (whenText.isEmpty() || instructions.isEmpty()) return@Tool ToolResult("A suggested task needs \"when\" and \"instructions\".", failed = true)
            val repeat = rowOf(args.text("repeat"))
            val plan = runCatching { app.swarm.core.planIn(args) }.getOrNull()
            val problem = plan?.problem()
            if (plan == null || problem != null) return@Tool ToolResult(problem ?: "I couldn't work out when that would be. Give a date and time like 2027-01-01T09:00.", failed = true)
            if (plan.next(java.time.Instant.ofEpochMilli(assistant.clock()), assistant.zone) == null) return@Tool ToolResult("That time has already gone. It's ${app.swarm.core.moment(assistant.clock(), assistant.zone)}.", failed = true)
            // The person is asked first. The task is made only if they say yes.
            val made = assistant.propose(title, about) {
                assistant.save(Task(title = title, instructions = instructions, plan = plan))
            }
            return@Tool made
        }
        else -> return@Tool ToolResult("I can only suggest scheduling a task for now. Say so plainly instead.", failed = true)
    }
}

/** Reads a repeat the way a model might write it. */
private fun rowOf(text: String?): String = when (text?.trim()?.lowercase()) {
    "daily", "day", "every day", "everyday" -> "daily"
    "weekly", "week", "every week" -> "weekly"
    "minutes", "hourly", "every hour", "hour" -> "minutes"
    else -> "once"
}
