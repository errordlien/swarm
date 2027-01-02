package app.swarm.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * Two ways to follow longer work. A checklist shows the steps and ticks off as
 * the model goes. A plan comes first, and nothing is changed until the person
 * has agreed to it. Both are ordinary tool calls in the chat, so they get to
 * every device with it and there's nothing else to keep.
 */

/** Goes up by one with what an older Swarm can't do for a newer app. 1: plans that come first. 2: undoing changes to files. 3: pull requests. 4: files and changes beside the chat. 5: a terminal there, and workspaces. */
const val CODING = 5
const val UNDOES = 2
const val PULLS = 3
const val BESIDE = 4
const val TERMINAL = 5

/** Whether what does the work here knows [what]. An older server would change things without waiting for a plan. */
fun SwarmState.codes(what: Int): Boolean = home.let { it == null || it.coding >= what }

/** Whether there are files of its own to show beside [chat]. */
fun SwarmState.worksInFiles(chat: Conversation): Boolean = codes(BESIDE) && !chat.isWatch && (chat.folder != null || project(chat.projectId)?.let { it.links.isNotEmpty() || it.onGitHub.isNotEmpty() } == true)

const val CHECKLIST = "update_checklist"
const val PROPOSE_PLAN = "propose_plan"

enum class CheckState { TODO, DOING, DONE }

data class CheckItem(val text: String, val state: CheckState)

private const val MAX_ITEMS = 40
private const val MAX_ITEM = 300

private const val CHECKLIST_SCHEMA = """{"type":"object","properties":{"items":{"type":"array","items":{"type":"object","properties":{
"text":{"type":"string","description":"The step, in a few plain words"},
"state":{"type":"string","enum":["todo","doing","done"]}},"required":["text","state"]}}},"required":["items"]}"""

/** What a call of [CHECKLIST] put on it, or null if it's something else. */
fun ToolCall.checklist(): List<CheckItem>? = if (name == CHECKLIST) (parse(arguments) as? JsonObject)?.let(::checkItems) else null

private fun checkItems(arguments: JsonObject): List<CheckItem>? = arguments.list("items").mapNotNull { one ->
    // Some models send only the words.
    val text = ((one as? JsonObject)?.text("text") ?: (one as? JsonPrimitive)?.content)?.trim()?.replace(Regex("\\s+"), " ")?.ifEmpty { null } ?: return@mapNotNull null
    CheckItem(visible(text.take(MAX_ITEM)), when ((one as? JsonObject)?.text("state")?.lowercase()) { "done" -> CheckState.DONE; "doing" -> CheckState.DOING; else -> CheckState.TODO })
}.take(MAX_ITEMS).ifEmpty { null }

/** The checklist as it stands, to show above the message box. Gone once all of it is done, or the chat has moved on to other things. */
fun Conversation.checklist(): List<CheckItem>? {
    val replies = path().filter { it.role == Role.ASSISTANT }.takeLast(2)
    val list = replies.asReversed().firstNotNullOfOrNull { reply -> reply.steps.asReversed().firstNotNullOfOrNull { step -> step.calls.lastOrNull { it.state == CallState.DONE && it.name == CHECKLIST }?.checklist() } } ?: return null
    return list.takeIf { busy || it.any { item -> item.state != CheckState.DONE } }
}

internal fun checklistTool(): Tool = Tool(
    CHECKLIST, "Update the checklist",
    "Shows the person a checklist of your steps, which ticks off as you go. Use it for work with three or more steps. Send the whole list each time: mark a step doing before you start on it, and done as soon as it is. Keep one step doing at a time, and never mark one done that isn't.",
    parse(CHECKLIST_SCHEMA) as JsonObject, asks = false, extra = true,
) { args ->
    val items = checkItems(args) ?: return@Tool ToolResult("\"items\" has to be a list of steps, each with a text and a state.", failed = true)
    val left = items.count { it.state != CheckState.DONE }
    ToolResult(if (left == 0) "The person sees it all ticked off." else "The person sees it. $left of ${items.size} to go.")
}

/** What a call of [PROPOSE_PLAN] says, or null if it's something else. */
fun ToolCall.plan(): String? = if (name == PROPOSE_PLAN) (parse(arguments) as? JsonObject)?.text("plan")?.trim()?.ifEmpty { null } else null

/** Whether the person asked for a plan and hasn't agreed to one yet. [now] is what the reply being written did so far. */
internal fun List<Message>.planning(now: List<Step> = emptyList()): Boolean {
    val asked = indexOfLast { it.role == Role.USER && !it.fromTeam }
    if (asked < 0 || !this[asked].plan) return false
    return (drop(asked + 1).flatMap { it.steps } + now).none { step -> step.calls.any { it.name == PROPOSE_PLAN && it.state == CallState.DONE } }
}

/** Whether what's said next should still be about the plan. */
val Conversation.planning: Boolean get() = path().planning()

internal fun planTool(): Tool = Tool(
    PROPOSE_PLAN, "Approve this plan",
    "Shows the person your plan to approve. Call it once you've looked around enough to know what has to be done.",
    schema(Triple("plan", "string", "The plan, in Markdown: what you'll change and where, in what order, how you'll check it, and what you're unsure of")),
    asks = true, extra = true,
    known = { it.text("plan").isNullOrBlank() },
    doubt = { _, _ -> Doubt(once = true) },
) { args ->
    if (args.text("plan").isNullOrBlank()) ToolResult("There was no plan in that.", failed = true)
    else ToolResult("The person approved this plan, so you can make changes now. Carry it out as it says, and tell them if something turns out to need a different approach.")
}

/** What still works before the person has agreed to a plan: looking, and nothing else. Whatever isn't here or only reads is refused, so a new tool has to be thought about first. */
private val WHILE_PLANNING = setOf(
    PROPOSE_PLAN, CHECKLIST, "list_folder", "read_file", CHECK_APP, "search_files", "repository_changes", "read_pull_request", "read_github_file", "read_web_page", "open_document",
    ASK_WEB, USE_SKILL, READ_DOC, LIST_DOCS, READ_THREAD, READ_CHANNEL, LIST_WATCHES, RECALL, OPEN, READ, LOOK, HAND_OVER, ServerTools.CODE, ServerTools.SEARCH,
)

internal fun Tool.worksWhilePlanning() = name in WHILE_PLANNING || reads

internal const val NOT_PLANNED_YET = "Nothing was done. The person wants to approve a plan before anything is changed. Use what only looks, like reading and searching files, and then call $PROPOSE_PLAN."
internal const val KEEP_PLANNING = "The person didn't approve this plan, so still change nothing. Ask in a sentence what they'd like different, and end your reply there."

internal const val PLANNING = """The person wants to approve a plan before anything is changed. Look around first, with the tools that only look: anything that changes something is refused until they agree. If you need a decision from them, ask and end your reply. Otherwise call $PROPOSE_PLAN, and carry the plan out once it's approved. If all they want is an answer, just answer."""
internal const val PLANNING_ALONE = """The person wants to approve a plan before anything is changed. Reply with the plan, in Markdown: what should change and where, in what order, how to check it, and what you're unsure of. Then ask whether to go ahead."""
