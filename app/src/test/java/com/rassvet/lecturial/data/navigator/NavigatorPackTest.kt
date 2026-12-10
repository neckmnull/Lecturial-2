package com.rassvet.lecturial.data.navigator

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** The app opens exactly what tools/navi_pack.py writes (fixture made by its encrypt() with a throwaway test key). */
class NavigatorPackTest {
    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
    private val blob = Base64.getDecoder().decode("ZGVmZ2hpamtsbW5vJH69EgybP/9SQjGJrAxKjSOhbSr/CYAGcKgeC04J97frKDDulaOWsA==")

    @Test
    fun `a pack from the packer decrypts`() {
        assertEquals("lecturial navi pack test", String(NavigatorPack.decrypt(blob, key)))
    }

    @Test
    fun `a wrong key or a changed byte is refused`() {
        val other = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        assertThrows(java.security.GeneralSecurityException::class.java) { NavigatorPack.decrypt(blob, other) }
        val broken = blob.copyOf().also { it[20] = (it[20] + 1).toByte() }
        assertThrows(java.security.GeneralSecurityException::class.java) { NavigatorPack.decrypt(broken, key) }
    }
}
