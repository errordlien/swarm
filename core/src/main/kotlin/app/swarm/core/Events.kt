package app.swarm.core

import kotlinx.serialization.Serializable
import java.security.SecureRandom

/** What starts a watch, besides the clock. */
@Serializable
data class Trigger(
    val kind: Kind,
    /** For GitHub: like "owner/name". */
    val repo: String = "",
    /** For a web call: the part of the address nobody can guess. */
    val key: String = "",
) {
    @Serializable
    enum class Kind { ISSUE, PULL, RELEASE, WEB }

    fun words(): String = when (kind) {
        Kind.ISSUE -> "when $repo gets a new issue"
        Kind.PULL -> "when $repo gets a new pull request"
        Kind.RELEASE -> "when $repo has a new release"
        Kind.WEB -> "when its web address is called"
    }

    companion object {
        fun newKey(): String = ByteArray(24).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

        /** One the person set up: [repo] as they typed it, or [key] for a web address. Null if that's no repository. */
        fun made(kind: Kind, repo: String, key: String): Trigger? = if (kind == Kind.WEB) Trigger(kind, key = key) else repositoryIn(repo)?.let { Trigger(kind, it) }

        /** "web", or like "issue owner/name". Null if it's neither. */
        internal fun of(text: String): Trigger? {
            val words = text.trim().split(Regex("\\s+"), 2)
            val kind = Kind.entries.firstOrNull { words[0].trimEnd('s').equals(it.name, ignoreCase = true) } ?: return null
            if (kind == Kind.WEB) return Trigger(kind, key = newKey())
            return Trigger(kind, repositoryIn(words.getOrNull(1) ?: return null) ?: return null)
        }
    }
}

/** Something that happened, for a watch that hasn't dealt with it yet. */
@Serializable
data class WatchEvent(val id: String, val watch: String, val text: String, val at: Long) {
    companion object {
        const val MAX_TEXT = 64 * 1024
        /** Waiting for one watch. */
        const val MOST = 20
        /** For one watch in an hour, so a loop somewhere can't run up a bill. */
        const val AN_HOUR = 12
    }
}

/** What kind of watch it is, and what else it's allowed. Apart from the rest, as an older Swarm that changes that knows nothing of these. */
@Serializable
data class WatchExtra(
    val kind: Kind = Kind.PLAIN,
    /** Services it may read from without asking, by id. */
    val reads: Set<String> = emptySet(),
    /** Sites it may use the browser on, like "example.com". */
    val sites: List<String> = emptyList(),
    /** With one, it doesn't go by the clock. */
    val trigger: Trigger? = null,
    /** For a check-in: after how many days without an answer a conversation is worth another go. */
    val chase: Int = 3,
    val at: Long = 0,
) {
    @Serializable
    enum class Kind { PLAIN, /** Once a day: what's on, and what needs the person. */ BRIEF, /** Goes through what came in, and prepares answers. */ CHECK_IN }

    companion object {
        /** A plan that's over, so an older Swarm never runs it. */
        val NEVER = Plan("2000-01-01T00:00")
        const val MOST_SITES = 20

        /** Hosts out of what someone typed, or null if something there isn't one. */
        fun sitesIn(typed: String): List<String>? = typed.split(Regex("[\\s,;]+")).filter { it.isNotBlank() }.map { siteIn(it) ?: return null }.distinct()
        private fun siteIn(typed: String): String? = typed.trim().lowercase().substringAfter("://").substringBefore('/').removePrefix("*.").removePrefix("www.").takeIf { HOST.matches(it) }
        private val HOST = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")

        internal fun covers(sites: List<String>, host: String) = host.lowercase().let { h -> sites.any { h == it || h.endsWith(".$it") } }
    }
}
