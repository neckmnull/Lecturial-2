package com.rassvet.lecturial.data.supabase

import com.rassvet.lecturial.model.ScheduleDay
import com.rassvet.lecturial.model.ScheduleEvent
import com.rassvet.lecturial.model.ScheduleWeek
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.LocalDate

class CuratedScheduleTest {
    private val monday = LocalDate.of(2026, 12, 14)

    private fun pair(start: String, end: String, discipline: String, room: String = "Альфа 4.4") = ScheduleEvent(
        id = "$start-$discipline", date = monday, startTime = start, endTime = end, pairNumber = null,
        discipline = discipline, type = "Практика", classroom = room, address = null, teachers = listOf("Иванов И. И."),
        comment = null, onlineUrl = null,
    )

    private val week = ScheduleWeek(
        group = "ИОП-ИТ-26/1",
        weekStart = monday,
        days = listOf(ScheduleDay(monday, listOf(pair("09:00", "10:20", "Математика"), pair("10:40", "12:00", "Физика")))),
    )

    private fun change(action: ScheduleOverride.Action, start: String, date: LocalDate = monday, id: String = "1") =
        ScheduleOverride(id = id, groupName = "ИОП-ИТ-26/1", date = date, startTime = start, action = action)

    @Test
    fun `a cancelled pair is gone and the others stay`() {
        val day = week.withOverrides(listOf(change(ScheduleOverride.Action.Cancel, "09:00"))).eventsFor(monday)

        assertEquals(listOf("Физика"), day.map { it.discipline })
    }

    @Test
    fun `a change replaces only the fields it gives, and a moved pair is sorted into place`() {
        val moved = change(ScheduleOverride.Action.Change, "10:40").copy(newStartTime = "08:00", endTime = "09:20", classroom = "К9")
        val day = week.withOverrides(listOf(moved)).eventsFor(monday)

        assertEquals(listOf("Физика", "Математика"), day.map { it.discipline })
        val physics = day.first()
        assertEquals("08:00" to "09:20", physics.startTime to physics.endTime)
        assertEquals("К9", physics.classroom)
        assertEquals(listOf("Иванов И. И."), physics.teachers)
    }

    @Test
    fun `an added pair appears even on a day the site had nothing`() {
        val friday = monday.plusDays(4)
        val added = change(ScheduleOverride.Action.Add, "14:00", friday, id = "x")
            .copy(endTime = "15:20", discipline = "Тьюторский час", classroom = "Бета 3.3")
        val result = week.withOverrides(listOf(added))

        assertEquals(listOf("override:x"), result.eventsFor(friday).map { it.id })
        assertEquals(listOf(monday, friday), result.days.map { it.date })
    }

    @Test
    fun `changes apply in order, and ones for other weeks or missing pairs change nothing`() {
        val first = change(ScheduleOverride.Action.Change, "09:00", id = "a").copy(classroom = "К1")
        val later = change(ScheduleOverride.Action.Change, "09:00", id = "b").copy(classroom = "К2")
        assertEquals("К2", week.withOverrides(listOf(first, later)).eventsFor(monday).first().classroom)

        val elsewhere = listOf(change(ScheduleOverride.Action.Cancel, "09:00", monday.plusWeeks(1)))
        assertSame(week, week.withOverrides(elsewhere))
        assertEquals(week, week.withOverrides(listOf(change(ScheduleOverride.Action.Cancel, "13:00"))))
    }

