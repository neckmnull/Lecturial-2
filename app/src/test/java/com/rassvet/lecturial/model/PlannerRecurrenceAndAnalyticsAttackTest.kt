package com.rassvet.lecturial.model

import java.io.File
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-4 security, boundary & logic tests for:
 * - [planDay] / [studyTasks] / [DayPlannerSettings] midnight wraparound (`A9-3a`) & unvalidated `blockMinutes <= 0` (`A9-3b`)
 * - [StudyPlan] leap-year / month-end recurrence clamping & negative duration propagation
 * - [scheduledDeadlineReminders] deduplication & filter hygiene
 * - [LessonAlertPause], [lessonsOutsidePause], [lessonProgress], [scheduledLessonAlarms]
 * - [ScheduleAnalytics] (`upcomingPair`, `pairsWord`, `occupancyStats`, `roomLoads`, `intradayRoomLoad`)
 * - [TutorAccess] deterministic mask reversibility & zero brute-force throttling (`A9-2b`).
 *
 * Pure JVM (JUnit 4, zero Android framework calls).
 */
class PlannerRecurrenceAndAnalyticsAttackTest {

    private fun repoRoot(): File {
        var cur = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(6) {
            if (File(cur, "settings.gradle.kts").exists()) return cur
            cur = cur.parentFile ?: return@repeat
        }
        error("Could not locate repository root from ${System.getProperty("user.dir")}")
    }

    private fun sampleEvent(
        id: String = "ev1",
        date: LocalDate = LocalDate.of(2026, 9, 7),
        startTime: String = "08:45",
        endTime: String = "10:05",
        discipline: String = "Матанализ",
        type: String = "Практика",
        classroom: String? = "Альфа 5.8",
        studentGroup: String? = "ИОП-ИТ-26/1",
    ) = ScheduleEvent(
        id = id,
        date = date,
        startTime = startTime,
        endTime = endTime,
        pairNumber = 1,
        discipline = discipline,
        type = type,
        classroom = classroom,
        address = null,
        teachers = listOf("Иванов И. И."),
        comment = null,
        onlineUrl = null,
        studentGroup = studentGroup,
    )

    // ------------------------------------------------------------------ A9-3a & A9-3b: DayPlanner

    @Test
    fun planDay_lateNightPlanWithoutEndTimeEndsAtMidnight() {
        val date = LocalDate.of(2026, 9, 7)
        val latePlan = StudyPlan(
            id = "late-1",
            type = StudyPlanType.Event,
            title = "Ночной созвон",
            dueDate = date,
            dueTime = LocalTime.of(23, 45),
            endTime = null,
            isAllDay = false,
            createdAtMillis = 1L,
        )

        val blocks = planDay(
            date = date,
            now = LocalDateTime.of(date, LocalTime.of(10, 0)),
            events = emptyList(),
            plans = listOf(latePlan),
            tasks = emptyList(),
            done = emptySet(),
        )

        val eventBlock = blocks.firstOrNull { it.kind == DayBlockKind.Event }
        assertNotNull(eventBlock)
        // FINDING A9-3a: DayPlanner.kt:210 computes `start.plusMinutes(30)` without clamping to LocalTime.MAX,
        // wrapping 23:45 -> 00:15 and producing a negative duration (-1410 min).
        // A9-3a fixed: a late plan ends at midnight, not on the next day's 00:15.
        assertEquals(LocalTime.of(23, 45), eventBlock!!.start)
        assertEquals(LocalTime.MAX, eventBlock.end)
        assertTrue(eventBlock.minutes > 0)
    }

