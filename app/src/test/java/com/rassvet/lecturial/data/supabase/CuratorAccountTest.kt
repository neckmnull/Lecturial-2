package com.rassvet.lecturial.data.supabase

import com.rassvet.lecturial.ui.changedFields
import com.rassvet.lecturial.ui.normalizeTime
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class CuratorAccountTest {
    private val day = LocalDate.of(2026, 12, 14)

    @Test
    fun `a change sends only the fields that differ, and reads back as the same override`() {
        val before = PairChange("10:40", "12:00", "Физика", "Альфа 4.4", listOf("Иванов И. И."), null)
        val after = before.copy(startTime = "11:00", endTime = "12:20", classroom = "К9")

        val body = overrideBody("ИОП-ИТ-26/1", day, "10:40", "change", changedFields(before, after))

        assertEquals(setOf("group_name", "date", "start_time", "action", "new_start_time", "end_time", "classroom"), body.keys)
        assertEquals("2026-12-14", body["date"]!!.jsonPrimitive.content)
        val read = parseOverrides("[" + body.toString().dropLast(1) + ""","id":"x"}]""").single()
        assertEquals(ScheduleOverride.Action.Change, read.action)
        assertEquals("11:00" to "К9", read.newStartTime to read.classroom)
        assertNull(read.discipline)
    }

    @Test
    fun `an emptied comment is sent as empty, an untouched one isn't sent`() {
        val before = PairChange("09:00", "10:20", "Математика", "К1", null, "Принести ноутбук")

        assertEquals("", changedFields(before, before.copy(comment = null)).comment)
        assertNull(changedFields(before, before).comment)
        assertEquals("Новый", changedFields(before, before.copy(comment = "Новый")).comment)
    }

    @Test
    fun `reverting finds an added pair by its id and a site pair by its start, moved or not`() {
        assertEquals(listOf("id" to "eq.abc"), revertFilter("g", day, "14:00", "override:abc"))

        val site = revertFilter("ИОП-ИТ-26/1", day, "10:40", "evt-1").toMap()
        assertEquals("eq.ИОП-ИТ-26/1", site["group_name"])
        assertEquals("eq.2026-12-14", site["date"])
        assertEquals("(start_time.eq.\"10:40\",new_start_time.eq.\"10:40\")", site["or"])
        // A time that tries to close the quotes stays one value.
        assertEquals(
            "(start_time.eq.\"1\\\",id.not.is.null\",new_start_time.eq.\"1\\\",id.not.is.null\")",
            revertFilter("g", day, "1\",id.not.is.null", "evt-1").toMap()["or"],
        )
    }

    @Test
    fun `times are read as the database expects them`() {
        assertEquals("09:05", normalizeTime("9:05"))
        assertEquals("09:05", normalizeTime(" 09.05 "))
        assertNull(normalizeTime("25:00"))
        assertNull(normalizeTime("9-05"))
        assertEquals("17:00", normalizeTime("1700"))
        assertEquals("09:30", normalizeTime("930"))
        assertNull(normalizeTime("2460"))
        assertEquals(true, com.rassvet.lecturial.ui.showsCuratorEntry(true, "Семёнов  Михаил Евгеньевич"))
        assertEquals(false, com.rassvet.lecturial.ui.showsCuratorEntry(false, "Семенов Михаил Евгеньевич"))
        assertEquals(false, com.rassvet.lecturial.ui.showsCuratorEntry(true, "Иванов Иван Иванович"))
        assertFalse(overrideBody("g", day, "09:00", "cancel", PairChange()).containsKey("new_start_time"))
    }
}
