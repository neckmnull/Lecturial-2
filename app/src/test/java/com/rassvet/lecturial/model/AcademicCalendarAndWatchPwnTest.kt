package com.rassvet.lecturial.model

import com.rassvet.lecturial.data.devicecalendar.providerTimes
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-5 academic data-integrity, tutor-watch loop, and calendar-sync pwn tests:
 * - `A13-2a`: [encodeStamps] / [decodeStamps] / [watchStep] infinite 3-hour false-positive
 *   tutor notification loop when any Livewire field contains an interior `\t` or `\n`.
 * - `A13-1a`: [sameDisciplineName] & [lksMarkFor] prefix-without-boundary cross-subject spoofing.
 * - `A13-1b`: [fivePointGrade] & [assessmentHint] 100-point scale discontinuity (`10/100` -> `5.0` "Отлично").
 * - `A13-1c`: [parseLksJournal] string `"NaN"` silent coercion to `grade = 0`, `absent = false`.
 * - `A11-3c`: [planEntries] inverted all-day `end < start` vs verified timed midnight rollover defense.
 *
 * Pure JVM (zero Android framework stubs).
 */
class AcademicCalendarAndWatchPwnTest {

    private fun event(
        id: String = "e1",
        date: LocalDate = LocalDate.of(2026, 9, 10),
        start: String = "10:20",
        end: String = "11:40",
        discipline: String = "Математика",
        type: String = "Лекция",
        room: String? = "Альфа 5.8",
        teachers: List<String> = listOf("Иванов И. И."),
    ) = ScheduleEvent(
        id = id,
        date = date,
        startTime = start,
        endTime = end,
        pairNumber = 2,
        discipline = discipline,
        type = type,
        classroom = room,
        address = null,
        teachers = teachers,
        comment = null,
        onlineUrl = null,
    )

    // ------------------------------------------------------------------ A13-2a: TutorScheduleWatch infinite false-positive loop

    @Test
    fun tutorWatch_interiorTabOrNewlineInLessonIsNoChange() {
        val now = LocalDateTime.of(2026, 9, 7, 9, 0)
        val until = LocalDate.of(2026, 9, 20)
        // .trim() in ScheduleEvent.stamp() leaves interior \t intact, while encodeStamps() replaces \t with ' '.
        val unchangedEvent = event(discipline = "Алгебра\tи геометрия")
        val fresh = setOf(unchangedEvent.stamp())

        // First run: baseline snapshot saved to disk
        val first = watchStep(saved = null, fresh = fresh, now = now)
        assertTrue(first.changes.isEmpty())
        val diskRun1 = encodeStamps(until, first.keep)

        // Second run 3 hours later with the EXACT SAME unchanged schedule from site/Room
        val reloaded1 = decodeStamps(diskRun1)
        assertNotNull(reloaded1)
        val second = watchStep(saved = reloaded1, fresh = fresh, now = now.plusHours(3))
        // FINDING A13-2a: saved has "Алгебра и геометрия" (space), fresh has "Алгебра\tи геометрия" (tab).
        // Because scheduleChanges() only pairs items with equal `discipline`, one unchanged lesson explodes
        // into TWO fake changes: a fake cancellation ("Отменена") AND a fake new lesson ("Новая пара")!
        // A13-2a fixed: stamps fold all whitespace, so an unchanged lesson stays unchanged.
        assertEquals(0, second.changes.size)

        // Third run 6 hours later: encodeStamps(until, second.keep) STILL strips \t to ' ', so both fake alerts repeat FOREVER!
        val reloaded2 = decodeStamps(encodeStamps(until, second.keep))
        assertNotNull(reloaded2)
        val third = watchStep(saved = reloaded2, fresh = fresh, now = now.plusHours(6))
        assertEquals(0, third.changes.size)

        // Same bug on `room` (pairs on equal discipline -> emits 1 fake "Аудитория:" change every 3 hours forever)
        val tabRoomFresh = setOf(event(room = "Альфа\t5.8").stamp())
        val roomRun1 = watchStep(saved = null, fresh = tabRoomFresh, now = now)
        val roomRun2 = watchStep(saved = decodeStamps(encodeStamps(until, roomRun1.keep)), fresh = tabRoomFresh, now = now.plusHours(3))
        assertEquals(0, roomRun2.changes.size)
    }

    @Test
    fun decodeStamps_rejectsTruncatedOrCorruptedSnapshotGracefully() {
        assertNull(decodeStamps(""))
        assertNull(decodeStamps("not-a-date\n"))
        assertNull(decodeStamps("2026-09-20\n2026-09-10\t10:20\tonly-3-cols\n"))
    }

    // ------------------------------------------------------------------ A13-1a: Prefix-without-boundary discipline spoofing

