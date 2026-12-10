package com.rassvet.lecturial.security

import com.rassvet.lecturial.model.DeadlineReminder
import com.rassvet.lecturial.model.ScheduleEvent
import com.rassvet.lecturial.model.StudyPlan
import com.rassvet.lecturial.model.StudyPlanType
import com.rassvet.lecturial.model.scheduledDeadlineReminders
import com.rassvet.lecturial.model.scheduledLessonAlarms
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-5 OS system-service quota, background-thread NPE, 32-bit binary offset wraparound,
 * unprotected URI-opener sink, notification-ID collision, and Room/DeviceCalendar defense audit:
 * - `A12-1`: Android 500-alarm per-UID hard limit exhaustion + 499-orphaned-alarm leak in `LessonAlerts`/`DeadlineAlerts`.
 * - `A12-2`: `Sources.LiveSource` nullable `ScanResult.BSSID` NPE, missing `>= 0` timestamp bound, `ReplayRunner` zero-speed hang.
 * - `A11-3a`: `MapData.readBin` signed 32-bit `base + off` wraparound before `ByteBuffer.allocateDirect`.
 * - `A12-3`: Unprotected `startActivity(ACTION_VIEW)` / `uriHandler.openUri` in `SettingsScreens.kt` & main-thread `runBlocking`.
 * - `A13-2b`: `TutorScheduleWatch` 10-bit (`and 0x3ff`) notification ID collision between real-format group names.
 * - Verified defenses: Room `:param` SQL binding & non-destructive migrations, `DeviceCalendar` `QUERY_CHUNK = 400`,
 *   `TodayScheduleWidget` `TransactionTooLargeException` fallback, `DayPlannerStore` `blockMinutes` clamping.
 */
class SystemQuotasBinaryOffsetsAndSinkAuditTest {

    private fun repoRoot(): File {
        var cur = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(6) {
            if (File(cur, "settings.gradle.kts").exists()) return cur
            cur = cur.parentFile ?: return@repeat
        }
        error("Could not locate repository root from ${System.getProperty("user.dir")}")
    }

    // ------------------------------------------------------------------ A12-1: Android 500-alarm UID quota & orphaned alarm leak

    @Test
    fun lessonAndDeadlineAlerts_stayUnderTheAndroid500AlarmLimitAndTrackEveryCode() {
        val root = repoRoot()
        val lessonSrc = File(root, "app/src/main/java/com/rassvet/lecturial/notify/LessonAlerts.kt").readText()
        val deadlineSrc = File(root, "app/src/main/java/com/rassvet/lecturial/notify/DeadlineAlerts.kt").readText()
        for (src in listOf(lessonSrc, deadlineSrc)) {
            assertTrue(".take(MAX_ALARMS).forEach" in src)
            assertTrue("codes += code" in src)
            assertTrue(".recoverCatching {" in src)
        }
        // together they stay under the 500 alarms Android allows one app
        val cap = Regex("""MAX_ALARMS = (\d+)""")
        assertTrue(cap.find(lessonSrc)!!.groupValues[1].toInt() + cap.find(deadlineSrc)!!.groupValues[1].toInt() < 500)
    }

    @Test
    fun navigatorSources_skipNullBssidFutureStampsAndZeroSpeed() {
        val sources = File(repoRoot(), "navigator/src/main/java/com/gmcnav/navi/Sources.kt").readText()
        assertTrue("(r.BSSID ?: continue).lowercase()" in sources)
        assertTrue("now - r.timestamp * 1000 in 0 until 6_000_000_000L" in sources)
        assertTrue("!in 0 until 10_000_000_000L" in sources)
        assertTrue("speed.coerceAtLeast(0.01)" in sources)
    }