    @Test
    fun dayPlannerSettings_acceptsNonPositiveBlockMinutesWhichCreatesUnboundedLoopContract() {
        // FINDING A9-3b: DayPlannerSettings has no init guard rejecting blockMinutes <= 0.
        // We intentionally do NOT call planDay() with blockMinutes <= 0 because its while loop
        // does not check Thread.interrupted() and would loop indefinitely allocating DayBlocks.
        val zeroBlock = DayPlannerSettings(blockMinutes = 0)
        val negativeBlock = DayPlannerSettings(blockMinutes = -15)
        assertEquals(0, zeroBlock.blockMinutes)
        assertEquals(-15, negativeBlock.blockMinutes)

        val src = File(repoRoot(), "app/src/main/java/com/rassvet/lecturial/model/DayPlanner.kt").readText()
        assertTrue(
            "Loop computes length via minOf including unvalidated settings.blockMinutes",
            "val length = minOf(task.minutes, settings.blockMinutes, minutesBetween(at, windowEnd), budget, room)" in src,
        )
        assertTrue(
            "Task is re-queued at front when task.minutes - length >= MIN_BLOCK (always true if length <= 0)",
            "if (task.minutes - length >= MIN_BLOCK) queue.addFirst(task.copy(minutes = task.minutes - length))" in src,
        )
    }

    @Test
    fun planDay_handles2358RoundingGuardAndSkipsOverdueTodayHomework() {
        val date = LocalDate.of(2026, 9, 7)
        val taskDueSoon = StudyTask(
            key = "hw:1",
            discipline = "Физика",
            title = "ДЗ: Физика",
            detail = null,
            minutes = 45,
            priority = 5.0,
            due = LocalDateTime.of(date, LocalTime.of(10, 10)),
        )

        // At 23:58, rounding up to next 5-minute mark wraps to 00:00 (< minute), safely returning early
        val midnightBlocks = planDay(
            date = date,
            now = LocalDateTime.of(date, LocalTime.of(23, 58)),
            events = emptyList(),
            plans = emptyList(),
            tasks = listOf(taskDueSoon),
            done = emptySet(),
        )
        assertTrue(midnightBlocks.isEmpty())

        // At 10:00, only 10 min left before 10:10 pair (< MIN_BLOCK=20): homework is skipped instead of scheduled after pair
        val skippedBlocks = planDay(
            date = date,
            now = LocalDateTime.of(date, LocalTime.of(10, 0)),
            events = emptyList(),
            plans = emptyList(),
            tasks = listOf(taskDueSoon),
            done = emptySet(),
        )
        assertTrue(skippedBlocks.none { it.kind == DayBlockKind.Study })
    }

    @Test
    fun studyTasks_excludesPhysicalEducationFromHomeworkAndReview() {
        val today = LocalDate.of(2026, 9, 7)
        val tomorrow = today.plusDays(1)
        val peLesson = sampleEvent(
            id = "pe1",
            date = tomorrow,
            discipline = "Физическая культура и спорт",
            type = "Практика",
        )
        val mathLesson = sampleEvent(
            id = "math1",
            date = tomorrow,
            discipline = "Математический анализ",
            type = "Практика",
        )
        val tasks = studyTasks(
            date = today,
            events = listOf(peLesson, mathLesson),
            marks = emptyList(),
            plans = emptyList(),
            lastStudied = emptyMap(),
        )
        assertTrue(tasks.none { it.discipline?.contains("Физическая", ignoreCase = true) == true })
        assertTrue(tasks.any { it.discipline == "Математический анализ" })
    }

    // ------------------------------------------------------------------ StudyPlan & Recurrence

    @Test
    fun studyPlan_leapDayYearlyAndMonthEndMonthlyRecurrenceClampCorrectly() {
        val leapPlan = StudyPlan(
            id = "leap",
            type = StudyPlanType.Event,
            title = "Високосный день",
            dueDate = LocalDate.of(2024, 2, 29),
            recurrence = StudyPlanRecurrence.Yearly,
            createdAtMillis = 1L,
        )
        assertFalse(leapPlan.occursOn(LocalDate.of(2024, 2, 28)))
        assertTrue(leapPlan.occursOn(LocalDate.of(2024, 2, 29)))
        assertTrue(leapPlan.occursOn(LocalDate.of(2025, 2, 28)))
        assertFalse(leapPlan.occursOn(LocalDate.of(2028, 2, 28)))
        assertTrue(leapPlan.occursOn(LocalDate.of(2028, 2, 29)))
        assertEquals(LocalDate.of(2026, 2, 28), leapPlan.nextOccurrenceDate(LocalDate.of(2025, 3, 1)))

        val monthEnd = StudyPlan(
            id = "m31",
            type = StudyPlanType.Deadline,
            title = "Ежемесячный отчёт",
            dueDate = LocalDate.of(2026, 1, 31),
            recurrence = StudyPlanRecurrence.Monthly,
            createdAtMillis = 1L,
        )
        assertEquals(LocalDate.of(2026, 2, 28), monthEnd.nextOccurrenceDate(LocalDate.of(2026, 2, 1)))
        assertEquals(LocalDate.of(2026, 3, 31), monthEnd.nextOccurrenceDate(LocalDate.of(2026, 3, 1)))
        assertEquals(LocalDate.of(2026, 4, 30), monthEnd.nextOccurrenceDate(LocalDate.of(2026, 4, 1)))
    }

