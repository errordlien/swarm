package app.swarm.server

import app.swarm.core.SettingsFor
import app.swarm.core.SettingsPart
import app.swarm.core.CallState
import app.swarm.core.ChatException
import app.swarm.core.MAX_FOUND
import app.swarm.core.MAX_NOTE
import app.swarm.core.MAX_NOTES
import app.swarm.core.MEMORY_PROMPT
import app.swarm.core.Message
import app.swarm.core.MessageState
import app.swarm.core.ModelRef
import app.swarm.core.Note
import app.swarm.core.coordinatorModel
import app.swarm.core.watchDefault
import app.swarm.core.usable
import app.swarm.core.here
import app.swarm.core.Project
import app.swarm.core.ModelPick
import app.swarm.core.Role
import app.swarm.core.Seat
import app.swarm.core.ServerAccess
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ToolServer
import app.swarm.core.WatchRun
import app.swarm.core.choice
import app.swarm.core.isWatchChat
import app.swarm.core.lookTwice
import app.swarm.core.memorySources
import app.swarm.core.modelGroups
import app.swarm.core.moment
import app.swarm.core.nameOf
import app.swarm.core.newTo
import app.swarm.core.providerPresets
import app.swarm.core.qrCode
import app.swarm.core.serverPresets
import app.swarm.core.visible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDate

internal fun JsonObjectBuilder.putAll(name: String, all: Iterable<JsonElement>) { put(name, JsonArray(all.toList())) }
internal fun texts(all: Iterable<String>) = JsonArray(all.map(::JsonPrimitive))

private val presets: JsonObject = buildJsonObject {
    putAll("providers", providerPresets.map { p -> buildJsonObject { put("name", p.name); put("url", p.baseUrl); put("hint", p.hint) } })
    // An app of the person's own can't send them back to a server.
    putAll("servers", serverPresets.filter { it.access != ServerAccess.OWN_APP }.map { p ->
        buildJsonObject { put("id", p.id); put("name", p.name); put("url", p.url); put("access", p.access.name); put("about", p.about); put("setup", p.setup); put("help", p.help); put("example", p.example) }
    })
}

private fun message(m: Message) = buildJsonObject {
    put("id", m.id)
    put("mine", m.role == Role.USER)
    val task = m.role == Role.USER && m.text.startsWith(Assistant.RAN)
    if (task) put("task", true)
    if (m.role == Role.USER) put("text", m.text) else put("html", html(m.text))
    if (m.attachments.isNotEmpty()) put("files", texts(m.attachments.map { visible(it.name) }))
    put("state", m.state.name)
    m.notice?.let { put("notice", it) }
    putAll("made", Assistant.made(m).map { buildJsonObject { put("id", it.id); put("name", visible(it.name)) } })
    if (m.steps.isNotEmpty()) putAll("steps", m.steps.map { step ->
        buildJsonObject {
            if (step.text.isNotBlank()) put("html", html(step.text))
            putAll("calls", step.calls.map { c -> buildJsonObject { put("title", visible(c.title)); put("state", c.state.name) } })
        }
    })
    if (m.state == MessageState.STREAMING && m.text.isEmpty() && m.steps.flatMap { it.calls }.none { it.state == CallState.WAITING }) put("thinking", true)
}

private fun JsonObjectBuilder.putOpeners(r: Resident) = putAll("openers", r.openers.map { buildJsonObject { put("id", it.id); put("name", visible(it.name)); put("added", it.added) } })

/** All there is to show while it's locked. */
internal fun lockedView(r: Resident, config: Config): JsonObject = buildJsonObject {
    put("locked", true)
    put("changing", r.changing)
    put("user", r.userId)
    put("bot", config.botId)
    putOpeners(r)
}

/** What a tab shows: everything there is, with the chats as they look from there. Keys never leave the server. */
internal fun view(r: Resident, a: Assistant, config: Config, tpm: Boolean?, live: Live, now: Long): JsonObject {
    val state = Seat().view(a.swarm.state.value)
    val main = a.person.value.chatId
    // Chats change many times a second while they're written, and the rest hardly ever.
    val rest = live.rest(listOf(r.openers, r.keptHere, r.alone, tpm, a.person.value, a.questions.value, a.problems.value, state.copy(chats = emptyMap()))) { JsonObject(view(r, a, config, tpm, state) - "chat") }
    return JsonObject(rest + buildJsonObject { chats(live.seat.view(state), main, live.drawn, now) })
}

