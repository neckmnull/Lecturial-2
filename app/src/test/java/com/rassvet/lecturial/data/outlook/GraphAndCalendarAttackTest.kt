package com.rassvet.lecturial.data.outlook

import com.rassvet.lecturial.data.SyncedEntriesFile
import com.rassvet.lecturial.data.devicecalendar.providerTimes
import com.rassvet.lecturial.data.syncSummary
import com.rassvet.lecturial.model.CalendarEntry
import com.rassvet.lecturial.model.LESSON_MARK
import com.rassvet.lecturial.model.SyncPlan
import com.rassvet.lecturial.model.SyncedEntry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Wave-3 OAuth / Microsoft Graph API & Device Calendar attack-vector tests.
 *
 * Tests @odata.nextLink token exfiltration / path traversal / pagination DoS,
 * unencoded calendarId & remoteId OData batch path injection, 401 refresh retry,
 * plain-text body XSS mitigation, and DeviceCalendar SQL-injection resistance.
 */
class GraphAndCalendarAttackTest {

    private lateinit var graphServer: MockWebServer
    private lateinit var attackerServer: MockWebServer

    @Before
    fun setUp() {
        graphServer = MockWebServer().apply { start() }
        attackerServer = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        graphServer.shutdown()
        attackerServer.shutdown()
    }

    private fun baseUrl(): String = graphServer.url("/v1.0").toString().trimEnd('/')

    private fun sampleEntry(key: String = "lesson:1", subject: String = "Алгебра <script>alert(1)</script>") = CalendarEntry(
        key = key,
        subject = subject,
        date = LocalDate.of(2026, 12, 10),
        start = LocalDateTime.of(2026, 12, 10, 9, 0),
        end = LocalDateTime.of(2026, 12, 10, 10, 30),
        allDay = false,
        location = "К9",
        body = "<b>XSS</b>\n$LESSON_MARK",
        reminderMinutes = 15,
    )

    // -------------------------------------------------------------------------
    // 1. @odata.nextLink SSRF / Bearer Token Exfiltration / Path Traversal / DoS
    // -------------------------------------------------------------------------

