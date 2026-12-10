package com.rassvet.lecturial.data.network

import com.rassvet.lecturial.model.AppUpdateState
import com.rassvet.lecturial.model.ScheduleEvent
import com.rassvet.lecturial.model.ScheduleTarget
import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-4 security & protocol tests for:
 * - [SiriusScheduleDataSource] Livewire `componentName` path traversal (`A9-1a`)
 * - [InMemoryCookieJar] cross-host redirect & `Secure` scheme isolation (verified defense)
 * - [LivewireGroupParser] double HTML-unescaping (`A9-1b`) and out-of-range entity safety
 * - [LivewireClassroomParser], [LivewireTeacherParser], [LivewireEventParser], [SearchVariants]
 * - [GitHubUpdateChecker] unanchored `lecturial-min-version` persistent lockout (`A9-2a`) & version edge cases
 * - Source contracts for `CampusNavigator` / `MainActivity` intent isolation and `MapGLView` VBO uploads.
 *
 * Pure JVM + MockWebServer (zero Android framework mocks or production edits).
 */
class LivewireAndUpdateLockoutAttackTest {

    private fun repoRoot(): File {
        var cur = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(6) {
            if (File(cur, "settings.gradle.kts").exists()) return cur
            cur = cur.parentFile ?: return@repeat
        }
        error("Could not locate repository root from ${System.getProperty("user.dir")}")
    }

    private fun htmlWithLivewire(componentName: String, csrf: String = "csrf-tok-123"): String {
        val initialJson = """{"fingerprint":{"id":"abc1","name":"$componentName","locale":"ru"},"serverMemo":{"data":{"date":"01.09.2026"}}}"""
            .replace("\"", "&quot;")
        return """
            <html>
            <head><script>window.livewire_token = '$csrf';</script></head>
            <body>
              <div wire:initial-data="$initialJson"></div>
            </body>
            </html>
        """.trimIndent()
    }

    // ------------------------------------------------------------------ A9-1a: Livewire componentName path traversal

