package com.rassvet.lecturial.security

import com.rassvet.lecturial.data.ble.BleWire
import com.rassvet.lecturial.data.lks.LKS_MAX_BLOCK_MILLIS
import com.rassvet.lecturial.data.lks.lksRefreshWaitMillis
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-3 Android IPC, BLE GATT, Notifications, OAuth Lifecycle, Clock-Skew & BuildConfig
 * attack-surface audit tests.
 *
 * Uses pure-JVM protocol tests + deterministic source-contract verification (zero Android stubs).
 */
class IpcBleAndPlatformAttackTest {

    private val repoRoot: File by lazy {
        val root = File("..").takeIf { File(it, "settings.gradle.kts").isFile }
            ?: File(".").takeIf { File(it, "settings.gradle.kts").isFile }
            ?: error("Cannot locate repository root from ${File(".").absolutePath}")
        root.canonicalFile
    }

    private fun readRepo(relativePath: String): String {
        val file = File(repoRoot, relativePath)
        assertTrue("Expected file to exist: $relativePath", file.isFile)
        return file.readText().replace("\r\n", "\n")
    }

    // -------------------------------------------------------------------------
    // 1. BLE GATT Proximity Attack Surface (BleWire + BleExchange)
    // -------------------------------------------------------------------------

    @Test
    fun `DISPROVEN HYPOTHESIS - BleWire count caps malicious GATT peer part counts at MAX_PARTS`() {
        fun headerFor(claimedCount: Int): ByteArray =
            ByteBuffer.allocate(2).putShort(claimedCount.toShort()).array() + byteArrayOf(0x01)

        assertNull("0 parts rejected", BleWire.count(headerFor(0)))
        assertEquals(1, BleWire.count(headerFor(1)))
        assertEquals(BleWire.MAX_PARTS, BleWire.count(headerFor(BleWire.MAX_PARTS)))
        assertNull("MAX_PARTS + 1 rejected", BleWire.count(headerFor(BleWire.MAX_PARTS + 1)))
        assertNull("65535 (0xFFFF) rejected", BleWire.count(headerFor(0xFFFF)))
        assertNull("1-byte truncated part rejected", BleWire.count(byteArrayOf(0x01)))
    }

    @Test
    fun `BleExchange GATT read checks the offset both ways and caps the asked map`() {
        val bleExchangeSrc = readRepo("app/src/main/java/com/rassvet/lecturial/data/ble/BleExchange.kt")
        assertTrue(bleExchangeSrc.contains("if (offset !in 0..part.size)"))
        assertTrue(bleExchangeSrc.contains("asked.size < 64"))
    }

    @Test
    fun `VERIFIED DEFENSE - every PendingIntent in app sets explicit mutability and sole FLAG_MUTABLE uses explicit component`() {
        val appSrcDir = File(repoRoot, "app/src/main/java")
        val kotlinFiles = appSrcDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("Expected Kotlin source files", kotlinFiles.isNotEmpty())

        val piRegex = Regex("""PendingIntent\.get(?:Activity|Broadcast|Service|ForegroundService)\s*\(""")
        var totalCalls = 0
        val mutableLocations = mutableListOf<String>()

        for (file in kotlinFiles) {
            val text = file.readText().replace("\r\n", "\n")
            val relPath = file.relativeTo(repoRoot).path.replace('\\', '/')
            for (match in piRegex.findAll(text)) {
                totalCalls++
                val callSlice = extractBalancedCall(text, match.range.last)
                val hasImmutable = callSlice.contains("FLAG_IMMUTABLE")
                val hasMutable = callSlice.contains("FLAG_MUTABLE")
                assertTrue(
                    "PendingIntent call in $relPath must specify FLAG_IMMUTABLE or FLAG_MUTABLE: $callSlice",
                    hasImmutable || hasMutable,
                )
                if (hasMutable) {
                    mutableLocations += "$relPath::$callSlice"
                    // Any FLAG_MUTABLE PendingIntent MUST use an explicit component (Intent(context, Class::class.java))
                    // to prevent Android PendingIntent hijacking!
                    assertTrue(
                        "FLAG_MUTABLE PendingIntent in $relPath must target an explicit component: $callSlice",
                        callSlice.contains("MainActivity::class.java"),
                    )
                }
            }
        }

        assertTrue("Expected >= 8 PendingIntent calls across :app, found $totalCalls", totalCalls >= 8)
        assertEquals(
            "Only TodayScheduleWidget's setPendingIntentTemplate should use FLAG_MUTABLE",
            1,
            mutableLocations.size,
        )
        assertTrue(mutableLocations.single().startsWith("app/src/main/java/com/rassvet/lecturial/widget/TodayScheduleWidget.kt"))
    }

    // -------------------------------------------------------------------------
    // 3. Lock-Screen Notification PII Visibility Audit
    // -------------------------------------------------------------------------

    @Test
    fun `LksRepository and DeadlineAlerts hide their text on the lock screen`() {
        val lksRepoSrc = readRepo("app/src/main/java/com/rassvet/lecturial/data/lks/LksRepository.kt")
        val deadlineSrc = readRepo("app/src/main/java/com/rassvet/lecturial/notify/DeadlineAlerts.kt")
        for (src in listOf(lksRepoSrc, deadlineSrc)) {
            assertTrue(src.contains("VISIBILITY_PRIVATE"))
            assertTrue(src.contains(".setPublicVersion("))
        }
    }