    @Test
    fun sameDisciplineNameAndLksMarkFor_matchWholeWordsOnly() {
        // FINDING A13-1a: startsWith() without word-boundary or minimum-length check matches distinct subjects.
        // A13-1a fixed: a prefix counts only as whole words.
        assertFalse(sameDisciplineName("Право", "Правоведение"))
        assertTrue(sameDisciplineName("История", "История искусств"))
        assertFalse(sameDisciplineName("И (факультатив)", "Информатика"))

        val day = LocalDate.of(2026, 9, 10)
        val wrongSubjectMark = LksMark(
            id = "m1",
            discipline = "Правоведение",
            date = day,
            startTime = "10:20",
            type = "Лекции",
            grade = 2,
            absent = false,
            topic = "Теория государства",
            homework = "Прочитать гл. 1",
        )
        val matched = lksMarkFor(
            marks = listOf(wrongSubjectMark),
            date = day,
            discipline = "Право",
            lessonType = "Лекция",
            startMinutes = 10 * 60 + 20,
        )
        assertNull("a mark of 'Правоведение' is not one of 'Право'", matched)

        val csExam = event(id = "ex1", date = day, discipline = "Информатика", type = "Экзамен")
        val matchedExams = assessmentEvents(listOf(csExam), discipline = "И (факультатив)", from = day)
        assertEquals(0, matchedExams.size)
    }

    // ------------------------------------------------------------------ A13-1b: 100-point scale discontinuity in fivePointGrade

    @Test
    fun fivePointGradeAndAssessmentHint_rateFailing10OutOf100AsExcellentAndDropSharplyAt11() {
        // FINDING A13-1b: Thresholds (>10 -> /20, >5 -> /2, <=5 -> identity) misclassify failing 100-pt scores <= 10!
        assertEquals(5.0, fivePointGrade(10.0), 1e-9)
        assertEquals(4.0, fivePointGrade(8.0), 1e-9)
        assertEquals(5.0, fivePointGrade(5.0), 1e-9)
        assertEquals(0.55, fivePointGrade(11.0), 1e-9)

        val day = LocalDate.of(2026, 9, 10)
        val failingLowMarks = LksDisciplineStats(
            name = "Физика (100-балльная)",
            marks = listOf(
                LksMark("1", "Физика", day, "08:45", "Практика", grade = 10, absent = false, topic = null, homework = null),
                LksMark("2", "Физика", day.plusDays(1), "08:45", "Практика", grade = 8, absent = false, topic = null, homework = null),
            ),
        )
        val hintFor10And8 = assessmentHint(AssessmentKind.Exam, failingLowMarks)
        assertNotNull(hintFor10And8)
        assertTrue("10/100 and 8/100 are rated as average 4.5 with zero warnings: $hintFor10And8", hintFor10And8!!.contains("4,5"))
        assertFalse(hintFor10And8.contains("двойки"))

        val elevenPointMarks = LksDisciplineStats(
            name = "Физика (100-балльная)",
            marks = listOf(
                LksMark("3", "Физика", day, "08:45", "Практика", grade = 11, absent = false, topic = null, homework = null),
            ),
        )
        val hintFor11 = assessmentHint(AssessmentKind.Exam, elevenPointMarks)
        assertNotNull(hintFor11)
        assertTrue("11/100 suddenly triggers low-average & failing-grade warnings: $hintFor11", hintFor11!!.contains("ниже 3,5"))
        assertTrue(hintFor11.contains("двойки"))
    }

    // ------------------------------------------------------------------ A13-1c: parseLksJournal string "NaN" -> 0 coercion

