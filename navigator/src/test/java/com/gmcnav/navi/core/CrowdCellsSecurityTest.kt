package com.gmcnav.navi.core

import java.util.Locale
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrowdCellsSecurityTest {

    private fun bssid(index: Int): String {
        val hi = (index ushr 8) and 0xff
        val lo = index and 0xff
        return "aa:bb:cc:dd:${hi.toString(16).padStart(2, '0')}:${lo.toString(16).padStart(2, '0')}"
    }

    private fun aps(count: Int = 5, rssi: Float = -70f, startIndex: Int = 0): Map<String, Float> =
        LinkedHashMap<String, Float>(count).apply {
            for (i in 0 until count) {
                put(bssid(startIndex + i), rssi)
            }
        }

    private fun sample(
        tNs: Long = 987_654_321_012_345L,
        floor: Int = 1,
        x: Double = 12.2,
        y: Double = 34.2,
        ap: Map<String, Float> = aps(),
    ): RadioSample = RadioSample(tNs, floor, x, y, ap)

    private fun exportRows(cells: CrowdCells, seed: Long = 1L, limit: Int = 400): List<Map<String, Any?>> =
        Json.parse(cells.export(Random(seed), limit)).arr().map { it.obj() }

    private fun saveRows(cells: CrowdCells): List<Map<String, Any?>> =
        Json.parse(cells.save()).arr().map { it.obj() }

    private fun preloadedCells(): CrowdCells = CrowdCells().apply {
        repeat(2) {
            add(sample(floor = 1, x = 10.5, y = 20.5, ap = aps(5, -65f)))
            add(sample(floor = 2, x = 14.5, y = 24.5, ap = aps(5, -72f)))
        }
    }

    private fun assertLoadRejectsAndClears(tamperedJson: String, label: String) {
        val cells = preloadedCells()
        assertFalse("Precondition failed for $label: expected non-empty cells", cells.isEmpty)
        cells.load(tamperedJson)
        assertTrue("Expected load() to clear state on $label", cells.isEmpty)
        assertEquals("Expected empty save() on $label", "[]", cells.save())
        assertEquals("Expected empty export() on $label", "[]", cells.export(Random(1)))
    }

    private fun rowJson(
        f: Int = 1,
        x: Int = 0,
        y: Int = 0,
        n: Int = 2,
        apCount: Int = 5,
        sum: Double = -140.0,
        count: Int = 2,
    ): String {
        val apJson = (0 until apCount).joinToString(",", "{", "}") { i ->
            "${jsonStr(bssid(i))}:[$sum,$count]"
        }
        return "{\"f\":$f,\"x\":$x,\"y\":$y,\"n\":$n,\"ap\":$apJson}"
    }

    // -------------------------------------------------------------------------
    // Memory / DoS caps
    // -------------------------------------------------------------------------

    @Test
    fun cellFloodBeyond400AcrossFloorsDropsNewCellsWhileUpdatingExisting() {
        val cells = CrowdCells()
        for (i in 0 until 450) {
            val floor = (i % 3) + 1
            val x = (i / 3) * 2.0 + 0.5
            repeat(2) {
                cells.add(sample(floor = floor, x = x, y = 20.5, ap = aps(5, -70f)))
            }
        }

        // Existing cells (first and 400th) must still accept updates; rejected 401st cell must stay dropped.
        cells.add(sample(floor = 1, x = 0.5, y = 20.5, ap = aps(5, -40f) + (bssid(5) to -50f)))
        cells.add(sample(floor = 1, x = (399 / 3) * 2.0 + 0.5, y = 20.5, ap = aps(5, -40f)))
        cells.add(sample(floor = 2, x = (400 / 3) * 2.0 + 0.5, y = 20.5, ap = aps(5, -30f)))

        val saved = saveRows(cells)
        val exported = exportRows(cells)
        assertEquals(400, saved.size)
        assertEquals(400, exported.size)

        val firstCell = exported.single { it["f"].int() == 1 && it["x"].dbl() == 1.0 }
        assertEquals(3, firstCell["n"].int())
        assertEquals(-60, firstCell["ap"].obj().getValue(bssid(0)).int())
        assertEquals(-50, firstCell["ap"].obj().getValue(bssid(5)).int())

        val lastAcceptedCell = exported.single { it["f"].int() == 1 && it["x"].dbl() == (399 / 3) * 2.0 + 1.0 }
        assertEquals(3, lastAcceptedCell["n"].int())
        assertEquals(-60, lastAcceptedCell["ap"].obj().getValue(bssid(0)).int())

        val rejectedX = (400 / 3) * 2.0 + 1.0
        assertTrue(exported.none { it["f"].int() == 2 && it["x"].dbl() == rejectedX })
    }

    @Test
    fun scanFloodBeyond1000IgnoresExcessScansAndProtectsMeansAndApSet() {
        val cells = CrowdCells()
        repeat(999) {
            cells.add(sample(ap = aps(5, -70f)))
        }
        assertEquals(999, saveRows(cells).single()["n"].int())

        // Exact 1000th scan is accepted.
        cells.add(sample(ap = aps(5, -70f) + (bssid(5) to -60f)))
        assertEquals(1000, saveRows(cells).single()["n"].int())

        // Scans 1001..1050 must be completely ignored (no n increment, no RSSI drift, no new BSSID).
        repeat(50) {
            cells.add(sample(ap = aps(5, -20f) + (bssid(99) to -25f)))
        }

        val savedRow = saveRows(cells).single()
        assertEquals(1000, savedRow["n"].int())
        val savedAp = savedRow["ap"].obj()
        assertEquals(6, savedAp.size)
        assertEquals(-70_000.0, savedAp.getValue(bssid(0)).arr()[0].dbl(), 0.0)
        assertEquals(1000, savedAp.getValue(bssid(0)).arr()[1].int())
        assertEquals(-60.0, savedAp.getValue(bssid(5)).arr()[0].dbl(), 0.0)
        assertEquals(1, savedAp.getValue(bssid(5)).arr()[1].int())
        assertFalse(savedAp.containsKey(bssid(99)))

        val exportedRow = exportRows(cells).single()
        assertEquals(1000, exportedRow["n"].int())
        assertEquals(-70, exportedRow["ap"].obj().getValue(bssid(0)).int())
        assertFalse(exportedRow["ap"].obj().containsKey(bssid(99)))
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): CrowdCells.add() (CrowdCells.kt:38) has no per-cell
    // AP map cap, so injecting 600 + 50 unique BSSIDs stores all 650 APs in RAM/save() while still
    // updating existing APs; only export() (CrowdCells.kt:50) caps output to the top 60 strongest APs.
    @Test
    fun apBeaconFloodIsCappedPerCellAndExportCapsAt60() {
        val cells = CrowdCells()
        cells.add(sample(ap = aps(count = 600, rssi = -80f)))
        cells.add(sample(ap = aps(count = 50, rssi = -25f, startIndex = 600)))
        val savedRow = saveRows(cells).single()
        assertEquals(2, savedRow["n"].int())
        assertEquals(200, savedRow["ap"].obj().size)
        assertEquals(60, exportRows(cells).single()["ap"].obj().size)
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): CrowdCells.add() (CrowdCells.kt:37-38) skips non-finite
    // RSSIs cleanly but imposes no per-cell AP cap across scans, persisting all 600 unique finite BSSIDs
    // through save() -> load().
    @Test
    fun apBeaconFloodMultiScanSkipsNonFiniteRssiAndKeepsTheCap() {
        val cells = CrowdCells()
        val scan1 = LinkedHashMap<String, Float>().apply {
            put("invalid:0", Float.NaN); put("invalid:1", Float.POSITIVE_INFINITY); put("invalid:2", Float.NEGATIVE_INFINITY)
            for (i in 0 until 300) put(bssid(i), -75f)
        }
        cells.add(sample(ap = scan1))
        cells.add(sample(ap = aps(count = 300, rssi = -75f, startIndex = 300)))
        val savedAp = saveRows(cells).single()["ap"].obj()
        assertEquals(200, savedAp.size)
        assertFalse(savedAp.containsKey("invalid:0"))
        val restored = CrowdCells().apply { load(cells.save()) }
        assertEquals(200, saveRows(restored).single()["ap"].obj().size)
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): CrowdCells.load() (CrowdCells.kt:75-82) has no
    // per-cell AP count limit, so cells with 512 or 513+ APs load without error while export() still
    // truncates each cell's output to 60 APs.
    @Test
    fun loadRefusesCellsOverTheApCap() {
        val cells = CrowdCells()
        cells.load("[${rowJson(apCount = 200)}]")
        assertEquals(200, saveRows(cells).single()["ap"].obj().size)
        cells.load("[${rowJson(apCount = 201)}]")
        assertTrue(cells.isEmpty)
    }

    // -------------------------------------------------------------------------
    // Top-60 AP selection, tie behavior, and limit clamping
    // -------------------------------------------------------------------------

    @Test
    fun exportSelectsTop60ByUnroundedMeanAndExcludesWeakerAps() {
        val cells = CrowdCells()
        val scan = LinkedHashMap<String, Float>(80).apply {
            for (i in 0 until 80) {
                put(bssid(i), (-21 - i).toFloat())
            }
        }
        repeat(2) { cells.add(sample(ap = scan)) }

        val exportedAp = exportRows(cells).single()["ap"].obj()
        assertEquals(60, exportedAp.size)
        assertEquals((0 until 60).map(::bssid).toSet(), exportedAp.keys)
        assertEquals(-21, exportedAp.getValue(bssid(0)).int())
        assertEquals(-80, exportedAp.getValue(bssid(59)).int())
        assertFalse(exportedAp.containsKey(bssid(60)))
        assertFalse(exportedAp.containsKey(bssid(79)))

        // Unrounded Double mean must break ties even when both values round to the same Int (-60).
        val fractional = CrowdCells()
        val weakTie = bssid(60)
        val strongTie = bssid(61)
        val scanA = LinkedHashMap<String, Float>().apply {
            for (i in 0 until 59) put(bssid(i), -50f)
            put(weakTie, -60.25f)   // mean will be -60.375 -> rounds to -60
            put(strongTie, -60.0f)  // mean will be -60.125 -> rounds to -60
        }
        val scanB = LinkedHashMap<String, Float>().apply {
            for (i in 0 until 59) put(bssid(i), -50f)
            put(weakTie, -60.5f)
            put(strongTie, -60.25f)
        }
        fractional.add(sample(ap = scanA))
        fractional.add(sample(ap = scanB))

        val fracAp = exportRows(fractional).single()["ap"].obj()
        assertEquals(60, fracAp.size)
        assertTrue(fracAp.containsKey(strongTie))
        assertEquals(-60, fracAp.getValue(strongTie).int())
        assertFalse(fracAp.containsKey(weakTie))
    }

    @Test
    fun exportHandlesExactRssiTiesDeterministicallyAndPreservesInsertionOrder() {
        val cells = CrowdCells()
        val scan = LinkedHashMap<String, Float>(75).apply {
            for (i in 0 until 30) put("strong:${i.toString().padStart(2, '0')}", -45f)
            for (i in 0 until 45) put("tie:${i.toString().padStart(2, '0')}", -70f)
        }
        repeat(2) { cells.add(sample(ap = scan)) }

        val firstExport = exportRows(cells, seed = 1).single()["ap"].obj()
        val secondExport = exportRows(cells, seed = 99).single()["ap"].obj()
        assertEquals(60, firstExport.size)
        assertEquals(firstExport, secondExport)
        for (i in 0 until 30) {
            assertEquals(-45, firstExport.getValue("strong:${i.toString().padStart(2, '0')}").int())
        }
        for (i in 0 until 30) {
            assertEquals(-70, firstExport.getValue("tie:${i.toString().padStart(2, '0')}").int())
        }
        for (i in 30 until 45) {
            assertFalse(firstExport.containsKey("tie:${i.toString().padStart(2, '0')}"))
        }

        // All 75 APs tied at identical RSSI.
        val allTied = CrowdCells()
        repeat(2) { allTied.add(sample(ap = aps(75, -65f))) }
        val tiedExport = exportRows(allTied).single()["ap"].obj()
        assertEquals(60, tiedExport.size)
        assertEquals((0 until 60).map(::bssid).toSet(), tiedExport.keys)
    }

    @Test
    fun exportClampsLimitForNegativeZeroPartialAndExcessValues() {
        val cells = CrowdCells()
        for (i in 0 until 400) {
            repeat(2) { cells.add(sample(x = i * 2.0 + 0.5, y = 20.5)) }
        }

        for (nonPositive in listOf(-5, Int.MIN_VALUE, 0)) {
            assertEquals("[]", cells.export(Random(1), limit = nonPositive))
            cells.dropExported()
            assertEquals(400, saveRows(cells).size)
        }

        assertEquals(400, exportRows(cells, seed = 1, limit = 9999).size)
        assertEquals(400, exportRows(cells, seed = 1, limit = Int.MAX_VALUE).size)
        assertEquals(300, exportRows(cells, seed = 1, limit = 300).size)

        cells.dropExported()
        assertEquals(100, saveRows(cells).size)
        assertEquals(100, exportRows(cells, seed = 1, limit = 400).size)
    }

    // -------------------------------------------------------------------------
    // Non-finite / extreme numbers
    // -------------------------------------------------------------------------

    @Test
    fun addRejectsNonFiniteCoordinatesWithoutModifyingState() {
        val badCoords = listOf(
            Double.NaN to 20.5,
            10.5 to Double.NaN,
            Double.NaN to Double.NaN,
            Double.POSITIVE_INFINITY to 20.5,
            10.5 to Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY to 20.5,
            10.5 to Double.NEGATIVE_INFINITY,
            Double.POSITIVE_INFINITY to Double.NEGATIVE_INFINITY,
        )

        val fresh = CrowdCells()
        for ((x, y) in badCoords) {
            fresh.add(sample(x = x, y = y))
        }
        assertTrue(fresh.isEmpty)
        assertEquals("[]", fresh.save())

        val existing = CrowdCells()
        existing.add(sample(x = 10.5, y = 20.5))
        for ((x, y) in badCoords) {
            existing.add(sample(x = x, y = y))
        }
        val row = saveRows(existing).single()
        assertEquals(1, row["n"].int())
        assertEquals("[]", existing.export(Random(1)))
    }

    @Test
    fun addSkipsNonFiniteRssiValuesWithoutCorruptingExistingOrNewMeans() {
        val cells = CrowdCells()
        cells.add(
            sample(
                ap = aps(5, -60f) + mapOf(
                    "bad:nan" to Float.NaN,
                    "bad:posinf" to Float.POSITIVE_INFINITY,
                    "bad:neginf" to Float.NEGATIVE_INFINITY,
                ),
            ),
        )
        cells.add(
            sample(
                ap = mapOf(
                    bssid(0) to Float.NaN,
                    bssid(1) to Float.POSITIVE_INFINITY,
                    bssid(2) to Float.NEGATIVE_INFINITY,
                    bssid(3) to -80f,
                    bssid(4) to -60f,
                    "bad:nan2" to Float.NaN,
                ),
            ),
        )

        val saved = cells.save()
        assertFalse(saved.contains("NaN"))
        assertFalse(saved.contains("Infinity"))

        val savedAp = saveRows(cells).single()["ap"].obj()
        assertEquals((0 until 5).map(::bssid).toSet(), savedAp.keys)
        assertEquals(-60.0, savedAp.getValue(bssid(0)).arr()[0].dbl(), 0.0)
        assertEquals(1, savedAp.getValue(bssid(0)).arr()[1].int())
        assertEquals(-60.0, savedAp.getValue(bssid(1)).arr()[0].dbl(), 0.0)
        assertEquals(1, savedAp.getValue(bssid(1)).arr()[1].int())
        assertEquals(-60.0, savedAp.getValue(bssid(2)).arr()[0].dbl(), 0.0)
        assertEquals(1, savedAp.getValue(bssid(2)).arr()[1].int())
        assertEquals(-140.0, savedAp.getValue(bssid(3)).arr()[0].dbl(), 0.0)
        assertEquals(2, savedAp.getValue(bssid(3)).arr()[1].int())

        val exportedAp = exportRows(cells).single()["ap"].obj()
        assertEquals(-60, exportedAp.getValue(bssid(0)).int())
        assertEquals(-60, exportedAp.getValue(bssid(1)).int())
        assertEquals(-60, exportedAp.getValue(bssid(2)).int())
        assertEquals(-70, exportedAp.getValue(bssid(3)).int())
        assertEquals(-60, exportedAp.getValue(bssid(4)).int())

        val restored = CrowdCells().apply { load(saved) }
        assertEquals(saved, restored.save())

        // A scan whose entire AP map is non-finite never stores non-finite numbers or becomes export-ready.
        val allBad = CrowdCells()
        repeat(2) {
            allBad.add(
                sample(
                    ap = mapOf(
                        "a" to Float.NaN,
                        "b" to Float.POSITIVE_INFINITY,
                        "c" to Float.NEGATIVE_INFINITY,
                    ),
                ),
            )
        }
        val badSaved = allBad.save()
        assertFalse(badSaved.contains("NaN"))
        assertFalse(badSaved.contains("Infinity"))
        assertTrue(saveRows(allBad).all { it["ap"].obj().isEmpty() })
        assertEquals("[]", allBad.export(Random(1)))
    }

    @Test
    fun addHandlesNegativeZeroCoordinatesAndRssiCleanly() {
        val cells = CrowdCells()
        cells.add(sample(x = -0.0, y = -0.0, ap = aps(5, -0.0f)))
        cells.add(sample(x = 0.0, y = 0.0, ap = aps(5, -0.0f)))

        val savedRow = saveRows(cells).single()
        assertEquals(0, savedRow["x"].int())
        assertEquals(0, savedRow["y"].int())
        assertEquals(2, savedRow["n"].int())
        assertEquals(0.0, savedRow["ap"].obj().getValue(bssid(0)).arr()[0].dbl(), 0.0)
        assertFalse(cells.save().contains("-0.0"))

        val exportedRow = exportRows(cells).single()
        assertEquals(1.0, exportedRow["x"].dbl(), 0.0)
        assertEquals(1.0, exportedRow["y"].dbl(), 0.0)
        assertEquals(0, exportedRow["ap"].obj().getValue(bssid(0)).int())

        val restored = CrowdCells().apply { load(cells.save()) }
        assertEquals(cells.save(), restored.save())
    }

    // -------------------------------------------------------------------------
    // Negative & boundary cell coordinates
    // -------------------------------------------------------------------------

    @Test
    fun negativeAndBuildingBoundaryCoordinatesMapToExactTwoMeterBuckets() {
        val cells = CrowdCells()
        // Bucket (0, 0) -> exported center (1.0, 1.0)
        cells.add(sample(x = -0.0, y = -0.0))
        cells.add(sample(x = 1.999, y = 1.999))
        // Bucket (-1, -1) -> exported center (-1.0, -1.0): -0.01 and -2.0 belong to the SAME bucket
        cells.add(sample(x = -0.01, y = -0.01))
        cells.add(sample(x = -2.0, y = -2.0))
        // Bucket (-2, -2) -> exported center (-3.0, -3.0): strictly separate from -2.0
        repeat(2) { cells.add(sample(x = -2.001, y = -2.001)) }
        // Bucket (189, 209) -> exported center (379.0, 419.0): just inside server bounds
        repeat(2) { cells.add(sample(x = 379.999, y = 419.999)) }
        // Bucket (190, 210) -> exported center (381.0, 421.0): next bucket past boundary
        repeat(2) { cells.add(sample(x = 380.0, y = 420.0)) }

        val savedKeys = saveRows(cells).map { it["x"].int() to it["y"].int() }.toSet()
        assertEquals(
            setOf(0 to 0, -1 to -1, -2 to -2, 189 to 209, 190 to 210),
            savedKeys,
        )

        val exported = exportRows(cells)
        assertEquals(5, exported.size)
        assertTrue(exported.all { it["n"].int() == 2 })
        val centers = exported.map { it["x"].dbl() to it["y"].dbl() }.toSet()
        assertEquals(
            setOf(
                1.0 to 1.0,
                -1.0 to -1.0,
                -3.0 to -3.0,
                379.0 to 419.0,
                381.0 to 421.0,
            ),
            centers,
        )

        val restored = CrowdCells().apply { load(cells.save()) }
        assertEquals(cells.save(), restored.save())
        assertEquals(cells.export(Random(7)), restored.export(Random(7)))
    }

    // -------------------------------------------------------------------------
    // JSON injection via malicious BSSID keys & locale independence
    // -------------------------------------------------------------------------

    @Test
    fun maliciousBssidKeysCannotBreakOutOfJsonInSaveLoadOrExport() {
        val breakout = "a\":1},{\"f\":2,\"x\":1,\"y\":1,\"n\":2,\"ap\":{\""
        val quotesAndSlashes = "aa\\\"bb\\\\cc\"dd\\"
        val controls = "ctrl\u0000\u0001\u0008\t\n\u000c\r\u001b\u001fend"
        val jsonSyntax = "k:[1,2],\"v\":{3}"
        val unicodeBidi = "точка\u202e:ff:00"

        val maliciousAps = linkedMapOf(
            breakout to -51f,
            quotesAndSlashes to -52f,
            controls to -53f,
            jsonSyntax to -54f,
            unicodeBidi to -55f,
        )

        val cells = CrowdCells()
        repeat(2) {
            cells.add(sample(floor = 1, x = 10.5, y = 20.5, ap = maliciousAps))
        }

        val exportedRows = exportRows(cells)
        assertEquals(1, exportedRows.size)
        val row = exportedRows.single()
        assertEquals(1, row["f"].int())
        assertEquals(11.0, row["x"].dbl(), 0.0)
        assertEquals(21.0, row["y"].dbl(), 0.0)
        assertEquals(2, row["n"].int())
        val exportedAp = row["ap"].obj()
        assertEquals(5, exportedAp.size)
        assertEquals(-51, exportedAp.getValue(breakout).int())
        assertEquals(-52, exportedAp.getValue(quotesAndSlashes).int())
        assertEquals(-53, exportedAp.getValue(controls).int())
        assertEquals(-54, exportedAp.getValue(jsonSyntax).int())
        assertEquals(-55, exportedAp.getValue(unicodeBidi).int())

        val saved = cells.save()
        assertEquals(1, Json.parse(saved).arr().size)
        val restored = CrowdCells().apply { load(saved) }
        assertFalse(restored.isEmpty)
        assertEquals(saved, restored.save())
        assertEquals(cells.export(Random(7)), restored.export(Random(7)))

        val restoredAp = saveRows(restored).single()["ap"].obj()
        assertEquals(maliciousAps.keys, restoredAp.keys)
    }

    @Test
    fun saveLoadAndExportRemainLocaleIndependentAcrossNonUsLocales() {
        val controlKey = "ctl:\u0000\u0001\u000b\u001f\"\\"
        val scan1 = aps(4, -67.25f) + (controlKey to -55.25f)
        val scan2 = aps(4, -70.5f) + (controlKey to -58.25f)

        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            val baseline = CrowdCells().apply {
                add(sample(x = 12.2, y = 34.2, ap = scan1))
                add(sample(x = 12.8, y = 34.8, ap = scan2))
            }
            val expectedSaved = baseline.save()
            val expectedExported = baseline.export(Random(3))

            val locales = listOf(
                Locale.GERMANY,
                Locale.forLanguageTag("ar-SA"),
                Locale.forLanguageTag("tr-TR"),
            )
            for (locale in locales) {
                Locale.setDefault(locale)
                val cells = CrowdCells().apply {
                    add(sample(x = 12.2, y = 34.2, ap = scan1))
                    add(sample(x = 12.8, y = 34.8, ap = scan2))
                }
                val saved = cells.save()
                val exported = cells.export(Random(3))
                assertEquals("save() differed under ${locale.toLanguageTag()}", expectedSaved, saved)
                assertEquals("export() differed under ${locale.toLanguageTag()}", expectedExported, exported)
                assertTrue(exported.contains("\"x\":13.0"))

                val restored = CrowdCells().apply { load(saved) }
                assertEquals(expectedSaved, restored.save())
                assertEquals(-57, exportRows(restored, seed = 3).single()["ap"].obj().getValue(controlKey).int())
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    // -------------------------------------------------------------------------
    // load() tamper resistance & atomic clear()
    // -------------------------------------------------------------------------

    @Test
    fun loadRejectsDuplicateKeysIncludingNegativeZeroAndClearsState() {
        assertLoadRejectsAndClears(
            "[{\"f\":1,\"x\":6,\"y\":17,\"n\":2,\"ap\":{\"a\":[-70,2]}}," +
                "{\"f\":1,\"x\":6,\"y\":17,\"n\":2,\"ap\":{\"b\":[-60,2]}}]",
            "exact duplicate (f,x,y) keys",
        )
        assertLoadRejectsAndClears(
            "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":[-70,1]}}," +
                "{\"f\":1,\"x\":-0.0,\"y\":0,\"n\":1,\"ap\":{\"b\":[-60,1]}}]",
            "duplicate (f,x,y) via -0.0 and 0",
        )
        assertLoadRejectsAndClears(
            "[{\"f\":1,\"x\":1,\"y\":1,\"n\":1,\"ap\":{\"a\":[-70,1]}}," +
                "{\"f\":2,\"x\":1,\"y\":1,\"n\":1,\"ap\":{\"a\":[-70,1]}}," +
                "{\"f\":1,\"x\":1,\"y\":1,\"n\":1,\"ap\":{\"b\":[-60,1]}}]",
            "non-adjacent duplicate key after valid rows",
        )

        // Positive control: distinct floors at identical (x, y) must load cleanly.
        val distinctFloors = CrowdCells().apply {
            load(
                "[{\"f\":1,\"x\":6,\"y\":17,\"n\":2,\"ap\":{\"a\":[-70,2]}}," +
                    "{\"f\":2,\"x\":6,\"y\":17,\"n\":2,\"ap\":{\"a\":[-70,2]}}]",
            )
        }
        assertEquals(2, saveRows(distinctFloors).size)
    }

    @Test
    fun loadRejectsFractionalAndOutOfIntRangeIntegerFieldsAndClearsState() {
        val cases = listOf(
            "fractional f" to "[{\"f\":1.5,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,2]}}]",
            "fractional x" to "[{\"f\":1,\"x\":1.5,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,2]}}]",
            "fractional y" to "[{\"f\":1,\"x\":0,\"y\":1.5,\"n\":2,\"ap\":{\"a\":[-70,2]}}]",
            "fractional n" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1.5,\"ap\":{\"a\":[-70,1]}}]",
            "fractional count" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,1.5]}}]",
            "negative fractional x" to "[{\"f\":1,\"x\":-0.5,\"y\":0,\"n\":1,\"ap\":{\"a\":[-70,1]}}]",
            "overflow f" to "[{\"f\":2147483648,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":[-70,1]}}]",
            "underflow x" to "[{\"f\":1,\"x\":-2147483649,\"y\":0,\"n\":1,\"ap\":{\"a\":[-70,1]}}]",
            "overflow y" to "[{\"f\":1,\"x\":0,\"y\":2147483648,\"n\":1,\"ap\":{\"a\":[-70,1]}}]",
            "overflow n" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2147483648,\"ap\":{\"a\":[-70,1]}}]",
            "overflow count" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,2147483648]}}]",
        )
        for ((label, payload) in cases) {
            assertLoadRejectsAndClears(payload, label)
        }
    }

    @Test
    fun loadRejectsOutOfRangeNAndCountAndClearsState() {
        val cases = listOf(
            "n = 0 with empty ap" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":0,\"ap\":{}}]",
            "n = 0 with ap" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":0,\"ap\":{\"a\":[-70,1]}}]",
            "n = -1" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":-1,\"ap\":{}}]",
            "n = -1000" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":-1000,\"ap\":{}}]",
            "n = 1001" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1001,\"ap\":{\"a\":[-70,1]}}]",
            "count = 0" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,0]}}]",
            "count = -1" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,-1]}}]",
            "count > n (3 > 2)" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,3]}}]",
            "count > n (2 > 1)" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":[-70,2]}}]",
            "count > n (1001 > 1000)" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1000,\"ap\":{\"a\":[-70,1001]}}]",
            "empty ap pair" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[]}}]",
            "1-element ap pair" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70]}}]",
            "3-element ap pair" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,1,99]}}]",
        )
        for ((label, payload) in cases) {
            assertLoadRejectsAndClears(payload, label)
        }

        // Positive boundary checks: n=1 with empty ap, n=1000 with count=1000 must succeed.
        val validBoundaries = CrowdCells().apply {
            load(
                "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{}}," +
                    "{\"f\":1,\"x\":1,\"y\":0,\"n\":1000,\"ap\":{\"a\":[-70000,1000]}}]",
            )
        }
        assertEquals(2, saveRows(validBoundaries).size)
    }

    @Test
    fun loadRejectsMoreThan400RowsAndAcceptsExactly400Rows() {
        val exact400 = (0 until 400).joinToString(",", "[", "]") { i ->
            rowJson(f = 1, x = i, y = 0, n = 2, apCount = 1, sum = -140.0, count = 2)
        }
        val cells = CrowdCells()
        cells.load(exact400)
        assertEquals(400, saveRows(cells).size)

        val tooMany401 = (0 until 401).joinToString(",", "[", "]") { i ->
            rowJson(f = 1, x = i, y = 0, n = 2, apCount = 1, sum = -140.0, count = 2)
        }
        assertLoadRejectsAndClears(tooMany401, "401 rows exceeding 400 cap")
    }

    @Test
    fun loadRejectsNonFiniteSumsAndNumericOverflowsAndClearsState() {
        val cases = listOf(
            "sum = +1e309" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[1e309,1]}}]",
            "sum = -1e309" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-1e309,1]}}]",
            "f = 1e309" to "[{\"f\":1e309,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,1]}}]",
            "x = -1e309" to "[{\"f\":1,\"x\":-1e309,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,1]}}]",
            "y = 1e309" to "[{\"f\":1,\"x\":0,\"y\":1e309,\"n\":2,\"ap\":{\"a\":[-70,1]}}]",
            "n = 1e309" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1e309,\"ap\":{\"a\":[-70,1]}}]",
            "count = 1e309" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,1e309]}}]",
            "literal NaN" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[NaN,1]}}]",
            "literal Infinity" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[Infinity,1]}}]",
            "mid-stream non-finite sum" to
                "[${rowJson(f = 1, x = 0, y = 0)},{\"f\":1,\"x\":1,\"y\":0,\"n\":2,\"ap\":{\"a\":[1e309,1]}}]",
        )
        for ((label, payload) in cases) {
            assertLoadRejectsAndClears(payload, label)
        }
    }

    @Test
    fun loadRejectsWrongJsonTypesAndMissingFieldsAndAtomicallyClearsState() {
        val cases = listOf(
            "empty string" to "",
            "whitespace only" to "   \n\t  ",
            "top-level object" to "{}",
            "top-level string" to "\"[]\"",
            "top-level number" to "123",
            "top-level boolean" to "true",
            "top-level null" to "null",
            "row is null" to "[null]",
            "row is array" to "[[]]",
            "row is number" to "[42]",
            "row is string" to "[\"cell\"]",
            "missing f" to "[{\"x\":0,\"y\":0,\"n\":1,\"ap\":{}}]",
            "missing x" to "[{\"f\":1,\"y\":0,\"n\":1,\"ap\":{}}]",
            "missing y" to "[{\"f\":1,\"x\":0,\"n\":1,\"ap\":{}}]",
            "missing n" to "[{\"f\":1,\"x\":0,\"y\":0,\"ap\":{}}]",
            "missing ap" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1}]",
            "f is string" to "[{\"f\":\"1\",\"x\":0,\"y\":0,\"n\":1,\"ap\":{}}]",
            "f is boolean" to "[{\"f\":true,\"x\":0,\"y\":0,\"n\":1,\"ap\":{}}]",
            "f is null" to "[{\"f\":null,\"x\":0,\"y\":0,\"n\":1,\"ap\":{}}]",
            "x is string" to "[{\"f\":1,\"x\":\"0\",\"y\":0,\"n\":1,\"ap\":{}}]",
            "y is array" to "[{\"f\":1,\"x\":0,\"y\":[],\"n\":1,\"ap\":{}}]",
            "n is string" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":\"2\",\"ap\":{}}]",
            "n is boolean" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":false,\"ap\":{}}]",
            "ap is array" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":[]}]",
            "ap is null" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":null}]",
            "ap is string" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":\"{}\"}]",
            "ap value is number" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":-70}}]",
            "ap value is null" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":null}}]",
            "ap value is object" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":{}}}]",
            "sum is string" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":[\"-70\",1]}}]",
            "count is string" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":[-70,\"1\"]}}]",
            "sum is boolean" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":[true,1]}}]",
            "count is boolean" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":[-70,true]}}]",
            "sum is null" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":[null,1]}}]",
            "count is null" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{\"a\":[-70,null]}}]",
            "truncated array" to "[{\"f\":1,\"x\":0,\"y\":0,\"n\":1,\"ap\":{}}",
            "mid-stream wrong type" to
                "[${rowJson(f = 1, x = 0, y = 0)},${rowJson(f = 1, x = 1, y = 0)},{\"f\":1,\"x\":2,\"y\":0,\"n\":\"2\",\"ap\":{}}]",
        )
        for ((label, payload) in cases) {
            assertLoadRejectsAndClears(payload, label)
        }
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): Json.parse() (Json.kt:8) does not verify end-of-input
    // after parsing the root value, so CrowdCells.load() (CrowdCells.kt:68) silently ignores trailing
    // garbage after a valid JSON array and retains the parsed rows.
    @Test
    fun loadRefusesTrailingGarbageAfterValidArray() {
        val cells = preloadedCells()
        cells.load("[${rowJson(f = 1, x = 7, y = 9, n = 2, apCount = 5)}] trailing")
        assertTrue("strict JSON: a file with garbage after it is dropped", cells.isEmpty)
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): standalone CrowdCells edge cases mitigated in
    // RadioContributions.kt:81-83 — (1) empty/all-non-finite AP scans allocate cell slots toward the
    // 400-cell cap (CrowdCells.kt:29-35); (2) huge finite coordinates saturate/collide at Int.MAX_VALUE
    // / Int.MIN_VALUE via floor(x / 2.0).toInt() (CrowdCells.kt:28); (3) load() validates sum.isFinite()
    // only (CrowdCells.kt:78-80), so tampered sum = 1e300 / -1e300 exports Int.MAX_VALUE / Int.MIN_VALUE.
    @Test
    fun standaloneEdgeCasesEmptyApQuotaHugeCoordSaturationAndUnboundedLoadSum() {
        // 1. 400 scans with only non-finite RSSIs exhaust the 400-cell cap and starve a later valid cell.
        val starved = CrowdCells()
        for (i in 0 until 400) {
            starved.add(sample(x = i * 2.0 + 0.5, y = 20.5, ap = mapOf("bad" to Float.NaN)))
        }
        repeat(2) { starved.add(sample(x = 900.5, y = 20.5, ap = aps(5, -65f))) }
        val starvedRows = saveRows(starved)
        assertEquals(400, starvedRows.size)
        assertTrue(starvedRows.all { it["n"].int() == 1 && it["ap"].obj().isEmpty() })
        assertEquals("[]", starved.export(Random(1)))

        // 2. Distinct huge finite coordinates saturate/collide at Int.MAX_VALUE and Int.MIN_VALUE.
        val saturated = CrowdCells()
        saturated.add(sample(x = 1e12, y = 0.5))
        saturated.add(sample(x = 2e12, y = 0.5))
        saturated.add(sample(x = -1e12, y = 0.5))
        saturated.add(sample(x = -2e12, y = 0.5))
        val satRows = saveRows(saturated)
        assertEquals(2, satRows.size)
        assertEquals(2, satRows.single { it["x"].int() == Int.MAX_VALUE }["n"].int())
        assertEquals(2, satRows.single { it["x"].int() == Int.MIN_VALUE }["n"].int())

        // 3. Tampered huge finite sum loads and clamps to Int.MAX_VALUE / Int.MIN_VALUE on export().
        val hugeSum = CrowdCells()
        hugeSum.load(
            "[${rowJson(f = 1, x = 0, y = 0, n = 2, apCount = 5, sum = 1e300, count = 1)}," +
                "${rowJson(f = 1, x = 1, y = 0, n = 2, apCount = 5, sum = -1e300, count = 1)}]",
        )
        val hugeExported = exportRows(hugeSum)
        assertEquals(2, hugeExported.size)
        assertEquals(
            Int.MAX_VALUE,
            hugeExported.single { it["x"].dbl() == 1.0 }["ap"].obj().getValue(bssid(0)).int(),
        )
        assertEquals(
            Int.MIN_VALUE,
            hugeExported.single { it["x"].dbl() == 3.0 }["ap"].obj().getValue(bssid(0)).int(),
        )
    }

    @Test
    fun loadResetsExportedKeysSoDropExportedCannotDeleteReloadedCells() {
        val cells = CrowdCells()
        repeat(2) { cells.add(sample(floor = 1, x = 10.5, y = 20.5)) }
        val saved = cells.save()
        assertEquals(1, exportRows(cells).size)

        // Reloading state must clear previously remembered exportedKeys.
        cells.load(saved)
        cells.dropExported()

        assertFalse(cells.isEmpty)
        assertEquals(1, saveRows(cells).size)
    }

    // -------------------------------------------------------------------------
    // Privacy verification & RadioSample isolation
    // -------------------------------------------------------------------------

    @Test
    fun exportAndSaveContainOnlyCoarseAnonymousSchemaAndNeverLeakTimestampsOrIdentifiers() {
        val tNs1 = 1_734_567_890_123_456_789L
        val tNs2 = 1_734_567_999_987_654_321L
        val s1 = RadioSample(tNs1, 1, 12.73419, 34.89123, aps(5, -62f))
        val s2 = RadioSample(tNs2, 1, 13.12847, 35.41982, aps(5, -68f))

        assertEquals(tNs1, s1.tNs)
        assertEquals(1, s1.floor)
        assertEquals(12.73419, s1.x, 0.0)
        assertEquals(34.89123, s1.y, 0.0)

        val cells = CrowdCells()
        cells.add(s1)
        cells.add(s2)

        val exported = cells.export(Random(1))
        val exportedRow = Json.parse(exported).arr().single().obj()
        assertEquals(setOf("f", "x", "y", "n", "ap"), exportedRow.keys)
        assertEquals(13.0, exportedRow["x"].dbl(), 0.0)
        assertEquals(35.0, exportedRow["y"].dbl(), 0.0)
        assertEquals(-65, exportedRow["ap"].obj().getValue(bssid(0)).int())

        val saved = cells.save()
        val savedRow = Json.parse(saved).arr().single().obj()
        assertEquals(setOf("f", "x", "y", "n", "ap"), savedRow.keys)

        val forbidden = listOf(
            "1734567890123456789",
            "1734567999987654321",
            "1734567",
            "tNs",
            "time",
            "timestamp",
            "user",
            "device",
            "install",
            "uid",
            "token",
            "session",
            "lks",
            "12.734",
            "34.891",
            "13.128",
            "35.419",
        )
        for (secret in forbidden) {
            assertFalse("export() leaked '$secret'", exported.contains(secret, ignoreCase = true))
            assertFalse("save() leaked '$secret'", saved.contains(secret, ignoreCase = true))
        }
    }

    @Test
    fun exportShufflesOrderHidesLowDensityCellsAndIsolatesCallerApMap() {
        val cells = CrowdCells()
        val chronologicalCenters = (0 until 25).map { it * 2.0 + 1.0 }
        for (i in 0 until 25) {
            repeat(2) { cells.add(sample(x = i * 2.0 + 0.5, y = 20.5)) }
        }
        // Low-density privacy gates: n=1 cell and <5 AP cell must never export.
        cells.add(sample(x = 100.5, y = 20.5, ap = aps(5, -65f)))
        repeat(5) { cells.add(sample(x = 120.5, y = 20.5, ap = aps(4, -65f))) }

        val exported = exportRows(cells, seed = 42)
        assertEquals(25, exported.size)
        val exportedCenters = exported.map { it["x"].dbl() }
        assertEquals(chronologicalCenters.toSet(), exportedCenters.toSet())
        assertNotEquals(chronologicalCenters, exportedCenters)

        // Mutating the caller's MutableMap after add() must not alter CrowdCells internal state.
        val isolated = CrowdCells()
        val callerMap = aps(5, -70f).toMutableMap()
        isolated.add(sample(ap = callerMap))
        callerMap[bssid(0)] = -1f
        callerMap["mutated:ap"] = -10f
        callerMap.clear()

        isolated.add(sample(ap = aps(5, -70f)))
        val ap = exportRows(isolated).single()["ap"].obj()
        assertEquals(5, ap.size)
        assertEquals(-70, ap.getValue(bssid(0)).int())
        assertFalse(ap.containsKey("mutated:ap"))
    }
}
