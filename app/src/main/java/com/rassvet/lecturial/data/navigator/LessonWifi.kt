package com.rassvet.lecturial.data.navigator

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.location.LocationManagerCompat
import com.gmcnav.navi.core.Match
import com.gmcnav.navi.core.RadioMap
import com.gmcnav.navi.core.RadioSample
import com.rassvet.lecturial.LecturialApplication
import com.rassvet.lecturial.model.ScheduleEvent
import com.rassvet.lecturial.model.UniversityZone
import com.rassvet.lecturial.model.campusRouteQuery
import com.rassvet.lecturial.model.eventEpochMillis
import com.rassvet.lecturial.model.matchesLanguageTeacher
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.math.hypot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Wi-Fi learning during pairs (a second opt-in on top of [RadioContributions]): about 20 minutes into an in-building
 * pair, one Wi-Fi scan in the background is labelled with the pair's room on the map and joins the crowd cells.
 * A scan that doesn't look like that part of the building (a skipped pair, a moved room) is dropped here, and
 * tools/radio_learn.py takes a cell only after 3 different days, so one student elsewhere can't teach the map.
 */
object LessonWifi {
    private const val TAG = "LessonWifi"
    private const val JOB_ID = 0x4C57
    private const val PREFS = "lesson_wifi"
    private const val KEY_DONE = "done"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Fine location, and on Android 10+ also «all the time»: Wi-Fi scans in the background need both. */
    fun granted(context: Context): Boolean {
        fun has(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        return has(Manifest.permission.ACCESS_FINE_LOCATION) &&
            (Build.VERSION.SDK_INT < 29 || has(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
    }

    /** Plans the job for the next pair, or cancels it when collecting is off. */
    fun schedule(context: Context) {
        val app = context.applicationContext as? LecturialApplication ?: return
        scope.launch { runCatching { reschedule(app) }.onFailure { Log.w(TAG, "Scheduling failed", it) } }
    }

    private fun active(app: LecturialApplication) =
        app.radioContributions.lessons.value && app.lks.state.value.connected && granted(app)

    private suspend fun reschedule(app: LecturialApplication) {
        val jobs = app.getSystemService(JobScheduler::class.java) ?: return
        val slot = if (active(app)) nextLessonSlot(lessons(app), System.currentTimeMillis(), done(app)) else null
        if (slot == null) { jobs.cancel(JOB_ID); return }
        val delay = (slot.atMillis - System.currentTimeMillis()).coerceAtLeast(0)
        val job = JobInfo.Builder(JOB_ID, ComponentName(app, LessonWifiJob::class.java))
            .setMinimumLatency(delay)
            .setOverrideDeadline(delay + TimeUnit.MINUTES.toMillis(15))
            .setPersisted(true)
            .build()
        jobs.schedule(job)
    }

    private fun done(app: LecturialApplication) = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DONE, null)

    private suspend fun lessons(app: LecturialApplication): List<ScheduleEvent> {
        val group = app.preferences.selectedGroup.first() ?: return emptyList()
        val teacher = app.preferences.languageTeacher(group).first()
        val today = LocalDate.now(UniversityZone)
        return app.repository.eventsBetween(group, today, today.plusDays(7))
            .filter { matchesLanguageTeacher(it.discipline, it.teachers, teacher) }
    }

    /** One scan for the pair going on now, if any (the job's work). */
    internal suspend fun collect(app: LecturialApplication) {
        if (!active(app)) return
        val now = System.currentTimeMillis()
        val slot = nextLessonSlot(lessons(app), now, done(app)) ?: return
        if (slot.atMillis > now + TimeUnit.MINUTES.toMillis(1)) return   // too early: the job is planned again
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(KEY_DONE, slot.key) }
        val zip = app.navigatorPack.cachedZip() ?: return
        val room = lessonRoomPoint(zipText(zip, "map/places.json") ?: return, slot.event.classroom) ?: return
        val scan = scan(app) ?: return
        val radio = RadioMap().apply { loadPacked(zipText(zip, "radio/wifi.json") ?: return) }
        // only the building's known access points, as the navigator's own samples
        val known = scan.filterKeys { radio.dict.find(it) >= 0 }
        if (known.size < MIN_KNOWN_APS || !agreesWithRoom(radio.match(known), room)) return
        val sample = RadioSample(SystemClock.elapsedRealtimeNanos(), room.floor, room.x, room.y, known)
        if (app.radioContributions.addAnchored(sample)) app.radioContributions.uploadIfDue()
    }

    /** A fresh Wi-Fi scan (BSSID → dBm), or null without Wi-Fi scanning, location services or a result. */
    private suspend fun scan(context: Context): Map<String, Float>? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val wifi = context.getSystemService(WifiManager::class.java) ?: return null
        val location = context.getSystemService(LocationManager::class.java)
        if (location == null || !LocationManagerCompat.isLocationEnabled(location)) return null
        if (!wifi.isWifiEnabled && !wifi.isScanAlwaysAvailable) return null
        val arrived = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { arrived.complete(Unit) }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        try {
            // In the background Android allows one scan per 30 minutes: a refused one leaves the last results
            @Suppress("DEPRECATION")
            if (runCatching { wifi.startScan() }.getOrDefault(false)) withTimeoutOrNull(20_000) { arrived.await() }
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
        val nowMicros = SystemClock.elapsedRealtime() * 1000
        val results = runCatching { wifi.scanResults }.getOrNull() ?: return null
        return results
            .filter { nowMicros - it.timestamp in 0..FRESH_MICROS && it.level in -100..-20 }
            .mapNotNull { result -> result.BSSID?.lowercase()?.let { it to result.level.toFloat() } }
            .toMap()
            .takeIf { it.isNotEmpty() }
    }

    private fun zipText(zip: ByteArray, path: String): String? =
        ZipInputStream(ByteArrayInputStream(zip)).use { input ->
            generateSequence { input.nextEntry }.firstOrNull { it.name == path } ?: return null
            input.readBytes().toString(Charsets.UTF_8)
        }

    private const val FRESH_MICROS = 2L * 60 * 1_000_000
}

/** Runs [LessonWifi.collect] once, then plans the next pair. */
class LessonWifiJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? LecturialApplication ?: return false
        scope.launch {
            runCatching { LessonWifi.collect(app) }.onFailure { Log.w("LessonWifi", "Collecting failed", it) }
            // finished before the next one is planned: planning the same job id would stop this one
            jobFinished(params, false)
            LessonWifi.schedule(app)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        scope.coroutineContext.cancelChildren()
        return false
    }
}

