package com.rassvet.lecturial.navi

import com.gmcnav.navi.CrowdLearning
import com.gmcnav.navi.SitePack
import com.gmcnav.navi.core.RadioSample
import com.rassvet.lecturial.model.RoomCategories
import com.rassvet.lecturial.model.RoomKind
import com.rassvet.lecturial.model.campusRouteQuery
import com.rassvet.lecturial.model.mergedRooms
import com.rassvet.lecturial.model.naturalRoomKey
import com.rassvet.lecturial.model.normalizeRoom
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure-JVM unit and security tests for campus navigation boundaries:
 * [SitePack] archive lifecycle & zip-bomb / traversal isolation, [CrowdLearning.sink] sign-out wipe,
 * and adversarial / homoglyph / ReDoS inputs to [campusRouteQuery], [normalizeRoom], [mergedRooms],
 * and [naturalRoomKey].
 */
class CampusNavigationSecurityTest {
    private val validRouteQueryPattern = Regex("""^(?:[αβγδ]\d+(?:\.\d+)*|К\d+)$""")

    @Before
    fun resetBefore() {
        SitePack.clear()
        CrowdLearning.sink = null
    }

    @After
    fun cleanUpAfter() {
        SitePack.clear()
        CrowdLearning.sink = null
    }

    private fun buildZip(
        vararg entries: Pair<String, ByteArray>,
        compressionLevel: Int = Deflater.DEFAULT_COMPRESSION,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.setLevel(compressionLevel)
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sample(
        tNs: Long = 1_000_000L,
        floor: Int = 2,
        x: Double = 42.5,
        y: Double = 118.0,
        ap: Map<String, Float> = mapOf("aa:bb:cc:dd:ee:01" to -62.5f),
    ) = RadioSample(tNs, floor, x, y, ap)

    // Allocate a concrete android.content.ContextWrapper without running the unmocked Android constructor stub.
    // When SitePack.open() finds the requested path in the installed zip, it returns ByteArrayInputStream
    // without touching ctx.assets; when it misses (or after SitePack.clear()), it falls through to ctx.assets
    // and throws an unmocked-method RuntimeException, empirically proving a zip miss / wipe.
    private fun dummyContext(): android.content.Context {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(theUnsafe, android.content.ContextWrapper::class.java) as android.content.Context
    }

    private fun readFromPackOrNull(path: String): ByteArray? = try {
        SitePack.open(dummyContext(), path).use { it.readBytes() }
    } catch (e: RuntimeException) {
        if (e.message?.contains("not mocked") == true) null else throw e
    }

    // -------------------------------------------------------------------------
    // SitePack lifecycle, sign-out wipe, compression & traversal characterization
    // -------------------------------------------------------------------------

    @Test
    fun `sitePack starts cleared and open falls through to assets before install`() {
        assertFalse(SitePack.ready)
        assertNull(readFromPackOrNull("map/places.json"))
    }

    @Test
    fun `sitePack install open assets and clear lifecycle verifies sign-out wipe`() {
        val placesBytes = """{"rooms":[{"name":"Альфа 4.1"}]}""".toByteArray(Charsets.UTF_8)
        val binaryGrid = ByteArray(256) { it.toByte() }
        val zip = buildZip(
            "map/places.json" to placesBytes,
            "map/nav1.u16" to binaryGrid,
        )

        SitePack.install(zip)
        assertTrue(SitePack.ready)
        assertArrayEquals(placesBytes, readFromPackOrNull("map/places.json"))
        assertArrayEquals(binaryGrid, readFromPackOrNull("map/nav1.u16"))
        // SitePack.assets(ctx) delegates to SitePack.open(ctx, path).
        assertArrayEquals(placesBytes, SitePack.assets(dummyContext()).open("map/places.json").use { it.readBytes() })
        // Repeated reads must re-scan cleanly without exhausting underlying bytes.
        assertArrayEquals(placesBytes, readFromPackOrNull("map/places.json"))
        assertNull(readFromPackOrNull("map/does_not_exist.json"))

        // Sign-out wipe must clear both readiness flag and in-memory entry access.
        SitePack.clear()
        assertFalse(SitePack.ready)
        assertNull(readFromPackOrNull("map/places.json"))
        assertNull(readFromPackOrNull("map/nav1.u16"))

        // Repeated clear calls are idempotent.
        SitePack.clear()
        assertFalse(SitePack.ready)
        assertNull(readFromPackOrNull("map/places.json"))
    }

    @Test
    fun `sitePack reinstall replaces previous pack atomically`() {
        val v1 = """{"v":1}""".toByteArray(Charsets.UTF_8)
        val v2 = """{"v":2}""".toByteArray(Charsets.UTF_8)
        val oldOnly = "old".toByteArray(Charsets.UTF_8)
        val newOnly = "new".toByteArray(Charsets.UTF_8)

        SitePack.install(buildZip("map/places.json" to v1, "map/old.txt" to oldOnly))
        assertArrayEquals(v1, readFromPackOrNull("map/places.json"))
        assertArrayEquals(oldOnly, readFromPackOrNull("map/old.txt"))

        SitePack.install(buildZip("map/places.json" to v2, "map/new.txt" to newOnly))
        assertTrue(SitePack.ready)
        assertArrayEquals(v2, readFromPackOrNull("map/places.json"))
        assertArrayEquals(newOnly, readFromPackOrNull("map/new.txt"))
        assertNull(readFromPackOrNull("map/old.txt"))
    }

    @Test
    fun `sitePack reads empty zip entry cleanly`() {
        SitePack.install(buildZip("map/empty.json" to ByteArray(0)))
        val actual = readFromPackOrNull("map/empty.json")
        assertNotNull(actual)
        assertArrayEquals(ByteArray(0), actual)
    }

    @Test
    fun `sitePack empirically reads full high-ratio deflated entry without streaming cap`() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): SitePack.kt:30 uses ZipInputStream.readBytes()
        // without a max-uncompressed-bytes cap (unlike BleWire.unpack's MAX_PLAIN). A 200 KiB zero-filled
        // entry compresses to < 4 KiB and unfolds completely into memory.
        val uncompressed = ByteArray(200 * 1024)
        val highRatioZip = buildZip("compressed.bin" to uncompressed, compressionLevel = Deflater.BEST_COMPRESSION)
        assertTrue("Expected tightly compressed zip (< 4 KiB), got ${highRatioZip.size} bytes", highRatioZip.size < 4 * 1024)

