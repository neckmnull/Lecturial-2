package com.rassvet.lecturial.ui

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicroGuideTest {
    private val setUp = LocalDate.of(2026, 11, 20)

    @Test
    fun `nothing on the day the app was set up`() {
        assertNull(microTipIndex(setUp, setUp, dismissedOn = null, seen = 0, total = 10, stopped = false))
        assertNull(microTipIndex(start = null, setUp, dismissedOn = null, seen = 0, total = 10, stopped = false))
    }

    @Test
    fun `one tip a day from the next day, in order`() {
        assertEquals(0, microTipIndex(setUp, setUp.plusDays(1), dismissedOn = null, seen = 0, total = 10, stopped = false))
        // Put away today: the next one waits for tomorrow.
        assertNull(microTipIndex(setUp, setUp.plusDays(1), dismissedOn = setUp.plusDays(1), seen = 1, total = 10, stopped = false))
        assertEquals(1, microTipIndex(setUp, setUp.plusDays(2), dismissedOn = setUp.plusDays(1), seen = 1, total = 10, stopped = false))
    }

    @Test
    fun `it ends after the last tip or when switched off`() {
        assertNull(microTipIndex(setUp, setUp.plusDays(30), dismissedOn = null, seen = 10, total = 10, stopped = false))
        assertNull(microTipIndex(setUp, setUp.plusDays(3), dismissedOn = null, seen = 2, total = 10, stopped = true))
    }

    @Test
    fun `each role learns its own tools`() {
        val student = guideTips(teacher = false, tutor = false, navigator = true).map { it.id }
        val teacher = guideTips(teacher = true, tutor = false, navigator = true).map { it.id }
        val tutor = guideTips(teacher = false, tutor = true, navigator = true).map { it.id }

        assertTrue("study" in student && "plans" in student)
        assertTrue("stats" in teacher && "study" !in teacher)
        assertTrue("tutor-groups" in tutor && "study" !in tutor)
        assertEquals("pair", student.first())
        assertFalse("route" in guideTips(teacher = false, tutor = false, navigator = false).map { it.id })
        assertEquals(student.size, student.toSet().size)
    }
}
