package com.rassvet.lecturial.model

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/** One pair of the Sirius timetable grid. */
data class PairSlot(val number: Int, val start: LocalTime, val end: LocalTime) {
    val label: String get() = "$number пара · ${start.format(TimeFormat)}–${end.format(TimeFormat)}"
}

private val TimeFormat = java.time.format.DateTimeFormatter.ofPattern("HH:mm")

/** Pair times used by the Sirius schedule. */
val SiriusPairSlots: List<PairSlot> = listOf(
    PairSlot(1, LocalTime.of(8, 45), LocalTime.of(10, 5)),
    PairSlot(2, LocalTime.of(10, 20), LocalTime.of(11, 40)),
    PairSlot(3, LocalTime.of(11, 55), LocalTime.of(13, 15)),
    PairSlot(4, LocalTime.of(13, 30), LocalTime.of(14, 50)),
    PairSlot(5, LocalTime.of(15, 5), LocalTime.of(16, 25)),
    PairSlot(6, LocalTime.of(16, 40), LocalTime.of(18, 0)),
    PairSlot(7, LocalTime.of(18, 15), LocalTime.of(19, 35)),
)

/** Monday–Saturday: the days classes can be scheduled. */
fun studyDays(range: ClosedRange<LocalDate>): List<LocalDate> =
    generateSequence(range.start) { it.plusDays(1) }
        .takeWhile { !it.isAfter(range.endInclusive) }
        .filter { it.dayOfWeek != DayOfWeek.SUNDAY }
        .toList()

enum class AnalyticsPeriod(val title: String) {
    Week("Неделя"),
    Month("Месяц"),
    Semester("Семестр");

    /**
     * The period containing [today]. Autumn semester: 1 Sep – 31 Jan (session included),
     * spring: 1 Feb – 30 Jun; in summer the coming autumn semester is used.
     */
    fun range(today: LocalDate): ClosedRange<LocalDate> = when (this) {
        Week -> today.with(DayOfWeek.MONDAY).let { it..it.plusDays(6) }
        Month -> today.withDayOfMonth(1).let { it..it.plusMonths(1).minusDays(1) }
        Semester -> when (today.month) {
            java.time.Month.FEBRUARY, java.time.Month.MARCH, java.time.Month.APRIL, java.time.Month.MAY, java.time.Month.JUNE ->
                LocalDate.of(today.year, 2, 1)..LocalDate.of(today.year, 6, 30)
            java.time.Month.JANUARY -> LocalDate.of(today.year - 1, 9, 1)..LocalDate.of(today.year, 1, 31)
            else -> LocalDate.of(today.year, 9, 1)..LocalDate.of(today.year + 1, 1, 31)
        }
    }
}

/** Mondays of every week that touches [range]. */
fun weekStartsOf(range: ClosedRange<LocalDate>): List<LocalDate> =
    generateSequence(range.start.with(DayOfWeek.MONDAY)) { it.plusWeeks(1) }
        .takeWhile { !it.isAfter(range.endInclusive) }
        .toList()

private fun ScheduleEvent.timeRange(): Pair<LocalTime, LocalTime>? {
    val start = parseEventMinutes(startTime) ?: return null
    val end = parseEventMinutes(endTime) ?: return null
    if (end <= start || start < 0 || end > 24 * 60) return null
    return LocalTime.of(start / 60, start % 60) to (if (end == 24 * 60) LocalTime.MAX else LocalTime.of(end / 60, end % 60))
}

private fun ScheduleEvent.overlaps(date: LocalDate, slot: PairSlot): Boolean {
    if (this.date != date) return false
    val (start, end) = timeRange() ?: return false
    return start < slot.end && end > slot.start
}

/** Whether any of [events] on [date] overlaps [slot]. */
fun isBusy(events: List<ScheduleEvent>, date: LocalDate, slot: PairSlot): Boolean = events.any { it.overlaps(date, slot) }

/**
 * Lessons of [events] on [date] overlapping [slot], earliest first; a lesson listed once per
 * group in a teacher's schedule is kept once.
 */
