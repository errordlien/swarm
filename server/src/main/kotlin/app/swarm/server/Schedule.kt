package app.swarm.server

import app.swarm.core.Plan
import app.swarm.core.newId
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** How one go at a task went. */
@Serializable
data class Run(val at: Long, val outcome: Outcome, val text: String, val tokens: Long = 0) {
    @Serializable
    enum class Outcome { DONE, NOTHING, FAILED }
}

/** Something the assistant does by itself, at set times. */
@Serializable
data class Task(
    val id: String = newId().take(8),
    val title: String,
    val instructions: String,
    val plan: Plan,
    /** Sites it may use the browser on, with nobody watching. */
    val sites: List<String> = emptyList(),
    val nextAt: Long? = null,
    val paused: Boolean = false,
    /** It was going when this was saved. If the server stopped then, it never finished. */
    val running: Boolean = false,
    /** In a row. */
    val failures: Int = 0,
    /** Newest first. */
    val runs: List<Run> = emptyList(),
) {
    val over: Boolean get() = nextAt == null && !running && !paused
}

fun today(at: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
