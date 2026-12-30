package app.swarm.server

import app.swarm.core.Tool
import app.swarm.core.ToolResult
import app.swarm.core.schema
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Some models send numbers as text, and the other way round.
private fun JsonObject.word(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }

private fun plan(args: JsonObject): Plan {
    val start = args.word("start").orEmpty().replace(' ', 'T').take(16)
    val repeat = when (val r = args.word("repeat")?.lowercase()) {
        null, "once", "no", "none", "never" -> Repeat.ONCE
        else -> Repeat.entries.firstOrNull { it.name.equals(r, ignoreCase = true) } ?: throw IllegalArgumentException("\"repeat\" has to be once, minutes, daily, weekly or monthly.")
    }
    val days = args.word("days")?.split(',', ' ')?.filter { it.isNotBlank() }?.map { Plan.day(it) ?: throw IllegalArgumentException("\"$it\" isn't a day.") }.orEmpty()
    val every = args.word("every")?.let { it.toDoubleOrNull()?.toInt() ?: throw IllegalArgumentException("\"every\" has to be a number.") } ?: if (repeat == Repeat.MINUTES) 60 else 1
    return Plan(start, repeat, every, days.toSet())
}

/** What the assistant can do about its own schedule. They ask first once something from outside is in the chat. */
internal fun taskTools(assistant: Assistant, now: () -> Long): List<Tool> {
    fun line(task: Task): String {
        val state = when { task.running -> "running now"; task.paused -> "paused"; task.nextAt == null -> "finished"; else -> "next ${moment(task.nextAt, assistant.zone)}" }
        return "[${task.id}] ${task.title}: ${task.plan.words()} (${assistant.zone.id}), $state"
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
                Triple("start", "string", "The first time, on the person's clock, like 2026-12-31T07:30"),
                Triple("repeat?", "string", "once (the default), minutes, daily, weekly or monthly"),
                Triple("every?", "integer", "Every so many minutes (at least ${Plan.MIN_MINUTES}), days, weeks or months. 1 if left out."),
                Triple("days?", "string", "For weekly: which days, like MON,WED,FRI"),
            ),
            asks = false, wary = true, about = { args -> runCatching { plan(args) }.getOrNull()?.takeIf { it.problem() == null }?.words() },
        ) { args ->
            val plan = try { plan(args) } catch (e: IllegalArgumentException) { return@Tool ToolResult(e.message!!, failed = true) }
            val task = Task(title = args.word("title").orEmpty(), instructions = args.word("instructions").orEmpty(), plan = plan)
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