fun lessonsIn(events: List<ScheduleEvent>, date: LocalDate, slot: PairSlot): List<ScheduleEvent> =
    events.filter { it.overlaps(date, slot) }
        .sortedBy { it.startTime }
        .distinctBy { Triple(it.startTime, it.endTime, it.discipline) }

// ---------------------------------------------------------------------------------------
// Common free time (teachers or groups)

data class SlotAvailability(
    val date: LocalDate,
    val slot: PairSlot,
    /** Labels of participants who have a lesson in this slot. */
    val busy: List<String>,
) {
    val isFreeForAll: Boolean get() = busy.isEmpty()
}

/**
 * Every study-day pair in [range] with who is busy in it. [schedules] maps a participant
 * label to that participant's lessons.
 */
fun slotAvailability(
    schedules: Map<String, List<ScheduleEvent>>,
    range: ClosedRange<LocalDate>,
    slots: List<PairSlot> = SiriusPairSlots,
): List<SlotAvailability> = studyDays(range).flatMap { date ->
    slots.map { slot ->
        SlotAvailability(date, slot, schedules.filter { (_, events) -> isBusy(events, date, slot) }.keys.toList())
    }
}

/**
 * The best meeting slots: free for everyone first, then those with the fewest busy people.
 * Mid-day pairs (2–5) on weekdays come before early, late and Saturday slots; past slots
 * (before [now]) are skipped.
 */
fun recommendMeetingSlots(
    availability: List<SlotAvailability>,
    now: java.time.LocalDateTime,
    limit: Int = 5,
): List<SlotAvailability> = availability
    .filter { it.date.atTime(it.slot.start).isAfter(now) }
    .sortedWith(
        compareBy<SlotAvailability> { it.busy.size }
            .thenBy { if (it.date.dayOfWeek == DayOfWeek.SATURDAY) 1 else 0 }
            .thenBy { if (it.slot.number in 2..5) 0 else 1 }
            .thenBy { it.date }
            .thenBy { it.slot.number },
    )
    .take(limit)

// ---------------------------------------------------------------------------------------
// Occupancy of a teacher or a group

data class OccupancyStats(
    /** Distinct time slots with lessons (parallel subgroups count once). */
    val pairs: Int,
    /** Academic hours: two per pair. */
    val academicHours: Int,
    val busyMinutes: Int,
    val studyDays: Int,
    val activeDays: Int,
    val maxPairsInDay: Int,
    val busiestDay: LocalDate?,
    val pairsByWeekday: Map<DayOfWeek, Int>,
    val pairsByType: Map<String, Int>,
    /** Free gaps of at least one pair between lessons on the same day. */
    val windows: Int,
) {
    val averagePerActiveDay: Double get() = if (activeDays == 0) 0.0 else pairs.toDouble() / activeDays
}

fun occupancyStats(events: List<ScheduleEvent>, range: ClosedRange<LocalDate>): OccupancyStats {
    val inRange = events.filter { it.date in range }
    // One entry per (date, start, end): parallel subgroups and duplicated groups count once.
    val lessons = inRange
        .mapNotNull { event -> event.timeRange()?.let { Triple(event.date, it, event) } }
        .distinctBy { (date, time, _) -> date to time }
    val byDay = lessons.groupBy { it.first }
    val busiest = byDay.maxByOrNull { it.value.size }
    val windows = byDay.values.sumOf { day ->
        day.sortedBy { it.second.first }.zipWithNext().count { (a, b) ->
            ChronoUnit.MINUTES.between(a.second.second, b.second.first) >= 60
        }
    }
    return OccupancyStats(
        pairs = lessons.size,
        academicHours = lessons.size * 2,
        busyMinutes = lessons.sumOf { (_, time, _) -> ChronoUnit.MINUTES.between(time.first, time.second).toInt() },
        studyDays = studyDays(range).size,
        activeDays = byDay.size,
        maxPairsInDay = busiest?.value?.size ?: 0,
        busiestDay = busiest?.key,
        pairsByWeekday = DayOfWeek.entries.filter { it != DayOfWeek.SUNDAY }
            .associateWith { day -> lessons.count { it.first.dayOfWeek == day } },
        pairsByType = lessons.groupingBy { it.third.type.ifBlank { "Другое" } }.eachCount()
            .entries.sortedByDescending { it.value }.associate { it.key to it.value },
        windows = windows,
    )
}

