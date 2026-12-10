package com.gmcnav.navi.core

import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioAndCellMapTest {

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun fpPoint(
        m: Int = 1,
        floor: Int = 1,
        x: Double = 0.0,
        y: Double = 0.0,
        outdoor: Boolean = false,
        ids: IntArray = intArrayOf(0),
        rssi: FloatArray = floatArrayOf(-60f),
        raw: Float = 0f,
    ): FpPoint = FpPoint(
        session = 0,
        m = m,
        owner = m,
        seg = false,
        floor = floor,
        x = x,
        y = y,
        nScans = 1,
        tMs = 1_000L,
        part = 0,
        outdoor = outdoor,
        ids = ids,
        rssi = rssi,
    ).apply { this.raw = raw }

    private fun packedWifiJson(
        sessions: List<String>,
        bssids: List<String>,
        fields: List<String>,
        pointsJson: String,
    ): String {
        val sessJson = sessions.joinToString(",") { jsonStr(it) }
        val bssJson = bssids.joinToString(",") { jsonStr(it) }
        val fieldsJson = fields.joinToString(",") { jsonStr(it) }
        return """{"sessions":[$sessJson],"bssids":[$bssJson],"fields":[$fieldsJson],"points":[$pointsJson]}"""
    }

    private fun packedCellJson(
        keys: List<String>,
        fields: List<String>,
        pointsJson: String,
    ): String {
        val keysJson = keys.joinToString(",") { jsonStr(it) }
        val fieldsJson = fields.joinToString(",") { jsonStr(it) }
        return """{"keys":[$keysJson],"fields":[$fieldsJson],"points":[$pointsJson]}"""
    }

    private fun singlePointWifiMap(
        bssidRssi: Map<String, Float>,
        m: Int = 1,
        floor: Int = 1,
        x: Double = 10.0,
        y: Double = 20.0,
        outdoor: Boolean = false,
    ): RadioMap {
        val map = RadioMap()
        val bssids = bssidRssi.keys.toList()
        val idxList = bssids.indices.joinToString(",")
        val rssiList = bssids.joinToString(",") { bssidRssi.getValue(it).toString() }
        val outFlag = if (outdoor) 1 else 0
        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi")
        val json = packedWifiJson(
            sessions = listOf("s0"),
            bssids = bssids,
            fields = fields,
            pointsJson = "[0,$m,$m,0,$floor,$x,$y,1,1000,0,$outFlag,[$idxList],[$rssiList]]",
        )
        map.loadPacked(json)
        return map
    }

    // -------------------------------------------------------------------------
    // KeyDict
    // -------------------------------------------------------------------------

    @Test
    fun keyDictAssignsDenseIdsFromZeroAndIsIdempotent() {
        val dict = KeyDict()
        assertEquals(0, dict.size)
        assertTrue(dict.keys.isEmpty())
        assertEquals(-1, dict.find("aa:bb:cc:dd:ee:01"))

        val id0 = dict.id("aa:bb:cc:dd:ee:01")
        val id1 = dict.id("aa:bb:cc:dd:ee:02")
        val id2 = dict.id("L:2850:277")

        assertEquals(0, id0)
        assertEquals(1, id1)
        assertEquals(2, id2)
        assertEquals(3, dict.size)
        assertEquals(listOf("aa:bb:cc:dd:ee:01", "aa:bb:cc:dd:ee:02", "L:2850:277"), dict.keys)

        // Idempotent repeated calls must return existing IDs without growing dictionary
        assertEquals(0, dict.id("aa:bb:cc:dd:ee:01"))
        assertEquals(2, dict.id("L:2850:277"))
        assertEquals(1, dict.id("aa:bb:cc:dd:ee:02"))
        assertEquals(3, dict.size)
        assertEquals(0, dict.find("aa:bb:cc:dd:ee:01"))
        assertEquals(1, dict.find("aa:bb:cc:dd:ee:02"))
        assertEquals(2, dict.find("L:2850:277"))
    }

    @Test
    fun keyDictFindReturnsMinusOneWithoutMutatingAndHandlesSpecialStrings() {
        val dict = KeyDict()
        assertEquals(-1, dict.find("missing"))
        assertEquals(-1, dict.find(""))
        assertEquals(0, dict.size)

        val lower = dict.id("aa:bb")
        val upper = dict.id("AA:BB")
        val empty = dict.id("")
        val withNul = dict.id("ab\u0000cd")

        assertEquals(0, lower)
        assertEquals(1, upper)
        assertEquals(2, empty)
        assertEquals(3, withNul)
        assertEquals(4, dict.size)
        assertEquals(-1, dict.find("Aa:Bb"))
        assertEquals(4, dict.size)
    }

    // -------------------------------------------------------------------------
    // FpPoint & ScanVec
    // -------------------------------------------------------------------------

    @Test
    fun fpPointTopIdsIgnoresBelowMinus88IncludesBoundaryAndSortsDescending() {
        val ids = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
        val rssi = floatArrayOf(-89f, -88f, -88.001f, -55f, Float.NaN, -72.5f, -120f, Float.NEGATIVE_INFINITY)

        val top = FpPoint.topIds(ids, rssi)
        assertArrayEquals(intArrayOf(3, 5, 1), top)

        // All below threshold -> empty top
        assertArrayEquals(IntArray(0), FpPoint.topIds(intArrayOf(1, 2), floatArrayOf(-88.1f, -100f)))
        // Empty input -> empty top
        assertArrayEquals(IntArray(0), FpPoint.topIds(IntArray(0), FloatArray(0)))
    }

    @Test
    fun fpPointTopIdsCapsAtTwentyStrongestWhileNApCountsAll() {
        // 25 APs >= -88 dBm (RSSI -40..-64) interleaved with 5 APs < -88 dBm
        val ids = IntArray(30) { it }
        val rssi = FloatArray(30) { i ->
            if (i < 5) -95f - i else -64f + (i - 5) // ID 29 is strongest (-40f), ID 5 is -64f
        }

        val pt = fpPoint(ids = ids, rssi = rssi)
        assertEquals(30, pt.nAp)
        assertEquals(20, pt.top.size)
        // Strongest 20 should be IDs 29 down to 10 in descending RSSI order
        val expected = IntArray(20) { 29 - it }
        assertArrayEquals(expected, pt.top)
    }

    @Test
    fun fpPointGetBinarySearchReturnsExactRssiOrNan() {
        val pt = fpPoint(
            ids = intArrayOf(2, 5, 11, 25, 100),
            rssi = floatArrayOf(-45.5f, -60f, -77.25f, -88f, -99f),
        )
        assertEquals(0f, pt.raw, 0f)
        assertEquals(-45.5f, pt.get(2), 0f)
        assertEquals(-60f, pt.get(5), 0f)
        assertEquals(-77.25f, pt.get(11), 0f)
        assertEquals(-88f, pt.get(25), 0f)
        assertEquals(-99f, pt.get(100), 0f)

        // Missing IDs below min, in gaps, above max, and negative
        assertTrue(pt.get(-1).isNaN())
        assertTrue(pt.get(0).isNaN())
        assertTrue(pt.get(1).isNaN())
        assertTrue(pt.get(3).isNaN())
        assertTrue(pt.get(12).isNaN())
        assertTrue(pt.get(99).isNaN())
        assertTrue(pt.get(101).isNaN())

        // Empty and single-element fingerprints
        val emptyPt = fpPoint(ids = IntArray(0), rssi = FloatArray(0))
        assertEquals(0, emptyPt.nAp)
        assertTrue(emptyPt.get(0).isNaN())

        val singlePt = fpPoint(ids = intArrayOf(7), rssi = floatArrayOf(-63f))
        assertEquals(-63f, singlePt.get(7), 0f)
        assertTrue(singlePt.get(6).isNaN())
        assertTrue(singlePt.get(8).isNaN())
    }

    @Test
    fun scanVecHandlesEmptyMapsAndUnsortedKeys() {
        val emptyDict = KeyDict()
        val emptyVec = ScanVec(emptyDict, emptyMap())
        assertEquals(0, emptyVec.n)
        assertArrayEquals(IntArray(0), emptyVec.ids)
        assertArrayEquals(FloatArray(0), emptyVec.rssi, 0f)
        assertArrayEquals(IntArray(0), emptyVec.top)
        assertEquals(0, emptyVec.dense.size)

        // Pre-populate dict in custom order so insertion order != sorted ID order
        val dict = KeyDict()
        val idZ = dict.id("zz:00") // 0
        val idM = dict.id("mm:00") // 1
        val idA = dict.id("aa:00") // 2
        val idUnused = dict.id("un:00") // 3

        val emptyWithDict = ScanVec(dict, emptyMap())
        assertEquals(0, emptyWithDict.n)
        assertEquals(4, emptyWithDict.dense.size)
        assertTrue(emptyWithDict.dense.all { it.isNaN() })

        // Pass keys unsorted relative to dictionary IDs plus a brand-new weak key
        val ap = linkedMapOf(
            "aa:00" to -65f,
            "new:weak" to -92f,
            "zz:00" to -50f,
            "mm:00" to -88f,
        )
        val vec = ScanVec(dict, ap)
        val idNew = dict.find("new:weak")
        assertEquals(4, idNew)
        assertEquals(4, vec.n)
        assertArrayEquals(intArrayOf(idZ, idM, idA, idNew), vec.ids)
        assertArrayEquals(floatArrayOf(-50f, -88f, -65f, -92f), vec.rssi, 0f)

        assertEquals(5, vec.dense.size)
        assertEquals(-50f, vec.dense[idZ], 0f)
        assertEquals(-88f, vec.dense[idM], 0f)
        assertEquals(-65f, vec.dense[idA], 0f)
        assertTrue(vec.dense[idUnused].isNaN())
        assertEquals(-92f, vec.dense[idNew], 0f)

        // top excludes -92f (< -88f) and orders remaining descending: zz(-50), aa(-65), mm(-88)
        assertArrayEquals(intArrayOf(idZ, idA, idM), vec.top)
    }

    // -------------------------------------------------------------------------
    // RadioMap.loadPacked
    // -------------------------------------------------------------------------

    @Test
    fun radioMapLoadPackedHandlesPermutedFieldsOrderAndUnsortedApIndices() {
        val canonicalFields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi")
        val canonicalJson = packedWifiJson(
            sessions = listOf("sess1"),
            bssids = listOf("b0", "b1", "b2"),
            fields = canonicalFields,
            // ap_idx intentionally unsorted [2, 0, 1] to verify sorting by dict ID
            pointsJson = "[0,42,40,1,2,15.5,27.25,7,1700000123,3,1,[2,0,1],[-75.5,-52.0,-64.0]]",
        )

        val permutedFields = listOf("rssi", "y", "outdoor", "part", "t_ms", "ap_idx", "x", "floor", "seg", "nScans", "owner", "m", "session")
        val permutedJson = packedWifiJson(
            sessions = listOf("sess1"),
            bssids = listOf("b0", "b1", "b2"),
            fields = permutedFields,
            pointsJson = "[[-75.5,-52.0,-64.0],27.25,1,3,1700000123,[2,0,1],15.5,2,1,7,40,42,0]",
        )

        val m1 = RadioMap().apply { loadPacked(canonicalJson) }
        val m2 = RadioMap().apply { loadPacked(permutedJson) }

        assertEquals(1, m1.points.size)
        assertEquals(1, m2.points.size)
        val p1 = m1.points[0]
        val p2 = m2.points[0]

        assertEquals(0, p2.session)
        assertEquals(42, p2.m)
        assertEquals(40, p2.owner)
        assertTrue(p2.seg)
        assertEquals(2, p2.floor)
        assertEquals(15.5, p2.x, 0.0)
        assertEquals(27.25, p2.y, 0.0)
        assertEquals(7, p2.nScans)
        assertEquals(1700000123L, p2.tMs)
        assertEquals(3, p2.part)
        assertTrue(p2.outdoor)
        assertArrayEquals(intArrayOf(0, 1, 2), p2.ids)
        assertArrayEquals(floatArrayOf(-52.0f, -64.0f, -75.5f), p2.rssi, 0f)
        assertArrayEquals(p1.ids, p2.ids)
        assertArrayEquals(p1.rssi, p2.rssi, 0f)
        assertArrayEquals(p1.top, p2.top)
        assertEquals(p1.outdoor, p2.outdoor)
    }

    @Test
    fun radioMapLoadPackedHandlesOptionalOutdoorFieldMissingVsPresent() {
        val fieldsNoOutdoor = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "ap_idx", "rssi")
        val jsonNoOutdoor = packedWifiJson(
            sessions = listOf("s0"),
            bssids = listOf("a0"),
            fields = fieldsNoOutdoor,
            pointsJson = "[0,1,1,0,1,1.0,2.0,1,100,0,[0],[-60]]",
        )
        val mapMissing = RadioMap().apply { loadPacked(jsonNoOutdoor) }
        assertEquals(1, mapMissing.points.size)
        assertFalse(mapMissing.points[0].outdoor)
        assertEquals(1, mapMissing.indoorCount)

        val fieldsWithOutdoor = fieldsNoOutdoor + "outdoor"
        val jsonWithOutdoor = packedWifiJson(
            sessions = listOf("s0"),
            bssids = listOf("a0"),
            fields = fieldsWithOutdoor,
            pointsJson =
                "[0,1,1,0,1,1.0,2.0,1,100,0,[0],[-60],0]," +
                "[0,2,2,0,1,3.0,4.0,1,200,0,[0],[-62],1]," +
                "[0,3,3,0,1,5.0,6.0,1,300,0,[0],[-64],2]",
        )
        val mapPresent = RadioMap().apply { loadPacked(jsonWithOutdoor) }
        assertEquals(3, mapPresent.points.size)
        assertFalse(mapPresent.points[0].outdoor)
        assertTrue(mapPresent.points[1].outdoor)
        assertFalse(mapPresent.points[2].outdoor)
        assertEquals(2, mapPresent.indoorCount)
    }

    @Test
    fun radioMapLoadPackedMultipleCallsOffsetSessionIndexAndShareDict() {
        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "ap_idx", "rssi")
        val pack1 = packedWifiJson(
            sessions = listOf("sA", "sB"),
            bssids = listOf("b1", "b2"),
            fields = fields,
            pointsJson =
                "[0,1,1,0,1,1.0,1.0,1,10,0,[0],[-55]]," +
                "[1,2,2,0,1,2.0,2.0,1,20,0,[1],[-60]]",
        )
        val pack2 = packedWifiJson(
            sessions = listOf("sC", "sD"),
            // b3 is new (dict id 2), b2 already exists (dict id 1)
            bssids = listOf("b3", "b2"),
            fields = fields,
            pointsJson =
                "[0,3,3,0,2,3.0,3.0,1,30,0,[0,1],[-70,-62]]," +
                "[1,4,4,0,2,4.0,4.0,1,40,0,[0],[-68]]",
        )

        val map = RadioMap()
        map.loadPacked(pack1)
        map.loadPacked(pack2)

        assertEquals(listOf("sA", "sB", "sC", "sD"), map.sessions)
        assertEquals(listOf(0, 1, 2, 3), map.points.map { it.session })
        assertEquals(3, map.dict.size)

        // Point 3 loaded [b3 (-70), b2 (-62)], must be sorted by dict ID: b2(1) then b3(2)
        val p3 = map.points[2]
        assertArrayEquals(intArrayOf(map.dict.find("b2"), map.dict.find("b3")), p3.ids)
        assertEquals(-62f, p3.get(map.dict.find("b2")), 0f)
        assertEquals(-70f, p3.get(map.dict.find("b3")), 0f)
    }

    @Test
    fun radioMapKnownCountCacheInvalidatesAcrossLoadsAndIgnoresUnusedDictKeys() {
        val map = RadioMap()
        val query = mapOf("ap1" to -60f, "ap2" to -65f, "ap3" to -70f, "ghost" to -55f)

        // Prime cache while empty
        assertEquals(0, map.knownCount(query))

        // Inserting a key into dict (e.g. via dict.id or match) must NOT count as known until in a fingerprint
        map.dict.id("ghost")
        assertEquals(0, map.knownCount(query))

        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "ap_idx", "rssi")
        // bssids contains "unused_bssid", not referenced by any point
        val pack1 = packedWifiJson(
            sessions = listOf("s0"),
            bssids = listOf("ap1", "unused_bssid"),
            fields = fields,
            pointsJson = "[0,1,1,0,1,0.0,0.0,1,10,0,[0],[-60]]",
        )
        map.loadPacked(pack1)
        assertEquals(1, map.knownCount(query))
        assertEquals(0, map.knownCount(mapOf("unused_bssid" to -50f)))

        // Second loadPacked must invalidate knownCache
        val pack2 = packedWifiJson(
            sessions = listOf("s1"),
            bssids = listOf("ap2", "ghost"),
            fields = fields,
            pointsJson = "[0,2,2,0,1,1.0,0.0,1,20,0,[0,1],[-65,-55]]",
        )
        map.loadPacked(pack2)
        assertEquals(3, map.knownCount(query))

        // addSession must also invalidate knownCache
        val marks = """{"marks":[{"id":10,"t_ns":1000000000,"part":1}]}"""
        val fpJsonl = """{"m":10,"f":1,"x":2.0,"y":0.0,"ap":{"AP3":-70}}"""
        map.addSession("live", marks, fpJsonl) { _, _, _ -> false }
        assertEquals(4, map.knownCount(query))
    }

    // -------------------------------------------------------------------------
    // RadioMap.addSession
    // -------------------------------------------------------------------------

    @Test
    fun radioMapAddSessionStripsNulBytesAndLowercasesBssids() {
        val map = RadioMap()
        val marks = """{"marks":[{"id":1,"t_ns":5000000000,"part":2}]}"""
        // Test JSON-escaped \u0000 in leading, interior, and trailing positions plus mixed-case hex
        val fpJsonl =
            "{\"m\":1,\"f\":1,\"x\":5.0,\"y\":6.0,\"ap\":{\"\\u0000AA:BB\\u0000:CC:dd:EE:FF\\u0000\":-55,\"11:22:33:\\u000044:55:AA\":-70}}"

        val added = map.addSession("calib1", marks, fpJsonl) { _, _, _ -> false }
        assertEquals(1, added)
        assertEquals(2, map.dict.size)
        assertTrue(map.dict.find("aa:bb:cc:dd:ee:ff") >= 0)
        assertTrue(map.dict.find("11:22:33:44:55:aa") >= 0)
        assertEquals(-1, map.dict.find("AA:BB:CC:dd:EE:FF"))
        assertTrue(map.dict.keys.none { it.contains('\u0000') || it != it.lowercase() })

        val match = map.match(mapOf("aa:bb:cc:dd:ee:ff" to -55f, "11:22:33:44:55:aa" to -70f))
        assertEquals(1f, match.bestIndoor, 1e-6f)
    }

    @Test
    fun radioMapAddSessionSkipsCorruptedAndBlankLinesWithoutAborting() {
        val map = RadioMap()
        val marks = """{"marks":[{"id":1,"t_ns":1000000000,"part":0},{"id":2,"t_ns":2000000000,"part":0}]}"""
        val fpJsonl = listOf(
            "",
            "   \t  ",
            "{corrupted json without closing brace",
            "not json at all",
            "[1, 2, 3]",
            "\"plain string\"",
            "42",
            "true",
            "null",
            """{"m":1,"f":1,"x":1.0,"y":2.0,"ap":{"aa:01":-60}}""",
            """{"m":1,"truncated":""",
            "   ",
            """{"m":2,"f":2,"x":3.0,"y":4.0,"ap":{"aa:02":-65}}""",
        ).joinToString("\n")

        val added = map.addSession("noisy", marks, fpJsonl) { _, _, _ -> false }
        assertEquals(2, added)
        assertEquals(2, map.points.size)
        assertEquals(listOf(1, 2), map.points.map { it.m })
    }

    @Test
    fun radioMapAddSessionDropsMissingOwnerMarksAndParsesSegmentMetadata() {
        val map = RadioMap()
        val marks = """{"marks":[{"id":10,"t_ns":123456000000,"part":3},{"id":20,"t_ns":200000000000,"part":4}]}"""
        val fpJsonl = listOf(
            // Valid mark point (no explicit "o" -> owner falls back to m=10; no "s"/"n" -> seg=false, nScans=1)
            """{"m":10,"f":1,"x":10.0,"y":20.0,"ap":{"b1":-60}}""",
            // Valid segment point owned by mark 10
            """{"m":101,"o":10,"s":1,"n":5,"f":1,"x":12.5,"y":22.5,"ap":{"b1":-62}}""",
            // Missing mark 99 (no "o") -> dropped
            """{"m":99,"f":1,"x":30.0,"y":40.0,"ap":{"b1":-60}}""",
            // m=20 exists, but explicit owner o=999 does NOT exist in marks.json -> dropped
            """{"m":20,"o":999,"s":1,"f":1,"x":50.0,"y":60.0,"ap":{"b1":-60}}""",
        ).joinToString("\n")

        val added = map.addSession("s0", marks, fpJsonl) { _, _, _ -> false }
        assertEquals(2, added)
        assertEquals(2, map.points.size)

        val pMark = map.points[0]
        assertEquals(10, pMark.m)
        assertEquals(10, pMark.owner)
        assertFalse(pMark.seg)
        assertEquals(1, pMark.nScans)
        assertEquals(123_456L, pMark.tMs)
        assertEquals(3, pMark.part)

        val pSeg = map.points[1]
        assertEquals(101, pSeg.m)
        assertEquals(10, pSeg.owner)
        assertTrue(pSeg.seg)
        assertEquals(5, pSeg.nScans)
        assertEquals(123_456L, pSeg.tMs)
        assertEquals(3, pSeg.part)
    }

    @Test
    fun radioMapAddSessionUsesLastWinsDedupByMAndAppliesOutdoorTest() {
        val map = RadioMap()
        val marks = """{"marks":[{"id":7,"t_ns":7000000000,"part":1},{"id":8,"t_ns":8000000000,"part":1}]}"""
        val fpJsonl = listOf(
            """{"m":7,"f":1,"x":10.0,"y":10.0,"ap":{"b1":-50}}""",
            """{"m":8,"f":1,"x":150.0,"y":10.0,"ap":{"b2":-55}}""",
            // Duplicate m=7 with updated position, floor, and RSSI -> must overwrite earlier m=7
            """{"m":7,"f":2,"x":25.0,"y":35.0,"n":4,"ap":{"b1":-72}}""",
        ).joinToString("\n")

        val seenArgs = ArrayList<Triple<Int, Double, Double>>()
        val added = map.addSession("dedup", marks, fpJsonl) { f, x, y ->
            seenArgs.add(Triple(f, x, y))
            f == 1 && x >= 100.0
        }

        assertEquals(2, added)
        assertEquals(2, map.points.size)
        assertEquals(3, seenArgs.size)

        val p7 = map.points.single { it.m == 7 }
        assertEquals(2, p7.floor)
        assertEquals(25.0, p7.x, 0.0)
        assertEquals(35.0, p7.y, 0.0)
        assertEquals(4, p7.nScans)
        assertEquals(-72f, p7.get(map.dict.find("b1")), 0f)
        assertFalse(p7.outdoor)

        val p8 = map.points.single { it.m == 8 }
        assertTrue(p8.outdoor)
        assertEquals(1, map.indoorCount)
        assertEquals(listOf("dedup"), map.sessions)
        assertEquals(0, p7.session)
        assertEquals(0, p8.session)
    }

    // -------------------------------------------------------------------------
    // RadioMap.match
    // -------------------------------------------------------------------------

    @Test
    fun radioMapMatchExactScoreIsOneAndBoundsAndSortingHold() {
        val emptyMap = RadioMap()
        val emptyRes = emptyMap.match(mapOf("a" to -60f, "b" to -70f))
        assertTrue(emptyRes.ranked.isEmpty())
        assertEquals(0f, emptyRes.bestIndoor, 0f)
        assertEquals(0f, emptyRes.bestOutdoor, 0f)
        assertEquals(2, emptyRes.nAp)

        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "ap_idx", "rssi")
        val json = packedWifiJson(
            sessions = listOf("s0"),
            bssids = listOf("a", "b", "c"),
            fields = fields,
            pointsJson =
                "[0,1,1,0,1,0.0,0.0,1,10,0,[0,1],[-55,-70]]," +
                "[0,2,2,0,1,5.0,0.0,1,20,0,[0,1],[-61,-76]]," +
                "[0,3,3,0,2,20.0,0.0,1,30,0,[2],[-50]]",
        )
        val map = RadioMap().apply { loadPacked(json) }

        val res = map.match(mapOf("a" to -55f, "b" to -70f))
        assertEquals(3, res.ranked.size)
        assertEquals(2, res.nAp)
        assertEquals(1, res.ranked[0].m)
        assertEquals(2, res.ranked[1].m)
        assertEquals(3, res.ranked[2].m)
        assertEquals(1f, res.ranked[0].raw, 1e-6f)
        assertEquals(1f, res.bestIndoor, 1e-6f)
        assertEquals(0f, res.bestOutdoor, 0f)

        for (p in res.ranked) {
            assertFalse(p.raw.isNaN())
            assertTrue("raw out of bounds: ${p.raw}", p.raw in 0f..1f)
        }
        assertTrue(res.ranked[0].raw > res.ranked[1].raw)
        assertTrue(res.ranked[1].raw > res.ranked[2].raw)
    }

    @Test
    fun radioMapMatchPenalizesRssiDifferenceAndMissingApsExactly() {
        val map = singlePointWifiMap(mapOf("a" to -60f))

        // Shared AP: |delta| = 9 dB -> dist = 9 -> exp(-1)
        val diff9 = map.match(mapOf("a" to -69f))
        assertEquals(exp(-1f), diff9.bestIndoor, 1e-5f)

        // Shared AP: |delta| = 40 dB -> capped at 25 dB -> exp(-25/9)
        val diff40 = map.match(mapOf("a" to -20f))
        assertEquals(exp(-25f / 9f), diff40.bestIndoor, 1e-5f)

        // Missing strong AP (-55 -> clamp(40, 3, 25) = 25) vs missing weak AP (-85 -> clamp(10, 3, 25) = 10)
        val strongMissing = map.match(mapOf("a" to -60f, "extra_strong" to -55f))
        val weakMissing = map.match(mapOf("a" to -60f, "extra_weak" to -85f))
        assertEquals(exp(-12.5f / 9f), strongMissing.bestIndoor, 1e-5f)
        assertEquals(exp(-5f / 9f), weakMissing.bestIndoor, 1e-5f)
        assertTrue(weakMissing.bestIndoor > strongMissing.bestIndoor)

        // Empty query against fingerprint with one AP at -60 -> penalty clamp(35, 3, 25) = 25 -> exp(-25/9)
        val emptyQuery = map.match(emptyMap())
        assertEquals(0, emptyQuery.nAp)
        assertEquals(exp(-25f / 9f), emptyQuery.bestIndoor, 1e-5f)

        // Fingerprint with only sub-threshold AP (top is empty) + empty query -> n == 0 -> dist = 25
        val weakFpMap = singlePointWifiMap(mapOf("weak_only" to -95f))
        val emptyVsWeak = weakFpMap.match(emptyMap())
        assertEquals(exp(-25f / 9f), emptyVsWeak.bestIndoor, 1e-5f)
    }

    @Test
    fun radioMapMatchExtremeAndNanRssiValuesProduceFiniteBoundedScores() {
        val map = singlePointWifiMap(mapOf("a" to -60f, "b" to -75f))

        val nanQuery = map.match(mapOf("a" to -60f, "b" to Float.NaN, "c" to Float.NaN))
        assertFalse(nanQuery.bestIndoor.isNaN())
        assertTrue(nanQuery.bestIndoor in 0f..1f)

        val extremeQuery = map.match(mapOf("a" to 50f, "b" to -200f, "c" to 100f))
        assertFalse(extremeQuery.bestIndoor.isNaN())
        assertTrue(extremeQuery.bestIndoor in 0f..1f)
    }

    @Test
    fun radioMapMatchExcludeZeroesExcludedRawAndOmitsFromRanked() {
        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi")
        val json = packedWifiJson(
            sessions = listOf("s0"),
            bssids = listOf("a", "b"),
            fields = fields,
            pointsJson =
                "[0,1,1,0,1,0.0,0.0,1,10,0,0,[0],[-60]]," +
                "[0,2,2,0,1,5.0,0.0,1,20,0,0,[0],[-75]]," +
                "[0,3,3,0,1,10.0,0.0,1,30,0,1,[0],[-60]]",
        )
        val map = RadioMap().apply { loadPacked(json) }

        val first = map.match(mapOf("a" to -60f))
        assertEquals(1f, map.points[0].raw, 1e-6f)
        assertEquals(1f, map.points[2].raw, 1e-6f)
        assertEquals(3, first.ranked.size)

        // Exclude the best indoor (m=1) and outdoor (m=3) points
        val second = map.match(mapOf("a" to -60f)) { it.m == 1 || it.m == 3 }
        assertEquals(0f, map.points[0].raw, 0f)
        assertEquals(0f, map.points[2].raw, 0f)
        assertEquals(1, second.ranked.size)
        assertEquals(2, second.ranked[0].m)
        assertEquals(map.points[1].raw, second.bestIndoor, 1e-6f)
        assertEquals(0f, second.bestOutdoor, 0f)
    }

    @Test
    fun radioMapMatchRespectsOutdoorInRankingFlag() {
        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi")
        val json = packedWifiJson(
            sessions = listOf("s0"),
            bssids = listOf("a", "b"),
            fields = fields,
            pointsJson =
                "[0,1,1,0,1,0.0,0.0,1,10,0,0,[0],[-78]]," +
                "[0,2,2,0,1,50.0,0.0,1,20,0,1,[0],[-60]]",
        )
        val map = RadioMap().apply { loadPacked(json) }
        assertTrue(map.outdoorInRanking)

        // outdoorInRanking == true: outdoor point included and ranks first
        val withOutdoor = map.match(mapOf("a" to -60f))
        assertEquals(2, withOutdoor.ranked.size)
        assertEquals(2, withOutdoor.ranked[0].m)
        assertTrue(withOutdoor.ranked[0].outdoor)
        assertEquals(1f, withOutdoor.bestOutdoor, 1e-6f)
        assertEquals(exp(-18f / 9f), withOutdoor.bestIndoor, 1e-5f)

        // outdoorInRanking == false: outdoor point omitted from ranked, but bestOutdoor still scored
        map.outdoorInRanking = false
        val indoorOnly = map.match(mapOf("a" to -60f))
        assertEquals(1, indoorOnly.ranked.size)
        assertEquals(1, indoorOnly.ranked[0].m)
        assertFalse(indoorOnly.ranked[0].outdoor)
        assertEquals(1f, indoorOnly.bestOutdoor, 1e-6f)
        assertEquals(1f, map.points[1].raw, 1e-6f)
        assertEquals(exp(-18f / 9f), indoorOnly.bestIndoor, 1e-5f)
    }

    // -------------------------------------------------------------------------
    // RadioMap.apPeaks
    // -------------------------------------------------------------------------

    @Test
    fun radioMapApPeaksEnforcesMinus75CutoffAndSkipsUnknownAps() {
        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi")
        val json = packedWifiJson(
            sessions = listOf("s0"),
            bssids = listOf("ap1", "ap2", "ap3"),
            fields = fields,
            pointsJson =
                "[0,1,1,0,1,0.0,0.0,1,10,0,0,[0,1,2],[-70,-80,-60]]," +
                "[0,2,2,0,1,10.0,0.0,1,20,0,0,[0,1,2],[-50,-65,-55]]," +
                "[0,3,3,0,1,20.0,0.0,1,30,0,0,[0,1,2],[-60,-52,-50]]",
        )
        val map = RadioMap().apply { loadPacked(json) }
        val dictSizeBefore = map.dict.size

        val peaks = map.apPeaks(
            mapOf(
                "unknown_strong" to -35f,
                "ap1" to -60f,
                "ap2" to -75f,     // exact cutoff: included
                "ap3" to -75.01f,  // below cutoff: excluded
            )
        )

        // apPeaks uses dict.find and must not pollute dictionary with unknown keys
        assertEquals(dictSizeBefore, map.dict.size)
        assertEquals(2, peaks.size)
        // Sorted by scan RSSI descending: ap1 (-60) -> peak at m=2 (-50), ap2 (-75) -> peak at m=3 (-52)
        assertEquals(2, peaks[0].first.m)
        assertEquals(-60f, peaks[0].second, 0f)
        assertEquals(3, peaks[1].first.m)
        assertEquals(-75f, peaks[1].second, 0f)
    }

    @Test
    fun radioMapApPeaksIgnoresOutdoorAndExcludedPoints() {
        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi")
        val json = packedWifiJson(
            sessions = listOf("s0"),
            bssids = listOf("ap1", "ap_out_only"),
            fields = fields,
            pointsJson =
                "[0,1,1,0,1,0.0,0.0,1,10,0,1,[0,1],[-35,-40]]," + // outdoor strongest
                "[0,2,2,0,1,10.0,0.0,1,20,0,0,[0],[-55]]," +      // indoor strongest
                "[0,3,3,0,1,20.0,0.0,1,30,0,0,[0],[-68]]",        // indoor runner-up
        )
        val map = RadioMap().apply { loadPacked(json) }

        val peaks = map.apPeaks(mapOf("ap1" to -50f, "ap_out_only" to -45f))
        assertEquals(1, peaks.size)
        assertEquals(2, peaks[0].first.m)

        val peaksExcluded = map.apPeaks(mapOf("ap1" to -50f)) { it.m == 2 }
        assertEquals(1, peaksExcluded.size)
        assertEquals(3, peaksExcluded[0].first.m)

        val peaksAllIndoorExcluded = map.apPeaks(mapOf("ap1" to -50f)) { it.m == 2 || it.m == 3 }
        assertTrue(peaksAllIndoorExcluded.isEmpty())
    }

    @Test
    fun radioMapApPeaksMergesVirtualApsWithinThreeMetersOnSameFloorOnly() {
        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi")
        val json = packedWifiJson(
            sessions = listOf("s0"),
            bssids = listOf("ap1", "ap2_near", "ap3_edge", "ap4_floor2"),
            fields = fields,
            pointsJson =
                "[0,1,1,0,1,10.0,10.0,1,10,0,0,[0],[-50]]," +    // ap1 peak
                "[0,2,2,0,1,12.99,10.0,1,20,0,0,[1],[-50]]," +   // 2.99 m away on floor 1 -> merged
                "[0,3,3,0,1,13.0,10.0,1,30,0,0,[2],[-50]]," +    // exactly 3.0 m away on floor 1 -> kept
                "[0,4,4,0,2,10.0,10.0,1,40,0,0,[3],[-50]]",      // 0.0 m away on floor 2 -> kept
        )
        val map = RadioMap().apply { loadPacked(json) }

        val peaks = map.apPeaks(
            mapOf(
                "ap1" to -50f,
                "ap2_near" to -55f,
                "ap3_edge" to -58f,
                "ap4_floor2" to -60f,
            )
        )
        assertEquals(listOf(1, 3, 4), peaks.map { it.first.m })
        assertEquals(listOf(-50f, -58f, -60f), peaks.map { it.second })
    }

    @Test
    fun radioMapApPeaksRespectsKLimit() {
        val fields = listOf("session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi")
        val bssids = (0 until 8).map { "ap$it" }
        val points = (0 until 8).joinToString(",") { i ->
            "[0,${i + 1},${i + 1},0,1,${i * 10.0},0.0,1,${i * 10},0,0,[$i],[-50]]"
        }
        val map = RadioMap().apply { loadPacked(packedWifiJson(listOf("s0"), bssids, fields, points)) }
        val scan = (0 until 8).associate { i -> "ap$i" to (-45f - i) } // ap0 strongest .. ap7 weakest

        // Default k = 6
        val defaultPeaks = map.apPeaks(scan)
        assertEquals(6, defaultPeaks.size)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), defaultPeaks.map { it.first.m })

        // Explicit k = 3
        val top3 = map.apPeaks(scan, k = 3)
        assertEquals(3, top3.size)
        assertEquals(listOf(1, 2, 3), top3.map { it.first.m })

        // k = 0
        assertTrue(map.apPeaks(scan, k = 0).isEmpty())
    }

    // -------------------------------------------------------------------------
    // RadioMap.expectedApCount
    // -------------------------------------------------------------------------

    @Test
    fun radioMapExpectedApCountReturnsMinusOneBelowThreeAndMedianAtThreeOrMore() {
        val map = RadioMap()
        val mkPoint = { m: Int, floor: Int, x: Double, y: Double, apCount: Int ->
            fpPoint(
                m = m,
                floor = floor,
                x = x,
                y = y,
                ids = IntArray(apCount) { it },
                rssi = FloatArray(apCount) { -65f },
            )
        }

        // Empty map
        assertEquals(-1, map.expectedApCount(1, 0.0, 0.0))

        // Points on another floor and outside default 12.0 m radius must be ignored
        map.points.add(mkPoint(1, 2, 0.0, 0.0, 20))
        map.points.add(mkPoint(2, 2, 1.0, 0.0, 22))
        map.points.add(mkPoint(3, 2, 2.0, 0.0, 24))
        map.points.add(mkPoint(4, 1, 12.01, 0.0, 30))

        // Only 2 qualifying points on floor 1 within radius -> still -1
        map.points.add(mkPoint(5, 1, 0.0, 0.0, 14))
        map.points.add(mkPoint(6, 1, 6.0, 0.0, 4))
        assertEquals(-1, map.expectedApCount(1, 0.0, 0.0))

        // 3rd point right on exact 12.0 m boundary -> sorted [4, 8, 14] -> median 8
        map.points.add(mkPoint(7, 1, 0.0, 12.0, 8))
        assertEquals(8, map.expectedApCount(1, 0.0, 0.0))

        // 4th point -> sorted [4, 8, 14, 20] -> l[4 / 2] = l[2] = 14
        map.points.add(mkPoint(8, 1, 3.0, 4.0, 20))
        assertEquals(14, map.expectedApCount(1, 0.0, 0.0))

        // Smaller custom radius excludes points beyond 5.0 m -> only 2 points (0,0) and (3,4) -> -1
        assertEquals(-1, map.expectedApCount(1, 0.0, 0.0, r = 5.0))
        // Radius 6.0 m includes (0,0), (3,4), (6,0) -> [4, 14, 20] -> median 14
        assertEquals(14, map.expectedApCount(1, 0.0, 0.0, r = 6.0))
    }

    // -------------------------------------------------------------------------
    // WifiKnn
    // -------------------------------------------------------------------------

    @Test
    fun wifiKnnIgnoresWeakAndEmptyMatchesWhileAcceptingBoundary() {
        val knn = WifiKnn()
        assertNull(knn.est)

        // Empty match and weak match (< 0.05f) keep null estimate
        assertNull(knn.update(Match(emptyList(), 0f, 0f, 0)))
        val weak = fpPoint(m = 1, floor = 1, x = 50.0, y = 50.0, raw = 0.0499f)
        assertNull(knn.update(Match(listOf(weak), 0.0499f, 0f, 1)))
        assertNull(knn.est)

        // Exact 0.05f boundary is accepted
        val atBoundary = fpPoint(m = 2, floor = 1, x = 10.0, y = 20.0, raw = 0.05f)
        val first = knn.update(Match(listOf(atBoundary), 0.05f, 0f, 1))
        assertNotNull(first)
        assertEquals(1, first!!.floor)
        assertEquals(10.0, first.x, 1e-9)
        assertEquals(20.0, first.y, 1e-9)
        assertEquals(1.5, first.radius, 1e-9) // single point spread 0 -> clamped to 1.5
        assertEquals(0.05f, first.best, 0f)

        // Subsequent empty or weak match preserves exact previous PosEst
        val weakFar = fpPoint(m = 3, floor = 3, x = 200.0, y = 300.0, raw = 0.049f)
        assertSame(first, knn.update(Match(emptyList(), 0f, 0f, 0)))
        assertSame(first, knn.update(Match(listOf(weakFar), 0.049f, 0f, 1)))
        assertSame(first, knn.est)
    }

    @Test
    fun wifiKnnWeightsTopFiveOnBestFloorByFourthPower() {
        val knn = WifiKnn()
        val p1 = fpPoint(m = 1, floor = 1, x = 0.0, y = 0.0, raw = 0.8f)
        val pOtherFloor = fpPoint(m = 99, floor = 2, x = 999.0, y = 999.0, raw = 0.7f)
        val p2 = fpPoint(m = 2, floor = 1, x = 10.0, y = 0.0, raw = 0.4f)
        val p3 = fpPoint(m = 3, floor = 1, x = 0.0, y = 10.0, raw = 0.4f)
        val p4 = fpPoint(m = 4, floor = 1, x = 10.0, y = 10.0, raw = 0.2f)
        val p5 = fpPoint(m = 5, floor = 1, x = 5.0, y = 5.0, raw = 0.2f)
        val p6Ignored = fpPoint(m = 6, floor = 1, x = 1000.0, y = 1000.0, raw = 0.2f)

        val est = knn.update(Match(listOf(p1, pOtherFloor, p2, p3, p4, p5, p6Ignored), 0.8f, 0f, 5))!!

        val used = listOf(p1, p2, p3, p4, p5)
        val ws = used.sumOf { it.raw.toDouble().pow(4) }
        val ex = used.sumOf { it.raw.toDouble().pow(4) * it.x } / ws
        val ey = used.sumOf { it.raw.toDouble().pow(4) * it.y } / ws
        val er = sqrt(used.sumOf { it.raw.toDouble().pow(4) * ((it.x - ex).pow(2) + (it.y - ey).pow(2)) } / ws)

        assertEquals(1, est.floor)
        assertEquals(ex, est.x, 1e-9)
        assertEquals(ey, est.y, 1e-9)
        assertEquals(er, est.radius, 1e-9)
        assertTrue(est.radius > 1.5)
        assertEquals(0.8f, est.best, 0f)
    }

    @Test
    fun wifiKnnAppliesSixtyPercentExponentialSmoothingOnSameFloor() {
        val knn = WifiKnn()
        val s1 = knn.update(Match(listOf(fpPoint(m = 1, floor = 2, x = 10.0, y = 20.0, raw = 0.7f)), 0.7f, 0f, 3))!!
        assertEquals(10.0, s1.x, 1e-9)
        assertEquals(20.0, s1.y, 1e-9)

        // Second scan on same floor: prev + (new - prev) * 0.6
        val s2 = knn.update(Match(listOf(fpPoint(m = 2, floor = 2, x = 20.0, y = 40.0, raw = 0.6f)), 0.6f, 0f, 3))!!
        assertEquals(2, s2.floor)
        assertEquals(16.0, s2.x, 1e-9) // 10 + 10 * 0.6
        assertEquals(32.0, s2.y, 1e-9) // 20 + 20 * 0.6

        // Third scan on same floor
        val s3 = knn.update(Match(listOf(fpPoint(m = 3, floor = 2, x = 26.0, y = 32.0, raw = 0.8f)), 0.8f, 0f, 3))!!
        assertEquals(2, s3.floor)
        assertEquals(22.0, s3.x, 1e-9) // 16 + 10 * 0.6
        assertEquals(32.0, s3.y, 1e-9)
    }

    @Test
    fun wifiKnnEnforcesTwoConsecutiveScanFloorHysteresis() {
        val knn = WifiKnn()
        // Initial fix on floor 1
        val init = knn.update(Match(listOf(fpPoint(m = 1, floor = 1, x = 10.0, y = 20.0, raw = 0.8f)), 0.8f, 0f, 4))!!
        assertEquals(1, init.floor)

        // 1) Single spoofed jump to floor 2 -> rejected, holds floor 1 & previous coords
        val spoof1 = knn.update(Match(listOf(fpPoint(m = 2, floor = 2, x = 90.0, y = 95.0, raw = 0.9f)), 0.9f, 0f, 4))!!
        assertEquals(1, spoof1.floor)
        assertEquals(10.0, spoof1.x, 1e-9)
        assertEquals(20.0, spoof1.y, 1e-9)

        // 2) Return to floor 1 clears pendingFloor
        val backOn1 = knn.update(Match(listOf(fpPoint(m = 1, floor = 1, x = 10.0, y = 20.0, raw = 0.8f)), 0.8f, 0f, 4))!!
        assertEquals(1, backOn1.floor)

        // 3) Another single spoof to floor 2 must still be rejected (non-consecutive)
        val spoof2 = knn.update(Match(listOf(fpPoint(m = 2, floor = 2, x = 90.0, y = 95.0, raw = 0.9f)), 0.9f, 0f, 4))!!
        assertEquals(1, spoof2.floor)
        assertEquals(10.0, spoof2.x, 1e-9)
        assertEquals(20.0, spoof2.y, 1e-9)

        // 4) Switching spoof target to floor 3 resets pendingFloor to 3 and still rejects
        val spoofFloor3First = knn.update(Match(listOf(fpPoint(m = 3, floor = 3, x = 50.0, y = 60.0, raw = 0.85f)), 0.85f, 0f, 4))!!
        assertEquals(1, spoofFloor3First.floor)
        assertEquals(10.0, spoofFloor3First.x, 1e-9)
        assertEquals(20.0, spoofFloor3First.y, 1e-9)

        // 5) Second consecutive scan on floor 3 switches floor directly to new coordinates
        val confirmedFloor3 = knn.update(Match(listOf(fpPoint(m = 4, floor = 3, x = 52.0, y = 64.0, raw = 0.85f)), 0.85f, 0f, 4))!!
        assertEquals(3, confirmedFloor3.floor)
        assertEquals(52.0, confirmedFloor3.x, 1e-9)
        assertEquals(64.0, confirmedFloor3.y, 1e-9)
    }

    @Test
    fun wifiKnnResetClearsEstimateAndPendingFloorState() {
        val knn = WifiKnn()
        knn.update(Match(listOf(fpPoint(m = 1, floor = 1, x = 10.0, y = 20.0, raw = 0.8f)), 0.8f, 0f, 3))
        // Arm pendingFloor = 2
        knn.update(Match(listOf(fpPoint(m = 2, floor = 2, x = 80.0, y = 80.0, raw = 0.8f)), 0.8f, 0f, 3))
        assertEquals(1, knn.est!!.floor)

        knn.reset()
        assertNull(knn.est)

        // Fresh scan on floor 2 sets coordinates directly without 60% blend from pre-reset position
        val fresh = knn.update(Match(listOf(fpPoint(m = 3, floor = 2, x = 40.0, y = 50.0, raw = 0.7f)), 0.7f, 0f, 3))!!
        assertEquals(2, fresh.floor)
        assertEquals(40.0, fresh.x, 1e-9)
        assertEquals(50.0, fresh.y, 1e-9)

        // Hysteresis still active after reset: single jump back to floor 1 is rejected
        val singleJump = knn.update(Match(listOf(fpPoint(m = 4, floor = 1, x = 0.0, y = 0.0, raw = 0.9f)), 0.9f, 0f, 3))!!
        assertEquals(2, singleJump.floor)
        assertEquals(40.0, singleJump.x, 1e-9)
        assertEquals(50.0, singleJump.y, 1e-9)
    }

    // -------------------------------------------------------------------------
    // CellPoint & CellMap
    // -------------------------------------------------------------------------

    @Test
    fun cellMapLoadPackedHandlesPermutedFieldsAndOptionalOutdoor() {
        val fieldsNoOutdoor = listOf("dbm", "y", "cell_idx", "x", "floor", "t_ms", "src")
        val pack1 = packedCellJson(
            keys = listOf("L:2850:277", "L:2850:26"),
            fields = fieldsNoOutdoor,
            pointsJson = "[[-85,-95],239.5,[0,1],117.25,2,18537309,\"mark\"]",
        )
        val fieldsWithOutdoor = listOf("src", "floor", "x", "y", "t_ms", "outdoor", "cell_idx", "dbm")
        val pack2 = packedCellJson(
            keys = listOf("L:2850:26", "G:650:0"),
            fields = fieldsWithOutdoor,
            pointsJson = "[\"wifi\",1,172.0,114.5,51234759,1,[0,1],[-90,-110]]",
        )

        val map = CellMap()
        map.loadPacked(pack1)
        map.loadPacked(pack2)

        assertEquals(2, map.points.size)
        assertEquals(3, map.dict.size) // L:2850:26 shared across packs

        val p0 = map.points[0]
        assertEquals("mark", p0.src)
        assertEquals(2, p0.floor)
        assertEquals(117.25, p0.x, 0.0)
        assertEquals(239.5, p0.y, 0.0)
        assertFalse(p0.outdoor)
        assertEquals(18537309L, p0.tMs)
        assertEquals(0f, p0.raw, 0f)
        assertEquals(-85f, p0.cells[map.dict.find("L:2850:277")]!!, 0f)
        assertEquals(-95f, p0.cells[map.dict.find("L:2850:26")]!!, 0f)

        val p1 = map.points[1]
        assertEquals("wifi", p1.src)
        assertEquals(1, p1.floor)
        assertTrue(p1.outdoor)
        assertEquals(51234759L, p1.tMs)
        assertEquals(-90f, p1.cells[map.dict.find("L:2850:26")]!!, 0f)
        assertEquals(-110f, p1.cells[map.dict.find("G:650:0")]!!, 0f)
    }

    @Test
    fun cellMapAddJsonlMarkOverridesNonMarkAndSkipsMalformedLines() {
        val map = CellMap()
        val jsonl = listOf(
            "",
            "   ",
            "{malformed json",
            "[1,2,3]",
            "\"not an object\"",
            "null",
            // Key 14:1000000000 -> wifi first, then mark -> mark must override wifi
            """{"p":14,"t":1000000000,"src":"wifi","f":1,"x":1.0,"y":1.0,"c":{"L:1:1":-90}}""",
            """{"p":14,"t":1000000000,"src":"mark","f":1,"x":2.0,"y":2.0,"c":{"L:1:1":-85}}""",
            // Key 14:2000000000 -> mark first, then wifi -> mark must be preserved (wifi cannot downgrade)
            """{"p":14,"t":2000000000,"src":"mark","f":2,"x":10.0,"y":10.0,"c":{"L:1:2":-80}}""",
            """{"p":14,"t":2000000000,"src":"wifi","f":2,"x":99.0,"y":99.0,"c":{"L:1:2":-110}}""",
            // Key 15:2000000000 -> wifi then wifi -> later wifi wins
            """{"p":15,"t":2000000000,"src":"wifi","f":1,"x":5.0,"y":5.0,"c":{"L:1:3":-95}}""",
            """{"p":15,"t":2000000000,"src":"wifi","f":1,"x":6.0,"y":6.0,"c":{"L:1:3":-92}}""",
            // Key 16:3000000000 -> mark then mark -> later mark wins
            """{"p":16,"t":3000000000,"src":"mark","f":3,"x":7.0,"y":7.0,"c":{"L:1:4":-88}}""",
            """{"p":16,"t":3000000000,"src":"mark","f":3,"x":8.0,"y":8.0,"c":{"L:1:4":-84}}""",
        ).joinToString("\n")

        map.addJsonl(jsonl)

        assertEquals(4, map.points.size)

        val p0 = map.points[0]
        assertEquals("mark", p0.src)
        assertEquals(2.0, p0.x, 0.0)
        assertEquals(1_000L, p0.tMs)
        assertFalse(p0.outdoor)

        val p1 = map.points[1]
        assertEquals("mark", p1.src)
        assertEquals(10.0, p1.x, 0.0)
        assertEquals(2_000L, p1.tMs)

        val p2 = map.points[2]
        assertEquals("wifi", p2.src)
        assertEquals(6.0, p2.x, 0.0)

        val p3 = map.points[3]
        assertEquals("mark", p3.src)
        assertEquals(8.0, p3.x, 0.0)
        assertEquals(3_000L, p3.tMs)
    }

    @Test
    fun cellMapMatchAppliesNonMarkPenaltyClampsDistancesAndHonorsExclude() {
        val fields = listOf("src", "floor", "x", "y", "t_ms", "cell_idx", "dbm")
        val json = packedCellJson(
            keys = listOf("L:1:10", "L:1:20"),
            fields = fields,
            pointsJson =
                "[\"wifi\",1,10.0,10.0,100,[0],[-90]]," +
                "[\"mark\",1,20.0,20.0,200,[0],[-90]]," +
                "[\"other\",1,30.0,30.0,300,[0],[-90]]",
        )
        val map = CellMap().apply { loadPacked(json) }

        // Exact match: mark gets 1.0, wifi and any non-mark src get 0.8 penalty
        val exact = map.match(mapOf("L:1:10" to -90f))
        assertEquals(3, exact.size)
        assertEquals("mark", exact[0].src)
        assertEquals(1.0f, exact[0].raw, 1e-6f)
        assertEquals(0.8f, exact[1].raw, 1e-6f)
        assertEquals(0.8f, exact[2].raw, 1e-6f)

        // Shared cell diff 5 dB -> exp(-5/5) = exp(-1) (mark) vs 0.8 * exp(-1) (non-mark)
        val diff5 = map.match(mapOf("L:1:10" to -95f))
        assertEquals(exp(-1f), diff5[0].raw, 1e-5f)
        assertEquals(0.8f * exp(-1f), diff5[1].raw, 1e-5f)

        // Shared cell diff 35 dB -> capped at 20 dB -> exp(-20/5) = exp(-4)
        val diff35 = map.match(mapOf("L:1:10" to -55f))
        assertEquals(exp(-4f), diff35[0].raw, 1e-5f)
        assertEquals(0.8f * exp(-4f), diff35[1].raw, 1e-5f)

        // Missing strong cell (-80 -> clamp(45, 3, 20) = 20) vs missing very weak cell (-130 -> clamp(-5, 3, 20) = 3)
        // Capture scalar raw before calling match() again since CellMap.match() mutates CellPoint.raw in place.
        val missingStrongRaw = map.match(mapOf("L:1:10" to -90f, "L:1:20" to -80f))[0].raw
        val missingWeakRaw = map.match(mapOf("L:1:10" to -90f, "L:1:20" to -130f))[0].raw
        assertEquals(exp(-10f / 5f), missingStrongRaw, 1e-5f)
        assertEquals(exp(-1.5f / 5f), missingWeakRaw, 1e-5f)
        assertTrue(missingWeakRaw > missingStrongRaw)

        // exclude predicate omits matching points
        val filtered = map.match(mapOf("L:1:10" to -90f)) { it.src == "mark" }
        assertEquals(2, filtered.size)
        assertTrue(filtered.none { it.src == "mark" })
    }

    @Test
    fun cellMapMatchHandlesEmptyMapsAndEmptyQueriesSafely() {
        val emptyMap = CellMap()
        assertTrue(emptyMap.match(mapOf("L:1:1" to -90f)).isEmpty())
        assertTrue(emptyMap.match(emptyMap()).isEmpty())
        // Early return on empty map does not mutate dict
        assertEquals(0, emptyMap.dict.size)

        val map = CellMap()
        map.addJsonl("""{"p":1,"t":1000000,"src":"mark","f":1,"x":0.0,"y":0.0,"c":{"L:1:1":-90}}""")

        assertTrue(map.match(emptyMap()).isEmpty())
        assertTrue(map.match(mapOf("L:1:1" to -90f)) { true }.isEmpty())

        // Completely disjoint unknown cell returns finite score in (0, 1]
        val unknown = map.match(mapOf("L:9:99" to -80f))
        assertEquals(1, unknown.size)
        assertFalse(unknown[0].raw.isNaN())
        assertTrue(unknown[0].raw > 0f && unknown[0].raw <= 1f)
    }

    // -------------------------------------------------------------------------
    // Empirical Characterization Tests (v1.15.2 untouched engine)
    // -------------------------------------------------------------------------

    @Test
    fun wifiKnnPendingFloorZeroSentinelBypassesHysteresisForFloorZero() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Radio.kt:192-193,208-211 uses pendingFloor = 0
        // as the "no pending floor" sentinel, so a single scan on floor 0 satisfies pendingFloor == fl
        // (0 == 0) and switches immediately without 2-consecutive-scan hysteresis.
        val knn = WifiKnn()
        val init = knn.update(Match(listOf(fpPoint(m = 1, floor = 1, x = 10.0, y = 20.0, raw = 0.8f)), 0.8f, 0f, 3))!!
        assertEquals(1, init.floor)

        val singleJumpToZero = knn.update(Match(listOf(fpPoint(m = 2, floor = 0, x = 80.0, y = 90.0, raw = 0.8f)), 0.8f, 0f, 3))!!
        assertEquals(0, singleJumpToZero.floor)
        assertEquals(80.0, singleJumpToZero.x, 1e-9)
        assertEquals(90.0, singleJumpToZero.y, 1e-9)
    }

    @Test
    fun radioMapDistLowerBoundMakesWifiKnnWeakMatchThresholdUnreachable() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Radio.kt:130-141,150,197 caps every dist() term
        // at 25f (and returns 25f when n == 0), so RadioMap.match() always yields raw >= exp(-25f/9f)
        // (~0.06218f) > WifiKnn's 0.05f weak-match cutoff; even foreign/empty scans update WifiKnn.
        val map = singlePointWifiMap(mapOf("ap1" to -55f, "ap2" to -60f), m = 1, floor = 2, x = 33.0, y = 44.0)

        val foreignMatch = map.match(mapOf("foreign_1" to -40f, "foreign_2" to -45f))
        assertEquals(exp(-25f / 9f), foreignMatch.ranked[0].raw, 1e-5f)
        assertTrue(foreignMatch.ranked[0].raw > 0.05f)

        val emptyMatch = map.match(emptyMap())
        assertEquals(exp(-25f / 9f), emptyMatch.ranked[0].raw, 1e-5f)
        assertTrue(emptyMatch.ranked[0].raw > 0.05f)

        val knn = WifiKnn()
        val est = knn.update(foreignMatch)
        assertNotNull(est)
        assertEquals(2, est!!.floor)
        assertEquals(33.0, est.x, 1e-9)
        assertEquals(44.0, est.y, 1e-9)
    }

    @Test
    fun radioMapDistSkipsSubMinus88QueryApPresentInFingerprintTop() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Radio.kt:132-139 excludes < -88f APs from s.top
        // and skips p.top entries whenever !s.dense[k].isNaN(), so querying a strong fingerprint AP (-55)
        // at -95 dBm incurs zero penalty and produces dist = 0f (raw = 1f).
        val map = singlePointWifiMap(mapOf("ap1" to -60f, "ap2" to -55f))
        val spoofed = map.match(mapOf("ap1" to -60f, "ap2" to -95f))
        assertEquals(1f, spoofed.bestIndoor, 1e-6f)
    }

    @Test
    fun radioMapAddSessionAndCellMapAddJsonlThrowOutsideRunCatchingOnEmptyJsonObject() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Radio.kt:117-124 and 251-255 wrap only
        // Json.parse(line).obj() in runCatching; a valid JSON object missing required fields ("{}")
        // throws NullPointerException outside runCatching and aborts the entire session/JSONL load.
        val radioMap = RadioMap()
        val marks = """{"marks":[{"id":1,"t_ns":1000000000,"part":0}]}"""
        val fpJsonl = "{}\n{\"m\":1,\"f\":1,\"x\":1.0,\"y\":2.0,\"ap\":{\"aa:01\":-60}}"
        var radioThrew: Throwable? = null
        try {
            radioMap.addSession("badObj", marks, fpJsonl) { _, _, _ -> false }
        } catch (e: NullPointerException) {
            radioThrew = e
        }
        assertNotNull(radioThrew)
        assertTrue(radioMap.points.isEmpty())

        val cellMap = CellMap()
        val cellJsonl = "{}\n{\"p\":1,\"t\":1000000,\"src\":\"mark\",\"f\":1,\"x\":0.0,\"y\":0.0,\"c\":{\"L:1:1\":-90}}"
        var cellThrew: Throwable? = null
        try {
            cellMap.addJsonl(cellJsonl)
        } catch (e: NullPointerException) {
            cellThrew = e
        }
        assertNotNull(cellThrew)
        assertTrue(cellMap.points.isEmpty())
    }

    @Test
    fun radioMapAndCellMapMatchGrowKeyDictOnUnknownQueryKeys() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Radio.kt:48,145,270 call dict.id() for every
        // query key in RadioMap.match() and CellMap.match(), permanently growing KeyDict on unknown keys.
        val radioMap = singlePointWifiMap(mapOf("known_ap" to -60f))
        assertEquals(1, radioMap.dict.size)
        radioMap.match(mapOf("spoof_1" to -50f, "spoof_2" to -55f))
        assertEquals(3, radioMap.dict.size)
        assertTrue(radioMap.dict.find("spoof_1") >= 0)
        assertTrue(radioMap.dict.find("spoof_2") >= 0)
        assertEquals(0, radioMap.knownCount(mapOf("spoof_1" to -50f, "spoof_2" to -55f)))

        val cellMap = CellMap()
        cellMap.addJsonl("""{"p":1,"t":1000000,"src":"mark","f":1,"x":0.0,"y":0.0,"c":{"L:1:1":-90}}""")
        assertEquals(1, cellMap.dict.size)
        cellMap.match(mapOf("L:9:991" to -80f, "L:9:992" to -85f))
        assertEquals(3, cellMap.dict.size)
        assertTrue(cellMap.dict.find("L:9:991") >= 0)
        assertTrue(cellMap.dict.find("L:9:992") >= 0)
    }

    @Test
    fun cellMapMatchLeavesStaleRawOnExcludedPoints() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Radio.kt:273 omits resetting p.raw = 0f on
        // excluded CellPoints (unlike RadioMap.match at Radio.kt:149), leaving stale raw scores.
        val map = CellMap()
        map.addJsonl(
            listOf(
                """{"p":1,"t":1000000,"src":"mark","f":1,"x":0.0,"y":0.0,"c":{"L:1:1":-90}}""",
                """{"p":2,"t":2000000,"src":"wifi","f":1,"x":5.0,"y":0.0,"c":{"L:1:1":-90}}""",
            ).joinToString("\n")
        )
        val markPt = map.points[0]
        val first = map.match(mapOf("L:1:1" to -90f))
        assertEquals(2, first.size)
        assertEquals(1.0f, markPt.raw, 1e-6f)

        val second = map.match(mapOf("L:1:1" to -90f)) { it === markPt }
        assertEquals(1, second.size)
        assertEquals("wifi", second[0].src)
        assertEquals(1.0f, markPt.raw, 1e-6f)
    }

    @Test
    fun radioMapAddSessionKeepsDuplicateIdsWhenNormalizedBssidsCollide() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Radio.kt:120 normalizes each BSSID entry
        // independently without deduplicating collisions after NUL-stripping and lowercasing.
        val map = RadioMap()
        val marks = """{"marks":[{"id":1,"t_ns":1000000000,"part":0}]}"""
        val fpJsonl = """{"m":1,"f":1,"x":0.0,"y":0.0,"ap":{"AA:BB:CC:DD:EE:FF":-55,"aa:bb:cc:dd:ee:ff":-75}}"""

        assertEquals(1, map.addSession("collide", marks, fpJsonl) { _, _, _ -> false })
        assertEquals(1, map.dict.size)
        val pt = map.points.single()
        val id = map.dict.find("aa:bb:cc:dd:ee:ff")
        assertEquals(2, pt.nAp)
        assertArrayEquals(intArrayOf(id, id), pt.ids)
    }
}
