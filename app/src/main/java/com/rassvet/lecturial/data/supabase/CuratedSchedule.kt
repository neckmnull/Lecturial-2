package com.rassvet.lecturial.data.supabase

import com.rassvet.lecturial.BuildConfig
import com.rassvet.lecturial.data.network.LivewireEventParser
import com.rassvet.lecturial.data.network.ScheduleRemoteDataSource
import com.rassvet.lecturial.data.network.SiriusScheduleDataSource
import com.rassvet.lecturial.data.network.httpsUrlOrNull
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import com.rassvet.lecturial.model.ScheduleDay
import com.rassvet.lecturial.model.ScheduleEvent
import com.rassvet.lecturial.model.ScheduleTarget
import com.rassvet.lecturial.model.ScheduleWeek
import com.rassvet.lecturial.model.parseEventMinutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** A curator's manual change to one pair of a group (table schedule_overrides, see supabase/schema.sql). */
data class ScheduleOverride(
    val id: String,
    val groupName: String,
    val date: LocalDate,
    /** The pair it is about; for [Action.Add], the new pair's start. */
    val startTime: String,
    val action: Action,
    val newStartTime: String? = null,
    val endTime: String? = null,
    val discipline: String? = null,
    val type: String? = null,
    val classroom: String? = null,
    val teachers: List<String>? = null,
    val comment: String? = null,
    val onlineUrl: String? = null,
) {
    enum class Action(val wire: String) { Cancel("cancel"), Change("change"), Add("add") }
}

/**
 * Curators' changes over a fetched week, in the order they were made: they win over the site. A change names its
 * pair by date and start time; one for a pair that isn't there does nothing. In a [teacherView] the changes come from
 * several groups and touch only the teacher's pairs of that one group.
 */
fun ScheduleWeek.withOverrides(overrides: List<ScheduleOverride>, teacherView: Boolean = false): ScheduleWeek {
    val week = weekStart..weekStart.plusDays(6)
    val mine = overrides.filter { it.date in week }
    if (mine.isEmpty()) return this
    val byDay = days.associate { it.date to it.events.toMutableList() }.toMutableMap()
    for (o in mine) {
        val events = byDay.getOrPut(o.date) { mutableListOf() }
        val at = parseEventMinutes(o.startTime)
        // shortcut: a teacher's pair shared by several groups keeps the site's version (one group's change isn't all of
        // theirs), and pairs a curator added don't show for the teacher; a curator per teacher would cover both.
        fun ScheduleEvent.isIt() = at != null && parseEventMinutes(startTime) == at &&
            (!teacherView || studentGroups(studentGroup) == listOf(o.groupName))
        when (o.action) {
            ScheduleOverride.Action.Cancel -> events.removeAll { it.isIt() }
            ScheduleOverride.Action.Change -> events.replaceAll { if (it.isIt()) it.changedBy(o) else it }
            ScheduleOverride.Action.Add -> if (!teacherView && o.endTime != null && o.discipline != null) events += ScheduleEvent(
                id = "override:${o.id}", date = o.date, startTime = o.startTime, endTime = o.endTime, pairNumber = null,
                discipline = o.discipline, type = o.type ?: "Занятие", classroom = o.classroom, address = null,
                teachers = o.teachers.orEmpty(), comment = o.comment?.ifEmpty { null }, onlineUrl = o.onlineUrl,
            )
        }
    }
    return copy(days = byDay.toSortedMap().map { (date, events) ->
        ScheduleDay(date, events.sortedBy { parseEventMinutes(it.startTime) ?: Int.MAX_VALUE })
    })
}

private fun ScheduleEvent.changedBy(o: ScheduleOverride) = copy(
    startTime = o.newStartTime ?: startTime,
    endTime = o.endTime ?: endTime,
    discipline = o.discipline ?: discipline,
    type = o.type ?: type,
    classroom = o.classroom ?: classroom,
    teachers = o.teachers ?: teachers,
    // An empty comment in a change clears the site's one.
    comment = when (o.comment) { null -> comment; "" -> null; else -> o.comment },
    onlineUrl = o.onlineUrl ?: onlineUrl,
)

/** The week as the app shows it: the site's data of it with the curators' changes it was signed with. */
fun SignedWeek.toScheduleWeek(): ScheduleWeek = LivewireEventParser.parse(JSONObject(siteData), group, weekStart).withOverrides(overrides)

