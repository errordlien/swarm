package app.swarm.server

import app.swarm.core.ChannelIdea
import app.swarm.core.ChatException
import app.swarm.core.DocVersion
import app.swarm.core.FolderKind
import app.swarm.core.Guide
import app.swarm.core.GuideNow
import app.swarm.core.MAIN_CHANNEL
import app.swarm.core.ModelPick
import app.swarm.core.ModelRef
import app.swarm.core.Plan
import app.swarm.core.Project
import app.swarm.core.News
import app.swarm.core.Repeat
import app.swarm.core.Role
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.Watch
import app.swarm.core.away
import app.swarm.core.builtInGuides
import app.swarm.core.coordinatorModel
import app.swarm.core.document
import app.swarm.core.documents
import app.swarm.core.guideIn
import app.swarm.core.here
import app.swarm.core.isChannel
import app.swarm.core.nameOf
import app.swarm.core.newChannelId
import app.swarm.core.obstacle
import app.swarm.core.sent
import app.swarm.core.threadPick
import app.swarm.core.usable
import app.swarm.core.visible
import app.swarm.core.todoList
import app.swarm.core.tips
import app.swarm.core.threadIdeas
import app.swarm.core.standing
import app.swarm.core.rule
import app.swarm.core.readable
import app.swarm.core.places
import app.swarm.core.limits
import app.swarm.core.allTodos
import app.swarm.core.WatchExtra
import app.swarm.core.Trigger
import app.swarm.core.Todo
import app.swarm.core.Tip
import app.swarm.core.Toolchain
import app.swarm.core.PanelAsk
import app.swarm.core.StandingRule
import app.swarm.core.Draft
import app.swarm.core.watchDefault
import app.swarm.core.whereabouts
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/*
 * Projects, channels and what runs by itself in them: what the page shows of
 * them, and what can be done there.
 */

/** A picked model the way the list of models has it, so the page finds it there. */
private fun SwarmState.shown(ref: ModelRef?): JsonObject? = ref?.let { refView(usable(it) ?: it) }
private fun SwarmState.shown(pick: ModelPick?): JsonObject? = shown(here(pick))

/** What's in an instruction file, and where it stands. */
private fun guideView(now: GuideNow, project: Boolean, sent: Boolean) = buildJsonObject {
    val g = now.guide
    put("id", g.id); put("name", visible(g.name)); put("text", g.text); put("on", g.on)
    if (now.general) put("general", true)
    if (now.ownVersion) put("own", true)
    if (now.changed) put("changed", true)
    if (now.newer) put("newer", true)
    if (g.on && !sent) put("left", true)
    if (g.builtIn) { put("builtIn", true); if (!project) builtInGuides.firstOrNull { it.id == g.id }?.let { put("ours", it.text) } }
}

/** The instruction files for every chat, or for those in [project]. */
internal fun guidesView(s: SwarmState, project: Project?): JsonArray {
    val all = s.guides(project)
    val sent = all.sent(project != null)
    return JsonArray(all.map { guideView(it, project != null, it in sent) })
}

private fun version(v: DocVersion) = buildJsonObject { put("file", v.file); put("size", v.size); put("at", v.at); if (v.by.isNotEmpty()) put("ai", true) }

