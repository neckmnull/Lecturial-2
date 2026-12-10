package com.rassvet.lecturial.data.supabase

import com.rassvet.lecturial.data.network.ScheduleRemoteDataSource
import com.rassvet.lecturial.model.ScheduleDay
import com.rassvet.lecturial.model.ScheduleEvent
import com.rassvet.lecturial.model.ScheduleTarget
import com.rassvet.lecturial.model.ScheduleWeek
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate

class CuratorSecurityTest {
    private val monday = LocalDate.of(2026, 12, 14)
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()

    @Before
    fun startServer() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stopServer() {
        server.close()
    }

    private fun pair(
        start: String,
        end: String,
        discipline: String,
        date: LocalDate = monday,
        room: String? = "Альфа 4.4",
        comment: String? = null,
        onlineUrl: String? = null,
        studentGroup: String? = null,
        id: String = "$date-$start-$discipline",
    ) = ScheduleEvent(
        id = id,
        date = date,
        startTime = start,
        endTime = end,
        pairNumber = null,
        discipline = discipline,
        type = "Практика",
        classroom = room,
        address = null,
        teachers = listOf("Иванов И. И."),
        comment = comment,
        onlineUrl = onlineUrl,
        studentGroup = studentGroup,
    )

    private fun override(
        action: ScheduleOverride.Action,
        startTime: String,
        groupName: String = "ИОП-ИТ-26/1",
        date: LocalDate = monday,
        id: String = "ov-1",
    ) = ScheduleOverride(
        id = id,
        groupName = groupName,
        date = date,
        startTime = startTime,
        action = action,
    )

    private class StubScheduleSource(
        private val provider: (group: String, weekStart: LocalDate) -> ScheduleWeek,
    ) : ScheduleRemoteDataSource {
        override suspend fun fetchWeek(group: String, weekStart: LocalDate): ScheduleWeek =
            provider(group, weekStart)
    }

    private fun supabaseClient(cache: File? = null): SupabaseSchedule = SupabaseSchedule(
        url = server.url("/").toString().trimEnd('/'),
        key = "test-pub-key",
        http = http,
        cache = cache,
    )

    // -------------------------------------------------------------------------
    // 1. PostgREST filter injection attacks on revertFilter & overrideBody
    // -------------------------------------------------------------------------

    @Test
    fun `revertFilter escapes hostile startTime payloads inside PostgREST double quotes`() {
        val payloads = listOf(
            "10:00\"),id.neq.0",
            "\"or(id.not.is.null)\"",
            "\\\"or(id.not.is.null)\\\"",
            "\\",
            "\\\\",
            "\\\\\"\"",
            "\\\"",
            "\\\\\"",
            "09:00),group_name.eq.ALL,(start_time.eq.09:00",
            "09:00\n\t\"injected\"",
            "09:00\r\n),id.neq.0",
            "09:00\\",
            "",
            "\"\"",
        )

        for (hostile in payloads) {
            val filter = revertFilter("ИОП-ИТ-26/1", monday, hostile, "site-event-1")
            assertEquals(listOf("group_name", "date", "or"), filter.map { it.first })
            val map = filter.toMap()
            assertEquals("eq.ИОП-ИТ-26/1", map["group_name"])
            assertEquals("eq.2026-12-14", map["date"])

            val expectedQuoted = "\"" + hostile.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            val orValue = map.getValue("or")
            assertEquals("(start_time.eq.$expectedQuoted,new_start_time.eq.$expectedQuoted)", orValue)
            assertSafePostgRestOrFilter(orValue, hostile)
        }
    }

    @Test
    fun `revertFilter routes exact override prefix to id filter and non-prefix variants to composite filter`() {
        assertEquals(
            listOf("id" to "eq.abc-123"),
            revertFilter("ИОП-ИТ-26/1", monday, "10:40", "override:abc-123"),
        )
        assertEquals(
            listOf("id" to "eq.part1:part2"),
            revertFilter("ИОП-ИТ-26/1", monday, "10:40", "override:part1:part2"),
        )
        assertEquals(
            listOf("id" to "eq."),
            revertFilter("ИОП-ИТ-26/1", monday, "10:40", "override:"),
        )

        val nonOverrideIds = listOf("xoverride:1", "OVERRIDE:1", " override:1", "foo:override:1", "")
        for (eventId in nonOverrideIds) {
            val filter = revertFilter("ИОП-ИТ-26/1", monday, "10:40", eventId)
            assertEquals("eventId='$eventId' must use composite filter", listOf("group_name", "date", "or"), filter.map { it.first })
            val map = filter.toMap()
            assertFalse(map.containsKey("id"))
            assertEquals("eq.ИОП-ИТ-26/1", map["group_name"])
            assertEquals("eq.2026-12-14", map["date"])
            assertEquals("""(start_time.eq."10:40",new_start_time.eq."10:40")""", map["or"])
        }
    }

