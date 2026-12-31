package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale

// The server saves plans too, so names and defaults here can't change.

@Serializable
enum class Repeat { ONCE, MINUTES, DAILY, WEEKLY, MONTHLY }

/** When something happens, by the clock on the person's wall. */
@Serializable
data class Plan(
    /** Like 2026-12-31T07:30. */
    val start: String,
    val repeat: Repeat = Repeat.ONCE,
    /** Every so many minutes, days, weeks or months. */
    val every: Int = 1,
    /** For weekly ones. None means the day it starts. */
    val days: Set<DayOfWeek> = emptySet(),
) {
    private val first: LocalDateTime get() = LocalDateTime.parse(start)

    /** What's wrong with it, or null. */
    fun problem(): String? = when {
        try { first; false } catch (_: DateTimeParseException) { true } -> "The start has to be a date and time, like 2026-12-31T07:30."
        first.year !in 2000..2200 -> "That start is too far away."
        repeat == Repeat.MINUTES && every < MIN_MINUTES -> "It can't run more often than every $MIN_MINUTES minutes."
        every !in 1..100_000 -> "\"every\" has to be a whole number from 1."
        else -> null
    }

    /** The first time after [after], or null if there's none. */
    fun next(after: Instant, zone: ZoneId): Instant? {
        val from = after.atZone(zone).toLocalDateTime()
        val begin = first
        fun at(time: LocalDateTime): Instant = ZonedDateTime.of(time, zone).toInstant()
        fun firstOf(times: Sequence<LocalDateTime>) = times.map(::at).firstOrNull { it > after }
        return when (repeat) {
            Repeat.ONCE -> at(begin).takeIf { it > after }
            // Real minutes, whatever the clocks do.
            Repeat.MINUTES -> at(begin).let { start ->
                if (start > after) start else start.plus((ChronoUnit.MINUTES.between(start, after) / every + 1) * every, ChronoUnit.MINUTES)
            }
            Repeat.DAILY -> {
                val done = maxOf(0, ChronoUnit.DAYS.between(begin, from) / every - 1)
                firstOf(generateSequence(done) { it + 1 }.map { begin.plusDays(it * every) })
            }
            Repeat.WEEKLY -> {
                val on = days.ifEmpty { setOf(begin.dayOfWeek) }
                val monday = begin.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                val done = maxOf(0, ChronoUnit.WEEKS.between(monday, from.toLocalDate()) / every - 1)
                firstOf(generateSequence(done) { it + 1 }.flatMap { week -> on.sorted().asSequence().map { monday.plusWeeks(week * every).plusDays(it.value - 1L).atTime(begin.toLocalTime()) } }.filter { it >= begin })
            }
            Repeat.MONTHLY -> {
                val done = maxOf(0, ChronoUnit.MONTHS.between(begin, from) / every - 1)
                firstOf(generateSequence(done) { it + 1 }.map { begin.plusMonths(it * every) })
            }
        }
    }

    /** Like "Every Monday and Friday at 7:30 am". */
    fun words(): String {
        val time = TIME.format(first).lowercase()
        val n = if (every == 1) "" else "$every "
        val s = if (every == 1) "" else "s"
        return when (repeat) {
            Repeat.ONCE -> "Once, on ${DAY.format(first)} at $time"
            Repeat.MINUTES -> if (every % 60 == 0) (if (every == 60) "Every hour" else "Every ${every / 60} hours") else "Every $every minutes"
            Repeat.DAILY -> "Every ${n}day$s at $time"
            Repeat.WEEKLY -> {
                val on = days.ifEmpty { setOf(first.dayOfWeek) }.sorted()
                val names = when {
                    on.size == 7 -> "day"
                    on == DayOfWeek.entries.take(5) -> "weekday"
                    else -> on.map { it.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH) }.let { if (it.size == 1) it[0] else it.dropLast(1).joinToString(", ") + " and " + it.last() }
                }
                if (every == 1) "Every $names at $time" else "Every $every weeks, on ${if (names == "day") "every day" else if (names == "weekday") "weekdays" else names}, at $time"
            }
            Repeat.MONTHLY -> "Every ${n}month$s on day ${first.dayOfMonth} at $time"
        }
    }

    companion object {
        const val MIN_MINUTES = 15
        private val TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
        private val DAY = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH)

        fun day(text: String): DayOfWeek? = DayOfWeek.entries.firstOrNull { text.trim().length >= 2 && it.name.startsWith(text.trim().uppercase()) }
    }
}

// Some models send numbers as text, and the other way round.
fun JsonObject.word(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }

/** The plan in a tool's arguments. Throws an [IllegalArgumentException] saying what's wrong with it. */
fun planIn(args: JsonObject): Plan {
    val start = args.word("start").orEmpty().replace(' ', 'T').take(16)
    val repeat = when (val r = args.word("repeat")?.lowercase()) {
        null, "once", "no", "none", "never" -> Repeat.ONCE
        else -> Repeat.entries.firstOrNull { it.name.equals(r, ignoreCase = true) } ?: throw IllegalArgumentException("\"repeat\" has to be once, minutes, daily, weekly or monthly.")
    }
    val days = args.word("days")?.split(',', ' ')?.filter { it.isNotBlank() }?.map { Plan.day(it) ?: throw IllegalArgumentException("\"$it\" isn't a day.") }.orEmpty()
    val every = args.word("every")?.let { it.toDoubleOrNull()?.toInt() ?: throw IllegalArgumentException("\"every\" has to be a number.") } ?: if (repeat == Repeat.MINUTES) 60 else 1
    return Plan(start, repeat, every, days.toSet())
}

/** What [planIn] reads, for a tool's schema. */
val PLAN_FIELDS: Array<Triple<String, String, String>> = arrayOf(
    Triple("start", "string", "The first time, on the person's clock, like 2026-12-31T07:30"),
    Triple("repeat?", "string", "once (the default), minutes, daily, weekly or monthly"),
    Triple("every?", "integer", "Every so many minutes (at least ${Plan.MIN_MINUTES}), days, weeks or months. 1 if left out."),
    Triple("days?", "string", "For weekly: which days, like MON,WED,FRI"),
)

private val MOMENT = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, h:mm a", Locale.ENGLISH)

fun moment(at: Long, zone: ZoneId): String = MOMENT.format(Instant.ofEpochMilli(at).atZone(zone)).replace("AM", "am").replace("PM", "pm")