/** Everything about one project that its own page shows, beyond what's in every tab's list. */
internal fun projectView(s: SwarmState, p: Project): JsonObject = buildJsonObject {
    put("instructions", p.instructions); put("memory", p.memory)
    putAll("repos", p.linkedRepos.map { r -> buildJsonObject { put("name", visible(r.name)); if (r.copied) put("copied", true) } })
    putJsonObject("build") {
        put("script", p.build.script); put("sites", JsonArray(p.build.sites.map(::JsonPrimitive)))
        putAll("chains", Toolchain.entries.map { tool -> buildJsonObject { put("id", tool.id); put("name", tool.title); if (tool.id in p.build.tools) put("on", true) } })
    }
    put("secrets", JsonArray(p.secrets.map { JsonPrimitive(visible(it)) }))
    putAll("files", p.files.map(::fileView))
    putAll("docs", p.documents.map { d -> buildJsonObject { put("name", visible(d.name)); version(d.version).forEach { (k, v) -> put(k, v) }; putAll("past", d.past.map(::version)) } })
    putAll("folders", p.links.map { f ->
        buildJsonObject {
            put("id", f.id); put("name", visible(f.name)); put("kind", if (f.kind == FolderKind.DEVICE) "folder_open" else if (f.kind in CLOUDS) "cloud" else "dns")
            put("readOnly", f.readOnly); if (f.forTrees) put("trees", !f.shared); put("where", visible(f.whereabouts())); s.away(f)?.let { put("away", visible(it)) }
        }
    })
    put("guides", guidesView(s, p))
    putJsonObject("models") {
        s.shown(p.picks[Project.COORDINATOR])?.let { put("coordinator", it) }
        put("coordinatorUsual", "Whatever's picked in its chat" + s.coordinatorModel(p)?.let { " (${it.words})" }.orEmpty())
        s.shown(s.threadPick(p))?.let { put("threads", it) }
        put("threadsUsual", followed(if (p.isChannel) "channel's chat" else "coordinator", s.coordinatorModel(p)))
        s.shown(p.picks[Project.WATCHES])?.let { put("watches", it) }
        put("watchesUsual", followed(if (p.isChannel) "channel's chat" else "coordinator", s.coordinatorModel(p)))
        putAll("more", s.settings.threadModels[p.id].orEmpty().map { ref ->
            val now = s.usable(ref, s.coordinator(p.id)?.tied)
            JsonObject(refView(ref) + ("place" to JsonPrimitive(now?.let { if (it.device == null) s.settings.providers.firstOrNull { x -> x.id == it.providerId }?.name?.let(::visible) else visible(s.nameOf(it.device!!)) } ?: "Not available here")))
        })
    }
    // What each chat last came to.
    putJsonObject("said") {
        s.chats.values.filter { it.projectId == p.id }.forEach { chat ->
            val last = chat.path().lastOrNull { it.role == Role.ASSISTANT } ?: return@forEach
            last.text.ifBlank { last.notice.orEmpty() }.take(300).replace(Regex("[*_`#>|]+"), "").replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }?.let { put(chat.id, visible(it)) }
        }
    }
    put("apart", p.apart)
    put("ideas", ideasView(s.threadIdeas(p.id)))
    putAll("tips", s.tips(p).map { buildJsonObject { put("tip", it.name); put("title", it.title); put("text", it.text) } })
    put("threadsAuto", s.settings.threadsAuto); put("threadsAtOnce", s.settings.threadsAtOnce)
}

private val CLOUDS = setOf(FolderKind.ONEDRIVE, FolderKind.GOOGLE_DRIVE, FolderKind.DROPBOX)

/** An argument's name as people would write it. */
private fun named(argument: String) = argument.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }

private fun draftText(d: Draft) = buildJsonObject {
    put("why", visible(d.why)); put("reach", visible(d.reach))
    putAll("fields", d.fields.map { (name, value) -> texts(listOf(name, visible(named(name)), value)) })
    putAll("fixed", d.fixed.map { (name, value) -> texts(listOf(visible(name), visible(value))) })
}

/** What the person and the AI share in every project and channel: the to-do list, standing rules and drafts. */
internal fun JsonObjectBuilder.desk(s: SwarmState) {
    putAll("todos", s.allTodos().map { (p, t) ->
        buildJsonObject { put("project", p.id); put("id", t.id); put("text", visible(t.text)); if (t.notes.isNotEmpty()) put("notes", t.notes); put("state", t.state.name); if (t.due.isNotEmpty()) put("due", t.due); put("at", t.at); if (t.chat.isNotEmpty()) put("ai", true) }
    })
    putJsonObject("rules") { s.places.forEach { p -> p.rules.forEach { r -> putJsonObject(r.id) { put("project", p.id); if (r.gone) put("gone", true) else { put("text", visible(r.text)); put("limits", visible(r.limits())); put("on", r.on); put("at", r.at) } } } } }
    // What one that's settled said is only sent when it's opened.
    putJsonObject("drafts") {
        s.places.forEach { p ->
            p.drafts.forEach { d ->
                putJsonObject(d.id) {
                    put("project", p.id); put("title", visible(d.title)); put("state", d.state.name); put("at", d.madeAt); if (d.note.isNotEmpty()) put("note", visible(d.note))
                    s.settings.servers.firstOrNull { it.id == d.server }?.let { put("service", visible(it.name)) }
                    if (d.waits) put("waits", draftText(d))
                }
            }
        }
    }
    putAll("readable", s.readable().map { buildJsonObject { put("id", it.id); put("name", visible(it.name)) } })
}

