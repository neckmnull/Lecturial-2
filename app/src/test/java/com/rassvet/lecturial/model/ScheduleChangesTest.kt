package com.rassvet.lecturial.model

import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleChangesTest {
    private val friday = LocalDate.of(2026, 11, 20)

    private fun stamp(
        date: LocalDate = friday,
        start: String = "10:20",
        discipline: String = "Математика",
        room: String = "1.25",
        teachers: String = "Семенов М. Е.",
    ) = LessonStamp(date, start, "11:40", discipline, "Практика", room, teachers)

    @Test
    fun `nothing changed gives no changes`() {
        val week = setOf(stamp(), stamp(start = "11:55", discipline = "Физика"))
        assertTrue(scheduleChanges(week, week.toList()).isEmpty())
    }

    @Test
    fun `another room is one change, not a cancelled and a new pair`() {
        val change = scheduleChanges(setOf(stamp()), setOf(stamp(room = "2.10"))).single()

        assertEquals("Аудитория: Математика, пт 20 нояб. 10:20 — 1.25 → 2.10", change.describe())
    }

    @Test
    fun `a moved pair is told as moved`() {
        val change = scheduleChanges(setOf(stamp()), setOf(stamp(date = friday.plusDays(1), start = "08:45"))).single()

        assertEquals(friday, change.before!!.date)
        assertTrue(change.describe().startsWith("Перенос: Математика, пт 20 нояб. 10:20 → сб 21 нояб. 08:45"))
    }

    @Test
    fun `added and cancelled pairs of different subjects stay apart`() {
        val changes = scheduleChanges(setOf(stamp()), setOf(stamp(start = "15:05", discipline = "Химия")))

        assertEquals(2, changes.size)
        assertTrue(changes.any { it.after == null && it.describe().startsWith("Отменена: Математика") })
        assertTrue(changes.any { it.before == null && it.describe().startsWith("Новая пара: Химия") })
    }

    @Test
    fun `another teacher is told`() {
        val change = scheduleChanges(setOf(stamp()), setOf(stamp(teachers = "Ваганов А. В."))).single()
        assertEquals("Преподаватель: Математика, пт 20 нояб. 10:20 — Ваганов А. В.", change.describe())
    }

    @Test
    fun `a lesson's stamp ignores the order of teachers and stray spaces`() {
        fun event(teachers: List<String>) = ScheduleEvent(
            id = "1", date = friday, startTime = "10:20 ", endTime = "11:40", pairNumber = 2, discipline = " Математика",
            type = "Практика", classroom = "1.25", address = null, teachers = teachers, comment = null, onlineUrl = null,
        )
        assertEquals(event(listOf("Б", "А")).stamp(), event(listOf(" А", "Б")).stamp())
        assertEquals(LocalDateTime.of(friday, java.time.LocalTime.of(10, 20)), event(emptyList()).stamp().startsAt())
    }

    // ---------------------------------------------------------------- the watch's step

    private val monday = LocalDate.of(2026, 11, 16)
    private val nextMonday = monday.plusWeeks(1)
    private fun at(date: LocalDate, hour: Int) = date.atTime(hour, 0)

    @Test
    fun `the first look only remembers`() {
        val lessons = setOf(stamp(date = monday.plusDays(2)), stamp(date = monday, start = "08:45"))
        val step = watchStep(saved = null, fresh = lessons, now = at(monday, 12))

        assertTrue(step.changes.isEmpty())
        // The morning pair is over: only what is ahead is remembered.
        assertEquals(setOf(stamp(date = monday.plusDays(2))), step.keep)
    }

    @Test
    fun `a pair that took place between looks tells nothing`() {
        val saved = monday.plusDays(13) to setOf(stamp(date = monday, start = "10:20"), stamp(date = monday.plusDays(3)))
        val step = watchStep(saved, setOf(stamp(date = monday.plusDays(3))), now = at(monday, 13))

        assertTrue(step.changes.isEmpty())
    }

    @Test
    fun `a week coming into view or newly published tells nothing`() {
        // Saved on Sunday: it covered up to the next Sunday. Monday's look reaches a week further.
        val sunday = monday.minusDays(1)
        val saved = sunday.plusDays(7) to setOf(stamp(date = monday.plusDays(1)))
        val fresh = setOf(stamp(date = monday.plusDays(1)), stamp(date = nextMonday.plusDays(1)))

        assertTrue(watchStep(saved, fresh, now = at(monday, 8)).changes.isEmpty())

        // Next week was empty on the site and got its pairs.
        val published = watchStep(monday.plusDays(13) to setOf(stamp(date = monday.plusDays(1))), fresh, at(monday, 8))
        assertTrue(published.changes.isEmpty())
        assertEquals(fresh, published.keep)
    }

    @Test
    fun `an empty week after a full one is kept and tells nothing`() {
        val thisWeek = stamp(date = monday.plusDays(2))
        val nextWeek = stamp(date = nextMonday.plusDays(2))
        val saved = monday.plusDays(13) to setOf(thisWeek, nextWeek)

        // The site answered next week with nothing (a broken page looks the same).
        val step = watchStep(saved, setOf(thisWeek), now = at(monday, 9))
        assertTrue(step.changes.isEmpty())
        assertEquals(setOf(thisWeek, nextWeek), step.keep)

        // Both weeks empty: the old snapshot stays whole.
        assertEquals(setOf(thisWeek, nextWeek), watchStep(saved, emptySet(), at(monday, 9)).keep)
    }

    @Test
    fun `a room changed in a week both looks have is told`() {
        val saved = monday.plusDays(13) to setOf(stamp(date = monday.plusDays(2)), stamp(date = monday.plusDays(3)))
        val fresh = setOf(stamp(date = monday.plusDays(2), room = "2.10"), stamp(date = monday.plusDays(3)))

        val step = watchStep(saved, fresh, now = at(monday, 9))
        assertEquals("2.10", step.changes.single().after!!.room)
        assertEquals(fresh, step.keep)
    }

    @Test
    fun `a snapshot reads back as written`() {
        val stamps = setOf(stamp(), stamp(start = "11:55", room = "", teachers = ""))
        val text = encodeStamps(friday.plusDays(9), stamps)

        assertEquals(friday.plusDays(9) to stamps, decodeStamps(text))
        assertEquals(friday to emptySet<LessonStamp>(), decodeStamps(encodeStamps(friday, emptyList())))
        assertNull(decodeStamps(""))
        assertNull(decodeStamps("2026-11-20\nbroken line"))
    }

    @Test
    fun `a carriage return from the site doesn't break the snapshot`() {
        val text = encodeStamps(friday, listOf(stamp(discipline = "Мате\r\nматика\tI")))

        assertEquals(setOf(stamp(discipline = "Мате  матика I")), decodeStamps(text)?.second)
    }
}
