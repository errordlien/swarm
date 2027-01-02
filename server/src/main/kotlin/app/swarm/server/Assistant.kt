package app.swarm.server

import app.swarm.core.WatchExtra
import app.swarm.core.draftId
import app.swarm.core.question
import app.swarm.core.moment
import app.swarm.core.Repeat
import app.swarm.core.Alone
import app.swarm.core.Answer
import app.swarm.core.Attachment
import app.swarm.core.ChatException
import app.swarm.core.ChatStore
import app.swarm.core.Helper
import app.swarm.core.Conversation
import app.swarm.core.Door
import app.swarm.core.Message
import app.swarm.core.MessageState
import app.swarm.core.PasswordManager
import app.swarm.core.PdfBox
import app.swarm.core.Role
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.Project
import app.swarm.core.Watch
import app.swarm.core.WatchKeeper
import app.swarm.core.isWatch
import app.swarm.core.ToolCall
import app.swarm.core.newId
import app.swarm.core.shown
import app.swarm.core.News
import app.swarm.core.visible
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** What the server keeps about one person, besides what Swarm itself does. */
@Serializable
data class Person(
    val userId: String,
    /** The Matrix chat they talk in. Without one, tasks wait. */
    val room: String? = null,
    /** What to say when they join [room]. Said earlier, a device they get later couldn't open it. */
    val greeting: String? = null,
    /** The one chat that carries on. */
    val chatId: String = newId(),
    val zone: String? = null,
    val tasks: List<Task> = emptyList(),
    /** What "always" was said to: which chat or task, a folder, the tool, its title, and what exactly. */
    val allowed: Set<List<String>> = emptySet(),
    /** Tokens that tasks may use in a day. */
    val limit: Long = 500_000,
    val spent: Long = 0,
    /** The day [spent] is about. */
    val spentOn: String = "",
    /** The day they were told tasks had reached [limit]. */
    val toldOn: String = "",
    /** They're owed a reply. If that's still so at the start, the server stopped in the middle. */
    val waiting: Boolean = false,
)

/** How an assistant reaches its person's chat. */
interface Mouth {
    /** Returns the message's id. */
    suspend fun send(room: String, body: String, html: String, quiet: Boolean = false): String?
    /** Sends a file, and returns the message's id. */
    suspend fun give(room: String, name: String, mime: String, bytes: ByteArray): String?
    suspend fun typing(room: String, on: Boolean)
    /** A one-time link to this person's page. */
    fun link(userId: String): String
}

/** A tool that's waiting for the person to say yes. */
data class Question(
    val key: String,
    val message: Message,
    val step: Int,
    val call: Int,
    val what: ToolCall,
    /** The title of the task or watch it's for, or null in the chat. */
    val task: String?,
    val since: Long,
) {
    val arguments: List<Pair<String, String>> get() = what.shown
    /** Too long to be sure they read it in a chat message. */
    val long: Boolean get() = arguments.sumOf { it.first.length + it.second.length } > 1_500
}

