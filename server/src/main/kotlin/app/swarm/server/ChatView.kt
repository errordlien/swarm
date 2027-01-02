package app.swarm.server

import app.swarm.core.Artifact
import app.swarm.core.ArtifactKind
import app.swarm.core.Attachment
import app.swarm.core.Block
import app.swarm.core.CallState
import app.swarm.core.ChatException
import app.swarm.core.CheckItem
import app.swarm.core.CheckState
import app.swarm.core.Form
import app.swarm.core.Conversation
import app.swarm.core.DiffRow
import app.swarm.core.EditState
import app.swarm.core.MAIN_CHANNEL
import app.swarm.core.Message
import app.swarm.core.MessageState
import app.swarm.core.ModelRef
import app.swarm.core.Project
import app.swarm.core.Role
import app.swarm.core.Screen
import app.swarm.core.Step
import app.swarm.core.SwarmState
import app.swarm.core.ThreadIdea
import app.swarm.core.ToolCall
import app.swarm.core.artifactKind
import app.swarm.core.artifactName
import app.swarm.core.away
import app.swarm.core.answerTo
import app.swarm.core.draftId
import app.swarm.core.fromProject
import app.swarm.core.limits
import app.swarm.core.openQuestion
import app.swarm.core.question
import app.swarm.core.rule
import app.swarm.core.standing
import app.swarm.core.threadIdeas
import app.swarm.core.waits
import app.swarm.core.channel
import app.swarm.core.channelsRead
import app.swarm.core.checklist
import app.swarm.core.choice
import app.swarm.core.coordinatorModel
import app.swarm.core.editsTitle
import app.swarm.core.emojiIn
import app.swarm.core.fileChange
import app.swarm.core.fileName
import app.swarm.core.fromMain
import app.swarm.core.fromGitHub
import app.swarm.core.fromTeam
import app.swarm.core.Pull
import app.swarm.core.PullState
import app.swarm.core.pullsSorted
import app.swarm.core.fromWatch
import app.swarm.core.ignoresEffort
import app.swarm.core.inks
import app.swarm.core.isChannel
import app.swarm.core.isCoordinator
import app.swarm.core.isThread
import app.swarm.core.isWatch
import app.swarm.core.modelGroups
import app.swarm.core.nameOf
import app.swarm.core.obstacle
import app.swarm.core.parseMarkdown
import app.swarm.core.parsePatch
import app.swarm.core.placeFor
import app.swarm.core.plan
import app.swarm.core.planning
import app.swarm.core.refines
import app.swarm.core.says
import app.swarm.core.stage
import app.swarm.core.thread
import app.swarm.core.toolArguments
import app.swarm.core.worksInFiles
import app.swarm.core.PanelAnswer
import app.swarm.core.TermRun
import app.swarm.core.compare
import app.swarm.core.undoOffer
import app.swarm.core.visible
import java.util.IdentityHashMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/*
 * Chats as a browser tab shows them. The page only ever gets text, and HTML
 * that [blocks] made, which escapes everything.
 */

/** What was made from each message and chat last time, so only new ones take any work. */
internal class Drawn {
    private var had = IdentityHashMap<Any, JsonElement>()
    private var has = IdentityHashMap<Any, JsonElement>()
    private var chats = HashMap<String, Triple<Conversation, Any, JsonElement>>()

    /** Forgets what wasn't asked for since the last time. */
    fun next() { had = has; has = IdentityHashMap() }

    fun of(what: Any, draw: () -> JsonElement): JsonElement = has[what] ?: (had[what] ?: draw()).also { has[what] = it }

    /** [with] is what else it depends on. */
    fun chat(chat: Conversation, with: Any, draw: () -> JsonElement): JsonElement {
        chats[chat.id]?.let { (before, than, drawn) -> if (before === chat && than === with) return drawn }
        return draw().also { chats[chat.id] = Triple(chat, with, it) }
    }

    fun keep(ids: Set<String>) { chats.keys.retainAll(ids) }
}

internal fun fileView(file: Attachment) = buildJsonObject { put("id", file.id); put("name", visible(file.name)); put("mime", file.mime); put("size", file.size); put("kind", file.kind.name) }

internal fun refView(ref: ModelRef) = buildJsonObject { put("provider", ref.providerId); put("model", ref.model); put("device", ref.device); put("effort", ref.effort) }