/** A shared week is used up to this old (the server refreshes groups twice an hour, but not at night). */
private val SHARED_MAX_AGE: Duration = Duration.ofHours(6)

/** As many weeks as the server takes from a phone at once. */
private const val SHARED_MAX_WEEKS = 6

/** «ИОП-ИТ-25/2, ИОП-ИТ-25/1», as a teacher's pair names its groups, one by one. */
internal fun studentGroups(text: String?): List<String> = text.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)

/**
 * Reads curators' changes from Supabase with the app's publishable key (read-only by the database's rules): one small
 * REST request per refresh, no database connection or realtime socket per phone, so the free Nano instance copes.
 * The last answer per group is kept in [cache], so the changes stay while Supabase is asleep (a free project pauses
 * after a week idle), far away or unreachable.
 */
class SupabaseSchedule(
    private val url: String = BuildConfig.SUPABASE_URL,
    private val key: String = BuildConfig.SUPABASE_KEY,
    private val http: OkHttpClient = DefaultClient,
    private val cache: File? = null,
) {
    val enabled: Boolean get() = url.isNotEmpty() && key.isNotEmpty()

    /** The changes of several groups at once (a teacher's week), in one request and without the cache. */
    suspend fun overridesOf(groups: Collection<String>, from: LocalDate, to: LocalDate): List<ScheduleOverride> =
        if (groups.isEmpty()) emptyList()
        else withContext(Dispatchers.IO) {
            parseOverrides(fetch(groups.take(20), from, to))
        }

    suspend fun overrides(group: String, from: LocalDate, to: LocalDate): List<ScheduleOverride> = withContext(Dispatchers.IO) {
        val file = cache?.let { File(it, URLEncoder.encode(group, "UTF-8") + ".json") }
        val fresh = runCatching { fetch(listOf(group), from, to) }
        val rows = synchronized(this@SupabaseSchedule) {
            val cached = file?.takeIf { it.exists() }?.let { f -> runCatching { Json.parseToJsonElement(f.readText()).jsonArray }.getOrNull() }
            when {
                fresh.isSuccess -> mergeCached(cached, fresh.getOrThrow(), from, to)
                    .also { merged -> file?.let { it.parentFile?.mkdirs(); it.writeText(merged.toString()) } }
                cached != null -> cached
                else -> throw fresh.exceptionOrNull()!!
            }
        }
        parseOverrides(rows).filter { it.date in from..to }
    }

    /** Through schedule_changes: what the pairs become, never who changed them or when (the table is closed). */
    private fun fetch(groups: List<String>, from: LocalDate, to: LocalDate): JsonArray {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("p_groups", JsonArray(groups.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            put("p_from", kotlinx.serialization.json.JsonPrimitive(from.toString()))
            put("p_to", kotlinx.serialization.json.JsonPrimitive(to.toString()))
        }
        val request = Request.Builder()
            .url("$url/rest/v1/rpc/schedule_changes")
            .header("apikey", key)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return http.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Supabase: HTTP ${response.code}" }
            Json.parseToJsonElement(response.body.string()).jsonArray
        }
    }

    private companion object {
        // Far region and a free instance: give up quickly, the site's schedule doesn't wait (the cache covers).
        val DefaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build()
        }
    }
}

/** The cached rows of a group with the ones for [from]..[to] replaced by [fresh] (so a deleted change goes too). */
internal fun mergeCached(cached: JsonArray?, fresh: JsonArray, from: LocalDate, to: LocalDate): JsonArray =
    JsonArray(cached.orEmpty().filterNot { row ->
        runCatching { LocalDate.parse(row.jsonObject["date"]!!.jsonPrimitive.content) in from..to }.getOrDefault(true)
    } + fresh)

internal fun parseOverrides(json: String): List<ScheduleOverride> = parseOverrides(Json.parseToJsonElement(json).jsonArray)

internal fun parseOverrides(rows: JsonArray): List<ScheduleOverride> = rows.mapNotNull { row ->
    runCatching {
        val o = row.jsonObject
        ScheduleOverride(
            id = o.text("id")!!,
            groupName = o.text("group_name")!!,
            date = LocalDate.parse(o.text("date")!!),
            startTime = o.text("start_time")!!,
            action = ScheduleOverride.Action.entries.first { it.wire == o.text("action") },
            newStartTime = o.text("new_start_time"),
            endTime = o.text("end_time"),
            discipline = o.text("discipline"),
            type = o.text("type"),
            classroom = o.text("classroom"),
            teachers = (o["teachers"] as? JsonArray)?.map { it.jsonPrimitive.content },
            // Kept even when empty: an empty comment clears the pair's one.
            comment = o["comment"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content?.trim(),
            onlineUrl = httpsUrlOrNull(o.text("online_url")),
        )
    }.getOrNull()  // a row this version doesn't understand is skipped, not the whole week
}

private fun JsonObject.text(name: String): String? =
    get(name)?.takeIf { it !is JsonNull }?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }

