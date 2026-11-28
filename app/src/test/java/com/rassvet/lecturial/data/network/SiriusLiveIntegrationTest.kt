package com.rassvet.lecturial.data.network

import com.rassvet.lecturial.model.ScheduleTarget
import com.rassvet.lecturial.model.ScheduleWeek
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate

class SiriusLiveIntegrationTest {
    @Test
    fun loadsCurrentWeekForSupportedGroup() = runBlocking {
        assumeTrue(System.getenv("LECTURIAL_LIVE_TEST") == "1")
        val weekStart = LocalDate.now().with(DayOfWeek.MONDAY)

        val week = SiriusScheduleDataSource().fetchWeek("ИОП-ИТ-26/2", weekStart)

        assertEquals("ИОП-ИТ-26/2", week.group)
        assertEquals(weekStart, week.weekStart)
        assertEquals(7, week.days.size)
        assertTrue(week.days.all { it.date >= weekStart && it.date <= weekStart.plusDays(6) })
    }

    @Test
    fun aGroupKeepsItsRoomsAfterATeacherWasLoaded() = runBlocking {
        assumeTrue(System.getenv("LECTURIAL_LIVE_TEST") == "1")
        val weekStart = LocalDate.now().with(DayOfWeek.MONDAY)
        val source = SiriusScheduleDataSource()
        fun rooms(week: ScheduleWeek) = week.days.flatMap { it.events }.map { "${it.date} ${it.startTime} ${it.discipline}: ${it.classroom}" }

        val groupWeek = source.fetchWeek(GROUP, weekStart)
        val before = rooms(groupWeek)
        val teacherName = groupWeek.days.flatMap { it.events }.flatMap { it.teachers }.first()
        val teacher = source.fetchTeachers(teacherName).first()
        val teacherWeek = source.fetchWeek(ScheduleTarget.teacherKey(teacher.id), weekStart)
        val after = rooms(source.fetchWeek(GROUP, weekStart))

        println("teacher ${teacher.name}: " + rooms(teacherWeek))
        println("before: $before")
        println("after:  $after")
        assertEquals(before, after)
    }

    private companion object {
        const val GROUP = "ИОП-ИТ-26/2"
    }
}
