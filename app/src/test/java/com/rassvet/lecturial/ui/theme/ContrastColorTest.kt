package com.rassvet.lecturial.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ContrastColorTest {
    private val dark = Color(0xFF171717)

    @Test
    fun `text colour is the better of near-black and white on any colour`() {
        val random = Random(42)
        repeat(2_000) {
            val argb = random.nextInt() or 0xFF000000.toInt()
            val background = Color(argb)
            val chosen = contrastRatio(contrastColor(argb), background)
            assertTrue(chosen >= contrastRatio(dark, background) && chosen >= contrastRatio(Color.White, background))
            // The worst background for this pair (a mid grey) still gives about 4.23:1.
            assertTrue("0x${argb.toUInt().toString(16)}: $chosen", chosen >= 4.2f)
        }
    }

    @Test
    fun `known colours`() {
        assertEquals(Color.White, contrastColor(0xFF345EBC.toInt()))
        assertEquals(dark, contrastColor(0xFF8AABFF.toInt()))
        assertEquals(21f, contrastRatio(Color.Black, Color.White), 0.01f)
    }
}