    @Test
    fun parseLksJournal_stringNaNIsNoGrade() {
        val grades = JSONObject(
            """
            {
              "2026": {
                "2026-09-10": {
                  "disciplines": {
                    "d1": {
                      "discipline": "Алгоритмы",
                      "grades": {
                        "g1": {
                          "mark_id": "m-nan",
                          "start_date": "10.09.2026",
                          "start_time": "10:20",
                          "action_type_name": "Практика",
                          "grade_as_long": "NaN",
                          "absent": "NaN",
                          "subject": "null",
                          "homework": "  "
                        }
                      }
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val parsed = parseLksJournal(grades)
        assertEquals(1, parsed.size)
        // A13-1c fixed: "NaN" is no number, so no grade.
        assertNull(parsed.first().grade)
        assertNull(parsed.first().absent)
        assertNull("Literal 'null' string is stripped by optText", parsed.first().topic)
        assertNull(parsed.first().homework)
    }

    @Test
    fun parseLksTrajectory_computesTriStatePassedControlsCorrectly() {
        val data = JSONObject(
            """
            {
              "semesters": {
                "2026-1": {
                  "yearTitle": "Осень 2026",
                  "disciplines": {
                    "Криптография": {
                      "labor": "4.0",
                      "size": 144,
                      "actionType": {
                        "a1": {"passed": true},
                        "a2": {"passed": null}
                      },
                      "marks": [{"title": "5"}, "зачтено", null]
                    },
                    "Сети": {
                      "actionType": {
                        "a1": {"passed": true},
                        "a2": {"passed": false}
                      }
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val semesters = parseLksTrajectory(data)
        assertEquals(1, semesters.size)
        val byName = semesters.first().disciplines.associateBy { it.name }
        assertNull("Any null passed action keeps discipline passed == null", byName.getValue("Криптография").passed)
        assertEquals(listOf("5", "зачтено"), byName.getValue("Криптография").results)
        assertEquals(false, byName.getValue("Сети").passed)
    }

    // ------------------------------------------------------------------ A11-3c & Verified defenses: CalendarSync

    @Test
    fun calendarSync_timedMidnightRollsOverAndInvertedAllDayEndsAfterStart() {
        val date = LocalDate.of(2026, 9, 10)
        // VERIFIED DEFENSE: Unlike DayPlanner.planDay (LocalTime wraparound), CalendarSync.planEntries uses LocalDateTime.
        val lateTimed = StudyPlan(
            id = "late-cal",
            type = StudyPlanType.Event,
            title = "Поздний митинг",
            dueDate = date,
            dueTime = LocalTime.of(23, 45),
            endTime = null,
            isAllDay = false,
            createdAtMillis = 1L,
        )
        val timedEntries = planEntries(listOf(lateTimed), from = date, to = date, reminderMinutes = 15)
        assertEquals(1, timedEntries.size)
        assertEquals(LocalDateTime.of(2026, 9, 10, 23, 45), timedEntries.first().start)
        assertEquals(LocalDateTime.of(2026, 9, 11, 0, 15), timedEntries.first().end)
        assertTrue(timedEntries.first().end.isAfter(timedEntries.first().start))

        // FINDING A11-3c: Inverted all-day plan (endDate < dueDate) produces end < start in CalendarEntry
        // (DeviceCalendar.providerTimes clamps it, but GraphCalendar sends inverted timestamps directly to Microsoft Graph).
        val invertedAllDay = StudyPlan(
            id = "inv-allday",
            type = StudyPlanType.Event,
            title = "Инвертированный весь день",
            dueDate = LocalDate.of(2026, 9, 10),
            endDate = LocalDate.of(2026, 9, 8),
            isAllDay = true,
            createdAtMillis = 1L,
        )
        val allDayEntries = planEntries(listOf(invertedAllDay), from = date, to = date, reminderMinutes = null)
        assertEquals(1, allDayEntries.size)
        val entry = allDayEntries.first()
        assertTrue("A11-3c fixed: end (${entry.end}) after start (${entry.start})", entry.end.isAfter(entry.start))

        // Contrast: DeviceCalendar.providerTimes safely clamps all-day end to start.plusDays(1)
        val clamped = providerTimes(entry, ZoneOffset.UTC)
        assertTrue("DeviceCalendar.providerTimes repairs inverted all-day end > start", clamped.end > clamped.start)
    }

    @Test
    fun calendarSync_adoptMarkedDeduplicatesStraysAndPlanSyncPreservesHistoryBeforeWindow() {
        val day = LocalDate.of(2026, 9, 10)
        val desired = listOf(
            CalendarEntry("lesson:1", "Матан · Лекция", day, day.atTime(8, 45), day.atTime(10, 5), false, "А1", LESSON_MARK, 15),
        )
        val marked = listOf(
            MarkedEvent(remoteId = "r-10", key = "lesson:1", look = "L1"),
            MarkedEvent(remoteId = "r-11", key = "lesson:1", look = "L1"), // duplicate copy -> stray
            MarkedEvent(remoteId = "r-12", key = null, look = "orphan"),  // unknown -> stray
        )
        val adoption = adoptMarked(desired, tracked = emptyList(), marked = marked) { "L1" }
        assertEquals(1, adoption.tracked.size)
        assertEquals("r-10", adoption.tracked.first().remoteId)
        assertEquals("", adoption.tracked.first().fingerprint) // blank forces rewrite
        assertEquals(listOf("r-11", "r-12"), adoption.strays)

        val historical = SyncedEntry("lesson:old", "r-old", "fp-old", LocalDate.of(2026, 9, 1))
        val plan = planSync(desired, synced = adoption.tracked + historical, windowStart = LocalDate.of(2026, 9, 7))
        assertTrue("Historical event before windowStart must never be deleted", plan.delete.isEmpty())
        assertEquals(1, plan.update.size)
        assertTrue(plan.create.isEmpty())
    }
}
