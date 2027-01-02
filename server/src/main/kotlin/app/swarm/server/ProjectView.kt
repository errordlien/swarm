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
    putAll("files", p.files.map(::fileView))
    putAll("docs", p.documents.map { d -> buildJsonObject { put("name", visible(d.name)); version(d.version).forEach { (k, v) -> put(k, v) }; putAll("past", d.past.map(::version)) } })
    putAll("folders", p.links.map { f ->
        buildJsonObject {
            put("id", f.id); put("name", visible(f.name)); put("kind", if (f.kind == FolderKind.DEVICE) "folder_open" else if (f.kind in CLOUDS) "cloud" else "dns")
            put("readOnly", f.readOnly); put("where", visible(f.whereabouts())); s.away(f)?.let { put("away", visible(it)) }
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
    put("threadsAuto", s.settings.threadsAuto); put("threadsAtOnce", s.settings.threadsAtOnce)
}

private val CLOUDS = setOf(FolderKind.ONEDRIVE, FolderKind.GOOGLE_DRIVE, FolderKind.DROPBOX)

/** Everything that runs by itself, in every channel and project, soonest first. */
internal fun JsonObjectBuilder.watches(s: SwarmState, swarm: SwarmController, now: Long) {
    val places = swarm.watchDevices(s).mapValues { (id, name) -> if (id == s.settings.me || name == "This device") "This server" else visible(name) }
    putAll("watching", (s.channels + s.projects).flatMap { p -> p.watching.map { p to it } }.map { (p, w) -> (p to w) to w.next(now, s.settings.quietHours) }.sortedBy { it.second ?: Long.MAX_VALUE }.map { (one, next) ->
        val (p, w) = one
        buildJsonObject {
            put("id", w.id); put("project", p.id); put("title", visible(w.title)); put("task", w.task); put("when", w.plan.words())
            put("start", w.plan.start); put("repeat", w.plan.repeat.name); put("every", w.plan.every); put("days", JsonArray(w.plan.days.sorted().map { JsonPrimitive(it.name.take(3)) }))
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
internal suspend fun projectAction(a: Assistant, what: String, b: JsonObject, model: () -> ModelRef): JsonObject? {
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
                goal = b.text("goal")?.replace('\n', ' ')?.trim()?.take(Project.MAX_GOAL) ?: goal, memory = b.flag("memory") ?: memory,
            )
            if (b.text("id") != null) { change { it.edited() }; return buildJsonObject { put("id", need("id")) } }
            need("name")
            val new = (if (b.flag("channel") == true) Project(newChannelId(), "") else Project(name = "")).edited()
            swarm.saveProject(new)
            return buildJsonObject { put("id", new.id) }
        }
        "project/repos" -> return buildJsonObject { putAll("repos", swarm.repositories().map { r -> buildJsonObject { put("name", r.name); put("about", visible(r.about)); if (r.closed) put("closed", true) } }) }
        "project/repo" -> { val name = need("name"); change { if (on()) it.linkingRepo(name) else it.unlinkingRepo(name) } }
        "project/delete" -> if (project().isChannel) swarm.deleteChannel(need("id")) else swarm.deleteProject(need("id"))
        "project/file/remove" -> change { p -> p.copy(files = p.files.filter { it.id != need("file") }) }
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
            val repeat = Repeat.entries.firstOrNull { it.name == b.text("repeat") } ?: throw ChatException("Say when it should run.")
            val plan = Plan(need("start").take(16), repeat, (b.number("every") ?: 1).coerceIn(1, 100_000).toInt(), if (repeat == Repeat.WEEKLY) b.list("days").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(Plan::day) }.toSortedSet() else emptySet())
            val task = need("task")
            val title = b.text("title")?.trim()?.ifEmpty { null } ?: task.lineSequence().first().take(50)
            val on = b.text("on").orEmpty()
            if (on.isNotEmpty() && on !in swarm.watchDevices(swarm.state.value)) throw ChatException("That device can't run it. Pick another one.")
            val watch = (old ?: Watch(title = title, task = task, plan = plan, zone = a.zone.id, on = on)).copy(title = title, task = task, plan = plan, on = on, zone = a.zone.id)
            swarm.saveWatch(project().id, watch, runNow = old == null && repeat == Repeat.MINUTES, model = picked())
        }
        "watch/delete" -> swarm.deleteWatch(need("id"))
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