        SitePack.install(highRatioZip)
        val actual = readFromPackOrNull("compressed.bin")
        assertNotNull(actual)
        assertEquals(200 * 1024, actual!!.size)
    }

    @Test
    fun `sitePack isolates path traversal and non-canonical entry names`() {
        val secret = "evil".toByteArray(Charsets.UTF_8)
        val zip = buildZip(
            "../evil.txt" to secret,
            "../map/places.json" to secret,
            "/map/places.json" to secret,
            "./map/places.json" to secret,
            "map/../map/places.json" to secret,
            "map\\places.json" to secret,
        )
        SitePack.install(zip)

        assertNull(readFromPackOrNull("map/places.json"))
        assertNull(readFromPackOrNull("evil.txt"))
    }

    @Test
    fun `sitePack handles corrupt and non-zip payloads safely without crashing`() {
        val validZip = buildZip("map/places.json" to ByteArray(4096) { i -> ((i * 31) xor (i ushr 3)).toByte() })
        val truncatedZip = validZip.copyOf(validZip.size / 2)
        // Skip the 30-byte local header + 15-byte entry name so open() matches the name and hits corrupt deflate data.
        val corruptedBodyZip = validZip.copyOf().also { bytes ->
            for (i in 50 until minOf(bytes.size, 130)) {
                bytes[i] = (bytes[i].toInt() xor 0xFF).toByte()
            }
        }
        val corruptInputs = listOf(
            "empty" to ByteArray(0),
            "plain text" to "this is not a zip archive".toByteArray(Charsets.UTF_8),
            "random-like bytes" to ByteArray(128) { i -> ((i * 73 + 19) and 0xFF).toByte() },
            "truncated PK header" to byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00),
            "truncated valid zip" to truncatedZip,
            "corrupted deflate stream" to corruptedBodyZip,
        )

        for ((label, bytes) in corruptInputs) {
            SitePack.install(bytes)
            assertTrue(label, SitePack.ready)
            val outcome = runCatching { readFromPackOrNull("map/places.json") }
            val safeNull = outcome.isSuccess && outcome.getOrNull() == null
            val safeIoFailure = outcome.exceptionOrNull() is IOException
            assertTrue(
                "Corrupt payload '$label' must fall through (null) or throw IOException, got: $outcome",
                safeNull || safeIoFailure,
            )
        }
    }

    @Test
    fun `sitePack volatile install and clear are visible across threads`() {
        val payload = """{"thread":"ok"}""".toByteArray(Charsets.UTF_8)
        val zip = buildZip("map/places.json" to payload)
        val installed = CountDownLatch(1)
        val requestClear = CountDownLatch(1)
        val cleared = CountDownLatch(1)
        val workerFailure = AtomicReference<Throwable?>()

        val worker = Thread {
            try {
                SitePack.install(zip)
                installed.countDown()
                assertTrue(requestClear.await(5, TimeUnit.SECONDS))
                SitePack.clear()
                cleared.countDown()
            } catch (t: Throwable) {
                workerFailure.set(t)
                installed.countDown()
                cleared.countDown()
            }
        }
        worker.start()

        assertTrue(installed.await(5, TimeUnit.SECONDS))
        assertTrue(SitePack.ready)
        assertArrayEquals(payload, readFromPackOrNull("map/places.json"))

        requestClear.countDown()
        assertTrue(cleared.await(5, TimeUnit.SECONDS))
        worker.join(5_000)
        assertNull(workerFailure.get())
        assertFalse(SitePack.ready)
        assertNull(readFromPackOrNull("map/places.json"))
    }

    // -------------------------------------------------------------------------
    // CrowdLearning.sink volatile lifecycle & sign-out wipe
    // -------------------------------------------------------------------------

    @Test
    fun `crowdLearning sink defaults to null and safe invocation is a no-op`() {
        assertNull(CrowdLearning.sink)
        CrowdLearning.sink?.invoke(sample())
        assertNull(CrowdLearning.sink)
    }

    @Test
    fun `crowdLearning sink receives exact radio samples when installed`() {
        val received = ArrayList<RadioSample>()
        CrowdLearning.sink = { received.add(it) }

        val first = sample(tNs = 10L, floor = 1, x = 12.0, y = 34.0, ap = mapOf("11:22:33:44:55:66" to -55f))
        val second = sample(tNs = 20L, floor = 3, x = 100.5, y = 200.25, ap = mapOf("aa:bb:cc:dd:ee:ff" to -78f))
        CrowdLearning.sink?.invoke(first)
        CrowdLearning.sink?.invoke(second)

        assertEquals(2, received.size)
        assertSame(first, received[0])
        assertSame(second, received[1])
        assertEquals(10L, received[0].tNs)
        assertEquals(1, received[0].floor)
        assertEquals(12.0, received[0].x, 0.0)
        assertEquals(34.0, received[0].y, 0.0)
        assertEquals(mapOf("11:22:33:44:55:66" to -55f), received[0].ap)
    }

    @Test
    fun `crowdLearning sink replacement stops delivery to previous sink`() {
        val firstSinkSamples = ArrayList<RadioSample>()
        val secondSinkSamples = ArrayList<RadioSample>()

        CrowdLearning.sink = { firstSinkSamples.add(it) }
        val s1 = sample(tNs = 1L)
        CrowdLearning.sink?.invoke(s1)

        CrowdLearning.sink = { secondSinkSamples.add(it) }
        val s2 = sample(tNs = 2L)
        CrowdLearning.sink?.invoke(s2)

        assertEquals(1, firstSinkSamples.size)
        assertSame(s1, firstSinkSamples.single())
        assertEquals(1, secondSinkSamples.size)
        assertSame(s2, secondSinkSamples.single())
    }

    @Test
    fun `crowdLearning sink reset to null on sign-out stops further delivery`() {
        val collected = ArrayList<RadioSample>()
        CrowdLearning.sink = { collected.add(it) }

        val beforeSignOut = sample(tNs = 100L)
        CrowdLearning.sink?.invoke(beforeSignOut)
        assertEquals(1, collected.size)

        // Sign-out wipe.
        CrowdLearning.sink = null
        assertNull(CrowdLearning.sink)
        CrowdLearning.sink?.invoke(sample(tNs = 200L))

        assertEquals(1, collected.size)
        assertSame(beforeSignOut, collected.single())
    }

    @Test
    fun `crowdLearning sink volatile assignment and null wipe are visible across threads`() {
        val captured = AtomicReference<RadioSample?>()
        val assigned = CountDownLatch(1)
        val requestWipe = CountDownLatch(1)
        val wiped = CountDownLatch(1)
        val workerFailure = AtomicReference<Throwable?>()

        val worker = Thread {
            try {
                CrowdLearning.sink = { captured.set(it) }
                assigned.countDown()
                assertTrue(requestWipe.await(5, TimeUnit.SECONDS))
                CrowdLearning.sink = null
                wiped.countDown()
            } catch (t: Throwable) {
                workerFailure.set(t)
                assigned.countDown()
                wiped.countDown()
            }
        }
        worker.start()

        assertTrue(assigned.await(5, TimeUnit.SECONDS))
        val s1 = sample(tNs = 42L)
        val activeSink = CrowdLearning.sink
        assertNotNull(activeSink)
        activeSink!!.invoke(s1)
        assertSame(s1, captured.get())

        requestWipe.countDown()
        assertTrue(wiped.await(5, TimeUnit.SECONDS))
        worker.join(5_000)
        assertNull(workerFailure.get())
        assertNull(CrowdLearning.sink)
        CrowdLearning.sink?.invoke(sample(tNs = 99L))
        assertSame(s1, captured.get())
    }

    // -------------------------------------------------------------------------
    // CampusRoute & RoomNames adversarial, homoglyph, and ReDoS tests
    // -------------------------------------------------------------------------

    @Test
    fun `campusRouteQuery and normalizeRoom handle empty blank and metadata-only inputs safely`() {
        assertNull(campusRouteQuery(null))
        val unroutable = listOf(
            "",
            "   ",
            "\t\r\n  ",
            "(Основной)",
            "(Университет)",
            "(комп)",
            "Альфа",
            "Альфа ...",
            "К_",
            "К_   ",
        )
        for (input in unroutable) {
            assertNull("Expected null route query for '$input'", campusRouteQuery(input))
            val info = normalizeRoom(input)
            assertEquals("normalizeRoom must be deterministic for '$input'", info, normalizeRoom(input))
        }

        val blankInfo = normalizeRoom("   \t\n  ")
        assertEquals("", blankInfo.name)
        assertEquals(RoomCategories.OTHER, blankInfo.category)
        assertEquals(RoomKind.Other, blankInfo.kind)

        val compOnly = normalizeRoom("(комп)")
        assertEquals(RoomCategories.OTHER, compOnly.category)
        assertEquals(RoomKind.Computer, compOnly.kind)

        val bareBuilding = normalizeRoom("Альфа")
        assertEquals("Альфа", bareBuilding.name)
        assertEquals(RoomCategories.building("Альфа"), bareBuilding.category)
        assertEquals(RoomKind.Classroom, bareBuilding.kind)
    }

    @Test
    fun `campusRouteQuery blocks injection payloads and only emits strict navigator codes`() {
        val hostileUnroutable = listOf(
            "<script>alert(1)</script>",
            "<img src=x onerror=alert('xss')>",
            "'; DROP TABLE rooms; --",
            "1' OR '1'='1",
            "../../etc/passwd",
            "..\\..\\windows\\system32",
            "../map/places.json",
            "\u0000",
            "\u0000Альфа 4.1",
            "Альфа\u00004.1",
            "К_9\u0000",
            "1.26К_9<script>alert(1)</script>",
            "К_9' OR '1'='1",
            "К_9/../../secret",
            "\u0001\u0007\u001B[31mred\u001B[0m\u007F",
            "https://evil.example/Альфа 4.1",
            "Альфа 4.1 https://phish.test/room",
            "К_9 zoom",
            "Альфа 4.1 дистанционно",
            "http://127.0.0.1/admin",
            "🏫 Альфа 4.1",
            "\u0130".repeat(20),
            "ßßßßßßßß",
        )

        for (payload in hostileUnroutable) {
            val info = normalizeRoom(payload)
            assertEquals("Deterministic normalizeRoom for hostile payload", info, normalizeRoom(payload))
            assertNull("Hostile input must not produce a navigator route: $payload", campusRouteQuery(payload))
            assertEquals("Deterministic naturalRoomKey", naturalRoomKey(payload), naturalRoomKey(payload))
        }

        // Online/URL markers override building or К_ prefixes.
        for (onlineInjection in listOf("Альфа 4.1 https://phish.test/room", "К_9 zoom", "Альфа 4.1 дистанционно")) {
            val info = normalizeRoom(onlineInjection)
            assertEquals(RoomKind.Online, info.kind)
            assertEquals(RoomCategories.ONLINE, info.category)
            assertFalse(info.isTeaching)
        }

        // Trailing injection after a valid building room number is quarantined into RoomInfo.note,
        // never reflected into campusRouteQuery's navigator lookup code.
        val trailingInjections = listOf(
            "Альфа 4.1<script>alert(1)</script>",
            "Альфа 4.1'; DROP TABLE places;--",
            "Альфа 4.1/../../etc/passwd",
            "Альфа 4.1\u0000evil",
            "Альфа 4.1\r\nX-Injected: true",
            "Альфа 4.1\u202Eevil",
            "Альфа 4.1 🏫",
        )
        for (payload in trailingInjections) {
            val query = campusRouteQuery(payload)
            assertEquals("Expected clean stripped code for payload: $payload", "\u03B14.1", query)
            assertTrue(
                "Query '$query' must match strict safe code format",
                validRouteQueryPattern.matches(query!!),
            )
            assertEquals(query, campusRouteQuery(payload))
        }
    }

    @Test
    fun `campusRouteQuery and normalizeRoom handle Greek Cyrillic and Latin homoglyphs deterministically`() {
        // Canonical Cyrillic building names -> exact Greek code points (α/β/γ/δ).
        assertEquals("\u03B14.1", campusRouteQuery("Альфа 4.1"))
        assertEquals("\u03B14.1", campusRouteQuery("альфа 4.1"))
        assertEquals("\u03B14.1", campusRouteQuery("АЛЬФА 4.1"))
        assertEquals("\u03B23.3", campusRouteQuery("Бета 3.3 + 3.4"))
        assertEquals("\u03B32.1", campusRouteQuery("Гамма 2.1"))
        assertEquals("\u03B41.5", campusRouteQuery("Дельта 1.5"))

        // Canonical Cyrillic К_ room -> exact Cyrillic К + digits.
        assertEquals("\u041A9", campusRouteQuery("1,26\u041A_9 (Основной)"))
        assertEquals("\u041A9", campusRouteQuery("\u041A_9"))

        // Direct short-code homoglyphs (Greek α4.1, Cyrillic а4.1, Latin a4.1, Cyrillic К9, Latin K9)
        // are not schedule-site building spellings and must not guess a route or collide with each other.
        val greekAlpha = "\u03B14.1" // α4.1 (U+03B1)
        val cyrillicA = "\u04304.1"  // а4.1 (U+0430)
        val latinA = "a4.1"          // a4.1 (U+0061)
        val cyrillicK9 = "\u041A9"   // К9   (U+041A)
        val latinK9 = "K9"           // K9   (U+004B)

        for (shortCode in listOf(greekAlpha, cyrillicA, latinA, cyrillicK9, latinK9)) {
            assertNull("Direct short code '$shortCode' must not bypass site-name validation", campusRouteQuery(shortCode))
            val info = normalizeRoom(shortCode)
            assertEquals(RoomCategories.OTHER, info.category)
            assertEquals(RoomKind.Other, info.kind)
            assertFalse(info.isTeaching)
        }

        val greekInfo = normalizeRoom(greekAlpha)
        val cyrillicInfo = normalizeRoom(cyrillicA)
        val latinInfo = normalizeRoom(latinA)
        assertEquals("\u03914.1", greekInfo.name)
        assertEquals("\u04104.1", cyrillicInfo.name)
        assertEquals("A4.1", latinInfo.name)
        assertEquals(3, setOf(greekInfo.key, cyrillicInfo.key, latinInfo.key).size)

        // mergedRooms must keep Greek, Cyrillic, and Latin homoglyphs distinct.
        val merged = mergedRooms(listOf(greekInfo, cyrillicInfo, latinInfo))
        assertEquals(3, merged.size)
        assertEquals(setOf("\u03914.1", "\u04104.1", "A4.1"), merged.values.map { it.name }.toSet())

        // Mixed-script confusable spoofing of building and К_ names must not match real buildings.
        val spoofed = listOf(
            "\u0041\u043B\u044C\u0444\u0430 4.1",       // Latin 'A' + Cyrillic 'льфа 4.1'
            "\u0410\u043B\u044C\u0444\u0061 4.1",       // Cyrillic 'Альф' + Latin 'a'
            "\u0042\u0065\u0442\u0430 3.3",             // Latin 'Be' + Cyrillic 'та 3.3'
            "\u004B_9",                                 // Latin 'K' + '_9'
            "1,26\u004B_9 (Основной)",                  // Latin 'K' in numbered room
            "\u200BАльфа 4.1",                          // leading zero-width space
            "Альфа\u200B 4.1",                          // zero-width space between name and number
            "\u0410\u0301льфа 4.1",                     // combining acute accent on 'А'
        )
        for (input in spoofed) {
            assertNull("Homoglyph-spoofed input '$input' must not produce a route", campusRouteQuery(input))
            assertNotEquals(
                "Homoglyph-spoofed input '$input' must not be categorized as К_",
                RoomCategories.K,
                normalizeRoom(input).category,
            )
        }
    }

    @Test
    fun `roomNames and campusRoute resist ReDoS and handle long adversarial strings within bounds`() {
        val longRepeatedCodes = "1-01-01 ".repeat(500) + "Альфа 4.1"
        val longDottedNumber = "Альфа " + "1.".repeat(1_500) + "1"
        val longPlusBacktrack = "Альфа " + "1 + ".repeat(800) + "!"
        val longKRoomMiss = "1" + ".".repeat(3_000) + "X"
        val deeplyNestedParens = "(".repeat(1_500) + "комп" + ")".repeat(1_500)
        val longInternalSpaces = "Альфа" + " ".repeat(2_000) + "4.1"
        val undoubleWorstCase = "b" + "a".repeat(3_000)
        val massiveDigits = "9".repeat(2_000)

        val startNs = System.nanoTime()

        assertEquals("\u03B14.1", campusRouteQuery(longRepeatedCodes))

        val dottedQuery = campusRouteQuery(longDottedNumber)
        assertNotNull(dottedQuery)
        assertTrue(validRouteQueryPattern.matches(dottedQuery!!))

        assertEquals("\u03B11", campusRouteQuery(longPlusBacktrack))
        assertNull(campusRouteQuery(longKRoomMiss))

        val nestedInfo = normalizeRoom(deeplyNestedParens)
        assertEquals(RoomKind.Computer, nestedInfo.kind)
        assertNull(campusRouteQuery(deeplyNestedParens))

        assertEquals("\u03B14.1", campusRouteQuery(longInternalSpaces))
        assertNull(campusRouteQuery(undoubleWorstCase))

        assertNull(campusRouteQuery(massiveDigits))
        assertEquals(massiveDigits, naturalRoomKey(massiveDigits))

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue("Adversarial long inputs took unexpectedly long (possible ReDoS): ${elapsedMs}ms", elapsedMs < 5_000L)
    }

    @Test
    fun `mergedRooms and naturalRoomKey stay deterministic under adversarial collections`() {
        assertTrue(mergedRooms(emptyList()).isEmpty())

        val adversarialRooms = listOf(
            "",
            "<script>alert(1)</script>",
            "'; DROP TABLE rooms; --",
            "../../etc/passwd",
            "ЛД \"Айсберг\"",
            "ЛД Айсберг",
            "1.25К_10 (Основной)",
            "У. К_10 (Университет)",
            "\u03B14.1",
            "\u04304.1",
            "a4.1",
            "Альфа 4.2",
            "Альфа 4.10",
            "Альфа 4.1\u0000evil",
        ).map(::normalizeRoom)

        val mergedForward = mergedRooms(adversarialRooms)
        val mergedReversed = mergedRooms(adversarialRooms.reversed())
        assertEquals(mergedForward.keys, mergedReversed.keys)
        for (key in mergedForward.keys) {
            assertEquals("mergedRooms must not depend on input order for key '$key'", mergedForward[key], mergedReversed[key])
        }

        // Natural numeric sort works cleanly without integer overflow on huge numbers or control chars.
        val sorted = listOf("Альфа 4.10", "Альфа 4.2", "Альфа " + "9".repeat(40), "<script>2</script>", "<script>10</script>")
            .sortedBy(::naturalRoomKey)
        assertTrue(sorted.indexOf("Альфа 4.2") < sorted.indexOf("Альфа 4.10"))
        assertTrue(sorted.indexOf("<script>2</script>") < sorted.indexOf("<script>10</script>"))
    }
}
