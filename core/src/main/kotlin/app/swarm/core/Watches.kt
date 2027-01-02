package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** Runs the watches that are this device's to run, one go at a time each. */
internal class Watches(
    private val state: MutableStateFlow<SwarmState>,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val host: Host,
    private val keeper: WatchKeeper? = null,
) {
    interface Host {
        /** Starts a run in the watch's own chat and returns the reply's id, or throws a [ChatException]. */
        suspend fun begin(project: Project, watch: Watch, aside: String, alone: Alone): String
        /** Puts what a run had to say in the channel. */
        fun report(project: Project, watch: Watch, reply: Message)
        fun answer(message: Message, step: Int, call: Int, answer: Answer)
        /** Stops what's going on in a chat. */
        fun halt(chatId: String)
        fun forget(chatId: String)
        fun problem(project: Project, title: String, text: String)
        /** The projects changed, so they need saving and sending on. */
        fun changed()
        /** Only something of this device's own did. */
        fun save()
    }

    /** What this device is known as. Blank until it has had a reason to have a name. */
    val name = MutableStateFlow("")
    var me by name::value
    private val running = ConcurrentHashMap<String, Job>()
    /** The day the person was told the limit was reached. */
    @Volatile private var toldOn = ""

    private fun today() = LocalDate.ofInstant(Instant.ofEpochMilli(now()), keeper?.zone ?: ZoneId.systemDefault()).toString()
    private fun spent() = state.value.settings.spentOn(today())
    private fun full() = keeper?.full ?: (spent() >= state.value.settings.watchLimit)

    private fun find(id: String): Pair<Project, Watch>? = state.value.all.firstNotNullOfOrNull { p -> p.watching.firstOrNull { it.id == id }?.let { p to it } }
    private fun mine() = if (me.isEmpty()) emptyList() else state.value.all.flatMap { p -> p.watching.filter { it.on == me }.map { p to it } }

    private fun edit(id: String, change: (Watch) -> Watch) {
        state.update { s -> s.copy(settings = s.settings.copy(projects = s.settings.projects.map { p -> if (p.watches.any { it.id == id }) p.watch(id, change) else p })) }
        host.changed()
    }

    /** When the next one here is due, or null if there's nothing to wait for. */
    fun next(s: SwarmState): Long? = if (s.settings.resting || me.isEmpty() || s.home != null) null else s.all.flatMap { it.watching }.filter { it.on == me && !it.running }.mapNotNull { s.due(it) }.minOrNull()

    /** When to run it next. Something that happened doesn't wait. */
    private fun SwarmState.due(watch: Watch): Long? = if (!watch.paused && settings.events.any { it.watch == watch.id }) now() else watch.next(now(), settings.quietHours)

    /** Collects what was going when Swarm last closed. */
    fun recover() = (if (state.value.home != null) emptyList() else mine()).filter { (_, watch) -> watch.running }.forEach { (_, watch) ->
        val reply = state.value.chats[watch.chatId]?.messages?.lastOrNull { it.role == Role.ASSISTANT && it.createdAt >= watch.last!!.at }
        launch(watch.id) { finish(watch.id, reply?.id, watch.last?.text.orEmpty(), counted = false) }
    }

    private fun launch(id: String, work: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) { work() }
        if (running.putIfAbsent(id, job) != null) return job.cancel()
        job.invokeOnCompletion { running.remove(id, job) }
        job.start()
    }

    /** Starts what's due. */
    @Synchronized
    fun tick() {
        // With a server that does the work, that has them all.
        if (!state.value.loaded || me.isEmpty() || state.value.home != null) return
        val at = now()
        val s = state.value
        // Taken out, here or on another device, or given to another one.
        val live = mine().map { it.second.chatId }.toSet()
        s.chats.keys.filter { isWatchChat(it) && it !in live }.forEach { host.halt(it); host.forget(it) }
        s.chats.values.filter { it.isWatch && it.busy }.forEach { chat ->
            val reply = chat.messages.first { it.state == MessageState.STREAMING }
            if (at - reply.createdAt > PATIENCE) reply.asking().forEach { (step, call) -> host.answer(reply, step, call, Answer.NO) }
        }
        if (s.settings.resting) return
        for ((project, watch) in mine()) {
            if (watch.running || running.containsKey(watch.id)) continue
            val due = s.due(watch) ?: continue
            if (due > maxOf(at, now())) continue
            if (full()) {
                if (toldOn != today()) {
                    toldOn = today()
                    host.problem(project, "Watches have stopped for today", if (keeper != null) "Today's limit for tasks and watches is used up, so they wait until tomorrow. You can change it on your page." else "They've used today's limit of ${"%,d".format(s.settings.watchLimit)} tokens on this device. You can change it under Activity.")
                }
                return
            }
            // One that waits for an answer isn't using the model.
            if (running.keys.count { !asks(it) } >= AT_ONCE) return
            launch(watch.id) { run(project, watch) }
        }
    }

    private suspend fun run(project: Project, watch: Watch) {
        val before = watch.last
        val at = maxOf(now(), (before?.at ?: 0) + 1, watch.wanted)
        // Before anything else, so one that brings Swarm down can't do it over and over. What it said is kept for the next run.
        edit(watch.id) { it.copy(last = WatchRun(at, text = before?.text.orEmpty(), failures = before?.failures ?: 0)) }
        var counted = false
        val alone = Alone({ if (full()) "Today's limit for watches was reached." else null }, { counted = true; spend(it) })
        val reply = try {
            host.begin(project, watch, watch.aside(at, before), alone)
        } catch (e: ChatException) {
            return finish(watch.id, null, before?.text.orEmpty(), true, e.message)
        }
        finish(watch.id, reply, before?.text.orEmpty()) { counted }
    }

    private fun spend(tokens: Long) {
        if (keeper != null) return keeper.spend(tokens)
        val day = today()
        state.update { s -> s.copy(settings = s.settings.copy(watchSpent = s.settings.spentOn(day) + tokens, watchSpentOn = day)) }
        host.save()
    }

    private suspend fun finish(id: String, replyId: String?, before: String, counted: Boolean, problem: String? = null) = finish(id, replyId, before, problem) { counted }

    /** Waits for a run to end, and tells the person if it's worth telling. */
    private suspend fun finish(id: String, replyId: String?, before: String, problem: String? = null, counted: () -> Boolean) {
        val chatId = WATCH + id
        fun SwarmState.reply() = chats[chatId]?.messages?.firstOrNull { it.id == replyId }
        val reply = if (replyId == null) null else state.first { it.reply()?.state != MessageState.STREAMING }.reply()
        val (project, watch) = find(id) ?: return
        if (watch.on != me) return
        // A model on another device can't count as it goes.
        if (reply != null && !counted()) spend(reply.tokens)
        val text = reply?.text?.trim().orEmpty()
        val outcome = when {
            reply?.state == MessageState.DONE -> if (text.trimStart('*', '`', '_').startsWith(NOTHING, ignoreCase = true)) WatchRun.Outcome.NOTHING else WatchRun.Outcome.DONE
            reply?.state == MessageState.STOPPED && reply.notice == STOPPED -> WatchRun.Outcome.STOPPED
            else -> WatchRun.Outcome.FAILED
        }
        val why = problem ?: reply?.notice ?: CLOSED
        val failures = if (outcome != WatchRun.Outcome.FAILED) 0 else (watch.last?.failures ?: 0) + 1
        // Phones close apps all the time. If it hadn't done anything yet, starting again does no harm.
        val again = outcome == WatchRun.Outcome.FAILED && why == CLOSED && failures < MAX_FAILURES && reply?.steps.orEmpty().flatMap { it.calls }.none { it.state != CallState.WAITING && it.state != CallState.REFUSED && it.name !in HARMLESS }
        val end = now()
        val gaveUp = !again && failures >= MAX_FAILURES && (watch.plan.repeat != Repeat.ONCE || watch.extra.trigger != null)
        val kept = when (outcome) {
            WatchRun.Outcome.DONE, WatchRun.Outcome.NOTHING -> text.take(MAX_KEPT)
            WatchRun.Outcome.STOPPED -> before
            else -> if (again) before else why
        }
        // What set it off is dealt with. What came since is for the next time.
        if (!again) state.update { s -> s.copy(settings = s.settings.copy(events = s.settings.events.filter { it.watch != id || it.at > (watch.last?.at ?: end) })) }
        edit(id) { it.copy(paused = it.paused || gaveUp, at = if (gaveUp || again) maxOf(end, it.at + 1) else it.at, wanted = if (again) maxOf(end, (it.last?.at ?: 0) + 1) else it.wanted, last = WatchRun(it.last?.at ?: end, outcome, kept, reply?.tokens ?: 0, failures, end)) }
        when (outcome) {
            WatchRun.Outcome.DONE -> host.report(project, watch, reply!!)
            // Once is enough to know, unless it gives up.
            WatchRun.Outcome.FAILED -> if (again) Unit else if (gaveUp) host.problem(project, watch.title, "It didn't work $failures times in a row, so it's paused. $why") else if (failures == 1) host.problem(project, watch.title, "It didn't work this time. $why")
            else -> Unit
        }
    }

    private fun asks(id: String) = state.value.chats[WATCH + id]?.messages.orEmpty().any { it.asking().isNotEmpty() }

    val active: Boolean get() = running.isNotEmpty()

    /** Whether there's something to do that can go on without the person. */
    val busy: Boolean get() = !state.value.settings.resting && (running.keys.any { !asks(it) } || (!full() && mine().any { (_, watch) -> !watch.running && (state.value.due(watch) ?: Long.MAX_VALUE) <= now() }))

    companion object {
        private const val AT_ONCE = 2
        private const val MAX_FAILURES = 3
        /** People sleep. After this, whatever it wanted to do, it shouldn't. */
        private const val PATIENCE = 12 * 3_600_000L
        private const val MAX_KEPT = 4_000
        /** Tools that only look. */
        private val HARMLESS = setOf(ASK_WEB, "read_web_page", ServerTools.SEARCH, "list_files", "read_file", "search_files", ASK_PERSON, LIST_TODOS)

        internal fun Settings.spentOn(day: String) = if (watchSpentOn == day) watchSpent else 0
    }
}

/** The calls in a reply that wait for the person to say yes: which step, which call. */
fun Message.asking(): List<Pair<Int, Int>> = if (state != MessageState.STREAMING) emptyList() else steps.flatMapIndexed { s, step -> step.calls.mapIndexedNotNull { c, call -> if (call.asking) s to c else null } }

/** Whether that call waits for a form, rather than a yes. */
internal fun Message.fills(at: Pair<Int, Int>) = steps[at.first].calls[at.second].form != null