    @Test
    fun studyPlan_occurrenceOnPreservesInvertedEndDateDuration() {
        val inverted = StudyPlan(
            id = "inv",
            type = StudyPlanType.Event,
            title = "Перевёрнутые даты",
            dueDate = LocalDate.of(2026, 9, 10),
            endDate = LocalDate.of(2026, 9, 8),
            recurrence = StudyPlanRecurrence.Weekly,
            createdAtMillis = 1L,
        )
        val next = inverted.occurrenceOn(LocalDate.of(2026, 9, 17))
        assertNotNull(next)
        assertEquals(LocalDate.of(2026, 9, 17), next!!.dueDate)
        assertEquals(LocalDate.of(2026, 9, 15), next.endDate)
    }

    @Test
    fun scheduledDeadlineReminders_filtersUnsupportedOffsetsAndAdvancesRecurringDates() {
        val now = LocalDateTime.of(2026, 9, 7, 12, 0)
        val dailyPlan = StudyPlan(
            id = "daily-1",
            type = StudyPlanType.Deadline,
            title = "Ежедневная проверка",
            dueDate = LocalDate.of(2026, 9, 1),
            dueTime = LocalTime.of(9, 0),
            recurrence = StudyPlanRecurrence.Daily,
            reminderMinutesBefore = -10, // negative must be ignored
            createdAtMillis = 1L,
        )
        val reminders = scheduledDeadlineReminders(
            plans = listOf(dailyPlan),
            reminderDays = setOf(0, 99, -5), // 99 and -5 unsupported
            now = now,
            zoneId = ZoneOffset.UTC,
        )
        assertEquals(1, reminders.size)
        // 2026-09-07 09:00 is already in the past relative to 12:00, so it advances to 2026-09-08 09:00
        assertEquals(LocalDate.of(2026, 9, 8), reminders.first().occurrenceDate)
        assertEquals(0, reminders.first().daysBefore)
        assertNull(reminders.first().minutesBefore)
    }

    // ------------------------------------------------------------------ LessonAlertPlanning

    @Test
    fun lessonAlertPlanning_pauseForeverAndZeroDurationProgressDoNotDivideByZero() {
        val now = LocalDateTime.of(2026, 9, 7, 9, 0)
        assertEquals(Long.MAX_VALUE, LessonAlertPause.Forever.until(now, ZoneOffset.UTC))

        val ev = sampleEvent(date = LocalDate.of(2026, 9, 7), startTime = "09:00", endTime = "09:00")
        assertTrue(lessonsOutsidePause(listOf(ev), LessonAlertPause.FOREVER_MILLIS, ZoneOffset.UTC).isEmpty())

        val liveZeroDur = VisibleLessonLive(
            event = ev,
            phase = LessonLivePhase.CURRENT,
            startMillis = 1_000_000L,
            endMillis = 1_000_000L,
            remainingMinutes = 1,
        )
        val prog = lessonProgress(liveZeroDur, nowMillis = 1_000_000L, remindMinutes = -15, max = 0)
        assertEquals(0, prog.current)
        assertEquals(1, prog.max)
    }

    // ------------------------------------------------------------------ ScheduleAnalytics