    @Test
    fun `a teacher's week takes a group's change only on that group's own pairs, and no added pairs`() {
        val solo = pair("09:00", "10:20", "Математика").copy(studentGroup = "ИОП-ИТ-26/1")
        val shared = pair("10:40", "12:00", "Физика").copy(studentGroup = "ИОП-ИТ-26/1, ИОП-ИТ-26/2")
        val other = pair("12:40", "14:00", "Химия").copy(studentGroup = "ИОП-ИТ-25/1")
        val teacherWeek = ScheduleWeek("teacher:1", monday, listOf(ScheduleDay(monday, listOf(solo, shared, other))))
        val changes = listOf(
            change(ScheduleOverride.Action.Change, "09:00").copy(classroom = "К9"),
            change(ScheduleOverride.Action.Cancel, "10:40", id = "2"),
            change(ScheduleOverride.Action.Cancel, "12:40", id = "3"),
            change(ScheduleOverride.Action.Add, "15:00", id = "4").copy(endTime = "16:20", discipline = "Тьюторский час"),
        )

        val day = teacherWeek.withOverrides(changes, teacherView = true).eventsFor(monday)

        assertEquals(listOf("К9", "Альфа 4.4", "Альфа 4.4"), day.map { it.classroom })
        assertEquals(listOf("Математика", "Физика", "Химия"), day.map { it.discipline })
    }

    @Test
    fun `an empty comment in a change clears the pair's one, a missing one keeps it`() {
        val commented = week.copy(days = listOf(ScheduleDay(monday, listOf(pair("09:00", "10:20", "Математика").copy(comment = "Принести ноутбук")))))
        val keep = change(ScheduleOverride.Action.Change, "09:00").copy(classroom = "К9")
        val clear = change(ScheduleOverride.Action.Change, "09:00", id = "2").copy(comment = "")

        assertEquals("Принести ноутбук", commented.withOverrides(listOf(keep)).eventsFor(monday).single().comment)
        assertEquals(null, commented.withOverrides(listOf(clear)).eventsFor(monday).single().comment)
        assertEquals("", parseOverrides("""[{"id":"1","group_name":"g","date":"2026-12-14","start_time":"09:00","action":"change","comment":""}]""").single().comment)
    }

    @Test
    fun `the cache keeps other weeks and takes the fresh rows for the fetched ones, so a deleted change goes`() {
        fun row(id: String, date: String) = """{"id":"$id","group_name":"g","date":"$date","start_time":"09:00","action":"cancel"}"""
        val cached = Json.parseToJsonElement("[${row("old-week", "2026-12-07")},${row("deleted", "2026-12-15")}]").jsonArray
        val fresh = Json.parseToJsonElement("[${row("new", "2026-12-16")}]").jsonArray

        val merged = parseOverrides(mergeCached(cached, fresh, monday, monday.plusDays(6)))

        assertEquals(listOf("old-week", "new"), merged.map { it.id })
    }

    @Test
    fun `rows from Supabase are read, and one this version doesn't know is skipped`() {
        val json = """[
            {"id":"1","group_name":"ИОП-ИТ-26/1","date":"2026-12-14","start_time":"09:00","action":"change",
             "classroom":"К9","teachers":["Петров П. П."],"comment":null,"new_start_time":null},
            {"id":"2","group_name":"ИОП-ИТ-26/1","date":"2026-12-14","start_time":"09:00","action":"teleport"}
        ]"""

        val rows = parseOverrides(json)

        assertEquals(1, rows.size)
        assertEquals(ScheduleOverride.Action.Change, rows[0].action)
        assertEquals("К9", rows[0].classroom)
        assertEquals(listOf("Петров П. П."), rows[0].teachers)
        assertEquals(null, rows[0].comment)
    }

    @Test
    fun `a change's link opens only over https and without a user part that hides the real host`() {
        fun url(link: String) = parseOverrides(
            """[{"id":"1","group_name":"g","date":"2026-12-14","start_time":"09:00","action":"change","online_url":"$link"}]""",
        ).single().onlineUrl

        assertEquals("https://conf.siriusuniversity.ru/1", url("https://conf.siriusuniversity.ru/1"))
        assertEquals(null, url("https://conf.siriusuniversity.ru@evil.example/1"))
        assertEquals(null, url("http://conf.siriusuniversity.ru/1"))
    }
}