/** All but the chats, other than the newest part of the one that's also in Matrix. */
internal fun view(r: Resident, a: Assistant, config: Config, tpm: Boolean? = null, s: SwarmState = Seat().view(a.swarm.state.value)): JsonObject = buildJsonObject {
    // Whether it can open by itself after a restart at all, and after the machine was off.
    put("canBeAlone", tpm != null)
    put("tpm", tpm == true)
    // Settings is named, grouped and ordered as in the apps.
    putAll("parts", SettingsPart.entries.filter { it.on != SettingsFor.APPS }.map { buildJsonObject { put("id", it.key); put("title", it.title); put("group", it.group.title) } })
    put("alone", r.alone)
    put("keptHere", r.keptHere)
    putOpeners(r)
    val p = a.person.value
    put("user", p.userId)
    put("bot", config.botId)
    put("loaded", s.loaded)
    put("room", p.room)
    put("zone", a.zone.id)
    put("zoneGuessed", p.zone == null)
    put("homeNetwork", config.homeNetwork)
    (a.problems.value ?: s.alert)?.let { put("problem", it) }
    put("presets", presets)

    val chat = s.chats[p.chatId]
    putJsonObject("chat") {
        put("busy", chat?.busy == true)
        putAll("messages", chat?.path().orEmpty().takeLast(60).map(::message))
    }
    putAll("questions", a.questions.value.map { q ->
        buildJsonObject {
            put("key", q.key); put("message", q.message.id); put("title", visible(q.what.title)); put("task", q.task); put("once", q.what.once); q.what.form?.let { put("form", formView(it)) }
            putAll("arguments", q.arguments.map { texts(listOf(it.first, it.second)) })
        }
    })
    putAll("tasks", p.tasks.sortedBy { it.nextAt ?: Long.MAX_VALUE }.map { t ->
        buildJsonObject {
            put("id", t.id); put("title", t.title); put("instructions", t.instructions); put("when", t.plan.words())
            put("start", t.plan.start); put("repeat", t.plan.repeat.name); put("every", t.plan.every); put("days", texts(t.plan.days.sorted().map { it.name.take(3) }))
            put("sites", texts(t.sites)); put("paused", t.paused); put("running", t.running); put("over", t.over)
            t.nextAt?.let { put("next", moment(it, a.zone)) }
            putAll("runs", t.runs.map { r -> buildJsonObject { put("at", moment(r.at, a.zone)); put("outcome", r.outcome.name); put("html", html(r.text)); put("tokens", r.tokens) } })
        }
    })
    fun ref(r: ModelRef, from: String) = buildJsonObject { put("provider", r.providerId); put("model", r.model); put("device", r.device); put("effort", r.effort); put("from", from) }
    watches(s, a.swarm, System.currentTimeMillis(), config.page)
    desk(s)
    put("limit", p.limit)
    put("spent", a.spentToday())

    val set = s.settings
    putAll("providers", set.providers.map { x -> buildJsonObject { put("id", x.id); put("name", x.name); put("url", x.baseUrl); put("key", x.id in s.withKey); put("models", texts(set.models[x.id].orEmpty())); put("hidden", texts(set.models[x.id].orEmpty().filter { set.hides(x.id, it) }))
        if (x.local) put("on", x.on!!.joinToString(" and ") { if (it == set.me) "this server" else s.nameOf(it) })
    } })
    // Each once. Where it runs is worked out each time it's used.
    putAll("models", s.modelGroups.flatMap { g -> g.shown.mapNotNull { s.choice(g, it, s.model) }.map { m -> ref(m, visible(g.name) + m.device?.let { " on ${s.nameOf(it)}" }.orEmpty()) } })
    s.model?.let { put("model", ref(it, "")) }
    putAll("servers", set.servers.map { x ->
        buildJsonObject {
            put("id", x.id); put("name", x.name); put("url", x.url); put("on", x.on); put("tools", x.tools.size); put("preset", x.preset); put("known", x.known)
            putJsonObject("may") { x.tools.groupingBy { x.permission(it.name).name }.eachCount().forEach { (may, count) -> put(may, count) } }
            put("key", x.id in s.withKey); put("signedIn", x.id + SwarmController.SIGN_IN in s.withKey)
        }
    })
    put("signingIn", s.signingIn > 0)
    s.vaultName?.let { name -> putJsonObject("vault") { put("name", name); put("count", set.vault); put("busy", s.vaultBusy); put("note", s.vaultNote) } }
    put("instructions", set.instructions)
    put("webPages", set.webPages)
    settings(s, a.swarm)
    put("routine", set.routine)
    put("memory", set.memory)
    put("learn", set.learn)
    put("learnLimit", set.learnLimit)
    put("learnSpent", if (set.learnSpentOn == LocalDate.now().toString()) set.learnSpent else 0)
    put("memories", s.notes.size)
    // So that the page knows when to ask for them again.
    put("memoriesAre", sha256(memoriesView(s).toString()).take(16))
    putAll("grants", (p.allowed + set.watchGrants).map { g ->
        val where = when { isWatchChat(g[0]) -> "Watch: ${set.projects.firstNotNullOfOrNull { c -> c.watching.firstOrNull { it.chatId == g[0] } }?.let { visible(it.title) } ?: "a deleted one"}"; g[0] == Assistant.MAIN -> "In our chat"; g[0].startsWith(Assistant.TASK) -> p.tasks.firstOrNull { it.id == g[0].removePrefix(Assistant.TASK) }?.let { "Task: ${it.title}" } ?: "A deleted task"; else -> "A chat in the Swarm app" }
        // For a web page that's the site. For a tool server it repeats the name.
        buildJsonObject { put("grant", texts(g)); put("where", where); put("title", visible(g[3])); put("what", g[4].takeIf { it.startsWith("http") }) }
    })

    set.hive?.let { put("matrix", it.userId) }
    put("lock", s.sync.lock.name)
    put("syncProblem", s.sync.problem)
    putJsonObject("trust") {
        put("available", s.trust.available); put("verified", s.trust.verified); put("problem", s.trust.problem)
        s.trust.check?.let { c ->
            putJsonObject("check") {
                put("step", c.step.name); put("device", c.device?.let(::visible)); put("problem", c.problem)
                putAll("emoji", c.emoji.map { buildJsonObject { put("symbol", it.picture); put("name", it.name) } })
            }
        }
    }
    putAll("devices", set.devices.map { d -> buildJsonObject { put("id", d.id); put("name", visible(d.name)); put("chats", d.chats); put("models", d.offers.sumOf { it.models.size }); put("reached", s.reached[d.id]); put("listed", set.known.any { it.id == d.id }) } })
    putAll("hidden", set.known.filter { it.id in set.hidden }.map { d -> buildJsonObject { put("id", d.id); put("name", visible(d.name)) } })
    put("autoLink", set.linksItself)
    s.code?.let { code -> put("code", code); put("qr", texts(qrCode(code).map { row -> row.joinToString("") { if (it) "1" else "0" } })) }
}