/**
 * The schedule site with the curators' changes over every week it delivers. A teacher's week gets the changes of the
 * groups it teaches (known only once the week is in, so asked for after it). Without Supabase this is just the site.
 */
class CuratedScheduleSource(
    private val site: ScheduleRemoteDataSource,
    private val supabase: SupabaseSchedule = SupabaseSchedule(),
    /** The shared cache: when set, the site is loaded only by the phone the server gives the refresh to. */
    private val shared: SharedSchedule? = null,
) : ScheduleRemoteDataSource by site {
    override suspend fun fetchWeek(group: String, weekStart: LocalDate): ScheduleWeek {
        var result: ScheduleWeek? = null
        fetchWeeks(group, weekStart, 1) { result = it }
        return requireNotNull(result)
    }

    // A group's changes load alongside the rest, not before it: Supabase never adds its round trip to a refresh.
    override suspend fun fetchWeeks(group: String, firstWeekStart: LocalDate, count: Int, onWeek: suspend (ScheduleWeek) -> Unit): Unit =
        if (ScheduleTarget.isTeacher(group)) site.fetchWeeks(group, firstWeekStart, count) { onWeek(teachersWeek(it)) }
        else coroutineScope<Unit> {
            val last = firstWeekStart.plusWeeks(count.toLong()).minusDays(1)
            val changes = async { overrides(group, firstWeekStart, last) }
            val cache = shared?.takeIf { it.enabled }?.let { runCatching { it.want(group, firstWeekStart, last) }.getOrNull() }
            cache?.weeks?.forEach { runCatching { shared.keep(it) } } // for phones nearby without internet (BleExchange)
            val wanted = (0 until count).map { firstWeekStart.plusWeeks(it.toLong()) }
            val fresh = cache?.weeks.orEmpty().filter { it.fetchedAt.isAfter(Instant.now().minus(SHARED_MAX_AGE)) }.associateBy { it.weekStart }
            val sirius = site as? SiriusScheduleDataSource
            val lease = cache?.lease
            when {
                lease == null && wanted.all { it in fresh } -> for (week in wanted) {
                    val signed = fresh.getValue(week)
                    // No answer from schedule_changes: the changes the week was signed with, not none.
                    onWeek(LivewireEventParser.parse(JSONObject(signed.siteData), group, week).withOverrides(changes.await() ?: signed.overrides))
                }
                lease != null && sirius != null -> {
                    // This phone's turn: load the site for everybody and hand the weeks to the server as they came.
                    val loaded = mutableListOf<Pair<LocalDate, String>>()
                    sirius.fetchRawWeeks(group, firstWeekStart, count) { week, data ->
                        loaded += week to (data.opt("events") ?: JSONObject()).toString()
                        onWeek(LivewireEventParser.parse(data, group, week).withOverrides(changes.await().orEmpty()))
                    }
                    runCatching { shared?.submit(group, lease, loaded.take(SHARED_MAX_WEEKS)) }
                }
                else -> site.fetchWeeks(group, firstWeekStart, count) { onWeek(it.withOverrides(changes.await().orEmpty())) }
            }
        }

    // Null when unreachable with nothing cached yet: then the site's schedule alone, or a signed week's own changes.
    private suspend fun overrides(group: String, from: LocalDate, to: LocalDate): List<ScheduleOverride>? =
        if (!supabase.enabled) emptyList()
        else runCatching { supabase.overrides(group, from, to) }.getOrNull()

    private suspend fun teachersWeek(week: ScheduleWeek): ScheduleWeek {
        if (!supabase.enabled) return week
        val groups = week.days.flatMap { it.events }.flatMap { studentGroups(it.studentGroup) }.toSet()
        val changes = runCatching { supabase.overridesOf(groups, week.weekStart, week.weekStart.plusDays(6)) }.getOrDefault(emptyList())
        return week.withOverrides(changes, teacherView = true)
    }
}
