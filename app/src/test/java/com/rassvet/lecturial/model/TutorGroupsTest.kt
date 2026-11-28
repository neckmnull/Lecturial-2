package com.rassvet.lecturial.model

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TutorGroupsTest {
    private val monday = LocalDate.of(2026, 11, 16)
    private val saturday = monday.plusDays(5)

    private fun lesson(
        date: LocalDate,
        start: String,
        end: String,
        discipline: String = "Математика",
        room: String? = "1.25",
        teacher: String = "Семенов М. Е.",
    ) = ScheduleEvent(
        id = "$date$start$room", date = date, startTime = start, endTime = end, pairNumber = null, discipline = discipline,
        type = "Практика", classroom = room, address = null, teachers = listOf(teacher), comment = null, onlineUrl = null,
    )

    private val week = listOf(
        lesson(monday, "08:45", "10:05"),
        // Two subgroups in parallel, and a duplicate of one of them.
        lesson(monday, "10:20", "11:40", "Английский язык", "2.10", "Иванова А. А."),
        lesson(monday, "10:20", "11:40", "Английский язык", "2.11", "Петрова Б. Б."),
        lesson(monday, "10:20", "11:40", "Английский язык", "2.11", "Петрова Б. Б."),
        lesson(monday, "15:05", "16:25", "Физика"),
        lesson(saturday, "10:20", "11:40", "Химия"),
    )

    @Test
    fun `a running pair shows every subgroup once`() {
        val now = groupNowOrNext(week, monday.atTime(10, 30))!!

        assertTrue(now.running)
        assertEquals(listOf("2.10", "2.11"), now.lessons.map { it.classroom })
    }

    @Test
    fun `in a break and after the pairs the next one shows`() {
        val inBreak = groupNowOrNext(week, monday.atTime(12, 0))!!
        assertFalse(inBreak.running)
        assertEquals("Физика", inBreak.lessons.single().discipline)

        val evening = groupNowOrNext(week, monday.atTime(18, 0))!!
        assertEquals(saturday, evening.lessons.single().date)

        // The pair ends at 10:05 sharp: at that minute the next one is what's coming.
        assertEquals("Английский язык", groupNowOrNext(week, monday.atTime(10, 5))!!.lessons.first().discipline)
    }

    @Test
    fun `nothing left in the loaded weeks gives null`() {
        assertNull(groupNowOrNext(week, LocalDateTime.of(saturday, LocalTime.of(20, 0))))
        assertNull(groupNowOrNext(emptyList(), monday.atTime(9, 0)))
    }

    @Test
    fun `a day counts parallel subgroups once and finds the windows`() {
        val (mon, tue) = dayLoads(week, listOf(monday, monday.plusDays(1)))

        assertEquals(3, mon.pairs)
        assertEquals(LocalTime.of(8, 45), mon.start)
        assertEquals(LocalTime.of(16, 25), mon.end)
        // 11:40 → 15:05 is a window; 10:05 → 10:20 is just a break.
        assertEquals(1, mon.windows)
        assertEquals(DayLoad(monday.plusDays(1), 0, null, null, 0), tue)
    }

    @Test
    fun `a day load agrees with the group statistics`() {
        val stats = occupancyStats(week, monday..monday)
        val day = dayLoads(week, listOf(monday)).single()

        assertEquals(stats.pairs, day.pairs)
        assertEquals(stats.windows, day.windows)
    }
}
