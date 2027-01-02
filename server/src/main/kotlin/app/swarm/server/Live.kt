package app.swarm.server

import app.swarm.core.ChatException
import app.swarm.core.Seat
import app.swarm.core.SwarmController
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * One browser tab with the page open. Each looks at its own chat, so each has
 * its own [seat], and is only sent what's different from what it has already.
 */
class Live(val userId: String) {
    /** Whoever changes this holds on to [doing]. */
    @Volatile var seat = Seat()
    private val doing = Any()
    /** Held by the connection that sends. Not a monitor, which would hold up everyone else's threads too. */
    internal val sending = ReentrantLock()
    private val changed = Semaphore(0)

    /** What the tab has, and how many times it was sent something. */
    internal var sent: JsonObject? = null
    internal var times = 0L
    /** Which of its connections is the one it listens to. */
    @Volatile internal var listener: Any? = null
    @Volatile internal var heardAt = System.nanoTime()
    internal val drawn = Drawn()
    /** The AI's browser, while this tab shows it. */
    @Volatile internal var watching: Watching? = null
    private var had: Pair<List<Any?>, JsonObject>? = null

    /** [draw]s again only if something in [from] is different. */
    internal fun rest(from: List<Any?>, draw: () -> JsonObject): JsonObject = had?.takeIf { it.first == from }?.second ?: draw().also { had = from to it }

    /** Does what this tab asks for, and remembers what it looks at then. */
    fun <T> act(swarm: SwarmController, work: SwarmController.() -> T): T {
        val done = synchronized(doing) { swarm.from(seat, work).also { seat = it.seat } }
        wake()
        done.problem?.let { throw ChatException(it) }
        return done.value
    }

    /** There may be something new. */
    fun wake() { if (changed.availablePermits() == 0) changed.release() }

    /** Waits a moment, or until [wake]. */
    internal fun rest(ms: Long) { if (changed.tryAcquire(ms, TimeUnit.MILLISECONDS)) changed.drainPermits() }
}

/** The tabs that are open, or were a moment ago. */
class Lives(private val now: () -> Long = System::nanoTime) {
    private val all = ConcurrentHashMap<Pair<String, String>, Live>()

    /** The tab that calls itself [id]. Somebody else's can't be reached with it. */
    fun find(userId: String, id: String): Live? = all[userId to id]

    /** A new one starts out looking from [seat]. */
    fun open(userId: String, id: String, seat: Seat): Live {
        all.entries.removeIf { (_, live) -> live.listener == null && now() - live.heardAt > KEPT_NS }
        val theirs = all.entries.filter { it.key.first == userId }
        if (theirs.size >= MOST && all[userId to id] == null) theirs.minBy { it.value.heardAt }.let { all.remove(it.key); it.value.listener = null }
        return all.computeIfAbsent(userId to id) { Live(userId).also { it.seat = seat } }
    }

    private companion object {
        /** A phone that was put away for a moment carries on where it was. */
        const val KEPT_NS = 120_000_000_000L
        const val MOST = 20
    }
}

/**
 * What turns [old] into [new], or null if they're the same: `v` is a new value,
 * `s` goes on the end of a text, `o` and `x` are what changed and went in an
 * object, and `a` and `n` are what changed in a list, by place, and how long it is now.
 */
internal fun patch(old: JsonElement?, new: JsonElement): JsonObject? {
    if (old === new) return null
    fun whole() = buildJsonObject { put("v", new) }
    return when {
        old is JsonObject && new is JsonObject -> {
            val changes = new.mapNotNull { (name, value) -> patch(old[name], value)?.let { name to it } }.toMap()
            val gone = old.keys.filter { it !in new }
            if (changes.isEmpty() && gone.isEmpty()) null else buildJsonObject {
                if (changes.isNotEmpty()) put("o", JsonObject(changes))
                if (gone.isNotEmpty()) put("x", JsonArray(gone.map(::JsonPrimitive)))
            }
        }
        old is JsonArray && new is JsonArray -> {
            val changes = new.mapIndexedNotNull { i, value -> patch(old.getOrNull(i), value)?.let { "$i" to it } }.toMap()
            if (changes.isEmpty() && old.size == new.size) null else buildJsonObject { put("a", JsonObject(changes)); put("n", new.size) }
        }
        old == new -> null
        old is JsonPrimitive && new is JsonPrimitive && old.isString && new.isString && old !is JsonNull && old.content.isNotEmpty() && new.content.startsWith(old.content) -> buildJsonObject { put("s", new.content.substring(old.content.length)) }
        else -> whole()
    }
}