private fun rows(all: List<DiffRow>) = JsonArray(all.map { r -> buildJsonObject { if (r.skipped > 0) put("skipped", r.skipped) else { r.left?.let { put("l", it) }; r.old?.let { put("old", it) }; r.right?.let { put("r", it) }; r.new?.let { put("new", it) } } } })

/** Code with where each colour starts and ends. */
internal fun codeView(code: String, language: String): JsonArray = JsonArray(inks(code, language).flatMap { listOf(JsonPrimitive(it.start), JsonPrimitive(it.end), JsonPrimitive(it.ink.name.lowercase())) })

/** What a model wrote, block by block: HTML, or an object for code. */
internal fun markdownView(text: String): JsonArray {
    if (text.isBlank()) return JsonArray(emptyList())
    val out = mutableListOf<JsonElement>()
    val rest = mutableListOf<Block>()
    fun settle() { if (rest.isNotEmpty()) out += JsonPrimitive(blocks(rest)); rest.clear() }
    // Lists are one piece, and other things one each, so that little is sent again while it's written.
    var code = 0
    parseMarkdown(text).forEach { block ->
        if (block is Block.Code) {
            settle()
            out += codeBlock(block, code++)
        } else {
            if (rest.isNotEmpty() && !(block is Block.Item && rest.last() is Block.Item)) settle()
            rest += block
        }
    }
    settle()
    return JsonArray(out)
}

private fun codeBlock(block: Block.Code, at: Int) = buildJsonObject {
    put("at", at)
    put("language", block.language)
    val kind = block.artifactKind()
    val patch = if (block.language.lowercase() in setOf("diff", "patch")) parsePatch(block.code) else emptyList()
    if (kind != null) {
        // It's opened beside the chat, and only then sent.
        put("made", block.artifactName()); put("kind", kind.name); put("label", kind.label); put("lines", block.code.count { it == '\n' } + 1)
    } else {
        put("code", block.code)
        if (patch.isNotEmpty()) putAll("files", patch.map { f -> buildJsonObject { put("name", f.name); put("rows", rows(f.rows)) } })
        else put("inks", codeView(block.code, block.language))
    }
}

/** All there is to know about one use of a tool. Results can be long, so it's only sent when it's opened, or has to be agreed to. */
internal fun callDetails(call: ToolCall): JsonObject = buildJsonObject {
    val change = fileChange(call)
    putAll("arguments", toolArguments(call.arguments).filter { (name, _) -> (change == null || name !in CHANGED) && !(call.about != null && name == "Ref") }.map { (name, value) -> JsonArray(listOf(JsonPrimitive(name), JsonPrimitive(value))) })
    change?.let { put("change", rows(it)) }
    call.about?.let { put("about", visible(it)) }
    call.result?.let { put("result", visible(it)) }
}

/** What a tool server asks for. Its words were cleaned as they came in. */
internal fun formView(form: Form): JsonObject = buildJsonObject {
    put("from", form.from); put("message", form.message); form.url?.let { put("url", it) }
    putAll("fields", form.fields.map { f ->
        buildJsonObject {
            put("name", f.name); put("title", f.title); put("about", f.about); put("kind", f.kind.name); put("needed", f.needed)
            putAll("options", f.options.map { texts(listOf(it.value, it.title)) }); put("start", texts(f.start))
        }
    })
}

/** What someone filled in for [call], or null. Throws a [ChatException] if it doesn't fit what was asked. */
internal fun filledIn(call: ToolCall, answer: JsonObject): Map<String, List<String>>? {
    val form = call.form ?: return null
    return filled(answer["filled"] as? JsonObject ?: return if (answer.text("answer") == "no") null else throw ChatException("This needs to be filled in. Reload the page.")).also { form.content(it) }
}