// ---------------------------------------------------------------------------------------
// Classroom load

data class RoomLoad(
    val room: String,
    /** Pair slots (study days × grid) with at least one lesson. */
    val busySlots: Int,
    val totalSlots: Int,
    /** Busy pair count for each slot of the grid, index = slot number - 1. */
    val bySlot: List<Int>,
) {
    val utilization: Double get() = if (totalSlots == 0) 0.0 else busySlots.toDouble() / totalSlots
}

/** Load of every room over [range], busiest first. */
fun roomLoads(
    schedules: Map<String, List<ScheduleEvent>>,
    range: ClosedRange<LocalDate>,
    slots: List<PairSlot> = SiriusPairSlots,
): List<RoomLoad> {
    val days = studyDays(range)
    return schedules.map { (room, events) ->
        val inRange = events.filter { it.date in range }
        val bySlot = slots.map { slot -> days.count { date -> isBusy(inRange, date, slot) } }
        RoomLoad(room, bySlot.sum(), days.size * slots.size, bySlot)
    }.sortedWith(compareByDescending<RoomLoad> { it.utilization }.thenBy { it.room })
}

/** Share of rooms busy in each pair of the day, averaged over [range]. */
fun intradayRoomLoad(loads: List<RoomLoad>, slots: List<PairSlot> = SiriusPairSlots): List<Pair<PairSlot, Double>> {
    if (loads.isEmpty()) return slots.map { it to 0.0 }
    val daysPerSlot = loads.first().totalSlots / slots.size.coerceAtLeast(1)
    return slots.mapIndexed { index, slot ->
        val busy = loads.sumOf { it.bySlot.getOrElse(index) { 0 } }
        slot to if (daysPerSlot == 0) 0.0 else busy.toDouble() / (daysPerSlot * loads.size)
    }
}

/** A room with nothing on in a pair; [freeUntil] is when its next lesson that day starts. */
data class FreeRoom(val room: String, val freeUntil: LocalTime?)

/** Rooms with no lesson overlapping [slot] on [date], and until when each stays free. */
fun freeRooms(schedules: Map<String, List<ScheduleEvent>>, date: LocalDate, slot: PairSlot): List<FreeRoom> =
    schedules.mapNotNull { (room, events) ->
        if (isBusy(events, date, slot)) return@mapNotNull null
        val next = events.asSequence()
            .filter { it.date == date }
            .mapNotNull { it.timeRange()?.first }
            .filter { it >= slot.end }
            .minOrNull()
        FreeRoom(room, next)
    }

/**
 * The pair to look up first: the current or next one today, or else the first pair of the
 * next study day.
 */
fun upcomingPair(now: LocalDateTime, slots: List<PairSlot> = SiriusPairSlots): Pair<LocalDate, PairSlot> {
    val today = now.toLocalDate()
    if (today.dayOfWeek != DayOfWeek.SUNDAY) {
        slots.firstOrNull { it.end > now.toLocalTime() }?.let { return today to it }
    }
    val next = today.plusDays(1).let { if (it.dayOfWeek == DayOfWeek.SUNDAY) it.plusDays(1) else it }
    return next to slots.first()
}

// ---------------------------------------------------------------------------------------
// A tutor's groups

/** What a group has on: the lessons running [now] ([running]), or else its next ones. */
data class GroupNow(val running: Boolean, val lessons: List<ScheduleEvent>)

/**
 * Where a group is at [now]: the lessons running then, or else the next ones in [events]
 * (parallel subgroups all listed, each in its own room); null when nothing is left.
 */
