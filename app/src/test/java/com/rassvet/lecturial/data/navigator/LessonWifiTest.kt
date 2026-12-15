package com.rassvet.lecturial.data.navigator

import com.gmcnav.navi.core.FpPoint
import com.gmcnav.navi.core.Match
import com.rassvet.lecturial.model.ScheduleEvent
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LessonWifiTest {
    private val zone = ZoneId.of("Europe/Moscow")
    private val day = LocalDate.of(2026, 12, 15)

    private fun lesson(id: String, start: String, end: String, room: String?, online: String? = null) =
        ScheduleEvent(id, day, start, end, null, "Матанализ", "Лекция", room, null, emptyList(), null, online)

    private fun at(time: String) = LocalDateTime.of(day, java.time.LocalTime.parse(time)).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `the scan waits for the 20th minute of the next pair in the building`() {
        val slot = nextLessonSlot(listOf(lesson("b", "11:00", "12:30", "Альфа 4.1"), lesson("a", "09:00", "10:30", "1-14-19.Альфа 4.1")), at("08:00"), null, zone)!!
        assertEquals("a", slot.event.id)
        assertEquals(at("09:20"), slot.atMillis)
    }

    @Test
    fun `a pair already going on is scanned now, but not in its last 10 minutes`() {
        val pair = lesson("a", "09:00", "10:30", "Альфа 4.1")
        assertEquals(at("09:50"), nextLessonSlot(listOf(pair), at("09:50"), null, zone)!!.atMillis)
        assertNull(nextLessonSlot(listOf(pair), at("10:21"), null, zone))
    }

    @Test
    fun `online pairs, unknown rooms, a done pair and two pairs at once are skipped`() {
        val online = lesson("o", "09:00", "10:30", "Альфа 4.1", online = "https://example.org/call")
        val gym = lesson("g", "09:00", "10:30", "Спортзал")
        assertNull(nextLessonSlot(listOf(online, gym), at("08:00"), null, zone))

        // the first scan done: the second one waits for the 55th minute
        val pair = lesson("a", "09:00", "10:30", "Альфа 4.1")
        val second = nextLessonSlot(listOf(pair), at("09:21"), "$day-a-0", zone)!!
        assertEquals(1, second.part)
        assertEquals(at("09:55"), second.atMillis)
        assertNull(nextLessonSlot(listOf(pair), at("09:56"), "$day-a-1", zone))

        val subgroups = listOf(lesson("x", "09:00", "10:30", "Альфа 4.1"), lesson("y", "09:00", "10:30", "Бета 3.3"))
        assertNull(nextLessonSlot(subgroups, at("08:00"), null, zone))
    }

    private val places = """
        {"rooms":[
          {"id":1,"floor":2,"nums":["1-14-19"],"names":["Альфа 4.1"],"area":80.0,"pole":[100.0,200.0],"labels":[[101.0,201.0]]},
          {"id":2,"floor":1,"nums":["1456","1455"],"names":["Альфа 5.5","Альфа 5.4"],"area":120.0,"pole":[133.0,214.0],"labels":[[130.0,210.0],[137.0,218.0]]},
          {"id":3,"floor":1,"nums":["1426"],"names":["Альфа 3.1 · Центр когнитивных исследований"],"area":90.0,"pole":[50.0,60.0],"labels":[[51.0,61.0]]},
          {"id":4,"floor":1,"nums":["К9"],"names":["Аудитория"],"area":60.0,"pole":[250.0,140.0],"labels":[[251.0,141.0]]},
          {"id":5,"floor":1,"nums":["1458"],"names":["Альфа 5.7"],"area":7759.2,"pole":[76.0,230.0],"labels":[[77.0,231.0]]}
        ]}
    """.trimIndent()

    @Test
    fun `the room point is the label of the pair's room on the map`() {
        assertEquals(LessonRoomPoint(2, 101.0, 201.0), lessonRoomPoint(places, "1-14-19.Альфа 4.1"))
        // a merged room: the label of the name asked for
        assertEquals(LessonRoomPoint(1, 137.0, 218.0), lessonRoomPoint(places, "Альфа 5.4"))
        assertEquals(LessonRoomPoint(1, 51.0, 61.0), lessonRoomPoint(places, "Альфа 3.1"))
        assertEquals(LessonRoomPoint(1, 251.0, 141.0), lessonRoomPoint(places, "1.26К_9 (Основной)"))
    }

    @Test
    fun `no point for big halls, unknown rooms or a broken map`() {
        assertNull(lessonRoomPoint(places, "Альфа 5.7"))
        assertNull(lessonRoomPoint(places, "Альфа 9.9"))
        assertNull(lessonRoomPoint(places, "Спортзал"))
        assertNull(lessonRoomPoint("{not json", "Альфа 4.1"))
    }

    private fun point(floor: Int, x: Double, y: Double) =
        FpPoint(0, 0, 0, false, floor, x, y, 1, 0L, 0, false, intArrayOf(), floatArrayOf())

    @Test
    fun `a scan counts only when it looks like the building near the room`() {
        val room = LessonRoomPoint(2, 100.0, 200.0)
        assertTrue(agreesWithRoom(Match(listOf(point(2, 120.0, 210.0)), 0.4f, 0f, 12), room))
        // the best match on another floor or far away: a skipped pair or a moved room
        assertFalse(agreesWithRoom(Match(listOf(point(1, 100.0, 200.0)), 0.4f, 0f, 12), room))
        assertFalse(agreesWithRoom(Match(listOf(point(2, 200.0, 200.0)), 0.4f, 0f, 12), room))
        // a weak similarity doesn't vouch for anything
        assertFalse(agreesWithRoom(Match(listOf(point(2, 100.0, 200.0)), 0.1f, 0f, 12), room))
    }
}
