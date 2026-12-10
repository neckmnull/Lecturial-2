package com.rassvet.lecturial.data.supabase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.LocalDate
import java.util.Base64

class SharedScheduleTest {
    // Signed by WebCrypto (as the Edge Function signs) with a throwaway P-256 key, not the project's.
    private val spki = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAExS9rpmNNR4AAz4kaiGS/dHdTZ2sYrpqtrYf3qyMh5zqZgipo2pyLGxyk/OyeUWhkw2wkH5X33wjRZiCRskTMsA=="
    private val signature = "J7nHXoX/P7EF+1xPPfiPVPd+lORFfQK2YAQZFtcU5AoI1ODSMo6mBAarxkaDZ+VYJqxtlvPCB2jPTdPtb0NeiQ=="
    private val payload = String(Base64.getDecoder().decode(
        "eyJ2IjoxLCJncm91cCI6ItCY0J7Qny3QmNCiLTI2LzEiLCJ3ZWVrU3RhcnQiOiIyMDI2LTEyLTE0IiwiZmV0Y2hlZEF0IjoiMjAyNi0xMi0wOVQxODowMDowMC4wMDBaIiwiZGF0YSI6eyJldmVudHMiOnsiMCI6W3siZGF0ZSI6IjE0LjEyLjIwMjYiLCJkaXNjaXBsaW5lIjoi0JzQsNGC0LXQvNCw0YLQuNC60LAiLCJzdGFydFRpbWUiOiIwOTowMCIsImVuZFRpbWUiOiIxMDoyMCIsImdyb3VwVHlwZSI6InByYWN0aWNlIn1dfX0sIm92ZXJyaWRlcyI6W3siaWQiOiJvMSIsImdyb3VwX25hbWUiOiLQmNCe0J8t0JjQoi0yNi8xIiwiZGF0ZSI6IjIwMjYtMTItMTQiLCJzdGFydF90aW1lIjoiMDk6MDAiLCJhY3Rpb24iOiJjaGFuZ2UiLCJjbGFzc3Jvb20iOiLQmjkifV19",
    ), Charsets.UTF_8)

    @Test
    fun `a week the server signed opens, with its site data and the curators' changes`() {
        val week = openSignedWeek(payload, signature, spki)

        assertNotNull(week)
        assertEquals("ИОП-ИТ-26/1", week!!.group)
        assertEquals(LocalDate.of(2026, 12, 14), week.weekStart)
        assertEquals("К9", week.overrides.single().classroom)
        assertTrue(week.siteData.contains("Математика"))
    }

    @Test
    fun `a changed payload, a zero signature or another key is refused`() {
        assertNull(openSignedWeek(payload.replace("Математика", "Физкультура"), signature, spki))
        assertNull(openSignedWeek(payload, Base64.getEncoder().encodeToString(ByteArray(64)), spki))
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertNull(openSignedWeek(payload, signature, Base64.getEncoder().encodeToString(other.public.encoded)))
    }

    @Test
    fun `raw r and s become DER, with a leading zero where the high bit is set`() {
        val raw = ByteArray(64).also { it[0] = 0x80.toByte(); it[33] = 0x01 }
        val der = rawToDer(raw)

        assertEquals(0x30, der[0].toInt())
        assertEquals(0x02, der[2].toInt())
        assertEquals(33, der[3].toInt())          // r: 0x00, then 32 bytes from 0x80
        assertEquals(0, der[4].toInt())
        assertEquals(31, der[3 + 33 + 2].toInt()) // s: its leading zero byte trimmed
    }
}