fun groupNowOrNext(events: List<ScheduleEvent>, now: LocalDateTime): GroupNow? {
    val timed = events.mapNotNull { event ->
        event.timeRange()?.let { (start, end) -> Triple(event, event.date.atTime(start), event.date.atTime(end)) }
    }
    // The same lesson listed twice (a site duplicate) shows once; subgroups differ by room or teacher.
    fun List<Triple<ScheduleEvent, LocalDateTime, LocalDateTime>>.lessons() =
        map { it.first }.distinctBy { listOf(it.startTime, it.discipline, it.classroom, it.teachers) }.sortedBy { it.classroom }
    val running = timed.filter { (_, start, end) -> !start.isAfter(now) && end.isAfter(now) }
    if (running.isNotEmpty()) return GroupNow(running = true, lessons = running.lessons())
    val next = timed.map { it.second }.filter { it.isAfter(now) }.minOrNull() ?: return null
    return GroupNow(running = false, lessons = timed.filter { it.second == next }.lessons())
}

/** A group's study day: pairs (parallel subgroups once), from when till when, windows between. */
data class DayLoad(val date: LocalDate, val pairs: Int, val start: LocalTime?, val end: LocalTime?, val windows: Int)

/** [DayLoad] of every day of [days], counted like [occupancyStats]: a window is a gap of an hour or more. */
fun dayLoads(events: List<ScheduleEvent>, days: List<LocalDate>): List<DayLoad> {
    val byDay = events.groupBy { it.date }
    return days.map { date ->
        val times = byDay[date].orEmpty().mapNotNull { it.timeRange() }.distinct().sortedBy { it.first }
        DayLoad(
            date = date,
            pairs = times.size,
            start = times.firstOrNull()?.first,
            end = times.maxOfOrNull { it.second },
            windows = times.zipWithNext().count { (a, b) -> ChronoUnit.MINUTES.between(a.second, b.first) >= 60 },
        )
    }
}

/** Specialist-degree ("специалитет") groups are the ИОП-ИТ ones, e.g. "ИОП-ИТ-26/1". */
fun isSpecialistGroup(name: String): Boolean = name.trim().uppercase().startsWith("ИОП-ИТ")

// ---------------------------------------------------------------------------------------
// Course overview for a teacher

/** "Семенов Михаил Евгеньевич" → "Семенов М. Е."; anything else is returned trimmed. */
fun surnameWithInitials(fullName: String): String {
    val parts = fullName.trim().split(Whitespace).filter { it.isNotEmpty() }
    if (parts.size < 2) return fullName.trim()
    val initials = parts.drop(1).take(2).mapNotNull { part -> part.firstOrNull { it.isLetter() }?.uppercaseChar() }
    return (listOf(parts.first()) + initials.map { "$it." }).joinToString(" ")
}

/** Groups a lesson is for; a teacher's merged lecture lists several, comma-separated. */
fun ScheduleEvent.studentGroups(): List<String> =
    studentGroup?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

/** Distinct pairs per week (parallel subgroups count once), for every week in [range]. */
fun weeklyPairs(events: List<ScheduleEvent>, range: ClosedRange<LocalDate>): List<Pair<LocalDate, Int>> {
    val lessons = events.filter { it.date in range }.distinctBy { Triple(it.date, it.startTime, it.endTime) }
    val byWeek = lessons.groupingBy { it.date.with(DayOfWeek.MONDAY) }.eachCount()
    return weekStartsOf(range).map { it to (byWeek[it] ?: 0) }
}

/** Distinct pairs of [events] held for at least one of [courseGroups]. */
fun coursePairs(events: List<ScheduleEvent>, courseGroups: Collection<String>, range: ClosedRange<LocalDate>): Int {
    val course = courseGroups.map { it.trim().lowercase() }.toSet()
    return events.filter { it.date in range && it.studentGroups().any { group -> group.lowercase() in course } }
        .distinctBy { Triple(it.date, it.startTime, it.endTime) }
        .size
}

/** A discipline's pairs, and how many of them are for the course groups. */
data class DisciplineLoad(val discipline: String, val pairs: Int, val coursePairs: Int)