    @Test
    fun `markedEvents refuses cross-origin odata nextLink without leaking Bearer token`() = runBlocking {
        val attackerLink = attackerServer.url("/steal-token").toString()
        graphServer.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("value", JSONArray())
                    .put("@odata.nextLink", attackerLink)
                    .toString(),
            ),
        )
        val graph = GraphCalendar(OkHttpClient(), { "SECRET_BEARER_TOKEN" }, baseUrl(), ZoneOffset.UTC)
        val events = graph.markedEvents("cal-1", LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 11))

        assertTrue(events.isEmpty())
        assertEquals(1, graphServer.requestCount)
        assertEquals(0, attackerServer.requestCount)
    }

    @Test
    fun `odata nextLink outside v1_0 is not followed`() = runBlocking {
        graphServer.enqueue(
            MockResponse().setBody(JSONObject().put("value", JSONArray()).put("@odata.nextLink", "${baseUrl()}/../beta/me/messages?top=1").toString()),
        )
        val graph = GraphCalendar(OkHttpClient(), { "SECRET_BEARER_TOKEN" }, baseUrl(), ZoneOffset.UTC)
        assertTrue(graph.markedEvents("cal-1", LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 11)).isEmpty())
        assertEquals(1, graphServer.requestCount)
    }

    @Test
    fun `EMPIRICAL FINDING - startsWith baseUrl without trailing slash permits authority confusion on root baseUrl`() {
        val rootBase = "https://graph.example.com"
        val userinfoSpoof = "https://graph.example.com@evil.example/steal"
        val suffixSpoof = "https://graph.example.com.evil.example/steal"

        // Replicates GraphCalendar.kt:84 exact predicate: nextLink.startsWith(baseUrl)
        assertTrue(userinfoSpoof.startsWith(rootBase))
        assertTrue(suffixSpoof.startsWith(rootBase))
        assertEquals("evil.example", userinfoSpoof.toHttpUrl().host)
        assertEquals("graph.example.com.evil.example", suffixSpoof.toHttpUrl().host)
    }

    @Test
    fun `EMPIRICAL FINDING - markedEvents follows chained odata nextLink pages with no page cap`() = runBlocking {
        val pageCount = 5
        for (i in 1..pageCount) {
            val body = JSONObject().put(
                "value",
                JSONArray().put(
                    JSONObject()
                        .put("id", "ev-$i")
                        .put("subject", "Пара $i")
                        .put("start", JSONObject().put("dateTime", "2026-12-10T09:00:00"))
                        .put("end", JSONObject().put("dateTime", "2026-12-10T10:30:00"))
                        .put("body", JSONObject().put("content", "Текст\n$LESSON_MARK")),
                ),
            )
            if (i < pageCount) body.put("@odata.nextLink", "${baseUrl()}/me/calendars/cal-1/calendarView?page=${i + 1}")
            graphServer.enqueue(MockResponse().setBody(body.toString()))
        }

        val graph = GraphCalendar(OkHttpClient(), { "tok" }, baseUrl(), ZoneOffset.UTC)
        val events = graph.markedEvents("cal-1", LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 11))
        assertEquals(pageCount, events.size)
        assertEquals(pageCount, graphServer.requestCount)
    }

    // -------------------------------------------------------------------------
    // 2. Unencoded calendarId & remoteId OData Path Injection
    // -------------------------------------------------------------------------

    @Test
    fun `calendarId is encoded as one path segment`() = runBlocking {
        graphServer.enqueue(MockResponse().setBody("""{"value":[]}"""))
        val graph = GraphCalendar(OkHttpClient(), { "SECRET_TOKEN" }, baseUrl(), ZoneOffset.UTC)
        graph.markedEvents("../../messages#", LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 11))
        val path = graphServer.takeRequest().path.orEmpty()
        assertTrue(path, path.startsWith("/v1.0/me/calendars/..%2F..%2Fmessages%23/calendarView?"))
    }

    @Test
    fun `SyncedEntry remoteId is encoded as one path segment in the batch`() = runBlocking {
        graphServer.enqueue(
            MockResponse().setBody(
                JSONObject().put(
                    "responses",
                    JSONArray()
                        .put(JSONObject().put("id", "0").put("status", 200))
                        .put(JSONObject().put("id", "1").put("status", 204)),
                ).toString(),
            ),
        )
        val graph = GraphCalendar(OkHttpClient(), { "SECRET_TOKEN" }, baseUrl(), ZoneOffset.UTC)
        val entry = sampleEntry("k1")
        val plan = SyncPlan(
            create = emptyList(),
            update = listOf(SyncedEntry("k1", "../../me/messages/msg1", "old-fp", entry.date) to entry),
            delete = listOf(SyncedEntry("k2", "../../me/drive/root", "old-fp", entry.date)),
        )
        graph.apply("cal-1", plan, listOf(plan.update.single().first, plan.delete.single()))
        val batchRequests = JSONObject(graphServer.takeRequest().body.readUtf8()).getJSONArray("requests")
        assertEquals("/me/events/..%2F..%2Fme%2Fmessages%2Fmsg1", batchRequests.getJSONObject(0).getString("url"))
        assertEquals("/me/events/..%2F..%2Fme%2Fdrive%2Froot", batchRequests.getJSONObject(1).getString("url"))
    }

    @Test
    fun `GraphCalendar retries once on 401 sanitizes errors and handles 404 and 429`() = runBlocking {
        val forceFlags = mutableListOf<Boolean>()
        val graph = GraphCalendar(
            OkHttpClient(),
            { force ->
                forceFlags += force
                if (force) "FRESH_TOKEN" else "STALE_TOKEN"
            },
            baseUrl(),
            ZoneOffset.UTC,
        )

        // 401 -> refreshes token once -> 200 succeeds.
        graphServer.enqueue(MockResponse().setResponseCode(401))
        graphServer.enqueue(MockResponse().setBody("""{"displayName":"Student","mail":"s@sirius.ru"}"""))
        val acct = graph.account()
        assertEquals("s@sirius.ru", acct.email)
        assertEquals(listOf(false, true), forceFlags)
        assertEquals("Bearer STALE_TOKEN", graphServer.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer FRESH_TOKEN", graphServer.takeRequest().getHeader("Authorization"))

        // Double 401 -> throws sanitized IOException without exposing token.
        graphServer.enqueue(MockResponse().setResponseCode(401))
        graphServer.enqueue(MockResponse().setResponseCode(401))
        val err401 = assertThrows(IOException::class.java) { runBlocking { graph.account() } }
        assertFalse(err401.message.orEmpty().contains("FRESH_TOKEN"))
        assertTrue(err401.message.orEmpty().contains("Microsoft"))

        // 404 -> GraphNotFoundException.
        graphServer.enqueue(MockResponse().setResponseCode(404))
        assertThrows(GraphNotFoundException::class.java) { runBlocking { graph.account() } }

        // 429 -> rate limit IOException.
        graphServer.enqueue(MockResponse().setResponseCode(429))
        val err429 = assertThrows(IOException::class.java) { runBlocking { graph.account() } }
        assertTrue(err429.message.orEmpty().contains("подождать"))

        // 500 with non-JSON HTML body -> generic HTTP 500 IOException without JSONException crash.
        graphServer.enqueue(MockResponse().setResponseCode(500).setBody("<html>Bad Gateway</html>"))
        val err500 = assertThrows(IOException::class.java) { runBlocking { graph.account() } }
        assertTrue(err500.message.orEmpty().contains("500"))
    }

    @Test
    fun `GraphCalendar chunks batches at 20 handles partial 404 and forces plain-text event bodies`() = runBlocking {
        val creates = (1..25).map { sampleEntry("lesson:$it", "Предмет $it") }
        val staleUpdate = SyncedEntry("u1", "ev-gone", "fp", LocalDate.of(2026, 12, 10))
        val deleteGone = SyncedEntry("d1", "ev-del-404", "fp", LocalDate.of(2026, 12, 10))
        val plan = SyncPlan(
            create = creates,
            update = listOf(staleUpdate to sampleEntry("u1", "Обновлённый")),
            delete = listOf(deleteGone),
        )

        // Chunk 1: 20 creates; Chunk 2: 5 creates + 1 update (404) + 1 delete (404).
        val resp1 = JSONArray().apply {
            for (i in 0 until 20) put(JSONObject().put("id", "$i").put("status", 201).put("body", JSONObject().put("id", "new-$i")))
        }
        val resp2 = JSONArray().apply {
            for (i in 0 until 5) put(JSONObject().put("id", "$i").put("status", 201).put("body", JSONObject().put("id", "new-${20 + i}")))
            put(JSONObject().put("id", "5").put("status", 404))
            put(JSONObject().put("id", "6").put("status", 404))
        }
        graphServer.enqueue(MockResponse().setBody(JSONObject().put("responses", resp1).toString()))
        graphServer.enqueue(MockResponse().setBody(JSONObject().put("responses", resp2).toString()))

        val graph = GraphCalendar(OkHttpClient(), { "tok" }, baseUrl(), ZoneOffset.UTC)
        val result = graph.apply("cal-1", plan, listOf(staleUpdate, deleteGone))

        assertEquals(2, graphServer.requestCount)
        assertEquals(25, result.created)
        assertEquals(0, result.updated)
        assertEquals(1, result.deleted) // 404 on DELETE counts as deleted
        assertEquals(1, result.failed)  // 404 on UPDATE removes stale entry & counts as failed
        assertFalse(result.synced.any { it.key == "u1" || it.key == "d1" })

        // Verify plain-text body contentType defense against HTML/script injection in Outlook clients.
        val eventPayload = graph.eventJson(sampleEntry())
        assertEquals("text", eventPayload.getJSONObject("body").getString("contentType"))
        val firstBatchReq = graphServer.takeRequest()
        assertTrue(firstBatchReq.getHeader("Prefer").orEmpty().contains("""outlook.body-content-type="text""""))
    }

    // -------------------------------------------------------------------------
    // 4. SyncedEntriesFile & DeviceCalendar SQL-injection resistance
    // -------------------------------------------------------------------------

    @Test
    fun `SyncedEntriesFile handles corruption atomically and DeviceCalendar stillPresent blocks SQL injection via toLongOrNull`() {
        val dir = Files.createTempDirectory("synced_entries_test").toFile()
        try {
            val file = File(dir, "device_calendar_synced.json")
            val store = SyncedEntriesFile(file)
            assertTrue(store.load().isEmpty())

            // Corrupt JSON degrades safely to emptyList.
            file.writeText("{not-json-array")
            assertTrue(store.load().isEmpty())

            val entries = listOf(
                SyncedEntry("k1", "1042", "fp1", LocalDate.of(2026, 12, 10)),
                SyncedEntry("k2", "1) OR 1=1 --", "fp2", LocalDate.of(2026, 12, 10)),
                SyncedEntry("k3", "1; DROP TABLE Events;--", "fp3", LocalDate.of(2026, 12, 10)),
            )

            // EMPIRICAL FINDING (CalendarSyncSupport.kt:70): partial.renameTo(file) ignores its Boolean
            // return value (unlike NavigatorPack.kt:133 / GitHubUpdateChecker.kt:153-156). On platforms
            // where File.renameTo fails on an existing destination (e.g. Windows NTFS), save() silently
            // drops the update and leaves .part behind; deleting first succeeds cleanly on all OSes.
            val partFile = File(dir, "device_calendar_synced.json.part")
            store.save(entries)
            if (partFile.exists()) {
                // Non-POSIX renameTo failed on existing destination without throwing.
                assertTrue("Old corrupt file stayed intact when renameTo silently returned false", store.load().isEmpty())
                partFile.delete()
                file.delete()
                store.save(entries)
            }
            assertFalse("Temporary .part file must be renamed away on clean save", partFile.exists())
            val loaded = store.load()
            assertEquals(3, loaded.size)

            // Replicate DeviceCalendar.kt:105 filtering: only numeric Long IDs can enter IN (...).
            val sqlIds = loaded.mapNotNull { it.remoteId.toLongOrNull() }
            assertEquals(listOf(1042L), sqlIds)
            assertNull("1) OR 1=1 --".toLongOrNull())

            store.delete()
            assertFalse(file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `providerTimes clamps degenerate all-day end date and syncSummary formats Russian plurals`() {
        val moscow = ZoneId.of("Europe/Moscow")
        val sameDayAllDay = sampleEntry().copy(
            allDay = true,
            start = LocalDateTime.of(2026, 12, 10, 0, 0),
            end = LocalDateTime.of(2026, 12, 10, 0, 0),
        )
        val times = providerTimes(sameDayAllDay, moscow)
        assertEquals("UTC", times.zone)
        assertEquals(24 * 60 * 60 * 1000L, times.end - times.start)

        val timed = providerTimes(sampleEntry(), moscow)
        assertEquals("Europe/Moscow", timed.zone)
        assertEquals(90 * 60 * 1000L, timed.end - timed.start)

        assertEquals("В календаре 1 событие · добавлено 1, изменено 0, удалено 0", syncSummary(1, 1, 0, 0, 0))
        assertEquals("В календаре 12 событий · не прошло 2, повторим позже", syncSummary(12, 0, 0, 0, 2))
    }
}