/** Each of a server's tools, and what it may do. Only for who asks: it's too much to send with every change of the page. */
internal fun toolsView(x: ToolServer): List<JsonObject> = x.tools.map { t ->
    buildJsonObject { put("name", t.name); put("title", visible(t.title ?: t.name).take(100)); put("about", visible(t.description).take(300)); put("reads", t.reads); put("may", x.permission(t.name).name) }
}

/** Everything that's remembered. Only for who asks: it's too much to send with every change of the page. */
internal fun memoriesView(s: SwarmState): JsonObject = buildJsonObject {
    put("prompt", MEMORY_PROMPT)
    put("most", MAX_NOTES)
    put("longest", MAX_NOTE)
    putAll("sources", memorySources.map { (name, url) -> buildJsonObject { put("name", name); put("url", url) } })
    putAll("all", s.notes.map { n ->
        buildJsonObject {
            put("id", n.id); put("text", n.text); put("at", n.changedAt); put("core", n.core)
            if (n.from != null) { put("later", true); s.chats[n.from]?.let { put("chat", visible(it.title)); put("chatId", it.id) } }
        }
    })
}

/** What was found in another assistant's memories, those to look at twice first. */
internal fun foundView(raw: List<String>, notes: List<Note>): JsonObject {
    val all = raw.newTo(notes).sortedByDescending(::lookTwice)
    if (all.isEmpty()) throw ChatException("Swarm didn't find anything new in that.")
    return buildJsonObject {
        putAll("found", all.map { buildJsonObject { put("text", it); put("twice", lookTwice(it)) } })
        if (raw.size >= MAX_FOUND) put("cut", MAX_FOUND)
        put("room", (MAX_NOTES - notes.size).coerceAtLeast(0))
    }
}