/** One person's assistant. */
class Assistant(
    folder: File,
    sealed: Sealed,
    userId: String,
    private val usualZone: ZoneId,
    private val mouth: Mouth,
    private val returnTo: String,
    parent: CoroutineScope,
    /** Told of a new chat before it's saved. */
    private val moved: (String?) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    asksRoom: Boolean = true,
    /** Their own sign-in to it, though the tool is shared. */
    passwords: PasswordManager? = null,
    /** What runs code, searches and has browsers for them, if this server's Honeycomb does. */
    helper: Helper? = null,
    /** Wakes their phones through Google. */
    gateway: String? = null,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
    private val saved = sealed.file("person")
    private val mutable = MutableStateFlow(saved.read()?.let { json.decodeFromString(Person.serializer(), it) } ?: Person(userId))
    val person: StateFlow<Person> = mutable

    private val allowed = object : AbstractMutableSet<List<String>>() {
        override val size get() = person.value.allowed.size
        override fun iterator(): MutableIterator<List<String>> = person.value.allowed.toMutableSet().iterator()
        override fun contains(element: List<String>) = element in person.value.allowed
        override fun add(element: List<String>): Boolean { if (element in this) return false; change { it.copy(allowed = it.allowed + setOf(element)) }; return true }
    }

    /** Done once everything below is made. Watches can end before that. */
    private val whole = CompletableDeferred<Unit>()

    val doors = Doors(returnTo)
    val swarm = SwarmController(
        ChatStore(folder, sealed::file, hidesNames = true), sealed.file("keys"), scope, now = now, usualName = "My server",
        tools = ::tools, allowed = allowed, door = { doors.open() }, keepsChats = false, picksImages = false, pdf = PdfBox, runsWatches = true, watchKeeper = Keeper(), asksRoom = asksRoom, passwords = passwords, leads = true,
        helper = { helper }, owner = userId, browses = true, catchesUp = true, gateway = gateway, elsewhere = { it == roomReply },
    )

    val zone: ZoneId get() = person.value.zone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: usualZone

    /** Watches in the person's channels and projects that they gave to this server. */
    private inner class Keeper : WatchKeeper {
        override val zone get() = this@Assistant.zone
        override val full get() = spentToday() >= person.value.limit
        override fun spend(tokens: Long) = this@Assistant.spend(tokens)
        override fun report(project: Project, watch: Watch, reply: Message) {
            val at = now()
            scope.launch {
                whole.await()
                say("**${plain(watch.title)}**, in ${plain(project.name)}\n\n${reply.said()}", quiet = swarm.reachesPhone)
                give(reply)
                queue.send(Result("$RAN \"${watch.title}\" from the channel \"${project.name}\" ran on ${moment(at, zone)}, and this was sent:]", reply.text.trim()))
            }
        }
        override fun problem(project: Project, title: String, text: String) { scope.launch { whole.await(); say("**${plain(title)}**, in ${plain(project.name)}\n\n$text", quiet = swarm.reachesPhone) } }
    }

    private sealed interface Item
    private class Heard(val text: String, val files: List<Attachment>, val inRoom: Boolean) : Item
    private class Result(val about: String, val text: String) : Item

    private val queue = Channel<Item>(Channel.UNLIMITED)
    /** What each running task has done so far, by its id. */
    val working = MutableStateFlow<Map<String, Message>>(emptyMap())
    val questions = MutableStateFlow<List<Question>>(emptyList())
    /** Questions by the message that asked them. */
    private val asked = ConcurrentHashMap<String, String>()
    private val asking = Mutex()
    /** The last thing said in the Matrix chat, by either. */
    @Volatile private var last: String? = null
    /** Held until [last] is up to date with what's being sent. An answer to it can be back before that. */
    private val speaking = Mutex()
    /** Whether the reply being written is for the Matrix chat, not the page. */
    @Volatile private var inRoom = true
    /** The last reply that was for the Matrix chat. It's sent there, so nobody needs to be told of it. */
    @Volatile private var roomReply: String? = null

    // Saving

    private var closed = false

    @Synchronized
    fun change(edit: (Person) -> Person) {
        val before = mutable.value
        val after = edit(before)
        if (after == before) return
        if (closed) throw LockedException()
        if (after.room != before.room) moved(after.room)
        saved.write(json.encodeToString(Person.serializer(), after))
        mutable.value = after
    }

    private fun changeTask(id: String, edit: (Task) -> Task) = change { p -> p.copy(tasks = p.tasks.map { if (it.id == id) edit(it) else it }) }

    /** What was cut off when the server last stopped. */
    private suspend fun recover() {
        val cut = person.value.tasks.filter { it.running }
        val waiting = person.value.waiting
        change { p -> p.copy(waiting = false, tasks = p.tasks.map { if (it.running) it.copy(running = false).ran(Run(now(), Run.Outcome.FAILED, "The server restarted before this finished.")) else it }) }
        if (waiting) say("I was restarted before I finished answering you. Please ask me again.")
        if (cut.isNotEmpty()) say("I was restarted in the middle of ${cut.joinToString(" and ") { "**${plain(it.title)}**" }}, so ${if (cut.size == 1) "it" else "they"} didn't finish. I haven't started again, in case part of it was already done.")
    }

    // Talking

    /** Sends something to the Matrix chat, if there is one. [quiet]: their phone has told them already. */
    suspend fun say(markdown: String, quiet: Boolean = false): String? {
        var id: String? = null
        // Matrix takes 64 KB at once. It holds this twice, and encryption makes it a third bigger.
        parts(markdown).flatMap { if (it.encodeToByteArray().size + html(it).encodeToByteArray().size > 36_000) parts(it, 3_000) else listOf(it) }.forEach { id = post(it, html(it), quiet) }
        return id
    }

    private suspend fun post(body: String, html: String, quiet: Boolean = false): String? {
        val room = person.value.room ?: return null
        return try {
            speaking.withLock { mouth.send(room, body, html, quiet).also { last = it } }
        } catch (e: java.io.IOException) {
            log("Couldn't send a message to ${person.value.userId}: ${e.message}")
            null
        }
    }

    /** Something the person wrote in the Matrix chat. [replyTo] is the message they were replying to. */
    suspend fun hear(event: String, text: String, files: List<Attachment> = emptyList(), replyTo: String? = null) {
        val word = text.trim().lowercase().trimEnd('.', '!', '?')
        val answer = if (files.isEmpty()) ANSWERS[word] else null
        val before = if (answer != null) speaking.withLock { last } else last
        last = event
        val open = questions.value
        val question = if (answer != null) questionFor(replyTo ?: before.orEmpty()) else null
        when {
            files.isNotEmpty() -> Unit
            word in STOP -> { if (!stop()) say("I'm not doing anything right now."); return }
            answer != null && question != null -> { answered(question, answer); return }
            answer != null && open.isNotEmpty() -> { say("Reply to the question you mean, so I don't get it wrong."); return }
            word in SETTINGS -> { say("Here's your page, for models, connections, tasks and settings. The link works once, for ten minutes, and is only for you:\n\n${mouth.link(person.value.userId)}"); return }
            word in NEW -> { fresh(); say("Done. I've started a new chat, and still have my notes about you."); return }
        }
        // They've moved on, so whatever it wanted to do there, it shouldn't.
        open.filter { it.task == null }.forEach { answer(it, Answer.NO) }
        change { it.copy(waiting = true) }
        queue.send(Heard(text, files, inRoom = true))
    }

    /** An emoji on one of the assistant's messages. */
    suspend fun react(to: String, emoji: String) {
        val key = questionFor(to) ?: return
        when {
            emoji.startsWith("👍") || emoji.startsWith("✅") -> answered(key, Answer.ONCE)
            emoji.startsWith("👎") || emoji.startsWith("❌") -> answered(key, Answer.NO)
        }
    }

    /** Something the person wrote on the page. */
    fun type(text: String, files: List<Attachment> = emptyList()) {
        questions.value.filter { it.task == null }.forEach { answer(it, Answer.NO) }
        queue.trySend(Heard(text, files, inRoom = false))
    }

    /** Stops the reply being written. False if there's none. */
    fun stop(): Boolean {
        val busy = chat()?.busy == true
        swarm.stop(person.value.chatId)
        return busy
    }

    fun fresh() {
        swarm.stop(person.value.chatId)
        if (chat()?.messages?.isEmpty() == true) return
        change { it.copy(chatId = newId()) }
        swarm.blank(person.value.chatId, CHAT)
    }

    /** How it answers in its own chat, wherever it's asked from. */
    private fun turn(text: String, files: List<Attachment>) = SwarmController.Turn(person.value.chatId, CHAT, text, files, aside(), MAIN, chat()?.path().orEmpty().any { it.role == Role.USER && it.text.startsWith(RAN) })

    /** For asking something in its own chat again, or in other words. */
    fun again(): SwarmController.Turn { inRoom = false; return turn("", emptyList()) }

    /** Whether it's answering or doing a task or watch. */
    val busy: Boolean get() = running.isNotEmpty() || swarm.watchRunning || swarm.state.value.chats.values.any { it.busy }

    private fun chat(): Conversation? = swarm.state.value.chats[person.value.chatId]

    /** Sends the files made while writing [reply] to the Matrix chat. */
    private suspend fun give(reply: Message) {
        val room = person.value.room ?: return
        made(reply).forEach { file ->
            try {
                val bytes = swarm.file(file.id) ?: throw java.io.IOException("It's gone.")
                speaking.withLock { last = mouth.give(room, file.name, file.mime, bytes) }
            } catch (e: java.io.IOException) {
                log("Couldn't send a file to ${person.value.userId}: ${e.message}")
                say("I made \"${plain(file.name)}\", but couldn't send it here" + if ((e as? RefusedException)?.code == "M_TOO_LARGE") ". It's bigger than this server allows." else ".")
            }
        }
    }

    private suspend fun idle() { while (true) { val id = person.value.chatId; swarm.state.first { it.chats[id]?.busy != true }; if (id == person.value.chatId) return } }

    private suspend fun talk() {
        var held: Item? = null
        while (true) {
            when (val item = held ?: queue.receive()) {
                is Result -> { held = null; idle(); swarm.record(person.value.chatId, CHAT, item.about, item.text) }
                is Heard -> {
                    // A picture and the question about it come as two messages.
                    val all = mutableListOf(item)
                    held = null
                    while (true) {
                        val more = queue.tryReceive().getOrNull() ?: break
                        if (more is Heard && more.inRoom == item.inRoom) all += more else { held = more; break }
                    }
                    try {
                        respond(all.map { it.text }.filter { it.isNotBlank() }.joinToString("\n\n"), all.flatMap { it.files }, item.inRoom)
                    } catch (e: ChatException) {
                        val problem = if (swarm.state.value.settings.providers.isEmpty() || swarm.state.value.model == null) "I need a model to think with first. Say \"settings\" for a link to your page, and add one there." else e.message!!
                        if (item.inRoom) say(problem) else change { it.copy(waiting = false) }.also { problems.value = problem }
                    }
                    if (held !is Heard && queue.isEmpty) change { it.copy(waiting = false) }
                }
            }
        }
    }

    /** Shown on the page until the next try. */
    val problems = MutableStateFlow<String?>(null)

    private suspend fun respond(text: String, files: List<Attachment>, here: Boolean) {
        idle()
        problems.value = null
        // It only sends the model the newest part, but there's no point keeping one file that grows for years.
        chat()?.let { if (it.messages.size > 400 && now() - it.updatedAt > 6 * HOUR) fresh() }
        val chatId = person.value.chatId
        inRoom = here
        val id = swarm.say(turn(text, files))
        if (here) roomReply = id
        val typing = if (here) scope.launch { while (true) { if (questions.value.none { it.task == null }) quietly { mouth.typing(it, true) }; delay(20_000) } } else null
        val reply = try {
            swarm.state.first { s -> s.chats[chatId]?.messages?.firstOrNull { it.id == id }?.state != MessageState.STREAMING }.chats[chatId]?.messages?.firstOrNull { it.id == id }
        } finally {
            typing?.cancel()
        }
        if (!here || reply == null) return
        quietly { mouth.typing(it, false) }
        say(listOfNotNull(reply.said().ifBlank { reply.fullText }.ifBlank { null }, reply.notice?.let { if (reply.state == MessageState.DONE) "_${it}_" else it }).joinToString("\n\n").ifEmpty { if (made(reply).isEmpty()) "I have nothing to say to that." else "Here it is." })
        give(reply)
    }

    /** What a reply says, with what it put on a card where the Matrix chat has none. */
    private fun Message.said(): String {
        val drafts = steps.flatMap { it.calls }.count { it.draftId() != null }
        return listOfNotNull(
            question()?.let { q -> listOf(text.trim().removeSuffix(q.text.trim()).trim(), q.written()).filter { it.isNotEmpty() }.joinToString("\n\n") } ?: text.trim(),
            if (drafts == 0) null else "_${if (drafts == 1) "There's a draft" else "There are $drafts drafts"} for you to check and send in Swarm, under Activity._",
        ).filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    private suspend fun quietly(work: suspend (String) -> Unit) { person.value.room?.let { try { work(it) } catch (_: java.io.IOException) { } } }

    private fun aside(): String = """
        You are the person's own always-on assistant. You run on their home server, and they write to you in a chat app, so keep answers short and plain unless they ask for more.
        It's ${moment(now(), zone)} where they are (${zone.id}).
        You can do things later or regularly with schedule_task. That's also the only way you can write to them first, so use it for reminders and for anything they want watched. Don't promise to do something later without it.
        They connect models, tool servers and their other devices on their Swarm page, not by telling you. If they need it, tell them to write "settings" to get a link. Never ask for passwords or keys here: the server can read this chat.
    """.trimIndent()

    // Questions from tools

    private fun ask(s: SwarmState, tasks: Map<String, Message>, person: Person) {
        val chat = s.chats[person.chatId]
        fun of(message: Message, task: String?) = message.steps.flatMapIndexed { s, step -> step.calls.mapIndexedNotNull { c, call -> if (call.asking) Question("${message.id}/$s/$c" + if (call.form != null) "/form" else "", message, s, c, call, task, now()) else null } }
        val open = chat?.messages.orEmpty().filter { it.state == MessageState.STREAMING }.flatMap { of(it, null) } +
            tasks.flatMap { (id, message) -> of(message, person.tasks.firstOrNull { it.id == id }?.title ?: "A deleted task") } +
            s.chats.values.filter { it.isWatch && it.busy }.flatMap { c -> of(c.messages.first { it.state == MessageState.STREAMING }, s.watch(c)?.title ?: c.title) }
        val before = questions.value
        if (open.map { it.key } == before.map { it.key }) return
        questions.value = open.map { q -> before.firstOrNull { it.key == q.key } ?: q }
        // What tasks do isn't in any chat, so Swarm can't see it there.
        before.filter { q -> open.none { it.key == q.key } }.forEach { swarm.settled(it.message.id, it.step, it.call) }
        open.filter { q -> tasks.values.any { it.id == q.message.id } && before.none { it.key == q.key } }.forEach { swarm.ask(it.message, it.step, it.call, "", it.task.orEmpty()) }
        val wait = if (inRoom) 0L else 60_000L
        open.filter { q -> before.none { it.key == q.key } }.forEach { q ->
            scope.launch {
                // On the page they can see it there.
                if (q.task == null) delay(wait)
                if (questions.value.any { it.key == q.key }) put(q)
            }
        }
    }

    private suspend fun put(q: Question) {
        val start = if (q.task != null) "For your task \"${visible(q.task)}\", I'd like to use this:" else "I'd like to use this:"
        val how = if (q.what.form != null) "${visible(q.what.form!!.from)} needs something from you before it carries on. Say \"settings\" to fill it in on your page, or do it in the app. No, or 👎, turns it down." else if (q.long) "It's too long to show here. Say \"settings\" to read it on your page and answer there. Until then I'll wait." else
            if (q.what.once) "Reply yes or no. 👍 and 👎 work too." else "Reply yes or no, or \"always\" to stop asking about this ${if (q.task != null) "for this task" else "in our chat"}. 👍 and 👎 work too."
        val list = if (q.what.form != null) listOf(q.what.form!!.message) else if (q.long) emptyList() else q.arguments.map { (name, value) -> "$name: ${value.replace("\n", "\n    ")}" }
        val body = listOf(start, visible(q.what.title), list.joinToString("\n"), how).filter { it.isNotEmpty() }.joinToString("\n\n")
        val html = "<p>${escape(start)}</p><p><strong>${escape(visible(q.what.title))}</strong></p>" + (if (list.isEmpty()) "" else "<pre><code>${escape(list.joinToString("\n"))}</code></pre>") + "<p>${escape(how)}</p>"
        asking.withLock { post(body, html, quiet = q.message.id != roomReply && swarm.reachesPhone)?.let { asked[it] = q.key } }
    }

    /** The question a message asked. An answer can come before Synapse has said what the message is called. */
    private suspend fun questionFor(message: String): String? = asking.withLock { asked[message] }

    private suspend fun answered(key: String, answer: Answer) {
        val q = questions.value.firstOrNull { it.key == key }
        when {
            q == null -> say("That's already been settled.")
            q.what.form != null && answer != Answer.NO -> say("That one has questions to fill in. Do it on your page or in the app. Say \"settings\" for a link.")
            q.long && answer != Answer.NO -> say("Read that one on your page first, then answer it there. Say \"settings\" for a link.")
            else -> answer(q, answer)
        }
    }

    fun answer(q: Question, answer: Answer, filled: Map<String, List<String>>? = null) = swarm.answer(q.message, q.step, q.call, answer, filled)

    // Tasks

    private fun tools(id: String): List<app.swarm.core.Tool> = if (id.removePrefix("device/").startsWith(TASK)) emptyList() else taskTools(this, now)

    /** Adds a task, or changes the one with its id. Returns what's wrong, or null. */
    fun save(task: Task): String? {
        val plan = task.plan
        plan.problem()?.let { return it }
        if (task.title.isBlank() || task.instructions.isBlank()) return "A task needs a name and something to do."
        if (task.sites.size > WatchExtra.MOST_SITES) return "That's too many websites. Keep it to ${WatchExtra.MOST_SITES}."
        if (task.title.length > 100 || task.instructions.length > 8_000) return "That's too long for a task."
        val next = plan.next(Instant.ofEpochMilli(now()), zone)?.toEpochMilli() ?: return "That time has already gone. It's ${moment(now(), zone)}."
        var problem: String? = null
        change { p ->
            val old = p.tasks.firstOrNull { it.id == task.id }
            when {
                old != null -> p.copy(tasks = p.tasks.map { if (it.id == task.id) it.copy(title = task.title.trim(), instructions = task.instructions.trim(), plan = plan, sites = task.sites, nextAt = next, failures = 0) else it })
                p.tasks.size >= MAX_TASKS -> p.also { problem = "There are already $MAX_TASKS tasks. Delete one first." }
                else -> p.copy(tasks = p.tasks + task.copy(title = task.title.trim(), instructions = task.instructions.trim(), nextAt = next))
            }
        }
        return problem
    }

    fun pause(id: String, on: Boolean) = changeTask(id) { it.copy(paused = on, failures = 0, nextAt = if (on) it.nextAt else it.plan.next(Instant.ofEpochMilli(now()), zone)?.toEpochMilli()) }

    fun delete(id: String) {
        running.remove(id)?.cancel()
        change { p -> p.copy(tasks = p.tasks.filter { it.id != id }, allowed = p.allowed.filterNot { it.first() == TASK + id }.toSet()) }
    }

    /** Returns why not, or null. */
    fun runNow(id: String): String? {
        val task = person.value.tasks.firstOrNull { it.id == id } ?: return "There's no such task."
        if (task.running) return "It's running already."
        if (spentToday() >= person.value.limit) return LIMIT
        if (swarm.state.value.settings.resting) return "Background work is paused. Turn it back on under Activity first."
        start(task)
        return null
    }

    /** The person's clock moved to another zone, so tasks do too. */
    fun moveTo(zone: ZoneId) = change { p ->
        p.copy(zone = zone.id, tasks = p.tasks.map { t -> if (t.nextAt == null) t else t.copy(nextAt = t.plan.next(Instant.ofEpochMilli(now()), zone)?.toEpochMilli() ?: t.nextAt) })
    }

    private val running = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** Starts what's due. Called every few seconds. */
    suspend fun tick() {
        val at = now()
        if (!swarm.state.value.loaded) return
        questions.value.filter { at - it.since > PATIENCE }.forEach { answer(it, Answer.NO) }
        val p = person.value
        if (p.tasks.any { it.over && at - (it.runs.firstOrNull()?.at ?: at) > 30 * 24 * HOUR }) change { it.copy(tasks = it.tasks.filterNot { t -> t.over && at - (t.runs.firstOrNull()?.at ?: at) > 30 * 24 * HOUR }) }
        if (p.room == null || swarm.state.value.settings.resting) return
        for (task in p.tasks) {
            if (task.paused || task.running || task.nextAt == null || task.nextAt > at) continue
            val late = task.plan.repeat != Repeat.ONCE && at - task.nextAt > LATE
            val broke = spentToday() >= p.limit
            when {
                late || (broke && task.plan.repeat != Repeat.ONCE) -> changeTask(task.id) { it.copy(nextAt = next(it)) }
                broke -> Unit
                running.size < AT_ONCE -> start(task)
            }
            if (broke && !late && p.toldOn != today(at, zone).toString()) {
                change { it.copy(toldOn = today(at, zone).toString()) }
                // By itself, as it waits if Synapse is away.
                scope.launch { say("Your tasks have used today's limit of ${"%,d".format(p.limit)} tokens, so they'll wait until tomorrow. You can change the limit on your page.") }
            }
        }
    }

    private fun next(task: Task) = task.plan.next(Instant.ofEpochMilli(now()), zone)?.toEpochMilli()

    fun spentToday(): Long = person.value.let { if (it.spentOn == today(now(), zone).toString()) it.spent else 0 }

    private fun spend(tokens: Long) = change { p ->
        val day = today(now(), zone).toString()
        p.copy(spentOn = day, spent = (if (p.spentOn == day) p.spent else 0) + tokens)
    }

    private fun Task.ran(run: Run) = copy(runs = (listOf(run) + runs).take(10))

    private fun start(task: Task) {
        // The next time is set first, so a task that brings the server down can't do it over and over.
        changeTask(task.id) { it.copy(running = true, nextAt = if (it.nextAt != null && it.nextAt > now()) it.nextAt else next(it)) }
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { run(task) } finally { working.update { it - task.id }; running.remove(task.id); changeTask(task.id) { it.copy(running = false) } }
        }
        running[task.id] = job
        job.start()
    }

    private suspend fun run(task: Task) {
        val began = now()
        var tokens = 0L
        val alone = Alone({ if (spentToday() >= person.value.limit) LIMIT else null }, { tokens += it; spend(it) })
        val before = task.runs.firstOrNull { it.outcome == Run.Outcome.DONE }
        val aside = """
            You are the person's own assistant, on their home server, doing a task they scheduled: "${task.title}". They aren't there. You can't ask them anything, and what you write is sent to them as a message, so write only what they should read, short and plain.
            It's ${moment(began, zone)} where they are (${zone.id}).
            If the task is to tell them only when something is the case, and it isn't, answer with exactly $NOTHING and they won't be disturbed.
        """.trimIndent() + if (before == null) "" else "\n\nWhat you sent last time, on ${moment(before.at, zone)}, as information only:\n${before.text.take(4_000)}"
        val done = try {
            swarm.work(task.instructions, aside, TASK + task.id, alone, task.sites) { m -> working.update { it + (task.id to m) } }
        } catch (e: ChatException) {
            Message(parentId = null, role = Role.ASSISTANT, text = "", createdAt = now(), state = MessageState.FAILED, notice = e.message)
        }
        val text = done.text.trim()
        val outcome = when {
            done.state != MessageState.DONE -> Run.Outcome.FAILED
            text.trim('.', '*', '`') == NOTHING -> Run.Outcome.NOTHING
            else -> Run.Outcome.DONE
        }
        val kept = if (outcome == Run.Outcome.FAILED) done.notice.orEmpty() else text
        changeTask(task.id) { t ->
            val failures = if (outcome == Run.Outcome.FAILED) t.failures + 1 else 0
            t.ran(Run(began, outcome, kept.take(8_000), tokens)).copy(failures = failures, paused = t.paused || (failures >= MAX_FAILURES && t.nextAt != null))
        }
        val after = person.value.tasks.firstOrNull { it.id == task.id } ?: return
        val title = "**${plain(task.title)}**"
        when (outcome) {
            Run.Outcome.NOTHING -> return
            Run.Outcome.DONE -> {
                tellOf(News.Kind.REPORT, task, text)
                say("$title\n\n$text", quiet = swarm.reachesPhone)
                give(done)
                queue.send(Result("$RAN \"${task.title}\" ran on ${moment(began, zone)}, and this was sent:]", text))
            }
            // Once is enough to know, unless it gives up.
            Run.Outcome.FAILED -> if (after.paused && !task.paused || after.failures == 1) { tellOf(News.Kind.PROBLEM, task, if (after.paused && !task.paused) "It has failed ${after.failures} times in a row, so it's paused. $kept" else "It didn't finish. $kept"); if (after.paused && !task.paused) say("$title has failed ${after.failures} times in a row, so I've paused it. The last problem: ${kept}\n\nYou can start it again on your page.", quiet = swarm.reachesPhone)
            else say("$title didn't finish. $kept" + (if (text.isNotEmpty()) "\n\nThis is how far it got:\n\n$text" else ""), quiet = swarm.reachesPhone) }
        }
    }

    private fun tellOf(kind: News.Kind, task: Task, text: String) = swarm.tell(kind, person.value.chatId, visible(task.title), text)

    /** Nothing is saved after this. */
    suspend fun close() {
        swarm.close()
        scope.coroutineContext.job.cancelAndJoin()
        synchronized(this) { closed = true }
    }

    // Last, because it uses everything above.
    init {
        whole.complete(Unit)
        scope.launch {
            swarm.state.first { it.loaded }
            launch { talk() }
            launch { combine(swarm.state, working, person) { s, w, p -> ask(s, w, p) }.collect {} }
            recover()
        }
    }

    companion object {
        /** The chat's name in the Swarm app, and what "always" is remembered by there. */
        const val CHAT = "Assistant"
        const val MAIN = "assistant"
        const val TASK = "task:"
        const val NOTHING = "[nothing]"
        const val RAN = "[Your task"
        const val MAX_TASKS = 50
        const val HOUR = 3_600_000L
        private const val LIMIT = "Today's limit for tasks is used up. You can change it on your page."
        private const val AT_ONCE = 3
        private const val MAX_FAILURES = 3
        /** An hour that a question waits is an hour the task isn't done, but people sleep. */
        private const val PATIENCE = 12 * HOUR
        private const val LATE = 12 * HOUR
        private val STOP = setOf("stop", "cancel")
        private val NEW = setOf("new chat", "start over")
        private val SETTINGS = setOf("settings", "setup", "set up", "sign in", "login", "log in", "connect", "connections", "link", "my page")
        private val ANSWERS = mapOf(
            "yes" to Answer.ONCE, "y" to Answer.ONCE, "yep" to Answer.ONCE, "ok" to Answer.ONCE, "okay" to Answer.ONCE, "👍" to Answer.ONCE,
            "no" to Answer.NO, "n" to Answer.NO, "nope" to Answer.NO, "👎" to Answer.NO, "always" to Answer.ALWAYS,
        )

        /** Text that goes in the middle of Markdown as it is. */
        /** The files a reply made. One made again under the same name replaces the one before. */
        fun made(reply: Message): List<Attachment> = reply.steps.flatMap { it.calls }.flatMap { it.files }.associateBy { it.name }.values.toList()

        fun plain(text: String) = visible(text).replace(Regex("([\\\\`*_\\[\\]~])"), "\\\\$1")
    }
}

/** Where browsers come back to after signing in somewhere: a page on this server. */
class Doors(private val address: String) {
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<HttpUrl>>()

    fun open(): Door = object : Door {
        override val address = this@Doors.address
        // An app someone registered would have to list this server's address, and have a secret.
        override val ownAddress: String? = null
        override suspend fun wait(state: String): HttpUrl {
            val back = CompletableDeferred<HttpUrl>().also { waiting[state] = it }
            return try { back.await() } finally { waiting.remove(state) }
        }
        override fun close() = Unit
    }

    /** False if nobody was waiting for it. */
    fun back(url: HttpUrl): Boolean = url.queryParameter("state")?.let(waiting::get)?.complete(url) == true
}

fun log(text: String) = println("${Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)} $text")