/** Where someone's pairs go: to which groups, in which disciplines, at which times. */
data class LoadBreakdown(
    /** Pairs with each course group, busiest first; a pair for several of them counts for each. */
    val byCourseGroup: List<Pair<String, Int>>,
    /** Pairs with none of the course groups. */
    val outsideCourse: Int,
    /** Pairs of each discipline, most first. */
    val byDiscipline: List<DisciplineLoad>,
    /** Pairs starting at each pair of the grid: "1 пара · 08:45" and so on. */
    val bySlot: List<Pair<PairSlot, Int>>,
    /** Pairs that start off the grid times. */
    val offGrid: Int,
)

/**
 * Splits the pairs of [events] within [range] by course group, discipline and start time.
 * As everywhere in the statistics, parallel subgroups and merged groups are one pair.
 */
fun loadBreakdown(
    events: List<ScheduleEvent>,
    courseGroups: Collection<String>,
    range: ClosedRange<LocalDate>,
    slots: List<PairSlot> = SiriusPairSlots,
): LoadBreakdown {
    val pairs = events.filter { it.date in range }
        .groupBy { Triple(it.date, it.startTime.trim(), it.endTime.trim()) }
        .values
        .map { lessons -> lessons to lessons.flatMap { it.studentGroups() }.map { it.lowercase() }.toSet() }
    val course = courseGroups.map { it.trim().lowercase() }.toSet()
    fun inCourse(groups: Set<String>) = groups.any { it in course }
    val bySlot = slots.map { slot ->
        val start = slot.start.hour * 60 + slot.start.minute
        slot to pairs.count { (lessons, _) -> parseEventMinutes(lessons.first().startTime) == start }
    }
    return LoadBreakdown(
        byCourseGroup = courseGroups
            .map { group -> group to pairs.count { (_, groups) -> group.trim().lowercase() in groups } }
            .filter { it.second > 0 }
            .sortedByDescending { it.second },
        outsideCourse = pairs.count { (_, groups) -> !inCourse(groups) },
        byDiscipline = pairs.groupBy { (lessons, _) -> lessons.first().discipline.trim() }
            .map { (discipline, list) -> DisciplineLoad(discipline, list.size, list.count { (_, groups) -> inCourse(groups) }) }
            .sortedWith(compareByDescending<DisciplineLoad> { it.pairs }.thenBy { it.discipline }),
        bySlot = bySlot,
        offGrid = pairs.size - bySlot.sumOf { it.second },
    )
}

/** Everyone teaching the course: teacher names found in the course groups' lessons. */
fun courseTeacherNames(groupLessons: List<ScheduleEvent>): List<String> =
    groupLessons.flatMap { it.teachers }
        .map { it.trim().replace(Whitespace, " ") }
        .filter { it.isNotEmpty() }
        .distinctBy { normalizePersonName(it) }
        .sortedWith(String.CASE_INSENSITIVE_ORDER)

/** Lowercase, "ё" → "е", single spaces: how names are compared between the site's lists. */
fun normalizePersonName(name: String): String =
    name.trim().lowercase().replace('ё', 'е').replace(Whitespace, " ")

private val Whitespace = Regex("""\s+""")

enum class LoadLevel(val title: String) { Low("низкая"), Medium("средняя"), High("высокая") }

/** Rough load level by pairs per week: a full-time rate is about ten pairs a week. */
fun loadLevel(pairsPerWeek: Double): LoadLevel = when {
    pairsPerWeek >= 10.0 -> LoadLevel.High
    pairsPerWeek >= 4.0 -> LoadLevel.Medium
    else -> LoadLevel.Low
}

/** "1 пара", "3 пары", "5 пар". */
fun pairsWord(count: Int): String {
    val n100 = count % 100
    val n10 = count % 10
    return when {
        n100 in 11..14 -> "пар"
        n10 == 1 -> "пара"
        n10 in 2..4 -> "пары"
        else -> "пар"
    }
}