/** Everything that runs by itself, in every channel and project, soonest first. */
internal fun JsonObjectBuilder.watches(s: SwarmState, swarm: SwarmController, now: Long, page: String) {
    val places = swarm.watchDevices(s).mapValues { (id, name) -> if (id == s.settings.me || name == "This device") "This server" else visible(name) }
    putAll("watching", (s.channels + s.projects).flatMap { p -> p.watching.map { p to it } }.map { (p, w) -> (p to w) to w.next(now, s.settings.quietHours) }.sortedBy { it.second ?: Long.MAX_VALUE }.map { (one, next) ->
        val (p, w) = one
        buildJsonObject {
            put("id", w.id); put("project", p.id); put("title", visible(w.title)); put("task", w.task); put("when", visible(w.whenWords))
            put("start", w.plan.start); put("repeat", w.plan.repeat.name); put("every", w.plan.every); put("days", JsonArray(w.plan.days.sorted().map { JsonPrimitive(it.name.take(3)) }))
            putJsonObject("extra") {
                put("kind", w.extra.kind.name); put("reads", texts(w.extra.reads)); put("sites", texts(w.extra.sites)); put("chase", w.extra.chase)
                w.extra.trigger?.let { t -> put("event", t.kind.name); put("repo", t.repo); if (t.kind == Trigger.Kind.WEB) { put("key", t.key); put("address", "${page}hook/${t.key}") } }
            }
            if (w.paused) put("paused", true)
            if (w.running) put("running", true)
            next?.takeIf { !w.running }?.let { put("next", it) }
            put("on", w.on)
            if (!swarm.runsHere(w)) {
                put("where", places[w.on] ?: "a device that isn't linked")
                if (s.settings.devices.any { it.id == w.on && it.server } && s.reached[w.on] == false && !w.paused) put("locked", true)
            }
            // Where it works is only on the device that runs it.
            s.chats[w.chatId]?.let { put("chat", it.id) }
            w.last?.let { l -> putJsonObject("last") { put("at", l.at); put("outcome", l.outcome.name); if (l.outcome == app.swarm.core.WatchRun.Outcome.FAILED) put("text", visible(l.text)) } }
            s.shown(w.pick)?.let { put("model", it) }
            put("usual", followed(if (p.isChannel) "channel" else "project", s.watchDefault(p)))
            s.here(w.pick)?.let { s.obstacle(it, null) }?.let { put("obstacle", visible(it)) }
        }
    })
    putAll("watchPlaces", places.map { (id, name) -> buildJsonObject { put("id", id); put("name", name) } })
    put("resting", s.settings.resting)
    // For this browser to show, by when it was: what's only for one phone isn't.
    putJsonObject("news") {
        s.news.filter { it.by == null || it.by == News.PAGE }.forEach { n ->
            putJsonObject(n.id.toString()) { put("title", visible(n.title)); put("text", visible(n.text)); if (n.chatId in s.chats) put("chat", n.chatId) }
        }
    }
    s.settings.quietHours?.let { putJsonObject("quietHours") { put("from", it.from); put("to", it.to) } }
}

/**
 * Something done to a project or channel, or null if [what] isn't about those.
 * What comes back is for the page, and may be nothing much.
 */
