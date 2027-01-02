package app.swarm.server

import app.swarm.core.Doubt
import app.swarm.core.Tool
import app.swarm.core.WatchExtra
import app.swarm.core.visible
import app.swarm.core.ToolResult
import app.swarm.core.PLAN_FIELDS
import app.swarm.core.moment
import app.swarm.core.planIn
import app.swarm.core.schema
import app.swarm.core.word
import kotlinx.serialization.json.JsonObject

/** What the assistant can do about its own schedule. They ask first once something from outside is in the chat. */
internal fun taskTools(assistant: Assistant, now: () -> Long): List<Tool> {
    fun line(task: Task): String {
        val state = when { task.running -> "running now"; task.paused -> "paused"; task.nextAt == null -> "finished"; else -> "next ${moment(task.nextAt, assistant.zone)}" }
        return "[${task.id}] ${task.title}: ${task.plan.words()} (${assistant.zone.id}), $state" + if (task.sites.isEmpty()) "" else ", may use the browser on ${task.sites.joinToString()}"
    }
    fun find(args: JsonObject) = args.word("id")?.trim('[', ']')?.let { id -> assistant.person.value.tasks.firstOrNull { it.id == id } }
    return listOf(
        Tool(
            "schedule_task", "Schedule a task",
            "Sets up something for you to do by yourself, once or regularly, and tell the person about: a reminder, a morning brief, keeping an eye on something. You'll get only the instructions then, not this chat, so write down everything you'd need. " +
                "While they're away you can still use tools, but most uses wait for the person to say yes. It's ${moment(now(), assistant.zone)} in ${assistant.zone.id}.",
            schema(
                Triple("title", "string", "A few words"),
                Triple("instructions", "string", "What to do each time, and what to tell them. For a reminder, what to remind them of."),
                *PLAN_FIELDS,
                Triple("sites?", "string", "Websites it may use the browser on, like example.com, one to a line"),
            ),
            asks = false, wary = true, about = { args -> runCatching { planIn(args) }.getOrNull()?.takeIf { it.problem() == null }?.words() },
            // Where it may go with nobody watching is for the person to say.
            doubt = { args, _ -> args.word("sites")?.let { Doubt("It could use the browser on ${visible(it).take(300)} with nobody watching, signed in wherever you are. Anything hard to undo still asks you.", once = true) } },
            covers = { args -> args.word("sites").orEmpty() },
        ) { args ->
            val plan = try { planIn(args) } catch (e: IllegalArgumentException) { return@Tool ToolResult(e.message!!, failed = true) }
            val sites = WatchExtra.sitesIn(args.word("sites").orEmpty()) ?: return@Tool ToolResult("\"sites\" has to be websites like example.com.", failed = true)
            val task = Task(title = args.word("title").orEmpty(), instructions = args.word("instructions").orEmpty(), plan = plan, sites = sites)
            assistant.save(task)?.let { return@Tool ToolResult(it, failed = true) }
            ToolResult("Scheduled. " + line(assistant.person.value.tasks.first { it.id == task.id }))
        },
        Tool("list_tasks", "See scheduled tasks", "Lists the tasks you've been given to do by yourself, with their ids.", schema(), asks = false) {
            val tasks = assistant.person.value.tasks
            ToolResult(if (tasks.isEmpty()) "There are none." else tasks.joinToString("\n") { line(it) + "\n  Instructions: ${it.instructions.take(500)}" })
        },
        Tool(
            "change_task", "Change a scheduled task", "Pauses, resumes, deletes or runs a task now. To change what it does or when, delete it and schedule a new one.",
            schema(Triple("id", "string", "The task's id, from list_tasks"), Triple("action", "string", "pause, resume, delete or run_now")),
            asks = false, wary = true, about = { args -> find(args)?.title },
        ) { args ->
            val task = find(args) ?: return@Tool ToolResult("There's no task with that id. Use list_tasks.", failed = true)
            when (args.word("action")?.lowercase()) {
                "pause" -> { assistant.pause(task.id, true); ToolResult("Paused.") }
                "resume" -> { assistant.pause(task.id, false); ToolResult("Resumed. " + line(assistant.person.value.tasks.first { it.id == task.id })) }
                "delete" -> { assistant.delete(task.id); ToolResult("Deleted.") }
                "run_now" -> assistant.runNow(task.id)?.let { ToolResult(it, failed = true) } ?: ToolResult("Started. The result will be sent to them by itself.")
                else -> ToolResult("\"action\" has to be pause, resume, delete or run_now.", failed = true)
            }
        },
    )
}
