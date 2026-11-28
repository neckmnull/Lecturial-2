package com.rassvet.lecturial.model

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CampusRouteTest {
    @Test
    fun `building rooms go by the navigator's code`() {
        assertEquals("α5.8", campusRouteQuery("Альфа 5.8Альфа 5.8 (Основной)"))
        assertEquals("α5.8", campusRouteQuery("У. Альфа 5.8 (Университет)"))
        assertEquals("α4.1", campusRouteQuery("1-14-19.Альфа 4.1"))
        assertEquals("β3.3", campusRouteQuery("1-07-17 1-07-18Бета 3.3+3.4 (комп)"))
        assertEquals("α5.12.1", campusRouteQuery("Альфа 5.12.1Альфа 5.12.1 Финтех (комп)"))
    }

    @Test
    fun `numbered К_ rooms go by their number`() {
        assertEquals("К11", campusRouteQuery("1.24К_11 (Основной)"))
        assertEquals("К11", campusRouteQuery("К_У. К_11 (Университет)"))
        assertEquals("К8", campusRouteQuery("1,27К_8 (комп) (Основной)"))
    }

    @Test
    fun `rooms the navigator could mistake get no route`() {
        assertNull(campusRouteQuery("1.161.16 К_Газпром нефть (Основной)"))
        assertNull(campusRouteQuery("зона 10.2 (переговорная)"))
        assertNull(campusRouteQuery("Дистанционно"))
        assertNull(campusRouteQuery(null))
        assertNull(campusRouteQuery("  "))
    }

    /** Set LECTURIAL_ROUTE_DUMP to a file to check every site room against the navigator's own search. */
    @Test
    fun `every site room can be dumped with its query`() {
        val target = System.getenv("LECTURIAL_ROUTE_DUMP") ?: return
        val rooms = javaClass.classLoader!!.getResource("site_rooms.txt")!!.readText(Charsets.UTF_8)
            .lines().map { it.trim() }.filter { it.isNotEmpty() }
        File(target).writeText(rooms.joinToString("\n") { "$it\t${campusRouteQuery(it).orEmpty()}" }, Charsets.UTF_8)
    }
}