internal const val MIN_KNOWN_APS = 8
/** Bigger rooms (merged halls) are too wide for one point to stand for them. */
internal const val MAX_ROOM_AREA_M2 = 400.0
/** The scan must look like the building within this distance of the room. */
internal const val MAX_MATCH_M = 30.0
/** Scans of a pair: at its 20th and 55th minute. Android allows one background scan per 30 minutes anyway. */
private val SCAN_MINUTES = listOf(20L, 55L)
private const val END_MARGIN_MILLIS = 10L * 60 * 1000

internal data class LessonRoomPoint(val floor: Int, val x: Double, val y: Double)

internal data class LessonSlot(val event: ScheduleEvent, val part: Int, val atMillis: Long) {
    val key: String get() = "${event.date}-${event.id}-$part"
}

/**
 * The next scan: in a pair in a room of the building (not online), the only pair at its time, not [done] already.
 * Scan k waits for [SCAN_MINUTES]`[k]` (now at the earliest) and lapses at the next one or 10 minutes before the end.
 */
internal fun nextLessonSlot(
    events: List<ScheduleEvent>,
    nowMillis: Long,
    done: String?,
    zone: ZoneId = UniversityZone,
): LessonSlot? {
    class Timed(val event: ScheduleEvent, val start: Long, val end: Long)
    val timed = events.mapNotNull { event ->
        val start = eventEpochMillis(event.date, event.startTime, zone) ?: return@mapNotNull null
        val end = eventEpochMillis(event.date, event.endTime, zone) ?: return@mapNotNull null
        Timed(event, start, end).takeIf { end > start }
    }
    return timed
        .filter { t ->
            t.event.onlineUrl == null && campusRouteQuery(t.event.classroom) != null &&
                // two pairs at once (subgroups): which room is unknown
                timed.none { o -> o !== t && o.start < t.end && t.start < o.end && o.event.classroom != t.event.classroom }
        }
        .flatMap { t ->
            SCAN_MINUTES.indices.mapNotNull { k ->
                val from = t.start + TimeUnit.MINUTES.toMillis(SCAN_MINUTES[k])
                val until = minOf(t.end - END_MARGIN_MILLIS, SCAN_MINUTES.getOrNull(k + 1)?.let { t.start + TimeUnit.MINUTES.toMillis(it) } ?: Long.MAX_VALUE)
                LessonSlot(t.event, k, maxOf(nowMillis, from)).takeIf { until > it.atMillis && it.key != done }
            }
        }
        .minByOrNull { it.atMillis }
}

private val GreekWords = mapOf('α' to "Альфа", 'β' to "Бета", 'γ' to "Гамма", 'δ' to "Дельта")

/** Where [classroom] is on the map (places.json of the navigator pack), or null when one point can't stand for it. */
internal fun lessonRoomPoint(placesJson: String, classroom: String?): LessonRoomPoint? {
    val query = campusRouteQuery(classroom) ?: return null   // «α5.8» or «К9»
    val word = GreekWords[query.first()]
    val rooms = runCatching { Json.parseToJsonElement(placesJson).jsonObject["rooms"]?.jsonArray }.getOrNull() ?: return null
    val hits = rooms.mapNotNull { element ->
        val room = element as? JsonObject ?: return@mapNotNull null
        fun strings(key: String) = (room[key] as? JsonArray)?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty()
        val index = if (word != null) {
            val wanted = "$word ${query.drop(1)}"
            strings("names").indexOfFirst { it == wanted || it.startsWith("$wanted ·") }
        } else strings("nums").indexOf(query)
        if (index < 0) return@mapNotNull null
        val area = room["area"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
        if (area > MAX_ROOM_AREA_M2) return@mapNotNull null
        val floor = room["floor"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
        // the label of this name in a merged room, else the room's own point
        val point = ((room["labels"] as? JsonArray)?.getOrNull(index) as? JsonArray) ?: (room["pole"] as? JsonArray)
        val x = point?.getOrNull(0)?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
        val y = point.getOrNull(1)?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
        LessonRoomPoint(floor, x, y)
    }
    return hits.singleOrNull()
}

/** The scan looks like the building near [room]: one of its 3 best matches on that floor within [MAX_MATCH_M]. */
internal fun agreesWithRoom(match: Match, room: LessonRoomPoint): Boolean =
    match.bestIndoor >= 0.2f && match.ranked.take(3).any {
        it.floor == room.floor && hypot(it.x - room.x, it.y - room.y) <= MAX_MATCH_M
    }
