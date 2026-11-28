package com.rassvet.lecturial.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class TutorAccessTest {
    @Test
    fun `the key is derived as RFC 7914 specifies`() {
        // PBKDF2-HMAC-SHA256, P = "passwd", S = "salt", c = 1: the first 32 bytes of the RFC's vector.
        val derived = TutorAccess.derive("passwd", "salt".toByteArray(), 1)

        assertEquals(
            "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc",
            derived.joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun `a wrong code doesn't open the tutor mode`() {
        assertNull(TutorAccess.check(""))
        assertNull(TutorAccess.check("tutor"))
        assertNull(TutorAccess.check("IT-specialty2026"))
    }

    @Test
    fun `an entry from tools tutor_code py opens with its code and names its tutor`() {
        // Made by tools/tutor_code.py for a throwaway code, salt 00…0f: the script and the app agree.
        val fixture = TutorAccess.Tutor(
            "fixture",
            byteArrayOf(105, -66, -124, -107, 45, -15, 42, -101, -117, 113, 77, 108, -118, 22, 12, -67, -38, -73, -88, 7, -13, -105, 84, -93, 41, 110, 116, -120, -94, -69, 1, 73),
            byteArrayOf(120, 127, -39, -85, -5, -3, 104, 9, 21, 92, -77, -28, -50, 66, 58, -69),
        )

        assertEquals("fixture", TutorAccess.check("not-a-real-code-42", listOf(fixture)))
        assertEquals("Spaces around it don't matter", "fixture", TutorAccess.check("  not-a-real-code-42 ", listOf(fixture)))
        assertNull(TutorAccess.check("not-a-real-code-43", listOf(fixture)))
    }

    @Test
    fun `only listed tutors stay tutors, the old shared code is gone`() {
        assertTrue(TutorAccess.isActive("t1"))
        assertFalse(TutorAccess.isActive(TutorAccess.SHARED))
        assertFalse(TutorAccess.isActive("removed-tutor"))
    }

    @Test
    fun `the real code opens it`() {
        // The code itself is never in the repository: pass it as LECTURIAL_TUTOR_CODE to check.
        val code = System.getenv("LECTURIAL_TUTOR_CODE")
        assumeTrue(!code.isNullOrBlank())

        assertNotNull(TutorAccess.check(code!!))
        assertNotNull("Spaces around it don't matter", TutorAccess.check("  $code  "))
    }
}