internal suspend fun projectAction(a: Assistant, what: String, b: JsonObject, page: String, model: () -> ModelRef): JsonObject? {
    val swarm = a.swarm
    val done = JsonObject(emptyMap())
    fun need(name: String) = b.text(name)?.trim()?.ifEmpty { null } ?: throw ChatException("Something's missing: $name.")
    fun on() = b.flag("on") == true
    fun project(id: String = need("id")): Project = swarm.state.value.let { s -> s.project(id) ?: MAIN_CHANNEL.takeIf { it.id == id } } ?: throw ChatException("That project is gone.")
    /** Changes it as it is now, which another tab or device may have changed as well. */
    fun change(how: (Project) -> Project) { val now = project(); how(now).takeIf { it != now }?.let { swarm.saveProject(it, now.takeIf { swarm.state.value.project(it.id) != null }) } }
    fun picked() = if (b.text("model") == null) null else model()
    when (what) {
        "project" -> return projectView(swarm.state.value, project())
        "project/save" -> {
            fun Project.edited() = copy(
                name = b.text("name")?.trim()?.take(60)?.ifEmpty { null } ?: name, instructions = b.text("instructions")?.take(50_000) ?: instructions,
                icon = b.text("icon")?.take(40) ?: icon, color = b.text("color")?.take(20) ?: color, group = b.text("group")?.trim()?.take(Project.MAX_GROUP) ?: group,
                goal = b.text("goal")?.replace('\n', ' ')?.trim()?.take(Project.MAX_GOAL) ?: goal, memory = b.flag("memory") ?: memory, apart = b.flag("apart") ?: apart,
            )
            if (b.text("id") != null) { change { it.edited() }; return buildJsonObject { put("id", need("id")) } }
            need("name")
            val new = (if (b.flag("channel") == true) Project(newChannelId(), "") else Project(name = "")).edited()
            swarm.saveProject(new)
            return buildJsonObject { put("id", new.id) }
        }
        "project/repos" -> return buildJsonObject { putAll("repos", swarm.repositories().map { r -> buildJsonObject { put("name", r.name); put("about", visible(r.about)); if (r.closed) put("closed", true) } }) }
        "project/repo" -> { val name = need("name"); change { if (on()) it.linkingRepo(name) else it.unlinkingRepo(name) } }
        "project/build" -> {
            val sites = b.text("sites")?.split(Regex("[\\s,]+"))?.filter { it.isNotEmpty() }
            change { p ->
                val tool = b.text("tool")
                // What's wrong with it is said here. Saving would only leave it out.
                p.copy(build = p.build.copy(script = b.text("script") ?: p.build.script, sites = sites ?: p.build.sites, tools = if (tool == null) p.build.tools else if (on()) p.build.tools + tool else p.build.tools - tool).checked())
            }
        }
        "project/secret" -> swarm.panel(project().id, PanelAsk.Secret(need("name"), b.text("value")))
        "project/delete" -> if (project().isChannel) swarm.deleteChannel(need("id")) else swarm.deleteProject(need("id"))
        "project/file/remove" -> change { p -> p.copy(files = p.files.filter { it.id != need("file") }) }
        "project/folder/trees" -> change { p -> p.links.firstOrNull { it.id == need("folder") }?.let { p.linking(it.copy(shared = !on())) } ?: p }
        "project/folder/remove" -> { change { it.unlinking(need("folder")) }; swarm.dropLooseFolders() }
        "project/model" -> when (need("for")) {
            "coordinator" -> swarm.setCoordinatorModel(project().id, picked())
            "threads" -> swarm.setThreadDefault(project().id, picked())
            "watches" -> swarm.setWatchDefault(project().id, picked())
            "add" -> swarm.setThreadModels(project().id, swarm.state.value.settings.threadModels[need("id")].orEmpty() + model())
            "remove" -> swarm.setThreadModels(project().id, swarm.state.value.settings.threadModels[need("id")].orEmpty() - model())
            else -> throw ChatException("Something's missing: for.")
        }
        "threads/limit" -> swarm.limitThreads(b.flag("auto") == true, (b.number("most") ?: 1).coerceIn(1, SwarmController.MOST_THREADS.toLong()).toInt())
        "channel/make" -> {
            val idea = b["idea"] as? JsonObject ?: throw ChatException("Something's missing: idea.")
            fun of(name: String) = idea.text(name).orEmpty()
            val id = of("id").takeIf { Project(it, "").isChannel && it.length <= 60 } ?: throw ChatException("That isn't a channel.")
            // One that was deleted stays that way, and one that's there isn't made again.
            if (swarm.state.value.settings.projects.any { it.id == id }) throw ChatException("That channel was made already.")
            if (of("name").isBlank()) throw ChatException("Give it a name.")
            swarm.makeChannel(ChannelIdea(id, of("name").trim().take(60), of("purpose").take(50_000), of("icon").take(40), of("notes").take(50_000), of("why").take(5_000)))
            idea.text("color")?.takeIf { it.isNotEmpty() }?.let { colour -> swarm.state.value.project(id)?.let { swarm.saveProject(it.copy(color = colour.take(20)), it) } }
            return buildJsonObject { put("id", id) }
        }

        "doc" -> {
            val doc = project().document(need("name")) ?: throw ChatException("That document was deleted.")
            val file = b.text("file") ?: doc.file
            if (file != doc.file && doc.past.none { it.file == file }) throw ChatException("That version is gone.")
            val text = swarm.file(file)?.decodeToString() ?: throw ChatException("This hasn't reached your server yet. Open Swarm on the device where it was last changed.")
            return buildJsonObject { put("text", text); put("blocks", markdownView(text)) }
        }
        "doc/save" -> return buildJsonObject { put("name", swarm.saveDoc(project().id, need("name"), b.text("text").orEmpty(), new = b.flag("new") == true)) }
        "doc/restore" -> {
            val past = project().document(need("name"))?.past?.firstOrNull { it.file == b.text("file") } ?: throw ChatException("That version is gone.")
            swarm.restoreDoc(project().id, need("name"), past)
        }
        "doc/delete" -> swarm.deleteDoc(project().id, need("name"))

        "guides" -> return buildJsonObject { put("guides", guidesView(swarm.state.value, b.text("id")?.let { project(it) })); put("longest", Guide.MAX_TEXT) }
        "guide/save" -> swarm.saveGuide(need("name"), need("text"), b.text("guide"), b.text("id"))
        "guide/switch" -> swarm.switchGuide(need("guide"), on(), b.text("id"))
        "guide/drop" -> swarm.dropGuide(need("guide"), b.text("id"))

        "watch/save" -> {
            val old = b.text("watch")?.let { id -> project().watching.firstOrNull { it.id == id } ?: throw ChatException("That was deleted.") }
            val kind = b.text("event")?.let { event -> Trigger.Kind.entries.firstOrNull { it.name == event } ?: throw ChatException("Say when it should run.") }
            // An address is only ever one that was made here.
            val trigger = kind?.let { Trigger.made(it, b.text("repo").orEmpty().take(200), b.text("key")?.takeIf(Regex("[0-9a-f]{48}")::matches) ?: Trigger.newKey()) ?: throw ChatException("Write the repository like owner/name.") }
            val sites = WatchExtra.sitesIn(b.text("sites").orEmpty().take(5_000)) ?: throw ChatException("Write websites like example.com, one to a line.")
            if (sites.size > WatchExtra.MOST_SITES) throw ChatException("That's too many websites. Keep it to ${WatchExtra.MOST_SITES}.")
            val extra = (old?.extra ?: WatchExtra()).copy(
                kind = old?.extra?.kind ?: WatchExtra.Kind.entries.firstOrNull { it.name == b.text("kind") } ?: WatchExtra.Kind.PLAIN, trigger = trigger, sites = sites,
                reads = b.list("reads").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet().intersect(swarm.state.value.settings.servers.mapTo(HashSet()) { it.id }),
                chase = (b.number("chase") ?: 3).coerceIn(1, 30).toInt(),
            )
            val repeat = if (trigger != null) Repeat.ONCE else Repeat.entries.firstOrNull { it.name == b.text("repeat") } ?: throw ChatException("Say when it should run.")
            val plan = if (trigger != null) WatchExtra.NEVER else Plan(need("start").take(16), repeat, (b.number("every") ?: 1).coerceIn(1, 100_000).toInt(), if (repeat == Repeat.WEEKLY) b.list("days").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(Plan::day) }.toSortedSet() else emptySet())
            val task = need("task")
            val title = b.text("title")?.trim()?.ifEmpty { null } ?: task.lineSequence().first().take(50)
            val on = b.text("on").orEmpty()
            if (on.isNotEmpty() && on !in swarm.watchDevices(swarm.state.value)) throw ChatException("That device can't run it. Pick another one.")
            if (kind == Trigger.Kind.WEB && on.isNotEmpty() && on != swarm.watchDevices(swarm.state.value).keys.first()) throw ChatException("Only your server can be called from the web, so this has to run there.")
            val watch = (old ?: Watch(title = title, task = task, plan = plan, zone = a.zone.id, on = on)).copy(title = title, task = task, plan = plan, on = on, zone = a.zone.id, extra = extra)
            swarm.saveWatch(project().id, watch, runNow = old == null && trigger == null && repeat == Repeat.MINUTES, model = picked())
        }
        "watch/delete" -> swarm.deleteWatch(need("id"))
        "watch/address" -> return Trigger.newKey().let { key -> buildJsonObject { put("key", key); put("address", "${page}hook/$key") } }

        "todo/save" -> {
            val project = project()
            // Whatever else changed about it meanwhile stays.
            val old = b.text("todo")?.let { id -> project.todoList.firstOrNull { it.id == id } ?: throw ChatException("That was taken off the list.") }
            val due = b.text("due")?.trim().orEmpty()
            if (due.isNotEmpty() && runCatching { java.time.LocalDate.parse(due) }.isFailure) throw ChatException("Write the date like 2027-01-31.")
            swarm.saveTodo(project.id, (old ?: Todo(text = "")).copy(text = need("text"), notes = b.text("notes").orEmpty().take(Todo.MAX_NOTES), due = due))
        }
        "todo/state" -> swarm.setTodo(project().id, need("todo"), Todo.State.entries.firstOrNull { it.name == b.text("state") } ?: throw ChatException("Something's missing: state."))
        "todo/remove" -> swarm.removeTodo(project().id, need("todo"))

        // What lets a tool go ahead only comes from a rule the person was shown, never from the page.
        "rule/save" -> swarm.saveRule(project().id, StandingRule(text = need("text").take(StandingRule.MAX_TEXT)))
        "rule/switch" -> project().let { p -> swarm.saveRule(p.id, (p.standing.firstOrNull { it.id == b.text("rule") } ?: throw ChatException("That rule was removed.")).copy(on = on())) }
        "rule/accept" -> {
            val chat = swarm.state.value.chats[need("chat")] ?: throw ChatException("That chat is gone.")
            val rule = chat.messages.flatMap { it.steps }.flatMap { it.calls }.firstNotNullOfOrNull { call -> call.rule()?.takeIf { it.id == b.text("rule") } } ?: throw ChatException("That's gone.")
            if (swarm.state.value.rule(rule.id) == null) swarm.acceptRule(chat.id, rule)
        }
        "rule/remove" -> swarm.removeRule(project().id, need("rule"))

        "draft" -> return draftText(project().drafts.firstOrNull { it.id == b.text("draft") } ?: throw ChatException("That's gone."))
        "draft/send" -> {
            val project = project()
            if (project.drafts.firstOrNull { it.id == b.text("draft") }?.waits != true) throw ChatException("That's already been settled.")
            swarm.sendDraft(project.id, need("draft"), (b["fields"] as? JsonObject).orEmpty().mapNotNull { (name, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { name to it.take(Draft.MAX_ARGS) } }.toMap())
        }
        "draft/skip" -> swarm.skipDraft(project().id, need("draft"))

        "idea/start" -> {
            val s = swarm.state.value
            val lead = s.coordinator(project().id) ?: throw ChatException("That's gone.")
            val idea = lead.messages.flatMap { it.steps }.flatMap { it.calls }.firstNotNullOfOrNull { it.threadIdeas()[b.text("idea")] } ?: throw ChatException("That's gone.")
            swarm.startIdea(lead.id, need("idea"), idea)
        }
        "tip/hide" -> swarm.hideTip(project().id, Tip.entries.firstOrNull { it.name == b.text("tip") } ?: throw ChatException("Something's missing: tip."))
        "seen" -> swarm.seen(need("id"))
        "resting" -> swarm.setResting(on())
        "quiet" -> swarm.setQuietHours(if (on()) app.swarm.core.QuietHours((b.number("from") ?: 22).coerceIn(0, 23).toInt(), (b.number("to") ?: 7).coerceIn(0, 23).toInt()) else null)
        else -> return null
    }
    return done
}

/** A file picked for a project, which goes in with its others or becomes one of its documents. */
internal suspend fun projectFile(a: Assistant, what: String, id: String, name: String, mime: String?, bytes: ByteArray, taken: Set<String>): JsonObject {
    val swarm = a.swarm
    if (what == "guide") return guideIn(name, bytes).let { buildJsonObject { put("name", it.name); put("text", it.text) } }
    fun project() = swarm.state.value.project(id) ?: throw ChatException("That project is gone.")
    if (what == "doc") return swarm.uploadDoc(project().id, name, bytes, taken).let { (made, how) -> buildJsonObject { put("name", made); put("how", how.name) } }
    val added = swarm.attachTo(project(), name, mime, bytes)
    val now = project()
    swarm.saveProject(now.copy(files = (now.files + added).distinctBy { it.id }), now)
    return fileView(added)
}
