package com.rassvet.lecturial.data.navigator

import android.content.Context
import com.gmcnav.navi.CrowdLearning
import com.gmcnav.navi.core.CrowdCells
import com.gmcnav.navi.core.RadioSample
import com.rassvet.lecturial.BuildConfig
import com.rassvet.lecturial.data.lks.LksRepository
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class RadioContributions(
    app: Context,
    private val lks: LksRepository,
    private val scope: CoroutineScope,
    private val url: String = BuildConfig.SUPABASE_URL,
    private val key: String = BuildConfig.SUPABASE_KEY,
) {
    val available = url.isNotEmpty() && key.isNotEmpty()
    private val prefs = app.getSharedPreferences("crowd", Context.MODE_PRIVATE)
    private val file = File(app.noBackupFilesDir, "navi/crowd.json")
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    private val lock = Any()
    private val cells = CrowdCells()
    private var added = 0
    private var generation = 0
    private var sending: Call? = null
    private val _enabled = MutableStateFlow(available && prefs.getBoolean("enabled", false))
    val enabled = _enabled.asStateFlow()
    private val _asked = MutableStateFlow(prefs.getBoolean("asked", false))
    val asked = _asked.asStateFlow()
    /** A second, separate consent: one background scan per in-building pair ([LessonWifi]). */
    private val _lessons = MutableStateFlow(_enabled.value && prefs.getBoolean("lessons", false))
    val lessons = _lessons.asStateFlow()
    private val _lessonsAsked = MutableStateFlow(prefs.getBoolean("lessons_asked", false))
    val lessonsAsked = _lessonsAsked.asStateFlow()

    init {
        synchronized(lock) {
            if (_enabled.value && lks.state.value.connected) {
                runCatching { cells.load(file.readText()) }
                installSink()
            } else forget()
        }
        scope.launch {
            lks.state.map { it.connected }.distinctUntilChanged().collect { connected ->
                synchronized(lock) {
                    if (!connected) forget() else installSink()
                }
            }
        }
    }

    fun setEnabled(on: Boolean): Unit = synchronized(lock) {
        _enabled.value = on && available
        _asked.value = true
        if (!_enabled.value) _lessons.value = false
        prefs.edit().putBoolean("enabled", _enabled.value).putBoolean("asked", true)
            .putBoolean("lessons", _lessons.value).apply()
        if (_enabled.value) installSink() else forget()
    }

    fun setLessons(on: Boolean): Unit = synchronized(lock) {
        _lessons.value = on && _enabled.value
        _lessonsAsked.value = true
        prefs.edit().putBoolean("lessons", _lessons.value).putBoolean("lessons_asked", true).apply()
    }

    /** A scan [LessonWifi] labelled with the pair's room; true when it was kept. */
    fun addAnchored(sample: RadioSample): Boolean = synchronized(lock) {
        if (!_lessons.value || !keep(sample)) return false
        save()
        true
    }

    private fun installSink() {
        if (!_enabled.value || !lks.state.value.connected) return
        val current = generation
        CrowdLearning.sink = { sample -> add(sample, current) }
    }

    private fun add(sample: RadioSample, current: Int) {
        val checkUpload = synchronized(lock) {
            if (current != generation || !keep(sample)) return
            added++
            if (added % 10 == 0) { save(); true } else false
        }
        if (checkUpload) scope.launch { uploadIfDue() }
    }

    /** Adds [sample] to the cells when sharing is on; the caller holds [lock]. */
    private fun keep(sample: RadioSample): Boolean {
        if (!_enabled.value || !lks.state.value.connected || sending != null) return false
        // Reject out-of-bounds fixes and invalid readings before they can poison a whole server batch.
        if (sample.floor !in 1..3 || sample.x !in 0.0..<380.0 || sample.y !in 20.0..<420.0) return false
        val ap = sample.ap.filterValues { it in -100f..-20f }
        if (ap.isEmpty()) return false
        cells.add(RadioSample(sample.tNs, sample.floor, sample.x, sample.y, ap))
        return true
    }

    /** Also called synchronously on sign-out, before another positioning callback can keep a scan. */
    fun forget(): Unit = synchronized(lock) {
        CrowdLearning.sink = null
        generation++
        sending?.cancel()
        sending = null
        cells.clear()
        added = 0
        file.delete()
        Unit
    }

    private fun save() {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(cells.save())
        }
    }

    suspend fun uploadIfDue(): Unit = withContext(Dispatchers.IO) {
        val call = synchronized(lock) {
            val now = System.currentTimeMillis()
            val last = maxOf(prefs.getLong("last_upload_ms", 0), prefs.getLong("last_attempt_ms", 0))
            if (!_enabled.value || !lks.state.value.connected || cells.isEmpty || sending != null ||
                now - last in 0 until TimeUnit.HOURS.toMillis(20)) return@withContext  // a future stamp (clock moved back) does not block
            val exported = cells.export(Random(), limit = 300)
            if (exported == "[]") return@withContext
            save()
            val request = Request.Builder().url("${url.trimEnd('/')}/rest/v1/rpc/contribute_radio")
                .header("apikey", key)
                .post("{\"p_cells\":$exported}".toRequestBody("application/json".toMediaType())).build()
            // A lost response may already have inserted rows: don't send the same batch again today.
            if (!prefs.edit().putLong("last_attempt_ms", now).commit()) return@withContext
            http.newCall(request).also { sending = it }
        }
        val success = runCatching { call.execute().use { it.isSuccessful } }.getOrDefault(false)
        synchronized(lock) {
            if (sending !== call) return@synchronized
            sending = null
            if (success) {
                cells.dropExported()
                if (cells.isEmpty) {
                    added = 0
                    file.delete()
                } else save()
                prefs.edit().putLong("last_upload_ms", System.currentTimeMillis()).apply()
            }
        }
    }
}