internal fun filled(sent: JsonObject?): Map<String, List<String>> = sent.orEmpty().mapValues { (_, of) -> (of as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }

/** A tool server's own screen that's kept as the file [id]. */
internal suspend fun screen(a: Assistant, id: String?): Screen = id?.takeIf { Regex("[0-9a-f]{64}").matches(it) }?.let { a.swarm.file(it) }?.let(Screen::read) ?: throw ChatException("This screen isn't here yet. Open Swarm on the device it was made on.")

/** The arguments a comparison shows instead. */
private val CHANGED = setOf("Content", "Old text", "New text")

internal fun checksView(items: List<CheckItem>) = JsonArray(items.map { buildJsonObject { put("text", it.text); put("state", it.state.name) } })

private fun callView(call: ToolCall) = buildJsonObject {
    put("name", call.name); put("title", visible(call.title)); put("state", call.state.name)
    val items = call.checklist()
    items?.let { put("checklist", checksView(it)); put("hint", "${it.count { i -> i.state == CheckState.DONE }} of ${it.size} done") }
    call.plan()?.let { put("plan", markdownView(it)) }
    if (items == null) (call.plan() ?: toolArguments(call.arguments).firstOrNull()?.second)?.replace(Regex("\\s+"), " ")?.take(200)?.let { put("hint", it) }
    call.why?.let { put("why", visible(it)) }
    if (call.asking) { put("asking", true); put("once", call.once); call.always?.let { put("always", visible(it)) }; put("details", callDetails(call)) }
    call.form?.takeIf { call.asking }?.let { put("form", formView(it)) }
    call.browser?.let { put("browser", it) }
    if (call.files.isNotEmpty()) putAll("files", call.files.map(::fileView))
    call.thread()?.let { put("thread", it) }
    // What these become is in what's sent for every tab: this is only where they came from.
    if (call.question() != null) put("question", true)
    call.draftId()?.let { put("draft", it) }
    call.rule()?.let { r -> putJsonObject("rule") { put("id", r.id); put("text", visible(r.text)); put("limits", visible(r.limits())) } }
    call.threadIdeas().takeIf { it.isNotEmpty() }?.let { put("ideas", ideasView(it)) }
    call.channel()?.let { c -> putJsonObject("channel") { put("id", c.id); put("name", visible(c.name)); put("purpose", visible(c.purpose)); put("icon", c.icon); put("notes", visible(c.notes)); put("why", visible(c.why)) } }
}

internal fun ideasView(ideas: Map<String, ThreadIdea>) = JsonArray(ideas.map { (id, idea) -> buildJsonObject { put("id", id); put("title", visible(idea.title)); put("task", visible(idea.task)) } })

private fun JsonObjectBuilder.question(m: Message) { m.question()?.let { q -> putJsonObject("question") { put("text", visible(q.text)); put("choices", texts(q.choices.map(::visible))); if (q.several) put("several", true) } } }

private fun stepView(step: Step) = buildJsonObject {
    if (step.reasoning.isNotBlank()) put("reasoning", visible(step.reasoning.trim()))
    if (step.text.isNotBlank()) put("text", markdownView(step.text))
    putAll("calls", step.calls.map(::callView))
}

private fun messageView(m: Message, drawn: Drawn) = buildJsonObject {
    val from = when {
        m.fromWatch -> "watch"
        m.fromMain -> "main"
        m.fromProject -> "project"
        m.fromGitHub -> "github"
        m.fromTeam -> "team"
        m.role == Role.USER && m.text.startsWith(Assistant.RAN) -> "task"
        m.role == Role.USER -> "me"
        else -> null
    }
    put("at", m.createdAt)
    put("state", m.state.name)
    if (m.attachments.isNotEmpty()) putAll("files", m.attachments.map(::fileView))
    if (from != null) {
        put("from", from)
        // A report starts with the watch's name.
        if (from == "watch") { put("title", visible(m.text.substringBefore('\n'))); put("text", markdownView(m.text.substringAfter('\n', "").trim()))
            // What it prepared or asks.
            if (m.steps.isNotEmpty()) putAll("steps", m.steps.map { step -> drawn.of(step) { stepView(step) } })
            question(m)
        }
        else put("said", if (from == "task") m.text.removePrefix("[").trimEnd().removeSuffix("]").removeSuffix(":") else m.text)
        if (m.research) put("research", true)
        if (m.review) put("review", true)
        if (m.plan) put("plan", true)
        m.skill?.let { put("skill", it) }
        if (m.refines) put("refines", true)
    } else {
        m.model?.let { put("model", it.model); put("device", it.device) }
        if (m.steps.isNotEmpty()) putAll("steps", m.steps.map { step -> drawn.of(step) { stepView(step) } })
        if (m.reasoning.isNotBlank()) put("reasoning", visible(m.reasoning.trim()))
        put("text", markdownView(m.text))
        question(m)
        m.notice?.let { put("notice", it) }
        if (m.tokens > 0) put("tokens", m.tokens)
        if (m.edits.isNotEmpty() && m.state != MessageState.STREAMING) putJsonObject("edits") {
            put("title", m.editsTitle())
            putAll("files", m.edits.map { e -> buildJsonObject { put("name", visible(e.shown)); put("says", visible(e.says())); if (e.why != null && e.state != EditState.UNDONE) put("stuck", true) } })
            if (m.moreEdits > 0) put("more", m.moreEdits)
        }
        m.channelsRead().takeIf { it.isNotEmpty() }?.let { put("read", JsonArray(it.map(::JsonPrimitive))) }
    }
}

/** What's beside a chat that works on code. */
internal fun benchView(answer: PanelAnswer, path: String): JsonObject = buildJsonObject {
    when (answer) {
        is PanelAnswer.Changes -> {
            val names = answer.places.associate { it.key to it.name }
            putAll("places", answer.places.map { p -> buildJsonObject { put("key", p.key); put("name", visible(p.name)); put("where", visible(p.where)); if (p.readOnly) put("readOnly", true); if (p.repository) put("repository", true) } })
            putAll("files", answer.files.map { f ->
                buildJsonObject {
                    val whole = visible(names[f.key].orEmpty().let { if (it.isEmpty()) f.path else "$it/${f.path}" })
                    put("key", f.key); put("path", f.path); put("whole", whole); put("name", whole.substringAfterLast('/')); put("within", whole.substringBeforeLast('/', "")); put("kind", f.kind.name)
                    f.added?.let { put("added", it); put("removed", f.removed) }
                }
            })
            if (answer.more > 0) put("more", answer.more)
        }
        is PanelAnswer.Change -> answer.problem?.let { put("problem", it) } ?: put("rows", rows(compare(answer.before.orEmpty(), answer.after.orEmpty())))
        is PanelAnswer.Folder -> { putAll("entries", answer.entries.map { e -> buildJsonObject { put("name", e.name); if (e.folder) put("folder", true) } }); if (answer.more > 0) put("more", answer.more) }
        is PanelAnswer.File -> { put("text", answer.text); put("version", answer.version); put("inks", if (answer.text.length > MOST_COLOURED) JsonArray(emptyList()) else codeView(answer.text, path.substringAfterLast('.', ""))) }
        is PanelAnswer.Saved -> put("version", answer.version)
        is PanelAnswer.Runs -> {
            putAll("places", answer.places.map { p -> buildJsonObject { put("key", p.key); put("name", visible(p.name)); if (p.repository) put("repository", true) } })
            putAll("runs", answer.runs.map(::runView))
            answer.without?.let { put("without", it) }
            answer.trouble?.let { put("trouble", visible(it)) }
            answer.app?.let { app -> putJsonObject("app") { put("command", app.command); put("port", app.port) } }
            if (answer.shows) put("shows", true)
        }
        is PanelAnswer.Started -> put("run", runView(answer.run))
        is PanelAnswer.Output -> { put("text", visible(answer.text)); put("upTo", answer.upTo) }
        is PanelAnswer.Shown -> put("place", answer.place)
        PanelAnswer.Done -> Unit
    }
}

private fun runView(r: TermRun) = buildJsonObject {
    put("id", r.id); put("key", r.key); put("command", visible(r.command)); put("by", r.by.name); put("at", r.at)
    if (r.running) put("running", true)
    r.exit?.let { put("exit", it) }
    r.note?.let { put("note", visible(it)) }
    r.port?.let { put("port", it) }
}
internal const val MOST_COLOURED = 60_000

private fun pullView(p: Pull) = buildJsonObject {
    put("repository", p.repository); put("number", p.number); put("short", visible(p.short)); put("title", visible(p.title)); put("about", p.about); put("link", p.link); put("base", visible(p.base)); put("status", p.status)
    put("mark", if (p.bad) "bad" else if (p.ready || p.state == PullState.MERGED) "good" else "waits")
    if (p.ready) put("ready", true)
    if (p.broken) put("broken", true)
    if (p.over) put("over", true)
    put("fixes", p.fixes); put("merges", p.merges)
    p.trouble?.let { put("trouble", visible(it)) }
    putAll("checks", p.checksSorted.map { c -> buildJsonObject { put("name", visible(c.name)); put("result", c.result.name); if (c.link.startsWith("https://")) put("link", c.link) } })
}

private fun chatRow(s: SwarmState, chat: Conversation) = buildJsonObject {
    put("title", visible(chat.title)); put("at", chat.updatedAt)
    chat.projectId?.takeIf { s.project(it) != null }?.let { project ->
        put("project", project)
        if (chat.isWatch) put("kind", "watch") else if (chat.isCoordinator) put("kind", "lead") else if (chat.isThread) { put("kind", "thread"); put("stage", s.stage(chat).name); if (chat.remindAt > chat.updatedAt) put("remindAt", chat.remindAt) }
    }
    if (chat.busy) put("busy", true)
    val asks = chat.openQuestion()
    if (chat.busy || chat.isThread || chat.isCoordinator || asks != null) put("state", s.threadState(chat).name)
    asks?.let { put("asks", visible(it.text)) }
    // A reminder that came due since this was drawn is for the page to see.
    if (chat.isThread && s.onTeam(chat)) put("standing", s.standing(chat).name)
    if (s.waits(chat)) put("waits", true)
    if (chat.messages.isEmpty()) put("empty", true)
}

internal fun projectRow(s: SwarmState, p: Project, now: Long) = buildJsonObject {
    put("name", visible(p.name)); put("icon", emojiIn(p.icon)?.let(::visible) ?: p.icon); put("color", p.color)
    if (p.isChannel) put("channel", true) else if (p.group.isNotEmpty()) put("group", visible(p.group))
    if (p.goal.isNotBlank()) put("goal", visible(p.goal))
    if (p.instructions.isNotBlank()) put("about", visible(p.instructions))
    s.unread(p).takeIf { it > 0 }?.let { put("unread", it) }
    p.watching.count { !it.paused && (it.running || it.next(now, s.settings.quietHours) != null) }.takeIf { it > 0 }?.let { put("watching", it) }
    if (p.links.isNotEmpty()) putAll("folders", p.links.map { f -> buildJsonObject { put("name", visible(f.name)); s.away(f)?.let { put("away", visible(it)) } } })
    // Changes with anything on its own page, which is only sent when that's open.
    put("rev", listOf(p, s.settings.threadModels[p.id], s.coordinatorModel(p), s.settings.guides, s.settings.threadsAuto, s.settings.threadsAtOnce).hashCode())
    if (p.isChannel) lastSaid(s, p)?.let { put("said", it) }
}

private fun lastSaid(s: SwarmState, channel: Project): String? = s.coordinator(channel.id)?.path()?.lastOrNull { it.fullText.isNotBlank() }?.let { m ->
    visible(if (m.fromMain) "From Main: " + m.text else if (m.fromWatch) m.text.substringBefore('\n') + ": " + m.text.substringAfter('\n').trim() else m.text.ifBlank { m.fullText }).take(600).replace(Regex("[*_`#>|]+"), "").replace(Regex("\\s+"), " ").take(200)
}

/** What [s], which is how things look from one tab, has in its chats. [main] is the chat that's also in Matrix. */
internal fun JsonObjectBuilder.chats(s: SwarmState, main: String, drawn: Drawn, now: Long) {
    drawn.next()
    putJsonObject("chats") { s.chats.values.forEach { chat -> put(chat.id, drawn.chat(chat, s.settings) { chatRow(s, chat) }) } }
    drawn.keep(s.chats.keys)
    putJsonObject("projects") { (s.channels + s.projects).forEach { put(it.id, projectRow(s, it, now)) } }
    put("folded", JsonArray(s.settings.foldedGroups.map(::JsonPrimitive)))
    put("main", main)
    val waiting = s.settings.mail.filter { s.chats[it.to]?.let(s::onTeam) == true }
    putJsonObject("mail") { waiting.groupBy { it.to }.forEach { (to, all) -> putJsonObject(to) { put("held", s.waitsForPerson(s.chats.getValue(to))); putAll("texts", all.map { JsonPrimitive(visible(it.text)) }) } } }
    putJsonObject("place") {
        put("open", s.openId); put("project", s.project?.id); put("solo", s.solo); put("meeting", s.meeting)
        put("picked", s.picked?.words)
        s.lender?.let { put("lender", visible(it.name)) }
        put("obstacle", s.obstacle)
        put("searches", s.searches)
        s.folder?.let { put("folder", visible(it)); s.folderDevice?.let { d -> put("folderOn", visible(d.name)) } }
        putAll("lends", s.settings.devices.filter { it.folders.isNotEmpty() && it.offers.isNotEmpty() }.map { d -> buildJsonObject { put("id", d.id); put("name", visible(d.name)); put("folders", JsonArray(d.folders.map(::JsonPrimitive))) } })
    }
    putAll("skills", s.skills.map { k -> buildJsonObject { put("id", k.id); put("name", visible(k.name)); put("about", visible(k.about)); put("on", k.on); if (k.builtIn) put("builtIn", true) } })
    val open = s.open ?: return
    val path = open.path()
    putJsonObject("open") {
        put("id", open.id)
        if (open.planning) put("planning", true)
        open.checklist()?.let { put("checklist", checksView(it)) }
        if (s.worksInFiles(open)) put("files", true)
        if (open.pulls.isNotEmpty()) putAll("pulls", open.pullsSorted.map(::pullView))
        put("path", JsonArray(path.map { JsonPrimitive(it.id) }))
        // Which of its versions each message is.
        putJsonObject("versions") {
            val together = open.messages.groupBy { it.parentId to it.role }
            path.forEach { m -> together.getValue(m.parentId to m.role).takeIf { it.size > 1 }?.sortedBy { it.createdAt }?.let { all -> put(m.id, JsonArray(all.map { JsonPrimitive(it.id) })) } }
        }
        // What's undone with each, which goes by everything that came after it.
        putJsonObject("undo") {
            path.filter { it.edits.isNotEmpty() }.forEach { m -> open.undoOffer(m.id)?.let { o -> putJsonObject(m.id) { put("title", o.title); put("words", o.words); put("files", JsonArray(o.files.map(::JsonPrimitive))) } } }
        }
        put("corrected", JsonArray(path.indices.filter { path[it].refines }.mapNotNull { at -> path.take(at).lastOrNull { it.role == Role.ASSISTANT }?.id }.distinct().map(::JsonPrimitive)))
        s.watch(open)?.let { put("watch", it.id) }
        // What was said to each question.
        putJsonObject("answers") { path.filter { it.question() != null }.forEach { m -> open.answerTo(m)?.let { put(m.id, it) } } }
        putJsonObject("messages") { path.forEach { m -> put(m.id, drawn.of(m) { messageView(m, drawn) }) } }
    }
}

/** What it says where no model was picked: that it goes by [whom], and what that comes to now. */
internal fun followed(whom: String, model: ModelRef?) = "Follow the $whom" + model?.let { " (${it.words})" }.orEmpty()

/** Every model once, and where it would run, for picking one in place of [picked]. [follows] is what it's called to pick none and what that is now, where that can be done. */
internal fun modelsView(s: SwarmState, picked: ModelRef?, follows: Pair<String, ModelRef?>? = null): JsonObject = buildJsonObject {
    picked?.let { put("now", refView(it)); if (s.ignoresEffort(it)) put("fixed", true) }
    follows?.let { (whom, model) -> put("usual", followed(whom, model)) }
    s.obstacle(picked, null)?.let { put("problem", it) }
    putAll("groups", s.modelGroups.map { g ->
        buildJsonObject {
            put("name", visible(g.name)); put("hidden", g.models.count { it !in g.shown })
            // For a name that isn't listed.
            s.placeFor(g.devices, null).let { at -> g.on(at, "")?.let { put("provider", it.providerId); put("device", it.device) } }
            putAll("models", g.shown.map { model ->
                buildJsonObject {
                    put("model", model)
                    val ref = s.choice(g, model, picked, null)
                    if (ref != null) put("ref", refView(ref))
                    if (picked != null && g.has(picked) && picked.model == model) put("on", true)
                    ref?.device?.let { put("place", visible(s.nameOf(it))); if (s.reached[it] == false) put("asleep", true) }
                }
            })
        }
    })
}

/** One version of something made in a chat, for the panel beside it. */
internal fun madeView(made: Artifact, at: Int): JsonObject = buildJsonObject {
    val version = made.versions[at]
    put("name", visible(made.name)); put("kind", made.kind.name); put("language", made.language); put("file", made.fileName())
    put("at", at); putAll("spots", made.versions.map { JsonPrimitive(it.spot) }); put("finished", version.finished)
    put("code", version.code); put("inks", codeView(version.code, made.language))
    if (made.kind == ArtifactKind.DOCUMENT) put("text", markdownView(version.code))
}