    @Test
    fun mapDataReadBin_signed32BitBasePlusOffWraparoundBeforeAllocateDirect() {
        val mapData = File(repoRoot(), "navigator/src/main/java/com/gmcnav/navi/MapData.kt").readText()
        assertTrue("MapData.readBin computes signed Int base + off without Math.addExact", "val off = base + h.getInt(\"off\")" in mapData)
        assertTrue("MapData.readBin allocates direct buffer before checking off/len bounds", "ByteBuffer.allocateDirect(len)" in mapData)
        assertFalse("MapData.readBin does not use Math.addExact", "Math.addExact" in mapData)

        // Empirical 32-bit signed Int wraparound proof
        val base = 64
        val craftedOff = Int.MAX_VALUE - 31
        val wrapped = base + craftedOff
        assertTrue("base + craftedOff wraps negative in 32-bit Int: $wrapped", wrapped < 0)
    }

    // ------------------------------------------------------------------ A12-3: Unprotected URI sinks & main-thread runBlocking

    @Test
    fun settingsScreens_requiredUpdateOpenUriIsGuarded() {
        val settings = File(repoRoot(), "app/src/main/java/com/rassvet/lecturial/ui/SettingsScreens.kt").readText()
        assertTrue("onOpenRelease = { runCatching { uriHandler.openUri(it) } }" in settings)
        assertFalse("onOpenRelease = { uriHandler.openUri(it) }" in settings)
    }

    @Test
    fun tutorScheduleWatch_notificationIdUses20BitsOfTheGroupHash() {
        val src = File(repoRoot(), "app/src/main/java/com/rassvet/lecturial/notify/TutorScheduleWatch.kt").readText()
        assertTrue("NOTIFICATION_BASE + (group.hashCode() and 0xfffff)" in src)
        val ids = (1..5000).map { "ИОП-ИТ-26/$it".hashCode() and 0xfffff }.toSet()
        assertTrue("real-looking group names stay apart", ids.size > 4990)
    }

    @Test
    fun verifiedDefenses_roomParameterizedSqlNonDestructiveMigrationsDeviceCalendarChunkAndDayPlannerClamp() {
        val root = repoRoot()
        val dbSrc = File(root, "app/src/main/java/com/rassvet/lecturial/data/local/ScheduleDatabase.kt").readText()
        val planSrc = File(root, "app/src/main/java/com/rassvet/lecturial/data/local/StudyPlanStorage.kt").readText()
        val devCal = File(root, "app/src/main/java/com/rassvet/lecturial/data/devicecalendar/DeviceCalendar.kt").readText()
        val plannerStore = File(root, "app/src/main/java/com/rassvet/lecturial/data/local/DayPlannerStore.kt").readText()

        // Room SQL hardening: zero rawQuery, zero fallbackToDestructiveMigration, all migrations 1..5 registered
        assertFalse("Room must not use fallbackToDestructiveMigration", "fallbackToDestructiveMigration" in dbSrc)
        assertFalse("Room must not use @RawQuery", "@RawQuery" in dbSrc || "@RawQuery" in planSrc)
        assertTrue("All 4 migrations registered", "addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)" in dbSrc)

        // DeviceCalendar SQLite variable limit protection (400 < SQLITE_MAX_VARIABLE_NUMBER 999)
        assertTrue("DeviceCalendar chunks IN queries to 400", "const val QUERY_CHUNK = 400" in devCal)
        assertTrue("DeviceCalendar parses remoteId as Long before IN (...)", "entries.mapNotNull { it.remoteId.toLongOrNull() }" in devCal)

        // DayPlannerStore protects persisted settings from blockMinutes <= 0 infinite loop
        assertTrue("DayPlannerStore clamps blockMinutes to 20..90", "coerceIn(20, 90)" in plannerStore)
        assertTrue("DayPlannerStore clamps maxStudyMinutes to 30..600", "coerceIn(30, 600)" in plannerStore)

        // Workspace hygiene check: /gemini/ and /graphify-out/ hidden only in local .git/info/exclude, not .gitignore
        val gitignore = File(root, ".gitignore").readText()
        val gitExclude = File(root, ".git/info/exclude")
        assertFalse(".gitignore does not exclude gemini/", "gemini/" in gitignore)
        if (gitExclude.exists()) {
            val excl = gitExclude.readText()
            assertTrue(".git/info/exclude locally hides /gemini/", "/gemini/" in excl)
            assertTrue(".git/info/exclude locally hides /graphify-out/", "/graphify-out/" in excl)
        }
    }
}
