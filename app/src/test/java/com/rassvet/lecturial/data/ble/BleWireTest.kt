package com.rassvet.lecturial.data.ble

import com.rassvet.lecturial.data.supabase.SignedWeek
import com.rassvet.lecturial.data.supabase.openSignedWeek
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

class BleWireTest {
    // The week SharedScheduleTest checks: ИОП-ИТ-26/1, 2026-12-14, signed with a throwaway P-256 key.
    private val spki = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAExS9rpmNNR4AAz4kaiGS/dHdTZ2sYrpqtrYf3qyMh5zqZgipo2pyLGxyk/OyeUWhkw2wkH5X33wjRZiCRskTMsA=="
    private val signature = "J7nHXoX/P7EF+1xPPfiPVPd+lORFfQK2YAQZFtcU5AoI1ODSMo6mBAarxkaDZ+VYJqxtlvPCB2jPTdPtb0NeiQ=="
    private val payload = String(Base64.getDecoder().decode(
        "eyJ2IjoxLCJncm91cCI6ItCY0J7Qny3QmNCiLTI2LzEiLCJ3ZWVrU3RhcnQiOiIyMDI2LTEyLTE0IiwiZmV0Y2hlZEF0IjoiMjAyNi0xMi0wOVQxODowMDowMC4wMDBaIiwiZGF0YSI6eyJldmVudHMiOnsiMCI6W3siZGF0ZSI6IjE0LjEyLjIwMjYiLCJkaXNjaXBsaW5lIjoi0JzQsNGC0LXQvNCw0YLQuNC60LAiLCJzdGFydFRpbWUiOiIwOTowMCIsImVuZFRpbWUiOiIxMDoyMCIsImdyb3VwVHlwZSI6InByYWN0aWNlIn1dfX0sIm92ZXJyaWRlcyI6W3siaWQiOiJvMSIsImdyb3VwX25hbWUiOiLQmNCe0J8t0JjQoi0yNi8xIiwiZGF0ZSI6IjIwMjYtMTItMTQiLCJzdGFydF90aW1lIjoiMDk6MDAiLCJhY3Rpb24iOiJjaGFuZ2UiLCJjbGFzc3Jvb20iOiLQmjkifV19",
    ), Charsets.UTF_8)
    private val group = "ИОП-ИТ-26/1"
    private val weekStart = LocalDate.of(2026, 12, 14)
    private val week: SignedWeek = openSignedWeek(payload, signature, spki)!!

    private fun gzip(text: String) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()

    @Test
    fun `a week split into parts joins back, with every part under an attribute's 512 bytes`() {
        val packed = Random(1).nextBytes(BleWire.PART * 3 + 17)
        val parts = BleWire.split(packed)!!

        assertEquals(4, parts.size)
        assertTrue(parts.all { it.size <= 512 })
        assertEquals(4, BleWire.count(parts[0]))
        assertArrayEquals(packed, BleWire.join(parts))
    }

    @Test
    fun `missing, extra or disagreeing parts don't join, and an oversized week isn't split`() {
        val parts = BleWire.split(Random(2).nextBytes(BleWire.PART * 2 + 1))!!

        assertNull(BleWire.join(parts.dropLast(1)))
        assertNull(BleWire.join(parts + parts.last()))
        assertNull(BleWire.join(listOf(byteArrayOf(0, 9, 1)) + parts.drop(1)))
        assertNull(BleWire.join(emptyList()))
        assertNull(BleWire.split(ByteArray(BleWire.MAX_BYTES + 1)))
        assertNull(BleWire.count(byteArrayOf(0, 0)))
    }

    @Test
    fun `only a week loaded later than ours is newer`() {
        val theirs = Instant.parse("2026-12-10T09:00:00Z")

        assertTrue(BleWire.isNewer(theirs, null))
        assertTrue(BleWire.isNewer(theirs, theirs.minusSeconds(60).toEpochMilli()))
        assertFalse(BleWire.isNewer(theirs, theirs.toEpochMilli()))
        assertFalse(BleWire.isNewer(theirs, theirs.plusSeconds(3600).toEpochMilli()))
    }

    @Test
    fun `the advertisement fits in 31 bytes, hides the group and carries the loading time`() {
        val day = LocalDate.of(2026, 12, 10)
        val tag = BleWire.tag(group, day, weekStart)
        val advert = BleWire.advert(tag, week.fetchedAt)

        assertTrue(3 + 4 + advert.size <= 31) // flags + manufacturer data header + ours
        assertFalse(String(advert, Charsets.UTF_8).contains("ИОП"))
        assertEquals(week.fetchedAt, BleWire.fetchedAt(advert, tag))
        assertNull(BleWire.fetchedAt(advert, BleWire.tag("ИОП-ИТ-26/2", day, weekStart)))
        assertFalse(tag.contentEquals(BleWire.tag(group, day.plusDays(1), weekStart)))
    }

    @Test
    fun `a signed week travels and is accepted for its group and week`() {
        val parts = BleWire.split(BleWire.pack(week))!!
        val received = BleWire.unpack(BleWire.join(parts)!!, group, weekStart, spki)

        assertNotNull(received)
        assertEquals(payload, received!!.payload)
        assertEquals("К9", received.overrides.single().classroom)
    }

    @Test
    fun `another group's week, another week, a changed payload or a forged signature is refused`() {
        val packed = BleWire.pack(week)

        assertNull(BleWire.unpack(packed, "ИОП-ИТ-26/2", weekStart, spki))
        assertNull(BleWire.unpack(packed, group, weekStart.plusWeeks(1), spki))
        val changed = """{"payload":${JsonPrimitive(payload.replace("К9", "К1"))},"signature":"$signature"}"""
        assertNull(BleWire.unpack(gzip(changed), group, weekStart, spki))
        val forged = """{"payload":${JsonPrimitive(payload)},"signature":"${Base64.getEncoder().encodeToString(ByteArray(64))}"}"""
        assertNull(BleWire.unpack(gzip(forged), group, weekStart, spki))
        assertNull(BleWire.unpack(byteArrayOf(1, 2, 3), group, weekStart, spki))
    }

    @Test
    fun `a gzip that unfolds past the limit is dropped`() {
        assertNull(BleWire.unpack(gzip(" ".repeat(BleWire.MAX_PLAIN + 1)), group, weekStart, spki))
    }
}
