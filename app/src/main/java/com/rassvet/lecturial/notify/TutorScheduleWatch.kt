package com.rassvet.lecturial.notify

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.rassvet.lecturial.LecturialApplication
import com.rassvet.lecturial.MainActivity
import com.rassvet.lecturial.R
import com.rassvet.lecturial.model.ScheduleChange
import com.rassvet.lecturial.model.UniversityZone
import com.rassvet.lecturial.model.decodeStamps
import com.rassvet.lecturial.model.describe
import com.rassvet.lecturial.model.encodeStamps
import com.rassvet.lecturial.model.stamp
import com.rassvet.lecturial.model.watchStep
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Tells a tutor when a pair of one of their groups is added, cancelled, moved or gets another
 * room or teacher, this week or the next. Each group's future lessons are remembered in
 * `files/tutor-watch`; the first look at a group only remembers them.
 */
object TutorScheduleWatch {
    const val ACTION_CHECK = "com.rassvet.lecturial.CHECK_TUTOR_SCHEDULE"
    private const val CHANNEL_ID = "tutor_schedule_changes"
    private const val REQUEST_CODE = 31
    private const val NOTIFICATION_BASE = 3100
    private const val PREFS = "tutor_watch"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_TRIED = "tried"
    /** What a background check may spend before it leaves the remaining groups for the next time. */
    private const val TIME_BUDGET = 40_000L
    /** Every few hours: each check loads two weeks of every group from the site. */
    private const val INTERVAL = 3 * AlarmManager.INTERVAL_HOUR
    private const val MAX_LINES = 5

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    /** Arms the watch for a tutor and looks now if it's due; a phone that isn't a tutor's drops it. */
    fun sync(context: Context, onComplete: (() -> Unit)? = null) {
        val app = context.applicationContext as? LecturialApplication ?: run {
            onComplete?.invoke()
            return
        }
        scope.launch {
            try {
                mutex.withLock {
                    if (app.preferences.tutorGroups.first().isEmpty()) {
                        cancel(app)
                    } else {
                        schedule(app)
                        runCatching { checkNow(app, minInterval = INTERVAL) }
                            .onFailure { if (it is CancellationException) throw it }
                    }
                }
            } finally {
                onComplete?.invoke()
            }
        }
    }

    /**
     * The repeating background check; inexact, so it costs no exact-alarm permission. Armed only when it isn't yet:
     * arming again on every app start would keep pushing the next check back.
     */
    fun schedule(context: Context) {
        val armed = PendingIntent.getBroadcast(context, REQUEST_CODE, checkIntentBase(context), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        if (armed != null) return
        context.getSystemService(AlarmManager::class.java)?.setInexactRepeating(
            AlarmManager.RTC,
            System.currentTimeMillis() + INTERVAL,
            INTERVAL,
            checkIntent(context),
        )
    }

    private fun cancel(app: LecturialApplication) {
        val pending = checkIntent(app)
        app.getSystemService(AlarmManager::class.java)?.cancel(pending)
        pending.cancel()
        File(app.filesDir, "tutor-watch").deleteRecursively()
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { clear() }
    }

    internal fun check(context: Context, onComplete: () -> Unit) {
        val app = context.applicationContext as? LecturialApplication ?: return onComplete()
        scope.launch {
            try {
                mutex.withLock { runCatching { checkNow(app, minInterval = INTERVAL / 2) } }
            } finally {
                onComplete()
            }
        }
    }

    private suspend fun checkNow(app: LecturialApplication, minInterval: Long) {
        val groups = app.preferences.tutorGroups.first()
        if (groups.isEmpty()) return cancel(app)
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val directory = File(app.filesDir, "tutor-watch").apply { mkdirs() }
        // A newly added group is looked at at once, so its snapshot starts before any change; one that failed to load
        // waits for the usual interval like the rest instead of being fetched on every start.
        val tried = prefs.getStringSet(KEY_TRIED, emptySet()).orEmpty()
        val unseen = groups.any { it !in tried }
        if (!unseen && System.currentTimeMillis() - prefs.getLong(KEY_LAST_CHECK, 0L) in 0 until minInterval) return  // future stamp: clock moved back
        prefs.edit { putStringSet(KEY_TRIED, groups.toSet()) }
        // The broadcast that woke the check gives it about a minute; groups left over are looked at next time.
        val started = android.os.SystemClock.elapsedRealtime()
        val now = LocalDateTime.now(UniversityZone)
        val today = now.toLocalDate()
        val until = today.with(DayOfWeek.MONDAY).plusDays(13)
        // Groups the tutor no longer has don't keep a snapshot.
        directory.listFiles()?.filter { file -> groups.none { fileName(it) == file.name } }?.forEach(File::delete)
        val remote = app.analyticsRepository.newRemote()
        for (group in groups) {
            if (android.os.SystemClock.elapsedRealtime() - started > TIME_BUDGET) break
            // A group that fails to load is looked at next time; the others still are.
            val lessons = try {
                app.analyticsRepository.lessons(group, today, until, today, remote, currentMaxAge = AlarmManager.INTERVAL_HOUR)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                continue
            }
            val file = File(directory, fileName(group))
            val saved = if (file.exists()) runCatching { decodeStamps(file.readText()) }.getOrNull() else null
            val step = watchStep(saved, lessons.mapTo(hashSetOf()) { it.stamp() }, now)
            if (step.changes.isNotEmpty()) notify(app, group, step.changes)
            file.writeText(encodeStamps(until, step.keep))
        }
        prefs.edit { putLong(KEY_LAST_CHECK, System.currentTimeMillis()) }
    }

    // The hash keeps groups that differ only in replaced characters («ИОП ИТ» and «ИОП_ИТ») in their own files.
    private fun fileName(group: String): String =
        group.replace(Regex("[^0-9A-Za-zА-Яа-яЁё._-]"), "_") + "-" + Integer.toHexString(group.hashCode()) + ".txt"

    private fun notify(context: Context, group: String, changes: List<ScheduleChange>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannel(context)
        val lines = changes.map { it.describe() }
        val style = NotificationCompat.InboxStyle()
        lines.take(MAX_LINES).forEach(style::addLine)
        if (lines.size > MAX_LINES) style.setSummaryText("и ещё ${lines.size - MAX_LINES}")
        val id = NOTIFICATION_BASE + (group.hashCode() and 0xfffff)  // 10 bits made real groups share one notification
        val open = PendingIntent.getActivity(
            context,
            id,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lecturial)
            .setContentTitle("Изменения в расписании $group")
            .setContentText(lines.first())
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
    }

    private fun checkIntentBase(context: Context): Intent =
        Intent(context, TutorScheduleWatchReceiver::class.java).setAction(ACTION_CHECK).setPackage(context.packageName)

    private fun checkIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        checkIntentBase(context),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Изменения в расписании групп", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Для тьютора: новые, отменённые и перенесённые пары групп, смена аудитории"
            },
        )
    }
}

class TutorScheduleWatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TutorScheduleWatch.ACTION_CHECK) return
        val pendingResult = goAsync()
        TutorScheduleWatch.check(context) { pendingResult.finish() }
    }
}
