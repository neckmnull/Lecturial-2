package com.rassvet.lecturial.model

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs

/** A lesson as a tutor's change watch remembers it. */
data class LessonStamp(
    val date: LocalDate,
    val start: String,
    val end: String,
    val discipline: String,
    val type: String,
    val room: String,
    val teachers: String,
) {
    fun startsAt(): LocalDateTime? = parseEventMinutes(start)?.takeIf { it in 0 until 24 * 60 }
        ?.let { date.atTime(it / 60, it % 60) }
}

fun ScheduleEvent.stamp() = LessonStamp(
    date = date,
    start = startTime.clean(),
    end = endTime.clean(),
    discipline = discipline.clean(),
    type = type.clean(),
    room = classroom?.clean().orEmpty(),
    teachers = teachers.map { it.clean() }.filter(String::isNotEmpty).sorted().joinToString(", "),
)

// Saved snapshots can't hold tabs or line breaks: a lesson must compare equal after a save and load.
private fun String.clean() = trim().replace(Regex("""\s+"""), " ")

/** One change: [before] null is a new lesson, [after] null a cancelled one, both a moved or changed one. */
data class ScheduleChange(val before: LessonStamp?, val after: LessonStamp?)

/**
 * What changed from [before] to [after]. A lesson of the same day, time and subject that got
 * another room or teacher is one change, and so is a lesson of the same subject and type that
 * moved (to the nearest such new lesson); anything else is added or cancelled.
 */
fun scheduleChanges(before: Collection<LessonStamp>, after: Collection<LessonStamp>): List<ScheduleChange> {
    val removed = (before.toSet() - after.toSet()).sortedWith(compareBy({ it.date }, { it.start })).toMutableList()
    val added = (after.toSet() - before.toSet()).sortedWith(compareBy({ it.date }, { it.start })).toMutableList()
    val changes = mutableListOf<ScheduleChange>()
    fun pair(matches: (LessonStamp, LessonStamp) -> Boolean) {
        removed.toList().forEach { old ->
            val new = added.filter { matches(old, it) }.minByOrNull { abs(ChronoUnit.DAYS.between(old.date, it.date)) }
                ?: return@forEach
            changes += ScheduleChange(old, new)
            removed -= old
            added -= new
        }
    }
    pair { a, b -> a.date == b.date && a.start == b.start && a.discipline == b.discipline }
    pair { a, b -> a.discipline == b.discipline && a.type == b.type }
    removed.forEach { changes += ScheduleChange(it, null) }
    added.forEach { changes += ScheduleChange(null, it) }
    return changes.sortedWith(compareBy({ (it.after ?: it.before)!!.date }, { (it.after ?: it.before)!!.start }))
}

/** What the watch tells after a new look at a group, and the snapshot it keeps. */
data class WatchStep(val changes: List<ScheduleChange>, val keep: Set<LessonStamp>)

/**
 * A new look ([fresh]) against the snapshot ([saved]: the last day it covers and its lessons), at
 * [now]. Only lessons still ahead count, and only weeks where both looks have some are compared:
 * the first look, a week coming into view and a newly published week are taken in silently.
 *
 * shortcut: the site answers a broken page with an empty week, which looks the same as a whole week
 * cancelled; such a week keeps its old lessons and tells nothing until they pass.
 */
fun watchStep(saved: Pair<LocalDate, Set<LessonStamp>>?, fresh: Set<LessonStamp>, now: LocalDateTime): WatchStep {
    val ahead = fresh.filterTo(linkedSetOf()) { it.startsAt()?.isAfter(now) == true }
    if (saved == null) return WatchStep(emptyList(), ahead)
    val (savedUntil, savedStamps) = saved
    fun LessonStamp.week(): LocalDate = date.with(DayOfWeek.MONDAY)
    val old = savedStamps.filter { it.startsAt()?.isAfter(now) == true }
    val newInRange = ahead.filter { !it.date.isAfter(savedUntil) }
    val newWeeks = newInRange.mapTo(hashSetOf()) { it.week() }
    val compared = old.mapTo(hashSetOf()) { it.week() } intersect newWeeks
    val changes = scheduleChanges(old.filter { it.week() in compared }, newInRange.filter { it.week() in compared })
    return WatchStep(changes, ahead + old.filter { it.week() !in newWeeks })
}

private val ru = Locale.forLanguageTag("ru")
private val dayFormatter = DateTimeFormatter.ofPattern("EE d MMM", ru)

private fun LessonStamp.whenText() = "${date.format(dayFormatter)} $start"

/** One line of the notification. */
fun ScheduleChange.describe(): String {
    val old = before
    val new = after
    return when {
        old == null && new != null -> "Новая пара: ${new.discipline}, ${new.whenText()}${new.room.let { if (it.isEmpty()) "" else ", $it" }}"
        new == null && old != null -> "Отменена: ${old.discipline}, ${old.whenText()}"
        old != null && new != null && (old.date != new.date || old.start != new.start) ->
            "Перенос: ${new.discipline}, ${old.whenText()} → ${new.whenText()}"
        old != null && new != null && old.room != new.room ->
            "Аудитория: ${new.discipline}, ${new.whenText()} — ${old.room.ifEmpty { "—" }} → ${new.room.ifEmpty { "—" }}"
        old != null && new != null && old.teachers != new.teachers ->
            "Преподаватель: ${new.discipline}, ${new.whenText()} — ${new.teachers.ifEmpty { "не указан" }}"
        new != null -> "Изменена пара: ${new.discipline}, ${new.whenText()}"
        else -> ""
    }
}

/** The watch's snapshot as text: the last day it covers, then one lesson per line. */
fun encodeStamps(until: LocalDate, stamps: Collection<LessonStamp>): String = buildString {
    appendLine(until.toString())
    stamps.forEach { stamp ->
        appendLine(
            listOf(stamp.date.toString(), stamp.start, stamp.end, stamp.discipline, stamp.type, stamp.room, stamp.teachers)
                .joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ') },
        )
    }
}

/** Null when [text] isn't a snapshot (missing, cut off or from an older format). */
fun decodeStamps(text: String): Pair<LocalDate, Set<LessonStamp>>? = runCatching {
    val lines = text.lines().filter(String::isNotEmpty)
    val until = LocalDate.parse(lines.first())
    until to lines.drop(1).map { line ->
        val parts = line.split('\t')
        require(parts.size == 7)
        LessonStamp(LocalDate.parse(parts[0]), parts[1], parts[2], parts[3], parts[4], parts[5], parts[6])
    }.toSet()
}.getOrNull()
