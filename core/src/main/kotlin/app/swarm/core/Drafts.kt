package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Something for a connected service that the AI prepared and only the person
 * can send: a reply to a mail, a message in a chat. Nothing is sent until they
 * say so, and then it's exactly what they saw.
 */
@Serializable
data class Draft(
    val id: String,
    /** The service it's for, by id, and the tool there. */
    val server: String,
    val tool: String,
    /** What that tool is given, as JSON. */
    val args: String,
    /** Like "Reply to Sam about Friday". */
    val title: String,
    val why: String = "",
    /** What Swarm itself found it would do when it was written, like who a reply goes to. */
    val reach: String = "",
    /** Where it was written. */
    val chat: String = "",
    /** The device that sends it. */
    val on: String = "",
    val state: State = State.OPEN,
    /** What went wrong. */
    val note: String = "",
    val madeAt: Long = 0,
    val at: Long = 0,
) {
    @Serializable
    enum class State {
        OPEN,
        /** The person said to send it. */
        SEND,
        SENDING, SENT, SKIPPED, FAILED,
    }

    /** What the person can change, by the argument's name. */
    val fields: Map<String, String> get() = (parse(args) as? JsonObject).orEmpty().mapNotNull { (name, value) -> (value as? JsonPrimitive)?.takeIf { it.isString }?.let { name to it.content } }.toMap()
    /** The rest, for them to read. */
    val fixed: List<Pair<String, String>> get() = fields.keys.let { own -> toolArguments(JsonObject((parse(args) as? JsonObject).orEmpty().filterKeys { it !in own }).toString()) }

    internal fun with(changed: Map<String, String>): Draft = (parse(args) as? JsonObject)?.let { all -> copy(args = JsonObject(all + changed.filterKeys { it in fields }.mapValues { JsonPrimitive(it.value) }).toString()) } ?: this

    /** Whether it still waits for the person. */
    val waits: Boolean get() = state == State.OPEN || state == State.FAILED

    companion object {
        const val MAX_ARGS = 60_000
        /** In one project. Older ones that are settled make room. */
        const val MOST = 100
        internal const val UNSURE = "Swarm closed while this was going out, so it may have been sent. Check there before you send it again."
    }
}

internal fun joinDrafts(a: List<Draft>, b: List<Draft>): List<Draft> = if (a == b) a else (a + b).groupBy { it.id }.toSortedMap().values.map { copies -> copies.maxWith(compareBy({ it.at }, { it.state }, { it.toString() })) }.kept()

/** The same on every device, so one doesn't bring back what another let go. */
internal fun List<Draft>.kept(): List<Draft> = if (size <= Draft.MOST) this else sortedWith(compareByDescending<Draft> { it.waits || it.state == Draft.State.SEND || it.state == Draft.State.SENDING }.thenByDescending { it.madeAt }.thenBy { it.id }).take(Draft.MOST).sortedBy { it.id }