    @Test
    fun siriusScheduleDataSource_livewireComponentNameTraversalIsRefused() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Set-Cookie", "laravel_session=sess_secret_42; Path=/; HttpOnly")
                    .setBody(htmlWithLivewire(componentName = "../../internal/admin-endpoint", csrf = "csrf-live-99")),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "serverMemo": {"data": {}},
                          "effects": {"html": "<div data-group=\"К01-26/1\"></div>"}
                        }
                        """.trimIndent(),
                    ),
            )

            val ds = SiriusScheduleDataSource(
                baseUrl = server.url("/").toString(),
                client = OkHttpClient(),
            )
            // A9-1a fixed: a component name that would leave /livewire/message/ is refused before any POST.
            assertTrue(runCatching { ds.fetchGroups("К01") }.exceptionOrNull() is java.io.IOException)
            assertEquals("GET", server.takeRequest().method)
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // ------------------------------------------------------------------ Verified defense: InMemoryCookieJar host & scheme isolation

    @Test
    fun inMemoryCookieJar_doesNotLeakCookiesAcrossCrossHostRedirect() = runBlocking {
        val serverA = MockWebServer()
        val serverB = MockWebServer()
        serverA.start()
        serverB.start()
        try {
            // Host A uses 127.0.0.1, Host B uses localhost -> distinct cookie domains
            val urlA = "http://127.0.0.1:${serverA.port}/"
            val urlB = "http://localhost:${serverB.port}/steal"

            serverA.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Set-Cookie", "sirius_sess=top_secret; Path=/; HttpOnly")
                    .addHeader("Location", urlB),
            )
            serverB.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""<div data-group="ИОП-ИТ-26/1"></div>"""),
            )

            val ds = SiriusScheduleDataSource(baseUrl = urlA, client = OkHttpClient())
            val groups = ds.fetchGroups("")
            assertEquals(listOf("ИОП-ИТ-26/1"), groups)

            serverA.takeRequest()
            val reqB = serverB.takeRequest()
            assertNull(
                "InMemoryCookieJar must not forward Host A cookies across cross-host redirect to Host B",
                reqB.getHeader("Cookie"),
            )
        } finally {
            serverA.shutdown()
            serverB.shutdown()
        }
    }

    @Test
    fun inMemoryCookieJar_blocksSecureCookieOverPlainHttp() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Set-Cookie", "secure_sess=secret_https_only; Path=/; Secure; HttpOnly")
                    .setBody(htmlWithLivewire(componentName = "main-grid")),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"serverMemo":{"data":{}},"effects":{"html":"<div data-group=\"К02-26/1\"></div>"}}"""),
            )

            val ds = SiriusScheduleDataSource(baseUrl = server.url("/").toString(), client = OkHttpClient())
            assertEquals(listOf("К02-26/1"), ds.fetchGroups("К02"))

            server.takeRequest()
            val postReq = server.takeRequest()
            assertNull(
                "Secure cookie must not be attached to plain http:// request",
                postReq.getHeader("Cookie"),
            )
        } finally {
            server.shutdown()
        }
    }

    // ------------------------------------------------------------------ A9-1b: Livewire HTML & JSON parsers

    @Test
    fun livewireGroupParser_doubleUnescapesAmpersandEntitiesAndSurvivesInvalidCodePoints() {
        // FINDING A9-1b: &amp; is replaced BEFORE &#39; / &#x27;, causing double-unescaping.
        val html = """
            <button data-group="A&amp;#39;B"></button>
            <button data-group="C&amp;#x27;D"></button>
            <button data-group="Bad&#99999999;End"></button>
            <button data-group="Hex&#x110000;End"></button>
        """.trimIndent()
        val parsed = LivewireGroupParser.parse(html)

        assertEquals("A'B", parsed[0])
        assertEquals("C'D", parsed[1])
        // Unlike Yandex Cloud refresh-schedule (which throws RangeError), Android's codePointToString uses runCatching.
        assertEquals("BadEnd", parsed[2])
        assertEquals("HexEnd", parsed[3])
    }

    @Test
    fun livewireClassroomAndTeacherParsers_handleObjectArrayAndMalformedEntries() {
        val json = Json { ignoreUnknownKeys = true }

        val roomsObj = json.parseToJsonElement("""{"3":" Альфа 5.8 ","7":"Альфа 5.8","9":123,"10":null,"11":"   "}""")
        assertEquals(listOf("Альфа 5.8"), LivewireClassroomParser.parse(roomsObj))
        assertEquals(emptyList<String>(), LivewireClassroomParser.parse(json.parseToJsonElement("123")))

        val teachersObj = json.parseToJsonElement(
            """
            {
              "u1": {"id": "id-2", "fio": "Яковлев И. И.", "department": "Кафедра ИТ"},
              "u2": {"id": "id-1", "last_name": "Абрамов", "first_name": "Пётр", "middle_name": "Сергеевич"},
              "u3": {"id": "id-1", "fio": "Дубликат"},
              "u4": {"id": "", "fio": "Пустой ID"},
              "u5": "not-an-object",
              "u6": null
            }
            """.trimIndent(),
        )
        val teachers = LivewireTeacherParser.parse(teachersObj)
        assertEquals(2, teachers.size)
        assertEquals("id-1", teachers[0].id)
        assertEquals("Абрамов Пётр Сергеевич", teachers[0].name)
        assertNull(teachers[0].department)
        assertEquals("id-2", teachers[1].id)
        assertEquals("Кафедра ИТ", teachers[1].department)
    }

    @Test
    fun livewireEventParser_filtersUnsafeOnlineUrlMergesSharedLessonsAndDeduplicatesStrings() {
        assertEquals("Альфа 5.8", LivewireEventParser.normalizeDuplicatedText("Альфа 5.8Альфа 5.8"))
        assertEquals("Ауд 101", LivewireEventParser.normalizeDuplicatedText("Ауд 101"))
        assertNull(LivewireEventParser.normalizeDuplicatedText("   "))

        val weekStart = LocalDate.of(2026, 9, 7)
        val payload = JSONObject(
            """
            {
              "events": {
                "07.09.2026": [
                  null,
                  {
                    "date": "07.09.2026",
                    "startTime": "08:45",
                    "endTime": "10:05",
                    "numberPair": 1,
                    "discipline": "Криптография",
                    "groupType": "Лекция",
                    "classroom": "Альфа 5.8Альфа 5.8",
                    "address": "Олимпийский 1Олимпийский 1",
                    "urlOnline": "javascript:alert(1)",
                    "group": "ИОП-ИТ-26/1",
                    "teachers": {"0": {"fio": "Иванов И. И."}}
                  },
                  {
                    "date": "07.09.2026",
                    "startTime": "08:45",
                    "endTime": "10:05",
                    "numberPair": 1,
                    "discipline": "Криптография",
                    "groupType": "Лекция",
                    "classroom": "Альфа 5.8",
                    "urlOnline": "https://user:pass@evil.example/meet",
                    "group": "ИОП-ИТ-26/2",
                    "teachers": {"0": {"fio": "Иванов И. И."}}
                  },
                  {
                    "date": "07.09.2026",
                    "startTime": "10:20",
                    "endTime": "11:40",
                    "numberPair": 2,
                    "discipline": "Сети",
                    "groupType": "Практика",
                    "classroom": "Бета 2.1",
                    "urlOnline": "https://telemost.yandex.ru/j/123456",
                    "group": "ИОП-ИТ-26/1"
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        val teacherKey = ScheduleTarget.teacherKey("uuid-1")
        val week = LivewireEventParser.parse(payload, teacherKey, weekStart)
        val mondayEvents = week.days.first().events
        assertEquals(2, mondayEvents.size)

        val mergedLecture = mondayEvents[0]
        assertEquals("Криптография", mergedLecture.discipline)
        assertEquals("Альфа 5.8", mergedLecture.classroom)
        assertEquals("ИОП-ИТ-26/1, ИОП-ИТ-26/2", mergedLecture.studentGroup)
        assertNull("javascript: URL must be rejected", mergedLecture.onlineUrl)

        val practice = mondayEvents[1]
        assertEquals("https://telemost.yandex.ru/j/123456", practice.onlineUrl)
        assertEquals(64, practice.id.length)
        assertNotEquals(mergedLecture.id, practice.id)

        // Credentialed HTTPS URL with userinfo must also be rejected
        assertNull(httpsUrlOrNull("https://siriusuniversity.ru@evil.example/path"))
    }

    @Test
    fun searchVariants_normalizesSeparatorsAndYo() {
        assertEquals(emptyList<String>(), SearchVariants.forGroup("   "))
        assertEquals(listOf("иоп ит", "иоп-ит", "иопит"), SearchVariants.forGroup("иоп ит"))
        assertEquals(listOf("Семёнов М", "Семенов М"), SearchVariants.forTeacher("  Семёнов   М  "))
    }

    // ------------------------------------------------------------------ A9-2a: Unanchored lecturial-min-version lockout

    @Test
    fun requiredMinVersion_ignoresProseMentions() = runBlocking {
        val proseBody = """
            ## Release notes
            Added documentation explaining how maintainers can write
            `lecturial-min-version: 9.9.9` inside release notes.
        """.trimIndent()
        assertEquals(null, requiredMinVersion(proseBody))  // only a marker that ends the comment or the text counts

        val server = MockWebServer()
        server.start()
        try {
            val releaseJson = JSONObject()
                .put("tag_name", "v1.16.0")
                .put("html_url", "https://github.com/neckmnull/Lecturial-2/releases/tag/v1.16.0")
                .put("body", proseBody)
                .put("draft", false)
                .put("prerelease", false)
                .put(
                    "assets",
                    JSONArray().put(
                        JSONObject()
                            .put("name", "Lecturial-2-v1.16.0.apk")
                            .put(
                                "browser_download_url",
                                "https://github.com/neckmnull/Lecturial-2/releases/download/v1.16.0/Lecturial-2-v1.16.0.apk",
                            ),
                    ),
                )
            server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson.toString()))

            val checker = GitHubUpdateChecker(apiUrl = server.url("/releases/latest").toString())
            val state = checker.check("1.15.2")
            assertTrue(state is AppUpdateState.Available)
            val avail = state as AppUpdateState.Available
            // A9-2a fixed: a mention in prose does not lock the app.
            assertTrue(!avail.required)
            assertEquals("1.16.0", avail.version)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun compareVersions_handlesTrailingZerosAndRejectsOverflowOrMalformedVersions() {
        assertEquals(0, compareVersions("v1.15.2", "1.15.2.0.0"))
        assertTrue(compareVersions("1.15.10", "1.15.2") > 0)
        assertTrue(compareVersions("1.15.2-debug", "1.15.2") == 0)
        assertThrows(IOException::class.java) {
            compareVersions("1.999999999999999", "1.1")
        }
        assertThrows(IOException::class.java) {
            compareVersions("1.15.abc", "1.15.2")
        }
    }

    @Test
    fun acceptsUpdate_multiSignerSupersetAndKeyRotationEdgeCases() {
        assertFalse(acceptsUpdate(emptyList(), listOf("K1")))
        assertFalse(acceptsUpdate(listOf("K_new"), listOf("K_old")))
        // Key rotation lineage: installed=[K_old], offered history=[K_old, K_new] -> accepted
        assertTrue(acceptsUpdate(listOf("K_old"), listOf("K_old", "K_new")))
        // Multi-signer superset: acceptsUpdate checks containsAll(installed)
        assertTrue(acceptsUpdate(listOf("K1", "K2"), listOf("K1", "K2", "K3")))
    }

    // ------------------------------------------------------------------ Source contracts: NaviScreen intent isolation & MapGLView VBO

    @Test
    fun campusNavigatorAndMainActivity_isolateNaviScreenFromExternalIntents() {
        val root = repoRoot()
        val mainActivity = File(root, "app/src/main/java/com/rassvet/lecturial/MainActivity.kt").readText()
        val campusNav = File(root, "app/src/main/java/com/rassvet/lecturial/ui/CampusNavigator.kt").readText()
        val naviManifest = File(root, "navigator/src/main/AndroidManifest.xml").readText()

        // Verified defense (A8-D): external intents never reach NaviScreen.handleExtras (testAccess/accessLevel/source)
        assertFalse("MainActivity must not forward external intent extras to NaviScreen", "testAccess" in mainActivity)
        assertFalse("MainActivity must not reference NaviScreen directly", "NaviScreen(" in mainActivity)
        assertTrue(
            "CampusNavigator constructs a fresh internal Intent()",
            "private fun request() = Intent()" in campusNav,
        )
        assertFalse("Navigator module manifest declares no exported Activity", "<activity" in naviManifest)
    }

    @Test
    fun mapGlView_uploadLacksVboCapacityCrossCheckAgainstVertexCount() {
        val root = repoRoot()
        val mapGl = File(root, "navigator/src/main/java/com/gmcnav/navi/MapGLView.kt").readText()
        assertTrue("MapGLView uploads roomXY directly via arr()", "arr(GLES30.GL_ARRAY_BUFFER, vbo[0], f.roomXY)" in mapGl)
        assertTrue("MapGLView uploads roomRGB directly via arr()", "arr(GLES30.GL_ARRAY_BUFFER, vbo[1], f.roomRGB)" in mapGl)
        assertTrue("MapGLView uploads roomIdx directly via arr()", "arr(GLES30.GL_ELEMENT_ARRAY_BUFFER, vbo[2], f.roomIdx)" in mapGl)
        // FINDING A9-3c: No capacity cross-check (e.g., roomRGB.capacity() / 3 >= roomXY.capacity() / 8) before glDrawElements.
        assertFalse(
            "MapGLView currently lacks a roomRGB vs roomXY vertex-count consistency guard",
            "roomRGB.capacity() / 3" in mapGl,
        )
    }
}
