package com.rassvet.lecturial.model

import java.io.IOException
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The tutor code is checked by the server (tutor_unlock / tutor_active in supabase/schema.sql), not in the APK. */
class TutorAccessTest {
    private fun withServer(vararg answers: Pair<Int, String>, block: suspend (url: String, server: MockWebServer) -> Unit) {
        val server = MockWebServer()
        answers.forEach { (code, body) -> server.enqueue(MockResponse.Builder().code(code).body(body).build()) }
        server.start()
        try {
            runBlocking { block(server.url("/").toString(), server) }
        } finally {
            server.close()
        }
    }

    @Test
    fun `a right code gives the tutor id, a wrong one null, and only the trimmed code is sent`() =
        withServer(200 to "\"t2\"", 200 to "null") { url, server ->
            assertEquals("t2", TutorAccess.check("  abc  ", url, "anon-key"))
            val request = server.takeRequest()
            assertEquals("/rest/v1/rpc/tutor_unlock", request.url.encodedPath)
            assertEquals("anon-key", request.headers["apikey"])
            assertEquals("{\"p_code\":\"abc\"}", request.body?.utf8())
            assertNull(TutorAccess.check("wrong", url, "anon-key"))
        }

    @Test
    fun `too many wrong codes and a server failure are told apart from a wrong code`() =
        withServer(
            400 to "{\"code\":\"54000\",\"message\":\"too many attempts\"}",
            503 to "",
        ) { url, _ ->
            for (expected in listOf("Слишком много попыток", "Сервер ответил 503")) {
                try {
                    TutorAccess.check("abc", url, "k")
                    fail("expected IOException")
                } catch (e: IOException) {
                    assertTrue(e.message, e.message!!.startsWith(expected))
                }
            }
        }

    @Test
    fun `the server decides who stays a tutor, and offline the mode stays`() =
        withServer(200 to "true", 200 to "false", 500 to "") { url, server ->
            assertEquals(true, TutorAccess.isActive("t1", url, "k"))
            assertEquals("{\"p_id\":\"t1\"}", server.takeRequest().body?.utf8())
            assertEquals(false, TutorAccess.isActive(TutorAccess.SHARED, url, "k"))
            assertNull(TutorAccess.isActive("t1", url, "k"))
            assertNull("no server in this build", TutorAccess.isActive("t1", "", ""))
        }

    @Test
    fun `no tutor codes or hashes are left in the app`() {
        val source = java.io.File("src/main/java/com/rassvet/lecturial/model/TutorAccess.kt").readText()
        assertFalse(source.contains("byteArrayOf("))
        assertFalse(source.contains("PBKDF2"))
    }
}
