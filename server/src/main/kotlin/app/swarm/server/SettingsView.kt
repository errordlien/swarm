package app.swarm.server

import app.swarm.core.BrowserPlace
import app.swarm.core.ChatException
import app.swarm.core.ModelRef
import app.swarm.core.Skill
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.pictureModel
import app.swarm.core.skillIn
import app.swarm.core.visible
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/*
 * What the page's settings show beyond what its other pages need as well, and
 * what can be changed there.
 */

internal fun JsonObjectBuilder.settings(s: SwarmState, swarm: SwarmController) {
    val set = s.settings
    putJsonObject("offers") { put("code", s.offers.code); put("office", s.offers.office); put("search", s.offers.search); put("internet", s.offers.internet); put("searchBrowser", s.offers.searchBrowser) }
    put("serverTools", set.serverTools)
    set.pictureModel()?.let { used ->
        set.near.firstOrNull { it.id == used.providerId }?.let { at -> putJsonObject("pictures") { put("provider", at.id); put("model", visible(used.model)); put("at", visible(at.name)); put("picked", set.imageModel != null) } }
    }
    putJsonObject("browser") {
        swarm.browserPlace(s)?.let { put("id", it.id); put("name", visible(it.name)) }
        putAll("places", swarm.browserPlaces(s).map { buildJsonObject { put("id", it.id); put("name", visible(it.name)) } })
    }
    put("theme", set.theme?.takeIf { it == "light" || it == "dark" })
    put("deviceName", swarm.deviceName)
    // So that the page knows when to ask for them again.
    put("guidesAre", set.guides.hashCode())
    put("hosting", s.hosting)
    put("threadsAuto", set.threadsAuto); put("threadsAtOnce", set.threadsAtOnce)
}

/** Something changed in Settings, or null if [what] isn't about those. */
internal suspend fun settingsAction(a: Assistant, what: String, b: JsonObject): JsonObject? {
    val swarm = a.swarm
    val s = swarm.state.value
    fun need(name: String) = b.text(name)?.trim()?.ifEmpty { null } ?: throw ChatException("Something's missing: $name.")
    fun on() = b.flag("on") == true
    when (what) {
        "pictures" -> return coroutineScope {
            val all = s.settings.near.map { at -> async { at to swarm.pictureModels(at) } }.awaitAll()
            buildJsonObject {
                putAll("from", all.map { (at, found) ->
                    fun shown(names: List<String>) = texts(names.filter { !s.settings.hides(at.id, it) })
                    buildJsonObject { put("id", at.id); put("name", visible(at.name)); put("known", shown(found.known)); put("others", shown(found.others)); found.problem?.let { put("problem", visible(it)) } }
                })
            }
        }
        "picture" -> swarm.pickImageModel(if (b.text("model") == null) null else ModelRef(need("provider").also { id -> if (s.settings.near.none { it.id == id }) throw ChatException("That provider is gone.") }, need("model").take(200)))
        "browser/pick" -> swarm.pickBrowser(need("place").also { to -> if (to != BrowserPlace.OFF && swarm.browserPlaces(s).none { it.id == to }) throw ChatException("That browser can't be reached now.") })
        "browser/empty" -> swarm.emptyBrowser(BrowserPlace.HONEYCOMB)
        "skill" -> return s.skills.firstOrNull { it.id == need("id") }?.let { k -> buildJsonObject { put("id", k.id); put("name", k.name); put("about", k.about); put("text", k.text); put("builtIn", k.builtIn) } } ?: throw ChatException("That skill was deleted.")
        "skill/save" -> swarm.saveSkill(need("name"), need("about"), need("text"), b.text("id")).let { }
        "skill/switch" -> swarm.switchSkill(need("id"), on()).let { }
        "skill/delete" -> swarm.deleteSkill(need("id")).let { }
        "look" -> swarm.setTheme(b.text("theme")?.also { if (it != "light" && it != "dark") throw ChatException("That isn't one of them.") })
        "server-tools" -> swarm.useServerTools(on())
        "offers" -> { swarm.checkOffers(); swarm.refreshDevices() }
        "device/name" -> swarm.nameDevice(need("name"))
        "device/forget" -> swarm.removeDevice(need("id"))
        "link/join" -> {
            // The person has just said they want this one, on the page.
            if (!swarm.offered(need("code").take(5_000))) { swarm.dismissAlert(); throw ChatException("That isn't a Swarm code.") }
            swarm.acceptInvitation()
        }
        else -> return null
    }
    return JsonObject(emptyMap())
}

/** A SKILL.md the person picked, to look at before it's kept. */
internal fun skillFile(name: String, bytes: ByteArray): JsonObject = skillIn(name, bytes).let { k: Skill -> buildJsonObject { put("name", k.name); put("about", k.about); put("text", k.text) } }