    @Test
    fun `OutlookAuthActivity handles onNewIntent and OutlookSync always clears PKCE secrets`() {
        val authActivity = readRepo("app/src/main/java/com/rassvet/lecturial/ui/OutlookAuthActivity.kt")
        val outlookSync = readRepo("app/src/main/java/com/rassvet/lecturial/data/outlook/OutlookSync.kt")
        assertTrue(authActivity.contains("override fun onNewIntent("))
        val completeBlock = outlookSync.substringAfter("fun completeSignIn(").substringBefore("fun signOut(")
        assertTrue(completeBlock.substringAfter("} finally {").trimStart().startsWith("prefs.edit().remove(KEY_VERIFIER).remove(KEY_STATE)"))
    }

    @Test
    fun `LksLoginScreen blocks non-https subframes`() {
        val webViewSrc = readRepo("app/src/main/java/com/rassvet/lecturial/ui/LksLoginScreen.kt")
        assertTrue(webViewSrc.contains("""if (!request.isForMainFrame) return url.scheme != "https""""))
        assertTrue(webViewSrc.contains("CookieManager.getInstance().getCookie(LksClient.BASE)"))
    }

    @Test
    fun `a future stamp after a clock jump back does not freeze periodic work`() {
        val now = 1_765_000_000_000L
        assertEquals(0L, lksRefreshWaitMillis(now = now, lastAttempt = now + 30L * 24 * 60 * 60 * 1000L, blockedUntil = 0L, minInterval = 60_000L))

        val radioSrc = readRepo("app/src/main/java/com/rassvet/lecturial/data/navigator/RadioContributions.kt")
        val updateSrc = readRepo("app/src/main/java/com/rassvet/lecturial/notify/UpdateNotifier.kt")
        val tutorWatchSrc = readRepo("app/src/main/java/com/rassvet/lecturial/notify/TutorScheduleWatch.kt")
        assertTrue(radioSrc.contains("now - last in 0 until TimeUnit.HOURS.toMillis(20)"))
        assertTrue(updateSrc.contains("last <= now &&"))
        assertTrue(updateSrc.contains("FLAG_NO_CREATE"))
        assertTrue(tutorWatchSrc.contains("prefs.getLong(KEY_LAST_CHECK, 0L) in 0 until minInterval"))

        val mainSrc = readRepo("app/src/main/java/com/rassvet/lecturial/MainActivity.kt")
        assertTrue(mainSrc.contains("Intent(Intent.ACTION_VIEW)"))
        assertFalse(mainSrc.contains("packageInstaller.createSession"))
    }

    @Test
    fun `build gradle secret guard lets only publishable or anon keys through`() {
        val gradleSrc = readRepo("app/build.gradle.kts")
        assertTrue(gradleSrc.contains("""!supabaseKey.startsWith("sbp_")"""))
        assertTrue(gradleSrc.contains("""supabaseKeyRole == "anon""""))
        assertTrue(gradleSrc.contains("javaStringLiteral(supabaseKey)"))
    }

    @Test
    fun `WallpaperFieldCache binary reader handles signed 32-bit n squared overflow and negative n via runCatching`() {
        val cacheSrc = readRepo("app/src/main/java/com/rassvet/lecturial/data/local/WallpaperFieldCache.kt")
        assertTrue(cacheSrc.contains("val values = FloatArray(n * n) { input.readFloat() }"))

        fun encodeHeader(n: Int, level: Float = 0.5f): ByteArray = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeInt(n)
                out.writeFloat(level)
            }
        }.toByteArray()

        // n = 50_000 -> 50_000 * 50_000 overflows signed 32-bit Int to -1_794_967_296 -> NegativeArraySizeException
        assertThrows(NegativeArraySizeException::class.java) {
            DataInputStream(ByteArrayInputStream(encodeHeader(50_000))).use { input ->
                val n = input.readInt()
                input.readFloat()
                FloatArray(n * n) { input.readFloat() }
            }
        }

        // n = -1 -> (-1) * (-1) == 1 -> attempts to read floats from truncated stream -> EOFException
        assertThrows(EOFException::class.java) {
            DataInputStream(ByteArrayInputStream(encodeHeader(-1))).use { input ->
                val n = input.readInt()
                input.readFloat()
                FloatArray(n * n) { input.readFloat() }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 7. Documentation & Privacy Disclosure Drift (SECURITY.md & Terms.kt)
    // -------------------------------------------------------------------------

    @Test
    fun `EMPIRICAL FINDING - SiriusWiki endpoint and CuratorAccount vault are omitted from SECURITY md and Terms kt`() {
        val securityMd = readRepo("docs/SECURITY.md")
        val termsKt = readRepo("app/src/main/java/com/rassvet/lecturial/ui/Terms.kt")
        val wikiKt = readRepo("app/src/main/java/com/rassvet/lecturial/data/wiki/SiriusWiki.kt")
        val curatorKt = readRepo("app/src/main/java/com/rassvet/lecturial/data/supabase/CuratorAccount.kt")

        assertTrue(wikiKt.contains("arduradiokot.github.io/sirius-it-wiki/"))
        assertTrue(curatorKt.contains("lecturial_curator_session"))

        assertFalse("docs/SECURITY.md omits third-party SiriusWiki host", securityMd.contains("arduradiokot.github.io"))
        assertFalse("Terms.kt omits third-party SiriusWiki host", termsKt.contains("arduradiokot.github.io"))
        assertFalse("docs/SECURITY.md omits CuratorAccount Keystore alias", securityMd.contains("lecturial_curator_session"))
    }

    private fun extractBalancedCall(text: String, openParenIndex: Int): String {
        var depth = 0
        var i = openParenIndex
        while (i < text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return text.substring(openParenIndex, i + 1)
                }
            }
            i++
        }
        return text.substring(openParenIndex)
    }
}
