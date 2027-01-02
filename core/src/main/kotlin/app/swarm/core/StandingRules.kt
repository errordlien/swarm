package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/*
 * Something the person says once, so a watch can go ahead without waiting for
 * them each time. Main's apply everywhere, and a project's or channel's there.
 *
 * What a watch reads can try to steer it, so the words of a rule only guide the
 * AI. What it may do because of one is checked by code: these tools, with these
 * values, this many times a day. Only the person's own tap turns one on.
 */

@Serializable
data class StandingRule(
    val id: String = newId().take(12),
    /** In plain words. */
    val text: String,
    /** The tools that needn't ask because of it, as service and tool: see [Tool.key]. With none, it's only something to go by. */
    val tools: Map<String, String> = emptyMap(),
    /** What a call has to have in it to go ahead: exactly these values, by the argument's name. */
    val only: Map<String, String> = emptyMap(),
    /** How many such calls may go ahead in a day. */
    val most: Int = USUAL,
    val on: Boolean = true,
    val at: Long = 0,
    /** Only kept so that linked devices take it out too. */
    val gone: Boolean = false,
) {
    /** Whether a call may go ahead because of this. */
    internal fun covers(tool: Tool, arguments: JsonObject): Boolean {
        if (!on || gone || tool.key == null || tool.key !in tools) return false
        if (only.any { (name, value) -> !holds(arguments[name], value) }) return false
        // Someone else added to it would slip past the person's own choice of who it goes to.
        return !reachesOut(tool.key) || (only.isNotEmpty() && arguments.none { (name, value) -> name !in only && WHO.containsMatchIn(name) && !isEmpty(value) })
    }

    companion object {
        const val MAX_TEXT = 1_000
        const val USUAL = 20
        const val MOST_A_DAY = 200
        const val MOST = 50

        private val OUT = Regex("send|forward|reply|respond|answer|accept|decline|approve|message|cancel|change_event|move_file|save_file|copy_file|upload|share|post|publish|invite|delete|trash|remove|pay|transfer|order|buy|purchase|merge|grant|create_event|update_event|execute|call_|command", RegexOption.IGNORE_CASE)
        private val WHO = Regex("^(to|cc|bcc)(_|$)|recipient|attendee|address|email|channel|member|invite|collaborator|user|reply|forward|chat|team|group|guest", RegexOption.IGNORE_CASE)

        /** What only tidies up or looks. */
        private val PLAIN = setOf("archive", "unarchive", "label", "labels", "unlabel", "mark", "star", "unstar", "flag", "unflag", "snooze", "categorize", "categorise", "pin", "unpin", "draft", "drafts", "get", "list", "search", "read", "find", "fetch", "todo", "task", "tasks", "reminder", "reminders")
        private val WORDS = Regex("[^A-Za-z]+|(?<=[a-z])(?=[A-Z])")

        /**
         * Whether it may reach other people or can't be taken back, going by its
         * name. Then a rule has to say exactly who or what. One with a name that
         * says nothing certain counts as such.
         */
        internal fun reachesOut(key: String) = key.substringAfter('/').let { name -> OUT.containsMatchIn(name) || name.split(WORDS).none { it.lowercase() in PLAIN } }

        private fun isEmpty(value: JsonElement) = when (value) { is JsonPrimitive -> value.contentOrNull.isNullOrBlank(); is JsonArray -> value.isEmpty(); is JsonObject -> value.isEmpty() }

        private fun holds(value: JsonElement?, wanted: String): Boolean = when (value) {
            is JsonPrimitive -> value.contentOrNull?.trim().equals(wanted.trim(), ignoreCase = true)
            is JsonArray -> value.isNotEmpty() && value.all { holds(it, wanted) }
            else -> false
        }
    }
}

/** The rules of a project or channel, without those taken out. */
val Project.standing: List<StandingRule> get() = if (deleted) emptyList() else rules.filter { !it.gone }

internal fun joinRules(a: List<StandingRule>, b: List<StandingRule>): List<StandingRule> = if (a == b) a else (a + b).groupBy { it.id }.toSortedMap().values.map { copies -> copies.maxWith(compareBy({ it.at }, { it.toString() })) }

/** What a watch may do without asking, on top of what anything may. */
class Leave internal constructor(
    val rules: List<StandingRule> = emptyList(),
    /** Services it may read from, by id. */
    val reads: Set<String> = emptySet(),
    /** Sites it may use the browser on. */
    val sites: List<String> = emptyList(),
    /** Counts one use of a rule, or says no if that's enough for today. */
    val count: (StandingRule) -> Boolean = { false },
) {
    /** Whether the person has already said yes to this. */
    fun allows(tool: Tool, arguments: JsonObject): Boolean {
        val key = tool.key ?: return false
        if (!tool.changes && key.substringBefore('/') in reads) return true
        return rules.any { it.covers(tool, arguments) && count(it) }
    }
}

internal fun List<StandingRule>.forModel(): String? = filter { it.on && !it.gone }.ifEmpty { null }?.let { rules ->
    "The person's standing rules. Go by them without asking again. Tools they cover go ahead by themselves, and anything else still asks:\n" + rules.joinToString("\n") { "- ${it.text.trim()}" }
}

/** What a rule lets through, as Swarm itself keeps to it. The rest of its words are for the AI to go by. */
fun StandingRule.limits(): String {
    if (tools.isEmpty()) return "The AI goes by it, and still asks wherever it does now."
    val what = tools.values.distinct().joinToString()
    val when_ = if (only.isEmpty()) "" else ", only with " + only.entries.joinToString(" and ") { (name, value) -> "${name.replace('_', ' ')} \"$value\"" }
    return "Watches may do this without asking: $what$when_. At most $most ${if (most == 1) "time" else "times"} a day."
}