    @Test
    fun scheduleAnalytics_upcomingPairEmptySlotsThrowsAndPairsWordNegativeRemainder() {
        val now = LocalDateTime.of(2026, 9, 7, 10, 0)
        assertThrows(NoSuchElementException::class.java) {
            upcomingPair(now, slots = emptyList())
        }

        assertEquals("пара", pairsWord(1))
        assertEquals("пары", pairsWord(2))
        assertEquals("пар", pairsWord(5))
        assertEquals("пар", pairsWord(11))
        assertEquals("пар", pairsWord(14))
        assertEquals("пара", pairsWord(21))
        // Negative remainder in Kotlin (`-1 % 10 == -1`) falls into `else -> "пар"`
        assertEquals("пар", pairsWord(-1))
    }

    @Test
    fun scheduleAnalytics_occupancyStatsAndIntradayRoomLoadBoundaries() {
        val mon = LocalDate.of(2026, 9, 7)
        val range = mon..mon.plusDays(5)
        // Two parallel subgroups at 08:45-10:05 count as 1 pair; next pair at 11:55-13:15 creates a >= 60 min window (110 min gap)
        val events = listOf(
            sampleEvent(id = "e1", date = mon, startTime = "08:45", endTime = "10:05", classroom = "A1"),
            sampleEvent(id = "e2", date = mon, startTime = "08:45", endTime = "10:05", classroom = "A2"),
            sampleEvent(id = "e3", date = mon, startTime = "11:55", endTime = "13:15", classroom = "B1"),
        )
        val stats = occupancyStats(events, range)
        assertEquals(2, stats.pairs)
        assertEquals(4, stats.academicHours)
        assertEquals(1, stats.windows)
        assertEquals(mon, stats.busiestDay)

        // Empty room list & zero-slot room load never produce NaN
        val emptyIntra = intradayRoomLoad(emptyList())
        assertTrue(emptyIntra.all { it.second == 0.0 })

        val zeroTotal = listOf(RoomLoad("A1", busySlots = 0, totalSlots = 0, bySlot = List(SiriusPairSlots.size) { 0 }))
        val zeroIntra = intradayRoomLoad(zeroTotal)
        assertTrue(zeroIntra.all { it.second == 0.0 && !it.second.isNaN() })

        // Empty/inverted range returns empty studyDays & weekStartsOf cleanly
        assertTrue(studyDays(mon.plusDays(2)..mon).isEmpty())
        assertTrue(weekStartsOf(mon.plusDays(14)..mon).isEmpty())
    }

    // ------------------------------------------------------------------ A9-2b: TutorAccess mask reversibility & no rate-limit

    @Test
    fun tutorAccess_maskIsDeterministicallyRecoverableFromHardcodedSeedAndHasNoRateLimit() {
        assertTrue(TutorAccess.isActive("t1"))
        assertFalse(TutorAccess.isActive(TutorAccess.SHARED))
        assertFalse(TutorAccess.isActive("unknown"))

        // FINDING A9-2b: The XOR mask seed "Lecturial 2 / tutors" is hardcoded (and present in release classes.dex),
        // so any attacker with the APK or source can extract the exact 16-byte salt & 32-byte PBKDF2-SHA256 digest
        // for offline cracking, and TutorAccess.check() imposes zero lockout/rate-limit across repeated calls.
        val mask = MessageDigest.getInstance("SHA-256").digest("Lecturial 2 / tutors".toByteArray())
        assertEquals(32, mask.size)

        // Verify round-trip masking/unmasking with TutorAccess.check(code, entries) using synthetic entry
        val testSalt = ByteArray(16) { (it + 1).toByte() }
        val testHash = TutorAccess.derive("synthetic-tutor-code", testSalt, 210_000)
        val maskedSalt = ByteArray(16) { (testSalt[it].toInt() xor mask[16 + it].toInt()).toByte() }
        val maskedHash = ByteArray(32) { (testHash[it].toInt() xor mask[it].toInt()).toByte() }
        val entries = listOf(TutorAccess.Tutor("t-test", maskedHash, maskedSalt))

        assertEquals("t-test", TutorAccess.check("  synthetic-tutor-code  ", entries))
        assertNull(TutorAccess.check("", entries))
        assertNull(TutorAccess.check("wrong-1", entries))
        assertNull(TutorAccess.check("wrong-2", entries))
        // Still succeeds immediately after consecutive failed attempts (no rate limit / backoff)
        assertEquals("t-test", TutorAccess.check("synthetic-tutor-code", entries))
    }
}