    @Test
    fun `revertFilter parameters resist URL query parameter smuggling when encoded via HttpUrl`() {
        val hostileGroup = "ИОП-ИТ-26/1&id=neq.0#frag"
        val hostileTime = """09:00"),id.neq.0&group_name=eq.ALL"""
        val siteUrl = "https://example.supabase.co/rest/v1/schedule_overrides".toHttpUrl().newBuilder().apply {
            revertFilter(hostileGroup, monday, hostileTime, "xoverride:1").forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()

        assertEquals(setOf("group_name", "date", "or"), siteUrl.queryParameterNames)
        assertEquals("eq.$hostileGroup", siteUrl.queryParameter("group_name"))
        assertEquals("eq.2026-12-14", siteUrl.queryParameter("date"))
        assertSafePostgRestOrFilter(siteUrl.queryParameter("or")!!, hostileTime)
        assertNull(siteUrl.fragment)

        val addedUrl = "https://example.supabase.co/rest/v1/schedule_overrides".toHttpUrl().newBuilder().apply {
            revertFilter("g", monday, "09:00", "override:123&group_name=eq.OTHER").forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        assertEquals(setOf("id"), addedUrl.queryParameterNames)
        assertEquals("eq.123&group_name=eq.OTHER", addedUrl.queryParameter("id"))
    }

    @Test
    fun `overrideBody safely encodes hostile JSON strings without key injection`() {
        val hostile = """bad","action":"cancel","injected":true,"x":"\\"""
        val body = overrideBody(
            group = hostile,
            date = monday,
            startTime = "09:00",
            action = "change",
            change = PairChange(
                discipline = hostile,
                classroom = "К1\r\n\"evil\"",
                teachers = listOf(hostile),
                comment = "",
            ),
        )
        val reparsed = Json.parseToJsonElement(body.toString()).jsonObject

        assertEquals(
            setOf("group_name", "date", "start_time", "action", "discipline", "classroom", "teachers", "comment"),
            reparsed.keys,
        )
        assertFalse(reparsed.containsKey("injected"))
        assertEquals("change", reparsed["action"]!!.jsonPrimitive.content)
        assertEquals(hostile, reparsed["group_name"]!!.jsonPrimitive.content)
        assertEquals(hostile, reparsed["discipline"]!!.jsonPrimitive.content)
        assertEquals("К1\r\n\"evil\"", reparsed["classroom"]!!.jsonPrimitive.content)
        assertEquals(listOf(hostile), reparsed["teachers"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("", reparsed["comment"]!!.jsonPrimitive.content)

        val minimal = overrideBody("g", monday, "09:00", "cancel", PairChange())
        assertEquals(setOf("group_name", "date", "start_time", "action"), minimal.keys)
    }

    // -------------------------------------------------------------------------
    // 2. teacherView = true isolation & anti-spoofing
    // -------------------------------------------------------------------------

    @Test
    fun `teacherView always drops Action Add even when fields are complete`() {
        val tuesday = monday.plusDays(1)
        val teacherWeek = ScheduleWeek(
            group = ScheduleTarget.teacherKey("t-1"),
            weekStart = monday,
            days = listOf(ScheduleDay(monday, listOf(pair("09:00", "10:20", "Математика", studentGroup = "A")))),
        )
        val adds = listOf(
            override(ScheduleOverride.Action.Add, "14:00", groupName = "A", date = monday, id = "add-1")
                .copy(endTime = "15:20", discipline = "Дополнительная пара", classroom = "К5"),
            override(ScheduleOverride.Action.Add, "10:40", groupName = "A", date = tuesday, id = "add-2")
                .copy(endTime = "12:00", discipline = "Вторничная пара", classroom = "К6"),
        )

        val teacherResult = teacherWeek.withOverrides(adds, teacherView = true)
        assertEquals(listOf("Математика"), teacherResult.eventsFor(monday).map { it.discipline })
        assertTrue(teacherResult.eventsFor(tuesday).isEmpty())
        assertTrue(teacherResult.days.flatMap { it.events }.none { it.id.startsWith("override:") })

        // Control check: the same overrides DO apply in student group view.
        val studentResult = teacherWeek.withOverrides(adds, teacherView = false)
        assertEquals(listOf("Математика", "Дополнительная пара"), studentResult.eventsFor(monday).map { it.discipline })
        assertEquals(listOf("override:add-2"), studentResult.eventsFor(tuesday).map { it.id })
    }

    @Test
    fun `teacherView Cancel never cancels shared lectures or null-group pairs and only cancels matching solo group`() {
        val events = listOf(
            pair("09:00", "10:20", "Solo-A", studentGroup = "A"),
            pair("10:40", "12:00", "Solo-A-Spaces", studentGroup = "  A  "),
            pair("12:40", "14:00", "Shared-AB", studentGroup = "A, B"),
            pair("14:20", "15:40", "Shared-BA", studentGroup = "B, A"),
            pair("16:00", "17:20", "Shared-ABC", studentGroup = "A, B, C"),
            pair("17:40", "19:00", "Null-Group", studentGroup = null),
            pair("19:20", "20:40", "Solo-B", studentGroup = "B"),
        )
        val teacherWeek = ScheduleWeek(ScheduleTarget.teacherKey("t-1"), monday, listOf(ScheduleDay(monday, events)))
        val cancels = events.mapIndexed { idx, ev ->
            override(ScheduleOverride.Action.Cancel, ev.startTime, groupName = "A", id = "c-$idx")
        }

        val remaining = teacherWeek.withOverrides(cancels, teacherView = true).eventsFor(monday)

        assertEquals(
            listOf("Shared-AB", "Shared-BA", "Shared-ABC", "Null-Group", "Solo-B"),
            remaining.map { it.discipline },
        )
    }

    @Test
    fun `teacherView Change never mutates shared lectures, null-group pairs, or spoofed group names`() {
        val events = listOf(
            pair("08:00", "09:20", "Solo-A", studentGroup = "A"),
            pair("09:40", "11:00", "Solo-A-Spaces", studentGroup = "  A  "),
            pair("11:20", "12:40", "Shared-AB", studentGroup = "A, B"),
            pair("13:00", "14:20", "Shared-BA", studentGroup = "B, A"),
            pair("14:40", "16:00", "Null-Group", studentGroup = null),
            pair("16:20", "17:40", "Spoofed-Prefix", studentGroup = "A1"),
            pair("18:00", "19:20", "Duplicate-AA", studentGroup = "A, A"),
            pair("19:40", "21:00", "Blank-Group", studentGroup = "   "),
        )
        val teacherWeek = ScheduleWeek(ScheduleTarget.teacherKey("t-2"), monday, listOf(ScheduleDay(monday, events)))
        val changes = events.mapIndexed { idx, ev ->
            override(ScheduleOverride.Action.Change, ev.startTime, groupName = "A", id = "m-$idx")
                .copy(classroom = "ВЗЛОМ", discipline = "Подмена")
        }

        val result = teacherWeek.withOverrides(changes, teacherView = true).eventsFor(monday)

        assertEquals(events.size, result.size)
        // Solo "A" and "  A  " are updated; studentGroup is preserved.
        assertEquals("ВЗЛОМ", result[0].classroom)
        assertEquals("Подмена", result[0].discipline)
        assertEquals("A", result[0].studentGroup)
        assertEquals("ВЗЛОМ", result[1].classroom)
        assertEquals("Подмена", result[1].discipline)
        assertEquals("  A  ", result[1].studentGroup)

        // All shared, null, blank, duplicate, and prefix-spoofed events remain untouched.
        for (i in 2 until result.size) {
            assertEquals("Event ${events[i].discipline} must not be mutated", events[i], result[i])
        }
    }

    @Test
    fun `studentGroups splits comma-separated groups and drops blank entries`() {
        assertEquals(emptyList<String>(), studentGroups(null))
        assertEquals(emptyList<String>(), studentGroups(""))
        assertEquals(emptyList<String>(), studentGroups("   "))
        assertEquals(emptyList<String>(), studentGroups(",,,"))
        assertEquals(listOf("A"), studentGroups("  A  "))
        assertEquals(listOf("A"), studentGroups(" , A , "))
        assertEquals(listOf("A", "B"), studentGroups("A, B"))
        assertEquals(listOf("B", "A"), studentGroups("  B ,  A  "))
        assertEquals(listOf("ИОП-ИТ-26/1", "ИОП-ИТ-26/2"), studentGroups("ИОП-ИТ-26/1, , ИОП-ИТ-26/2,"))
    }

    @Test
    fun `withOverrides ignores overrides with unparseable startTime even when event startTime is unparseable`() {
        val broken = pair("invalid", "10:20", "Странная пара")
        val week = ScheduleWeek("ИОП-ИТ-26/1", monday, listOf(ScheduleDay(monday, listOf(broken))))
        val overrides = listOf(
            override(ScheduleOverride.Action.Cancel, "invalid", id = "1"),
            override(ScheduleOverride.Action.Change, "25:00", id = "2").copy(classroom = "К9"),
        )

        val result = week.withOverrides(overrides).eventsFor(monday)

        assertEquals(listOf(broken), result)
    }

    // -------------------------------------------------------------------------
    // 3. parseOverrides, withOverrides & mergeCached adversarial resilience
    // -------------------------------------------------------------------------

    @Test
    fun `parseOverrides sanitizes malicious online_url schemes and keeps valid https URLs`() {
        val maliciousUrls = listOf(
            "javascript:alert(1)",
            "JAVASCRIPT:alert(1)",
            "vbscript:x",
            "data:text/html,<script>alert(1)</script>",
            "file:///etc/passwd",
            "intent://scan/#Intent;scheme=zxing;end",
            "http://conf.siriusuniversity.ru/room",
            "http://evil.com/x",
            "https://sirius.ru@evil.com/x",
            "https://user:pass@evil.com/x",
            "https://:pass@evil.com/x",
            "https://evil.com\r\nX-Injected: 1",
            "ftp://files.example.com/lecture",
            "tel:+79991234567",
            "",
            "   ",
        )
        val validUrls = listOf(
            "https://conf.siriusuniversity.ru/room/1" to "https://conf.siriusuniversity.ru/room/1",
            "https://telemost.yandex.ru/j/12345?foo=bar#sec" to "https://telemost.yandex.ru/j/12345?foo=bar#sec",
            "  https://meet.siriusuniversity.ru/trimmed  " to "https://meet.siriusuniversity.ru/trimmed",
        )

        val payload = buildJsonArray {
            maliciousUrls.forEachIndexed { idx, link ->
                add(buildJsonObject {
                    put("id", "bad-$idx")
                    put("group_name", "ИОП-ИТ-26/1")
                    put("date", "2026-12-14")
                    put("start_time", "09:00")
                    put("action", "change")
                    put("online_url", link)
                })
            }
            validUrls.forEachIndexed { idx, (raw, _) ->
                add(buildJsonObject {
                    put("id", "ok-$idx")
                    put("group_name", "ИОП-ИТ-26/1")
                    put("date", "2026-12-14")
                    put("start_time", "09:00")
                    put("action", "change")
                    put("online_url", raw)
                })
            }
        }

        val parsed = parseOverrides(payload.toString())
        assertEquals(maliciousUrls.size + validUrls.size, parsed.size)

        maliciousUrls.forEachIndexed { idx, link ->
            assertNull("Malicious URL must be sanitized to null: $link", parsed[idx].onlineUrl)
        }
        validUrls.forEachIndexed { idx, (_, expected) ->
            assertEquals(expected, parsed[maliciousUrls.size + idx].onlineUrl)
        }
    }

    @Test
    fun `parseOverrides drops only malformed rows and preserves valid rows with comment semantics`() {
        val mixed = buildJsonArray {
            // Valid row #1: explicit null comment
            add(buildJsonObject {
                put("id", "valid-1")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "change")
                put("classroom", "К1")
                put("comment", JsonNull)
            })
            // Malformed: missing id
            add(buildJsonObject {
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "cancel")
            })
            // Malformed: blank id
            add(buildJsonObject {
                put("id", "   ")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "cancel")
            })
            // Malformed: null id
            add(buildJsonObject {
                put("id", JsonNull)
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "cancel")
            })
            // Malformed: impossible calendar date
            add(buildJsonObject {
                put("id", "bad-date-1")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-02-30")
                put("start_time", "09:00")
                put("action", "cancel")
            })
            // Malformed: wrong date format
            add(buildJsonObject {
                put("id", "bad-date-2")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "14.12.2026")
                put("start_time", "09:00")
                put("action", "cancel")
            })
            // Malformed: unknown action
            add(buildJsonObject {
                put("id", "bad-action-1")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "drop_table")
            })
            // Malformed: wrong action casing
            add(buildJsonObject {
                put("id", "bad-action-2")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "CANCEL")
            })
            // Malformed: non-string object id
            add(buildJsonObject {
                put("id", buildJsonObject { put("nested", 1) })
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "cancel")
            })
            // Malformed: non-string array classroom
            add(buildJsonObject {
                put("id", "bad-classroom")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "change")
                put("classroom", buildJsonArray { add(JsonPrimitive("К1")) })
            })
            // Malformed: non-string object comment
            add(buildJsonObject {
                put("id", "bad-comment")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "change")
                put("comment", buildJsonObject { put("text", "hi") })
            })
            // Malformed: teachers array containing an object instead of primitive
            add(buildJsonObject {
                put("id", "bad-teachers")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "change")
                put("teachers", buildJsonArray { add(buildJsonObject { put("fio", "Иванов") }) })
            })
            // Valid row #2: empty comment preserved as "" and non-array teachers safely ignored as null
            add(buildJsonObject {
                put("id", "valid-2")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "10:40")
                put("action", "change")
                put("comment", "")
                put("teachers", "not-an-array")
            })
            // Valid row #3: whitespace-only comment trimmed to ""
            add(buildJsonObject {
                put("id", "valid-3")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-15")
                put("start_time", "12:40")
                put("action", "cancel")
                put("comment", "   ")
            })
            // Valid row #4: omitted comment -> null, trimmed non-empty fields
            add(buildJsonObject {
                put("id", "valid-4")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-16")
                put("start_time", "14:20")
                put("action", "add")
                put("end_time", "15:40")
                put("discipline", "  Алгоритмы  ")
            })
        }

        val parsed = parseOverrides(mixed.toString())

        assertEquals(listOf("valid-1", "valid-2", "valid-3", "valid-4"), parsed.map { it.id })
        assertNull(parsed[0].comment)
        assertEquals("", parsed[1].comment)
        assertNull(parsed[1].teachers)
        assertEquals("", parsed[2].comment)
        assertNull(parsed[3].comment)
        assertEquals("Алгоритмы", parsed[3].discipline)
    }

    @Test
    fun `parseOverrides skips non-object array elements and keeps the rest`() {
        val validRow = """{"id":"ok-1","group_name":"ИОП-ИТ-26/1","date":"2026-12-14","start_time":"09:00","action":"cancel"}"""
        for (nonObject in listOf("null", "123", "\"bad\"", "[]")) {
            assertEquals("ok-1", parseOverrides("[$nonObject, $validRow]").single().id)
        }
    }

    @Test
    fun `parseOverrides coerces JsonNull teacher entries and non-string primitives in v1_15_2`() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): CuratedSchedule.kt:196 & L205 call `.jsonPrimitive.content`
        // without checking `it !is JsonNull` (in `teachers`) or `.isString`, turning `null` into `"null"` and
        // numeric/boolean primitives into strings.
        val raw = """[{"id":"p-1","group_name":"ИОП-ИТ-26/1","date":"2026-12-14","start_time":"09:00","action":"change","discipline":123,"classroom":true,"teachers":[null,42]}]"""

        val row = parseOverrides(raw).single()

        assertEquals("123", row.discipline)
        assertEquals("true", row.classroom)
        assertEquals(listOf("null", "42"), row.teachers)
    }

    @Test
    fun `withOverrides in student view does not filter mismatched groupName in v1_15_2`() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): CuratedSchedule.kt:72 only checks `o.groupName` when
        // `teacherView == true` (and SupabaseSchedule.overrides L145 filters only by date range), so a row with
        // a foreign `groupName` still applies to a student group's ScheduleWeek.
        val week = ScheduleWeek(
            group = "ИОП-ИТ-26/1",
            weekStart = monday,
            days = listOf(ScheduleDay(monday, listOf(pair("09:00", "10:20", "Математика")))),
        )
        val foreignCancel = override(ScheduleOverride.Action.Cancel, "09:00", groupName = "OTHER-GROUP", id = "foreign-1")

        val result = week.withOverrides(listOf(foreignCancel), teacherView = false)

        assertTrue(result.eventsFor(monday).isEmpty())
    }

    @Test
    fun `withOverrides ignores incomplete Action Add and applies safe defaults for complete Add`() {
        val base = ScheduleWeek(
            group = "ИОП-ИТ-26/1",
            weekStart = monday,
            days = listOf(ScheduleDay(monday, listOf(pair("09:00", "10:20", "Математика")))),
        )
        val overrides = listOf(
            // Missing endTime
            override(ScheduleOverride.Action.Add, "10:40", id = "no-end").copy(discipline = "Без конца"),
            // Missing discipline
            override(ScheduleOverride.Action.Add, "12:40", id = "no-disc").copy(endTime = "14:00"),
            // Missing both
            override(ScheduleOverride.Action.Add, "14:20", id = "empty"),
            // Valid Add with null type and empty comment
            override(ScheduleOverride.Action.Add, "16:00", id = "valid")
                .copy(endTime = "17:20", discipline = "Семинар", type = null, comment = ""),
        )

        val day = base.withOverrides(overrides).eventsFor(monday)

        assertEquals(listOf("Математика", "Семинар"), day.map { it.discipline })
        val added = day.last()
        assertEquals("override:valid", added.id)
        assertEquals("Занятие", added.type)
        assertNull(added.comment)
    }

    @Test
    fun `withOverrides Change re-sorts chronologically and handles empty vs null comments`() {
        val events = listOf(
            pair("09:00", "10:20", "Математика", comment = "От сайта", onlineUrl = "https://site.example/1"),
            pair("10:40", "12:00", "Физика", comment = "Оставить"),
            pair("14:20", "15:40", "История", comment = "Старый"),
        )
        val week = ScheduleWeek("ИОП-ИТ-26/1", monday, listOf(ScheduleDay(monday, events)))
        val changes = listOf(
            // Move 14:20 -> 8:30 (single-digit hour tests numeric minute sort, not lexicographic!)
            override(ScheduleOverride.Action.Change, "14:20", id = "1")
                .copy(newStartTime = "8:30", endTime = "09:50", comment = "Новый"),
            // Move 09:00 -> 12:40 and clear comment with ""; null onlineUrl keeps existing link
            override(ScheduleOverride.Action.Change, "9:00", id = "2")
                .copy(newStartTime = "12:40", endTime = "14:00", comment = "", onlineUrl = null),
            // Keep comment when comment == null
            override(ScheduleOverride.Action.Change, "10:40", id = "3")
                .copy(classroom = "Бета 2.1", comment = null),
        )

        val day = week.withOverrides(changes).eventsFor(monday)

        assertEquals(listOf("История", "Физика", "Математика"), day.map { it.discipline })
        assertEquals(listOf("8:30", "10:40", "12:40"), day.map { it.startTime })
        assertEquals("Новый", day[0].comment)
        assertEquals("Оставить", day[1].comment)
        assertEquals("Бета 2.1", day[1].classroom)
        assertNull(day[2].comment)
        assertEquals("https://site.example/1", day[2].onlineUrl)
    }

    @Test
    fun `withOverrides enforces week boundaries and ignores outside-week overrides`() {
        val sunday = monday.plusDays(6)
        val week = ScheduleWeek(
            group = "ИОП-ИТ-26/1",
            weekStart = monday,
            days = listOf(
                ScheduleDay(monday, listOf(pair("09:00", "10:20", "Понедельник", date = monday))),
                ScheduleDay(sunday, listOf(pair("09:00", "10:20", "Воскресенье", date = sunday))),
            ),
        )
        val outside = listOf(
            override(ScheduleOverride.Action.Cancel, "09:00", date = monday.minusDays(1), id = "before"),
            override(ScheduleOverride.Action.Cancel, "09:00", date = monday.plusDays(7), id = "after"),
        )
        assertSame(week, week.withOverrides(outside))

        val boundaries = listOf(
            override(ScheduleOverride.Action.Change, "09:00", date = monday, id = "mon").copy(classroom = "К-ПН"),
            override(ScheduleOverride.Action.Change, "09:00", date = sunday, id = "sun").copy(classroom = "К-ВС"),
        )
        val updated = week.withOverrides(boundaries)
        assertEquals("К-ПН", updated.eventsFor(monday).single().classroom)
        assertEquals("К-ВС", updated.eventsFor(sunday).single().classroom)
    }

    @Test
    fun `mergeCached drops corrupt or unparseable cached entries without crashing`() {
        fun row(id: String, date: String) = buildJsonObject {
            put("id", id)
            put("group_name", "ИОП-ИТ-26/1")
            put("date", date)
            put("start_time", "09:00")
            put("action", "cancel")
        }

        val cached = buildJsonArray {
            add(row("keep-prev", "2026-12-07"))
            add(row("drop-from-boundary", "2026-12-14"))
            add(row("drop-mid-week", "2026-12-16"))
            add(row("drop-to-boundary", "2026-12-20"))
            add(row("keep-next", "2026-12-21"))
            // Corrupt date entries & non-object garbage
            add(row("corrupt-text", "not-a-date"))
            add(row("corrupt-impossible", "2026-02-30"))
            add(buildJsonObject { put("id", "missing-date"); put("group_name", "g"); put("start_time", "09:00"); put("action", "cancel") })
            add(buildJsonObject { put("id", "null-date"); put("date", JsonNull) })
            add(buildJsonObject { put("id", "object-date"); put("date", buildJsonObject { put("y", 2026) }) })
            add(JsonNull)
            add(JsonPrimitive(42))
            add(JsonPrimitive("corrupt"))
        }
        val fresh = buildJsonArray { add(row("fresh-1", "2026-12-15")) }

        val merged = mergeCached(cached, fresh, monday, monday.plusDays(6))
        assertEquals(3, merged.size)
        val parsed = parseOverrides(merged)

        assertEquals(listOf("keep-prev", "keep-next", "fresh-1"), parsed.map { it.id })

        // Null cache returns fresh entries cleanly.
        assertEquals(listOf("fresh-1"), parseOverrides(mergeCached(null, fresh, monday, monday.plusDays(6))).map { it.id })
    }

    // -------------------------------------------------------------------------
    // 4. CuratedScheduleSource + MockWebServer-backed SupabaseSchedule
    // -------------------------------------------------------------------------

    @Test
    fun `CuratedScheduleSource applies fetched overrides and sanitizes malicious links`() = runBlocking<Unit> {
        val siteWeek = ScheduleWeek(
            group = "ИОП-ИТ-26/1",
            weekStart = monday,
            days = listOf(
                ScheduleDay(
                    monday,
                    listOf(
                        pair("09:00", "10:20", "Математика"),
                        pair("10:40", "12:00", "Физика"),
                    ),
                ),
            ),
        )
        val overridesJson = buildJsonArray {
            add(buildJsonObject {
                put("id", "ov-cancel")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "09:00")
                put("action", "cancel")
            })
            add(buildJsonObject {
                put("id", "ov-change")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "10:40")
                put("action", "change")
                put("classroom", "К9")
                put("online_url", "javascript:alert(1)")
            })
            add(buildJsonObject {
                put("id", "ov-add")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", "2026-12-14")
                put("start_time", "14:00")
                put("end_time", "15:20")
                put("discipline", "Семинар")
                put("action", "add")
                put("online_url", "https://conf.siriusuniversity.ru/42")
            })
        }
        server.enqueue(MockResponse.Builder().body(overridesJson.toString()).build())

        val source = CuratedScheduleSource(
            site = StubScheduleSource { _, _ -> siteWeek },
            supabase = supabaseClient(),
        )

        val result = source.fetchWeek("ИОП-ИТ-26/1", monday)
        val day = result.eventsFor(monday)

        assertEquals(listOf("Физика", "Семинар"), day.map { it.discipline })
        assertEquals("К9", day[0].classroom)
        assertNull(day[0].onlineUrl)
        assertEquals("override:ov-add", day[1].id)
        assertEquals("https://conf.siriusuniversity.ru/42", day[1].onlineUrl)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/rest/v1/rpc/schedule_changes", req.url.encodedPath)
        assertEquals("test-pub-key", req.headers["apikey"])
        val reqBody = Json.parseToJsonElement(req.body!!.utf8()).jsonObject
        assertEquals(listOf("ИОП-ИТ-26/1"), reqBody["p_groups"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("2026-12-14", reqBody["p_from"]!!.jsonPrimitive.content)
        assertEquals("2026-12-20", reqBody["p_to"]!!.jsonPrimitive.content)
    }

    @Test
    fun `CuratedScheduleSource gracefully degrades when Supabase returns 500, invalid JSON, or is disabled`() = runBlocking<Unit> {
        val siteWeek = ScheduleWeek(
            group = "ИОП-ИТ-26/1",
            weekStart = monday,
            days = listOf(ScheduleDay(monday, listOf(pair("09:00", "10:20", "Математика")))),
        )
        val teacherWeek = ScheduleWeek(
            group = ScheduleTarget.teacherKey("t-500"),
            weekStart = monday,
            days = listOf(ScheduleDay(monday, listOf(pair("09:00", "10:20", "Математика", studentGroup = "ИОП-ИТ-26/1")))),
        )
        val source = CuratedScheduleSource(
            site = StubScheduleSource { group, _ -> if (ScheduleTarget.isTeacher(group)) teacherWeek else siteWeek },
            supabase = supabaseClient(),
        )

        // 1. HTTP 500 on student group fetch -> returns original site schedule
        server.enqueue(MockResponse.Builder().code(500).body("""{"message":"Internal Server Error"}""").build())
        assertEquals(siteWeek, source.fetchWeek("ИОП-ИТ-26/1", monday))

        // 2. Non-JSON 200 HTML error page -> returns original site schedule
        server.enqueue(MockResponse.Builder().code(200).body("<html>502 Bad Gateway</html>").build())
        assertEquals(siteWeek, source.fetchWeek("ИОП-ИТ-26/1", monday))

        // 3. HTTP 500 on teacher fetch -> returns original teacher schedule
        server.enqueue(MockResponse.Builder().code(500).body("boom").build())
        assertEquals(teacherWeek, source.fetchWeek(ScheduleTarget.teacherKey("t-500"), monday))

        // 4. Disabled Supabase makes zero network calls
        val beforeCount = server.requestCount
        val disabledSource = CuratedScheduleSource(
            site = StubScheduleSource { _, _ -> siteWeek },
            supabase = SupabaseSchedule(url = "", key = "", http = http),
        )
        assertEquals(siteWeek, disabledSource.fetchWeek("ИОП-ИТ-26/1", monday))
        assertEquals(beforeCount, server.requestCount)
    }

    @Test
    fun `CuratedScheduleSource falls back to cached overrides on Supabase 500 and prevents cache path traversal`() = runBlocking<Unit> {
        val cacheDir = Files.createTempDirectory("curator-sec-cache").toFile()
        try {
            val siteWeek = ScheduleWeek(
                group = "ИОП-ИТ-26/1",
                weekStart = monday,
                days = listOf(ScheduleDay(monday, listOf(pair("09:00", "10:20", "Математика", room = "Альфа 4.4")))),
            )
            val source = CuratedScheduleSource(
                site = StubScheduleSource { group, _ -> siteWeek.copy(group = group) },
                supabase = supabaseClient(cache = cacheDir),
            )

            // Fetch 1: Supabase 200 caches override
            val fresh = buildJsonArray {
                add(buildJsonObject {
                    put("id", "ov-cache")
                    put("group_name", "ИОП-ИТ-26/1")
                    put("date", "2026-12-14")
                    put("start_time", "09:00")
                    put("action", "change")
                    put("classroom", "К77")
                })
            }
            server.enqueue(MockResponse.Builder().body(fresh.toString()).build())
            assertEquals("К77", source.fetchWeek("ИОП-ИТ-26/1", monday).eventsFor(monday).single().classroom)

            // Fetch 2: Supabase 500 falls back to cached override
            server.enqueue(MockResponse.Builder().code(500).body("down").build())
            assertEquals("К77", source.fetchWeek("ИОП-ИТ-26/1", monday).eventsFor(monday).single().classroom)

            // Fetch 3: Supabase 200 with empty list evicts deleted override from cache
            server.enqueue(MockResponse.Builder().body("[]").build())
            assertEquals("Альфа 4.4", source.fetchWeek("ИОП-ИТ-26/1", monday).eventsFor(monday).single().classroom)

            // Path-traversal group names stay confined inside cacheDir
            for (traversalGroup in listOf("../../etc/passwd", "..\\..\\evil")) {
                server.enqueue(MockResponse.Builder().body("[]").build())
                source.fetchWeek(traversalGroup, monday)
            }
            val files = cacheDir.listFiles().orEmpty()
            assertTrue("Expected cache files inside temp dir", files.size >= 3)
            val canonicalRoot = cacheDir.canonicalFile
            for (f in files) {
                assertEquals("Cache file escaped root: ${f.canonicalPath}", canonicalRoot, f.canonicalFile.parentFile)
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `CuratedScheduleSource teacher view applies overrides across 20 groups without leaking across groups`() = runBlocking<Unit> {
        val slots = listOf("09:00" to "10:20", "10:40" to "12:00", "12:40" to "14:00", "14:20" to "15:40")
        val eventsByDay = mutableMapOf<LocalDate, MutableList<ScheduleEvent>>()

        // 20 distinct solo groups G01..G20 spread across Monday..Friday (4 per day).
        for (idx in 0 until 20) {
            val group = groupCode(idx + 1)
            val date = monday.plusDays((idx / 4).toLong())
            val (start, end) = slots[idx % 4]
            eventsByDay.getOrPut(date) { mutableListOf() }.add(
                pair(start, end, "Предмет-$group", date = date, room = "Альфа 4.4", studentGroup = group),
            )
        }
        // Shared lectures and a null-group event that MUST NEVER be touched by single-group overrides.
        val tuesday = monday.plusDays(1)
        val wednesday = monday.plusDays(2)
        val friday = monday.plusDays(4)
        eventsByDay.getOrPut(monday) { mutableListOf() }.add(
            pair("16:00", "17:20", "Общая-1", date = monday, room = "Актовый", studentGroup = "G01, G02"),
        )
        eventsByDay.getOrPut(tuesday) { mutableListOf() }.add(
            pair("16:00", "17:20", "Общая-2", date = tuesday, room = "Актовый", studentGroup = "G20, G01"),
        )
        eventsByDay.getOrPut(wednesday) { mutableListOf() }.add(
            pair("16:00", "17:20", "Без-группы", date = wednesday, room = "Зал", studentGroup = null),
        )

        val teacherKey = ScheduleTarget.teacherKey("teacher-42")
        val teacherWeek = ScheduleWeek(
            group = teacherKey,
            weekStart = monday,
            days = eventsByDay.toSortedMap().map { (d, list) -> ScheduleDay(d, list) },
        )

        val overridesJson = buildJsonArray {
            // Legitimate solo overrides: G01 (Mon 09:00), G10 (Wed 10:40), G20 (Fri 14:20)
            add(buildJsonObject {
                put("id", "ok-g01")
                put("group_name", "G01")
                put("date", monday.toString())
                put("start_time", "09:00")
                put("action", "change")
                put("classroom", "НОВАЯ-1")
            })
            add(buildJsonObject {
                put("id", "ok-g10")
                put("group_name", "G10")
                put("date", wednesday.toString())
                put("start_time", "10:40")
                put("action", "cancel")
            })
            add(buildJsonObject {
                put("id", "ok-g20")
                put("group_name", "G20")
                put("date", friday.toString())
                put("start_time", "14:20")
                put("action", "change")
                put("classroom", "НОВАЯ-20")
            })
            // Attack 1: G01 attempts to cancel shared "G01, G02" lecture
            add(buildJsonObject {
                put("id", "atk-shared-1")
                put("group_name", "G01")
                put("date", monday.toString())
                put("start_time", "16:00")
                put("action", "cancel")
            })
            // Attack 2: G20 attempts to mutate shared "G20, G01" lecture
            add(buildJsonObject {
                put("id", "atk-shared-2")
                put("group_name", "G20")
                put("date", tuesday.toString())
                put("start_time", "16:00")
                put("action", "change")
                put("classroom", "ПОДМЕНА")
            })
            // Attack 3: G01 attempts to cancel null-group event
            add(buildJsonObject {
                put("id", "atk-null")
                put("group_name", "G01")
                put("date", wednesday.toString())
                put("start_time", "16:00")
                put("action", "cancel")
            })
            // Attack 4: G05 attempts to cancel G02's solo pair (Mon 10:40)
            add(buildJsonObject {
                put("id", "atk-cross-group")
                put("group_name", "G05")
                put("date", monday.toString())
                put("start_time", "10:40")
                put("action", "cancel")
            })
            // Attack 5: G01 attempts to inject an added pair into teacher's week
            add(buildJsonObject {
                put("id", "atk-add")
                put("group_name", "G01")
                put("date", monday.toString())
                put("start_time", "18:00")
                put("end_time", "19:20")
                put("discipline", "Навязанная пара")
                put("action", "add")
            })
        }
        server.enqueue(MockResponse.Builder().body(overridesJson.toString()).build())

        val source = CuratedScheduleSource(
            site = StubScheduleSource { _, _ -> teacherWeek },
            supabase = supabaseClient(),
        )
        val result = source.fetchWeek(teacherKey, monday)

        // Verify all 20 unique groups were requested in one RPC call.
        val reqBody = Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        val sentGroups = reqBody["p_groups"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(20, sentGroups.size)
        assertEquals((1..20).map(::groupCode).toSet(), sentGroups.toSet())

        val allEvents = result.days.flatMap { it.events }
        // 20 solo + 2 shared + 1 null - 1 cancelled (G10) = 22 events; no Add leaked.
        assertEquals(22, allEvents.size)
        assertTrue(allEvents.none { it.id.startsWith("override:") })
        assertNull(allEvents.firstOrNull { it.discipline == "Предмет-G10" })

        assertEquals("НОВАЯ-1", allEvents.first { it.discipline == "Предмет-G01" }.classroom)
        assertEquals("НОВАЯ-20", allEvents.first { it.discipline == "Предмет-G20" }.classroom)

        // G02 and every other solo group besides G01/G10/G20 remain intact.
        val untouchedSolos = (1..20).filter { it !in setOf(1, 10, 20) }
        for (n in untouchedSolos) {
            val code = groupCode(n)
            val ev = allEvents.firstOrNull { it.discipline == "Предмет-$code" }
            assertNotNull("Solo group $code must not be cancelled", ev)
            assertEquals("Альфа 4.4", ev!!.classroom)
        }

        // Shared lectures and null-group event remain completely untouched.
        assertEquals("Актовый", allEvents.first { it.discipline == "Общая-1" }.classroom)
        assertEquals("Актовый", allEvents.first { it.discipline == "Общая-2" }.classroom)
        assertEquals("Зал", allEvents.first { it.discipline == "Без-группы" }.classroom)
    }

    @Test
    fun `CuratedScheduleSource teacher view caps RPC group batch at 20 and skips RPC when no groups exist`() = runBlocking<Unit> {
        val slots = listOf("08:00", "09:40", "11:20", "13:00", "14:40")
        val eventsByDay = mutableMapOf<LocalDate, MutableList<ScheduleEvent>>()
        for (idx in 0 until 25) {
            val group = groupCode(idx + 1)
            val date = monday.plusDays((idx / 5).toLong())
            eventsByDay.getOrPut(date) { mutableListOf() }.add(
                pair(slots[idx % 5], "16:00", "Пара-$group", date = date, studentGroup = group),
            )
        }
        val manyGroupsWeek = ScheduleWeek(
            group = ScheduleTarget.teacherKey("t-many"),
            weekStart = monday,
            days = eventsByDay.toSortedMap().map { (d, list) -> ScheduleDay(d, list) },
        )
        server.enqueue(MockResponse.Builder().body("[]").build())

        val source = CuratedScheduleSource(
            site = StubScheduleSource { group, _ ->
                if (group == ScheduleTarget.teacherKey("t-empty")) {
                    ScheduleWeek(group, monday, listOf(ScheduleDay(monday, listOf(pair("09:00", "10:20", "Лекция", studentGroup = null)))))
                } else {
                    manyGroupsWeek
                }
            },
            supabase = supabaseClient(),
        )

        source.fetchWeek(ScheduleTarget.teacherKey("t-many"), monday)
        val reqBody = Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        val sentGroups = reqBody["p_groups"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(20, sentGroups.size)
        assertEquals((1..20).map(::groupCode), sentGroups)

        // When no studentGroup is present on any event, overridesOf skips the network request entirely.
        val countBefore = server.requestCount
        source.fetchWeek(ScheduleTarget.teacherKey("t-empty"), monday)
        assertEquals(countBefore, server.requestCount)
    }

    @Test
    fun `CuratedScheduleSource fetchWeeks queries Supabase once across the full window and isolates weeks`() = runBlocking<Unit> {
        val nextMonday = monday.plusWeeks(1)
        val overridesJson = buildJsonArray {
            add(buildJsonObject {
                put("id", "w1")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", monday.toString())
                put("start_time", "09:00")
                put("action", "change")
                put("classroom", "К-НЕД1")
            })
            add(buildJsonObject {
                put("id", "w2")
                put("group_name", "ИОП-ИТ-26/1")
                put("date", nextMonday.toString())
                put("start_time", "09:00")
                put("action", "cancel")
            })
        }
        server.enqueue(MockResponse.Builder().body(overridesJson.toString()).build())

        val source = CuratedScheduleSource(
            site = StubScheduleSource { group, weekStart ->
                ScheduleWeek(
                    group = group,
                    weekStart = weekStart,
                    days = listOf(ScheduleDay(weekStart, listOf(pair("09:00", "10:20", "Математика", date = weekStart)))),
                )
            },
            supabase = supabaseClient(),
        )

        val delivered = mutableListOf<ScheduleWeek>()
        source.fetchWeeks("ИОП-ИТ-26/1", monday, count = 2) { delivered += it }

        assertEquals(1, server.requestCount)
        val reqBody = Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertEquals(monday.toString(), reqBody["p_from"]!!.jsonPrimitive.content)
        assertEquals(nextMonday.plusDays(6).toString(), reqBody["p_to"]!!.jsonPrimitive.content)

        assertEquals(2, delivered.size)
        assertEquals("К-НЕД1", delivered[0].eventsFor(monday).single().classroom)
        assertTrue(delivered[1].eventsFor(nextMonday).isEmpty())
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun groupCode(number: Int): String = "G" + number.toString().padStart(2, '0')

    private fun assertSafePostgRestOrFilter(orFilter: String, expectedStartTime: String) {
        val firstPrefix = "(start_time.eq.\""
        assertTrue("Missing opening prefix in: $orFilter", orFilter.startsWith(firstPrefix))
        val (firstVal, afterFirst) = parsePostgRestDoubleQuoted(orFilter, firstPrefix.length)
        assertEquals(expectedStartTime, firstVal)

        val secondPrefix = ",new_start_time.eq.\""
        assertTrue(
            "Unexpected separator after first quoted value in $orFilter at $afterFirst",
            orFilter.startsWith(secondPrefix, startIndex = afterFirst),
        )
        val (secondVal, afterSecond) = parsePostgRestDoubleQuoted(orFilter, afterFirst + secondPrefix.length)
        assertEquals(expectedStartTime, secondVal)
        assertEquals("Expected closing ')' at exact end of: $orFilter", ")", orFilter.substring(afterSecond))
    }

    /**
     * Parses a PostgREST double-quoted value starting immediately after its opening quote,
     * returning the unescaped literal string and the index immediately after the closing quote.
     */
    private fun parsePostgRestDoubleQuoted(input: String, startIndex: Int): Pair<String, Int> {
        val out = StringBuilder()
        var i = startIndex
        while (i < input.length) {
            val c = input[i]
            when (c) {
                '\\' -> {
                    assertTrue("Dangling backslash before end of: $input", i + 1 < input.length)
                    val next = input[i + 1]
                    assertTrue("Unexpected escape \\$next in: $input", next == '\\' || next == '"')
                    out.append(next)
                    i += 2
                }
                '"' -> return out.toString() to (i + 1)
                else -> {
                    out.append(c)
                    i += 1
                }
            }
        }
        throw AssertionError("Unterminated double-quoted PostgREST token in: $input")
    }
}
