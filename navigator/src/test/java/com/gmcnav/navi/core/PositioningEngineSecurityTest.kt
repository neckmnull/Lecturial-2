package com.gmcnav.navi.core

import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit & anti-spoofing security tests for the indoor positioning core
 * ([Orientation], [BaroDetector], [ParticleFilter], [PositionEngine],
 * [StepDetector], [ScanScheduler], [Vertical], [WalkAxis]).
 */
class PositioningEngineSecurityTest {

    // ------------------------------------------------------------------ in-memory synthetic building & radio fixtures

    private fun shortArrayToLeBytes(grid: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(grid.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.asShortBuffer().put(grid)
        return buf.array()
    }

    /**
     * Compact 2-floor 60x60 synthetic building (res = 1.0 m, x0 = 0, y1 = 60):
     * - Outer border walls on r=0, r=59, c=0, c=59.
     * - Solid 2 m vertical wall divider on c in 29..30 (x in [29, 31)), with a doorway on r in 52..55.
     * - Stair connector (id 101) at (10.5, 10.5) and Lift connector (id 102) at (48.5, 10.5)
     *   linking floor 1 (elev 0.0 m) and floor 2 (elev 5.1 m).
     */
    private fun buildSyntheticBuilding(): Building {
        val cols = 60
        val rows = 60
        val grid1 = ShortArray(rows * cols)
        val grid2 = ShortArray(rows * cols)
        for (r in 1 until rows - 1) {
            for (c in 1 until cols - 1) {
                val isWall = (c == 29 || c == 30) && r !in 52..55
                if (!isWall) {
                    val west = c <= 30
                    grid1[r * cols + c] = if (west) 1 else 2
                    grid2[r * cols + c] = if (west) 3 else 4
                }
            }
        }
        val placesJson = """
            {
              "title": "Synthetic Test Building",
              "grid": {"x0": 0.0, "y1": 60.0, "res": 1.0, "cols": 60, "rows": 60},
              "center": [30.0, 30.0],
              "floors": [
                {"n": 1, "elev": 0.0, "name": "1 этаж"},
                {"n": 2, "elev": 5.1, "name": "2 этаж"}
              ],
              "rooms": [
                {"id": 1, "floor": 1, "nums": ["101"], "names": ["West Wing 1"], "func": ["corridor"], "zone": null, "area": 1500.0, "pole": [15.5, 30.5]},
                {"id": 2, "floor": 1, "nums": ["102"], "names": ["East Wing 1"], "func": ["corridor"], "zone": null, "area": 1500.0, "pole": [45.5, 30.5]},
                {"id": 3, "floor": 2, "nums": ["201"], "names": ["West Wing 2"], "func": ["corridor"], "zone": null, "area": 1500.0, "pole": [15.5, 30.5]},
                {"id": 4, "floor": 2, "nums": ["202"], "names": ["East Wing 2"], "func": ["corridor"], "zone": null, "area": 1500.0, "pole": [45.5, 30.5]}
              ],
              "doors": [],
              "conn": [
                {"id": 101, "kind": "stair", "name": "Stair 1", "floors": [1, 2], "pos": {"1": [10.5, 10.5, 49, 10], "2": [10.5, 10.5, 49, 10]}},
                {"id": 102, "kind": "lift", "name": "Lift 1 (1000 кг)", "floors": [1, 2], "pos": {"1": [48.5, 10.5, 49, 48], "2": [48.5, 10.5, 49, 48]}}
              ]
            }
        """.trimIndent()
        val nav1 = shortArrayToLeBytes(grid1)
        val nav2 = shortArrayToLeBytes(grid2)
        val src = AssetSource { path ->
            when (path) {
                "map/places.json" -> ByteArrayInputStream(placesJson.toByteArray(Charsets.UTF_8))
                "map/nav1.u16" -> ByteArrayInputStream(nav1)
                "map/nav2.u16" -> ByteArrayInputStream(nav2)
                else -> throw FileNotFoundException(path)
            }
        }
        return Building(src)
    }

    /**
     * Compact 3-floor synthetic building with two chained stair connectors at (10.5, 10.5):
     * Stair 201 links floors 1 <-> 2, Stair 202 links floors 2 <-> 3.
     * [stair23First] controls declaration order in places.json.
     */
    private fun buildSynthetic3FloorBuilding(stair23First: Boolean = true): Building {
        val cols = 40
        val rows = 40
        val grid = ShortArray(rows * cols)
        for (r in 1 until rows - 1) {
            for (c in 1 until cols - 1) {
                grid[r * cols + c] = 1
            }
        }
        val stair12 = """{"id": 201, "kind": "stair", "name": "Stair 1-2", "floors": [1, 2], "pos": {"1": [10.5, 10.5, 29, 10], "2": [10.5, 10.5, 29, 10]}}"""
        val stair23 = """{"id": 202, "kind": "stair", "name": "Stair 2-3", "floors": [2, 3], "pos": {"2": [10.5, 10.5, 29, 10], "3": [10.5, 10.5, 29, 10]}}"""
        val connArray = if (stair23First) "$stair23,\n                $stair12" else "$stair12,\n                $stair23"
        val placesJson = """
            {
              "title": "Synthetic 3-Floor Building",
              "grid": {"x0": 0.0, "y1": 40.0, "res": 1.0, "cols": 40, "rows": 40},
              "center": [20.0, 20.0],
              "floors": [
                {"n": 1, "elev": 0.0, "name": "1 этаж"},
                {"n": 2, "elev": 5.1, "name": "2 этаж"},
                {"n": 3, "elev": 10.2, "name": "3 этаж"}
              ],
              "rooms": [
                {"id": 1, "floor": 1, "nums": ["101"], "names": ["Hall 1"], "func": ["hall"], "zone": null, "area": 1200.0, "pole": [10.5, 10.5]},
                {"id": 2, "floor": 2, "nums": ["201"], "names": ["Hall 2"], "func": ["hall"], "zone": null, "area": 1200.0, "pole": [10.5, 10.5]},
                {"id": 3, "floor": 3, "nums": ["301"], "names": ["Hall 3"], "func": ["hall"], "zone": null, "area": 1200.0, "pole": [10.5, 10.5]}
              ],
              "doors": [],
              "conn": [
                $connArray
              ]
            }
        """.trimIndent()
        val nav = shortArrayToLeBytes(grid)
        val src = AssetSource { path ->
            when (path) {
                "map/places.json" -> ByteArrayInputStream(placesJson.toByteArray(Charsets.UTF_8))
                "map/nav1.u16", "map/nav2.u16", "map/nav3.u16" -> ByteArrayInputStream(nav)
                else -> throw FileNotFoundException(path)
            }
        }
        return Building(src)
    }

    private fun zoneABssidsStrong(): List<String> = (0 until 8).map { "aa:11:00:00:00:%02x".format(it) }
    private fun zoneABssidsWeak(): List<String> = (8 until 28).map { "aa:11:00:00:00:%02x".format(it) }
    private fun zoneBBssids(): List<String> = (0 until 10).map { "bb:22:00:00:00:%02x".format(it) }
    private fun zoneCBssids(): List<String> = (0 until 3).map { "cc:33:00:00:00:%02x".format(it) }
    private fun zoneDBssids(): List<String> = (0 until 10).map { "dd:44:00:00:00:%02x".format(it) }
    private fun zoneOBssids(): List<String> = (0 until 10).map { "ee:55:00:00:00:%02x".format(it) }
    private fun zoneF2Bssids(): List<String> = (0 until 10).map { "ff:66:00:00:00:%02x".format(it) }
    private fun zoneSBssids(): List<String> = (0 until 10).map { "55:10:00:00:00:%02x".format(it) }

    private fun zoneAFullScan(): Map<String, Float> {
        val m = LinkedHashMap<String, Float>()
        for (b in zoneABssidsStrong()) m[b] = -60f
        for (b in zoneABssidsWeak()) m[b] = -90f
        return m
    }

    private fun zoneAStrongScan(count: Int = 8, rssi: Float = -60f): Map<String, Float> =
        zoneABssidsStrong().take(count).associateWith { rssi }

    private class FpSpec(
        val m: Int,
        val floor: Int,
        val x: Double,
        val y: Double,
        val outdoor: Int,
        val aps: Map<String, Float>,
    )

    private fun buildSyntheticRadioMap(): RadioMap {
        val bssids = ArrayList<String>()
        val idxOf = HashMap<String, Int>()
        fun reg(b: String): Int = idxOf.getOrPut(b) { bssids.add(b); bssids.size - 1 }

        val specs = listOf(
            // Zone A: 3 nearby fingerprints of 28 APs -> expectedApCount(1, 10.5, 45.5) == 28 (>= 20; 25% = 7.0)
            FpSpec(1, 1, 10.5, 45.5, 0, zoneAFullScan()),
            FpSpec(2, 1, 11.5, 45.5, 0, zoneAFullScan()),
            FpSpec(3, 1, 10.5, 46.5, 0, zoneAFullScan()),
            // Zone B: 42 m east of Zone A (outlier > 35 m)
            FpSpec(4, 1, 52.5, 45.5, 0, zoneBBssids().associateWith { -60f }),
            // Zone C: 3-AP indoor fingerprint (14 m from Zone A) for < 3 known AP rejection check
            FpSpec(5, 1, 24.5, 45.5, 0, zoneCBssids().associateWith { -60f }),
            // Zone D: 20 m south of Zone A along open corridor for displayed speed-limit check
            FpSpec(6, 1, 10.5, 25.5, 0, zoneDBssids().associateWith { -60f }),
            // Zone O: outdoor fingerprint (> 12 m from Zone A)
            FpSpec(7, 1, 45.5, 25.5, 1, zoneOBssids().associateWith { -60f }),
            // Zone F2: floor 2 fingerprint for floor-disagreement offerSample check
            FpSpec(8, 2, 25.5, 45.5, 0, zoneF2Bssids().associateWith { -60f }),
            // Zone S: floor 1 right at Stair 101 (10.5, 10.5)
            FpSpec(9, 1, 10.5, 10.5, 0, zoneSBssids().associateWith { -60f }),
        )
        for (s in specs) for (k in s.aps.keys) reg(k)

        val sb = StringBuilder()
        sb.append("""{"sessions":["s0"],"bssids":[""")
        sb.append(bssids.joinToString(",") { "\"$it\"" })
        sb.append("""],"fields":["session","m","owner","seg","floor","x","y","nScans","t_ms","part","outdoor","ap_idx","rssi"],"points":[""")
        sb.append(specs.joinToString(",") { s ->
            val entries = s.aps.entries.toList()
            val idxStr = entries.joinToString(",") { reg(it.key).toString() }
            val rssiStr = entries.joinToString(",") { it.value.toString() }
            "[0,${s.m},${s.m},0,${s.floor},${s.x},${s.y},5,1000,0,${s.outdoor},[$idxStr],[$rssiStr]]"
        })
        sb.append("]}")

        return RadioMap().apply { loadPacked(sb.toString()) }
    }

    /** Pumps a clean 2 Hz walking accelerometer wave until [eng.stepCount] reaches [targetSteps]. */
    private fun pumpSteps(eng: PositionEngine, targetSteps: Int, startNs: Long = 1_000_000_000L): Long {
        var t = startNs
        val dtNs = 20_000_000L // 50 Hz
        var i = 0
        while (eng.stepCount < targetSteps && i < 20_000) {
            val sec = i * 0.02
            val az = (9.81 + 3.0 * sin(2.0 * PI * 2.0 * sec)).toFloat()
            eng.onAccel(t, 0f, 0f, az)
            t += dtNs
            i++
        }
        assertEquals("Failed to pump exact step count", targetSteps, eng.stepCount)
        return t
    }

    // ------------------------------------------------------------------ 1. Orientation

    @Test
    fun orientationYawCoversAllQuadrantsUprightPoseAndAntipodalSymmetry() {
        // Flat rotation around +Z by theta => clockwise map yaw = -theta
        fun zQuat(cwHeadingRad: Double): DoubleArray {
            val theta = -cwHeadingRad
            return doubleArrayOf(0.0, 0.0, sin(theta / 2.0), cos(theta / 2.0))
        }

        // Cardinal directions
        assertEquals(0.0, Orientation.yaw(0.0, 0.0, 0.0, 1.0), 1e-9)
        val east = zQuat(PI / 2.0)
        assertEquals(PI / 2.0, Orientation.yaw(east[0], east[1], east[2], east[3]), 1e-9)
        val south = zQuat(PI)
        assertEquals(PI, abs(Orientation.yaw(south[0], south[1], south[2], south[3])), 1e-9)
        val west = zQuat(-PI / 2.0)
        assertEquals(-PI / 2.0, Orientation.yaw(west[0], west[1], west[2], west[3]), 1e-9)

        // All four diagonal quadrants
        for (deg in doubleArrayOf(45.0, 135.0, -135.0, -45.0)) {
            val rad = Math.toRadians(deg)
            val q = zQuat(rad)
            assertEquals("Quadrant $deg deg", rad, Orientation.yaw(q[0], q[1], q[2], q[3]), 1e-9)
            // Quaternion double-cover: q and -q represent the exact same rotation
            assertEquals("Antipodal $deg deg", rad, Orientation.yaw(-q[0], -q[1], -q[2], -q[3]), 1e-9)
        }

        // Phone held upright (+90 deg pitch around X): back camera (-Z) points North => yaw == 0
        val s = sqrt(0.5)
        assertEquals(0.0, Orientation.yaw(s, 0.0, 0.0, s), 1e-9)
    }

    @Test
    fun orientationWrapNormalizesBoundariesAndFullCircles() {
        assertEquals(0.0, Orientation.wrap(0.0), 1e-12)
        assertEquals(PI, Orientation.wrap(PI), 1e-12)
        // Interval is (-PI, PI], so -PI wraps to +PI
        assertEquals(PI, Orientation.wrap(-PI), 1e-12)
        assertEquals(-PI + 0.1, Orientation.wrap(PI + 0.1), 1e-12)
        assertEquals(PI - 0.1, Orientation.wrap(-PI - 0.1), 1e-12)
        // Full circles
        assertEquals(0.0, Orientation.wrap(2.0 * PI), 1e-12)
        assertEquals(0.0, Orientation.wrap(-2.0 * PI), 1e-12)
        assertEquals(0.3, Orientation.wrap(10.0 * PI + 0.3), 1e-11)
        assertEquals(-0.3, Orientation.wrap(-10.0 * PI - 0.3), 1e-11)
        // NaN passes through without hanging
        assertTrue(Orientation.wrap(Double.NaN).isNaN())
    }

    // ------------------------------------------------------------------ 2. BaroDetector

    @Test
    fun baroDetectorIgnoresOutOfRangePressure() {
        val baro = BaroDetector()
        var t = 1_000_000_000L
        val badValues = doubleArrayOf(
            -100.0, 0.0, 500.0, 799.99, 1100.01, 1500.0,
            Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY,
        )
        for (bad in badValues) {
            assertNull("Out-of-range $bad must be ignored", baro.add(t, bad))
            t += 500_000_000L
        }
        assertTrue(baro.events.isEmpty())
        assertEquals(0, baro.evidence(t))

        // Establish valid baseline, then interleave out-of-range spikes — none may trigger an event
        for (i in 0 until 40) {
            assertNull(baro.add(t, 1013.0))
            t += 500_000_000L
            assertNull(baro.add(t, if (i % 2 == 0) 750.0 else 1150.0))
            t += 500_000_000L
        }
        assertTrue(baro.events.isEmpty())
        assertEquals(0, baro.evidence(t))
    }

    @Test
    fun baroDetectorNanPressureAfterBaselineEmitsSpuriousEventCharacterization() {
        val baro = BaroDetector()
        var t = 1_000_000_000L
        // Fill 35 valid flat baseline samples (> 30 lookback window)
        for (i in 0 until 35) {
            assertNull(baro.add(t, 1013.0))
            t += 500_000_000L
        }
        // A NaN sample is dropped: no spurious floor event.
        assertNull(baro.add(t, Double.NaN))
        assertNull(baro.add(t + 1, Double.POSITIVE_INFINITY))
        assertEquals(0, baro.events.size)
        assertEquals(0, baro.evidence(t))
    }

    @Test
    fun verticalTrackerPressureNanAfterBaselineCharacterization() {
        val vt = VerticalTracker(buildSyntheticBuilding())
        var t = 1_000_000_000L
        vt.pressure(t, 1013.0)
        val h0 = vt.heightAt(t)
        assertTrue("Baseline barometric height must be finite", h0.isFinite())
        t += 500_000_000L
        val tNan = t
        vt.pressure(tNan, Double.NaN)
        // A NaN sample is dropped: the height stays finite.
        assertTrue(vt.heightAt(tNan).isFinite())
        t += 500_000_000L
        vt.pressure(t, 1013.0)
        val h1 = vt.heightAt(t)
        assertTrue("Subsequent valid sample resets lp and restores finite heightAt(t)", h1.isFinite())
    }

    @Test
    fun baroDetectorRejectsFastGripHeatingRate() {
        // Rate +0.06 hPa/s > 0.04 hPa/s cap over 22 s (dp ~ 1.3 hPa, monotonic, in [0.55, 1.6])
        val baroSlowHeat = BaroDetector()
        var t = 1_000_000_000L
        for (i in 0..44) {
            val hpa = 1013.0 + 0.06 * (i * 0.5)
            assertNull("0.06 hPa/s grip heating must be rejected", baroSlowHeat.add(t, hpa))
            t += 500_000_000L
        }
        assertTrue(baroSlowHeat.events.isEmpty())
        assertEquals(0, baroSlowHeat.evidence(t))

        // Faster grip heating +0.10 hPa/s over 18 s
        val baroFastHeat = BaroDetector()
        t = 1_000_000_000L
        for (i in 0..36) {
            val hpa = 1013.0 + 0.10 * (i * 0.5)
            assertNull("0.10 hPa/s grip heating must be rejected", baroFastHeat.add(t, hpa))
            t += 500_000_000L
        }
        assertTrue(baroFastHeat.events.isEmpty())
    }

    @Test
    fun baroDetectorRejectsNonMonotonicPressureSpike() {
        // Start at 1013.0, spike UP to 1014.2 in the middle, then drop to 1012.35 (dp = -0.65 over 16.5 s,
        // rate 0.039 <= 0.04, yet midpoint 1014.2 > max(1013.0, 1012.35) + 0.12 => non-monotonic)
        val baroSpike = BaroDetector()
        var t = 1_000_000_000L
        for (k in 0..34) {
            val hpa = when {
                k <= 4 -> 1013.0
                k <= 25 -> 1014.2
                else -> 1012.35
            }
            assertNull("Non-monotonic spike must be rejected at k=$k", baroSpike.add(t, hpa))
            t += 500_000_000L
        }
        assertTrue(baroSpike.events.isEmpty())

        // Contrast: monotonic linear drop between the same start (1013.0) and end (1012.35) DOES fire dir = +1
        val baroMono = BaroDetector()
        t = 1_000_000_000L
        for (k in 0..42) {
            val hpa = when {
                k <= 4 -> 1013.0
                else -> 1013.0 - 0.035 * ((k - 4) * 0.5)
            }
            baroMono.add(t, hpa)
            t += 500_000_000L
        }
        assertEquals(1, baroMono.events.size)
        assertEquals(1, baroMono.events[0].dir)
    }

    @Test
    fun baroDetectorDetectsGradualUpAndDownTransitions() {
        // Gradual 0.7 hPa drop over 20 s => going UP (dir = +1)
        val baroUp = BaroDetector()
        var t = 1_000_000_000L
        for (k in 0..10) {
            baroUp.add(t, 1013.0)
            t += 500_000_000L
        }
        for (k in 1..40) {
            baroUp.add(t, 1013.0 - 0.7 * (k / 40.0))
            t += 500_000_000L
        }
        assertEquals(1, baroUp.events.size)
        assertEquals(1, baroUp.events[0].dir)
        assertTrue(baroUp.events[0].dp < -0.55)

        // Gradual 0.7 hPa rise over 20 s => going DOWN (dir = -1)
        val baroDown = BaroDetector()
        t = 1_000_000_000L
        for (k in 0..10) {
            baroDown.add(t, 1012.3)
            t += 500_000_000L
        }
        for (k in 1..40) {
            baroDown.add(t, 1012.3 + 0.7 * (k / 40.0))
            t += 500_000_000L
        }
        assertEquals(1, baroDown.events.size)
        assertEquals(-1, baroDown.events[0].dir)
        assertTrue(baroDown.events[0].dp > 0.55)
    }

    @Test
    fun baroDetectorEnforcesCooldownAndEvidenceExpiry() {
        val baro = BaroDetector()
        var t = 1_000_000_000L
        for (k in 0..10) {
            baro.add(t, 1013.0)
            t += 500_000_000L
        }
        var firstEv: BaroDetector.Event? = null
        // Ramp down until first event fires
        var p = 1013.0
        for (k in 1..40) {
            p -= 0.0175 // -0.035 hPa/s
            val ev = baro.add(t, p)
            if (ev != null && firstEv == null) firstEv = ev
            t += 500_000_000L
        }
        assertNotNull(firstEv)
        val tE = firstEv!!.tNs
        assertEquals(1, firstEv.dir)

        // 40 s evidence expiry boundaries
        assertEquals(1, baro.evidence(tE))
        assertEquals(1, baro.evidence(tE + 39_999_999_999L))
        assertEquals(0, baro.evidence(tE + 40_000_000_000L))
        assertEquals(0, baro.evidence(tE + 45_000_000_000L))

        // 30 s cooldown: continue gentle drop up to tE + 29.5 s => MUST NOT emit second event
        while (t < tE + 30_000_000_000L) {
            p -= 0.015
            assertNull("Must respect 30 s event cooldown", baro.add(t, p))
            t += 500_000_000L
        }
        assertEquals(1, baro.events.size)

        // At exact t == tE + 30 s, cooldown expires and the ongoing drop immediately emits event #2 (+1)
        p -= 0.015
        val secondEv = baro.add(t, p)
        assertNotNull("Drop should fire once 30 s cooldown expires", secondEv)
        assertEquals(1, secondEv!!.dir)
        assertTrue(secondEv.tNs - tE >= 30_000_000_000L)
        assertEquals(2, baro.events.size)
        val tE2 = secondEv.tNs
        t += 500_000_000L

        // Hold flat for 32 s (clearing both the 30 s cooldown and the 30 s lookback window),
        // then ramp UP +0.7 hPa over 20 s => event #3 (-1)
        for (k in 0 until 64) {
            assertNull("Flat hold after cooldown must not fire", baro.add(t, p))
            t += 500_000_000L
        }
        for (k in 1..40) {
            p += 0.0175 // +0.035 hPa/s
            baro.add(t, p)
            t += 500_000_000L
        }
        assertEquals(3, baro.events.size)
        assertEquals(-1, baro.events[2].dir)
        assertTrue(baro.events[2].tNs - tE2 >= 30_000_000_000L)
    }

    // ------------------------------------------------------------------ 3. ParticleFilter

    @Test
    fun particleFilterMovesOncePerBaroEventAndAllowsNewEvent() {
        // Part A: 2-floor building — same event timestamp cannot jump a particle twice (1 -> 2, then blocked 2 -> 1)
        val b2 = buildSyntheticBuilding()
        val pf2 = ParticleFilter(b2, n = 200, seed = 7, useGrid = true)
        pf2.initAt(floor = 1, x = 10.5, y = 10.5, sd = 0.3, offPrior = null)
        assertTrue(pf2.fi.all { it == 0 })

        val ev1 = 10_000_000_000L
        pf2.floorMoves(baro = 1, event = ev1, pEvent = 1.0)
        assertTrue("All particles near stair must move to floor 2", pf2.fi.all { it == 1 })

        // Re-applying the SAME event timestamp must move zero particles
        pf2.floorMoves(baro = -1, event = ev1, pEvent = 1.0)
        assertTrue("Same baro event timestamp must not move particle a second time", pf2.fi.all { it == 1 })

        // A NEW event timestamp CAN move the particles back to floor 1
        val ev2 = 50_000_000_000L
        pf2.floorMoves(baro = -1, event = ev2, pEvent = 1.0)
        assertTrue("New baro event timestamp must move particles to floor 1", pf2.fi.all { it == 0 })

        // Part B: 3-floor building with chained stairs — single baro +1 event moves 1 -> 2 only, never 1 -> 2 -> 3
        val b3 = buildSynthetic3FloorBuilding(stair23First = true)
        val pf3 = ParticleFilter(b3, n = 200, seed = 7, useGrid = true)
        pf3.initAt(floor = 1, x = 10.5, y = 10.5, sd = 0.3, offPrior = null)

        pf3.floorMoves(baro = 1, event = ev1, pEvent = 1.0)
        assertTrue("First call advances floor 1 -> 2", pf3.fi.all { it == 1 })

        pf3.floorMoves(baro = 1, event = ev1, pEvent = 1.0)
        assertTrue("Second call with same event must NOT jump 2 -> 3", pf3.fi.all { it == 1 })

        pf3.floorMoves(baro = 1, event = ev2, pEvent = 1.0)
        assertTrue("Distinct event advances floor 2 -> 3", pf3.fi.all { it == 2 })
    }

    @Test
    fun particleFilterConnectorOrderShadowingAndZeroEventSentinelCharacterization() {
        // A connector with no floor in the event's direction ([1, 2] going up from 2) must not stop the next one ([2, 3]).
        val bShadow = buildSynthetic3FloorBuilding(stair23First = false)
        val pfShadow = ParticleFilter(bShadow, n = 100, seed = 7, useGrid = true)
        pfShadow.initAt(floor = 2, x = 10.5, y = 10.5, sd = 0.3, offPrior = null)
        pfShadow.floorMoves(baro = 1, event = 50_000_000_000L, pEvent = 1.0)
        assertTrue("Stair 2-3 must take the particles to floor 3", pfShadow.fi.all { it == 2 })

        // movedBy starts at Long.MIN_VALUE, so an event at t = 0 still moves the particles.
        val b2 = buildSyntheticBuilding()
        val pfDefault = ParticleFilter(b2, n = 100, seed = 7, useGrid = true)
        pfDefault.initAt(floor = 1, x = 10.5, y = 10.5, sd = 0.3, offPrior = null)
        pfDefault.floorMoves(baro = 1, pEvent = 1.0)
        assertTrue("event at t = 0 moves the particles to floor 2", pfDefault.fi.all { it == 1 })
    }

    @Test
    fun particleFilterEnforcesDirectionalAndConnectorGuards() {
        val b = buildSyntheticBuilding()
        val pf = ParticleFilter(b, n = 200, seed = 11, useGrid = true)

        // Top floor (floor 2, fi = 1) with baro = +1 must NEVER move down
        pf.initAt(floor = 2, x = 10.5, y = 10.5, sd = 0.3, offPrior = null)
        pf.floorMoves(baro = 1, event = 11_000_000_000L, pEvent = 1.0)
        assertTrue("baro +1 on top floor must stay on floor 2", pf.fi.all { it == 1 })

        // Bottom floor (floor 1, fi = 0) with baro = -1 must NEVER move
        pf.initAt(floor = 1, x = 10.5, y = 10.5, sd = 0.3, offPrior = null)
        pf.floorMoves(baro = -1, event = 22_000_000_000L, pEvent = 1.0)
        assertTrue("baro -1 on bottom floor must stay on floor 1", pf.fi.all { it == 0 })

        // Away from all connectors (35 m away): baro = +1 must NOT move floors
        pf.initAt(floor = 1, x = 10.5, y = 45.5, sd = 0.5, offPrior = null)
        pf.floorMoves(baro = 1, event = 33_000_000_000L, pEvent = 1.0)
        assertTrue("Particles away from connectors must stay on floor 1", pf.fi.all { it == 0 })

        // At Lift 102 (48.5, 10.5, r = 4.0): baro = +1 moves floor 1 -> 2
        pf.initAt(floor = 1, x = 48.5, y = 10.5, sd = 0.3, offPrior = null)
        pf.floorMoves(baro = 1, event = 44_000_000_000L, pEvent = 1.0)
        assertTrue("Particles at lift must move to floor 2 on baro +1", pf.fi.all { it == 1 })
    }

    @Test
    fun particleFilterWallSlidingAndRejectionKeepsParticlesOutOfWalls() {
        val b = buildSyntheticBuilding()
        val pfGrid = ParticleFilter(b, n = 400, seed = 7, useGrid = true)
        // Start just west of the solid vertical wall at x in [29.0, 31.0)
        pfGrid.initAt(floor = 1, x = 28.0, y = 30.5, sd = 0.2, offPrior = 0.0 to 0.001)

        // Drive 30 steps east (+PI/2) directly into the wall
        repeat(30) {
            pfGrid.step(yawDev = PI / 2.0, len = PositionEngine.STEP_LEN, offNoise = 0.005)
            for (i in 0 until pfGrid.n) {
                assertTrue(
                    "Particle $i entered impassable cell at (${pfGrid.px[i]}, ${pfGrid.py[i]})",
                    b.passableXY(pfGrid.fi[i], pfGrid.px[i], pfGrid.py[i]),
                )
                assertTrue(
                    "Particle $i tunneled through 2 m wall to x=${pfGrid.px[i]}",
                    pfGrid.px[i] < 29.0,
                )
            }
        }

        // Contrast with useGrid = false: walking east passes straight through x >= 31.0
        val pfNoGrid = ParticleFilter(b, n = 400, seed = 7, useGrid = false)
        pfNoGrid.initAt(floor = 1, x = 28.0, y = 30.5, sd = 0.2, offPrior = 0.0 to 0.001)
        repeat(15) {
            pfNoGrid.step(yawDev = PI / 2.0, len = PositionEngine.STEP_LEN, offNoise = 0.005)
        }
        assertTrue("Without grid constraints particles cross x=31", pfNoGrid.estimate().x > 31.0)
    }

    @Test
    fun particleFilterNeedsReseedAndReseededLifecycle() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()
        val pf = ParticleFilter(b, n = 300, seed = 7, useGrid = true)
        pf.initAt(floor = 1, x = 10.5, y = 45.5, sd = 1.0, offPrior = null)

        // Compute matches freshly before each update because RadioMap.match mutates FpPoint.raw in place
        fun farMatch() = radio.match(zoneBBssids().associateWith { -60f }) // 42 m east, 10 APs, raw = 1.0
        fun nearMatch() = radio.match(zoneAFullScan())

        assertFalse(pf.needsReseed())
        assertTrue(pf.wifi(farMatch()))
        assertFalse("1 poor scan must not trigger reseed", pf.needsReseed())
        assertTrue(pf.wifi(farMatch()))
        assertFalse("2 poor scans must not trigger reseed", pf.needsReseed())

        // A consistent scan resets the poor-scan streak back to 0
        assertTrue(pf.wifi(nearMatch()))
        assertFalse(pf.needsReseed())

        // Three consecutive poor scans trigger needsReseed()
        assertTrue(pf.wifi(farMatch()))
        assertFalse(pf.needsReseed())
        assertTrue(pf.wifi(farMatch()))
        assertFalse(pf.needsReseed())
        assertTrue(pf.wifi(farMatch()))
        assertTrue("3 consecutive poor scans must trigger needsReseed()", pf.needsReseed())

        pf.reseeded()
        assertFalse("reseeded() must clear needsReseed()", pf.needsReseed())
    }

    @Test
    fun particleFilterEstimateReturnsFiniteBoundedOutputs() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()
        val pf = ParticleFilter(b, n = 300, seed = 13, useGrid = true)
        pf.initAt(floor = 1, x = 10.5, y = 45.5, sd = 1.5, offPrior = 0.25 to 0.1)
        pf.step(0.0, PositionEngine.STEP_LEN)
        pf.compass(0.25, Math.toRadians(90.0), 0.3)
        pf.wifi(radio.match(zoneAFullScan()))

        val est = pf.estimate()
        assertTrue(est.fi in b.floors.indices)
        assertTrue(est.x.isFinite())
        assertTrue(est.y.isFinite())
        assertTrue(est.acc.isFinite() && est.acc in 1.0..80.0)
        assertTrue(est.off.isFinite())
        assertTrue(est.offConc.isFinite() && est.offConc in 0.0..1.0001)
        assertTrue(est.kMean.isFinite() && est.kMean in ParticleFilter.K_MIN..ParticleFilter.K_MAX)
        assertEquals(b.floors.size, est.floorProb.size)
        assertEquals(1.0, est.floorProb.sum(), 1e-6)
        assertTrue(est.floorProb.all { it.isFinite() && it >= 0.0 })
    }

    // ------------------------------------------------------------------ 4. PositionEngine Security & Crowd Learning

    @Test
    fun positionEngineStripsUnknownBssidsBeforeMatchingAndCrowdLearning() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()
        val eng = PositionEngine(b, radio, particles = 400, seed = 7)
        val samples = ArrayList<RadioSample>()
        eng.onSample = { samples.add(it) }

        val t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS)
        eng.startAt(floor = 1, x = 10.5, y = 45.5, sd = 0.5)

        val unknownBssids = (1..6).map { "de:ad:be:ef:00:%02x".format(it) }
        val scan = LinkedHashMap<String, Float>()
        scan.putAll(zoneAStrongScan(8, -60f))
        for (u in unknownBssids) scan[u] = -30f // attacker injects ultra-strong unknown APs

        eng.onWifi(t, scan)

        assertTrue(eng.radioOk)
        assertEquals("Unknown BSSIDs must be stripped before matching", 8, eng.lastMatch!!.nAp)
        assertEquals(8, eng.lastKnownAps)
        assertEquals("Valid scan with all gates passing should emit 1 RadioSample", 1, samples.size)
        val emitted = samples[0]
        assertEquals(8, emitted.ap.size)
        assertEquals(zoneABssidsStrong().toSet(), emitted.ap.keys)
        for (u in unknownBssids) {
            assertFalse("Unknown BSSID $u must never leak into RadioSample", u in emitted.ap)
        }
    }

    @Test
    fun positionEngineRejectsForeignBuildingAndFewKnownApsWithoutPoisoning() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()
        val eng = PositionEngine(b, radio, particles = 300, seed = 7)
        val samples = ArrayList<RadioSample>()
        eng.onSample = { samples.add(it) }

        var t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS)
        eng.startAt(floor = 1, x = 10.5, y = 45.5, sd = 0.5)
        eng.onWifi(t, zoneAFullScan())
        assertTrue(eng.radioOk)
        val goodOkNs = eng.radioOkNs
        assertEquals(t, goodOkNs)
        samples.clear()

        // Snapshot particle state before attacks
        val snapX = eng.pf.px.copyOf()
        val snapY = eng.pf.py.copyOf()
        val snapW = eng.pf.w.copyOf()
        val snapFi = eng.pf.fi.copyOf()

        // Attack 1: completely foreign building scan (0 known APs)
        t += 5_000_000_000L
        val foreignScan = (1..5).associate { "99:99:99:00:00:%02x".format(it) to -55f }
        eng.onWifi(t, foreignScan)
        assertFalse(eng.radioOk)
        assertEquals("wifi-invalid", eng.fix!!.source)
        assertEquals("radioOkNs must not advance on foreign scan", goodOkNs, eng.radioOkNs)
        assertTrue("Foreign scan must never emit RadioSample", samples.isEmpty())
        assertTrue(snapX.contentEquals(eng.pf.px))
        assertTrue(snapY.contentEquals(eng.pf.py))
        assertTrue(snapW.contentEquals(eng.pf.w))
        assertTrue(snapFi.contentEquals(eng.pf.fi))

        // Attack 2: < 3 known APs with RADIO_OK <= bestSim < 0.4 (2 of Zone C's 3 APs at -62 dBm => raw ~ 0.34)
        t += 5_000_000_000L
        val twoKnownScan = zoneCBssids().take(2).associateWith { -62f }
        eng.onWifi(t, twoKnownScan)
        assertEquals(2, eng.lastKnownAps)
        assertTrue(eng.lastMatch!!.bestIndoor >= PositionEngine.RADIO_OK && eng.lastMatch!!.bestIndoor < 0.4f)
        assertFalse("Scan with < 3 known APs and bestSim < 0.4 must be rejected", eng.radioOk)
        assertEquals("wifi-invalid", eng.fix!!.source)
        assertEquals(goodOkNs, eng.radioOkNs)
        assertTrue(samples.isEmpty())

        // Attack 3: >= 3 known APs but severely mismatched RSSI (+30 dB off -> capped 25 dB diff and 25 dB
        // missing penalty against all other fingerprints => bestSim = exp(-25/9) ~ 0.062 < RADIO_OK 0.2)
        t += 5_000_000_000L
        val badRssiScan = zoneAStrongScan(8, -30f)
        eng.onWifi(t, badRssiScan)
        assertEquals(8, eng.lastKnownAps)
        assertTrue(eng.lastMatch!!.bestIndoor < PositionEngine.RADIO_OK)
        assertFalse("Scan with bestSim < RADIO_OK must be rejected", eng.radioOk)
        assertEquals("wifi-invalid", eng.fix!!.source)
        assertEquals(goodOkNs, eng.radioOkNs)
        assertTrue(samples.isEmpty())
        assertTrue(snapW.contentEquals(eng.pf.w))
    }

    @Test
    fun positionEngineSkipsCollapsedScans() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()
        val eng = PositionEngine(b, radio, particles = 300, seed = 7)
        val samples = ArrayList<RadioSample>()
        eng.onSample = { samples.add(it) }

        var t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS)
        eng.startAt(floor = 1, x = 10.5, y = 45.5, sd = 0.5)
        eng.onWifi(t, zoneAFullScan())
        assertEquals(0, eng.collapsed)
        assertEquals(28, radio.expectedApCount(1, eng.fix!!.rawX, eng.fix!!.rawY))
        samples.clear()

        // Collapsed scan: 4 of Zone A's 8 strong APs => raw ~ 0.249 >= RADIO_OK, known = 4 >= 3,
        // yet ap.size = 4 < 28 * 0.25 (7.0) => must increment collapsed and emit "wifi-skip"
        t += 5_000_000_000L
        eng.onWifi(t, zoneAStrongScan(4, -60f))

        assertTrue(eng.radioOk)
        assertEquals(1, eng.collapsed)
        assertEquals("wifi-skip", eng.fix!!.source)
        assertTrue("Collapsed scan must not emit RadioSample", samples.isEmpty())

        // Padding the 4 known APs with 10 unknown BSSIDs must not hide the collapse: known APs are counted.
        t += 5_000_000_000L
        val paddedCollapsed = LinkedHashMap<String, Float>()
        paddedCollapsed.putAll(zoneAStrongScan(4, -60f))
        for (i in 1..10) paddedCollapsed["de:ad:cc:00:00:%02x".format(i)] = -60f
        eng.onWifi(t, paddedCollapsed)
        assertTrue(eng.radioOk)
        assertEquals(2, eng.collapsed)
        assertEquals("wifi-skip", eng.fix!!.source)
        assertTrue(samples.isEmpty())
    }

    @Test
    fun positionEngineGatesOutlierWifiSpoofingAndSuppressesCrowdSample() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()
        val eng = PositionEngine(b, radio, particles = 400, seed = 7)
        val samples = ArrayList<RadioSample>()
        eng.onSample = { samples.add(it) }

        var t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS)
        eng.startAt(floor = 1, x = 10.5, y = 45.5, sd = 0.5)
        eng.onWifi(t, zoneAFullScan())
        assertTrue("Cloud must be compact (acc < 12)", eng.fix!!.acc < 12.0)
        assertEquals(0, eng.gated)
        samples.clear()

        // Compare gated engine against an ungated reference ParticleFilter starting from the same compact cloud
        val refPf = ParticleFilter(b, n = 400, seed = 7, useGrid = true)
        refPf.initAt(floor = 1, x = 10.5, y = 45.5, sd = 0.5, offPrior = null)
        val spoofScan = zoneBBssids().associateWith { -60f } // (52.5, 45.5) => 42 m > 35 m away
        val spoofMatch = radio.match(spoofScan)
        // Simulate ungated sensor reset + full temper = 1.0 update
        refPf.init(spoofMatch, refPf.estimate().off to Math.toRadians(25.0), 0.03, 0.5, 0.2)
        refPf.wifi(spoofMatch, temper = 1.0)
        val ungatedEastWeight = (0 until refPf.n).filter { refPf.px[it] > 35.0 }.sumOf { refPf.w[it] }

        // Deliver spoofed outlier scan to PositionEngine after a 30 s gap (base temper = 1.0 before 0.3x gate)
        t += 30_000_000_000L
        eng.onWifi(t, spoofScan)

        assertEquals("Outlier scan > 35 m from compact cloud must increment gated", 1, eng.gated)
        assertTrue("Gated outlier scan MUST suppress onSample", samples.isEmpty())
        assertTrue(
            "Gated outlier must keep estimate near Zone A",
            hypot(eng.fix!!.rawX - 10.5, eng.fix!!.rawY - 45.5) < 5.0,
        )
        val gatedEastWeight = (0 until eng.pf.n).filter { eng.pf.px[it] > 35.0 }.sumOf { eng.pf.w[it] }
        assertTrue(
            "Gated temper (0.3x) must pull far less weight to spoofed location ($gatedEastWeight vs $ungatedEastWeight)",
            gatedEastWeight < ungatedEastWeight * 0.6,
        )
    }

    @Test
    fun positionEngineCrowdLearningEnforcesAllOfferSampleGates() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()

        // Gate 1: stepCount < 80 suppresses sample
        run {
            val eng = PositionEngine(b, radio, particles = 300, seed = 7)
            val samples = ArrayList<RadioSample>()
            eng.onSample = { samples.add(it) }
            val t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS - 1) // 79 steps
            eng.startAt(1, 10.5, 45.5, sd = 0.5)
            eng.onWifi(t, zoneAFullScan())
            assertTrue("stepCount = 79 < 80 must suppress onSample", samples.isEmpty())
        }

        // Gate 2: apKnown.size < 8 suppresses sample (7 known + 4 unknown => ap.size=11 avoids collapse)
        run {
            val eng = PositionEngine(b, radio, particles = 300, seed = 7)
            val samples = ArrayList<RadioSample>()
            eng.onSample = { samples.add(it) }
            val t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS)
            eng.startAt(1, 10.5, 45.5, sd = 0.5)
            val scan7Known = LinkedHashMap<String, Float>()
            scan7Known.putAll(zoneAStrongScan(7, -60f))
            for (i in 1..4) scan7Known["de:ad:00:00:00:%02x".format(i)] = -60f
            eng.onWifi(t, scan7Known)
            assertEquals(0, eng.collapsed)
            assertEquals(7, eng.lastKnownAps)
            assertTrue("apKnown.size = 7 < 8 must suppress onSample", samples.isEmpty())
        }

        // Gate 3: outsideCount >= 2 suppresses sample (1st outdoor scan emits; 2nd sets outsideCount = 2 and suppresses)
        run {
            val eng = PositionEngine(b, radio, particles = 300, seed = 7)
            val samples = ArrayList<RadioSample>()
            eng.onSample = { samples.add(it) }
            var t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS)
            eng.startAt(1, 45.5, 25.5, sd = 0.5)
            val outdoorScan = zoneOBssids().associateWith { -60f }
            eng.onWifi(t, outdoorScan)
            assertFalse("1st outdoor scan has outsideCount == 1 (outside == false)", eng.fix!!.outside)
            assertEquals(1, samples.size)
            samples.clear()

            t += 5_000_000_000L
            eng.onWifi(t, outdoorScan)
            assertTrue("2nd outdoor scan has outsideCount == 2 (outside == true)", eng.fix!!.outside)
            assertTrue("outsideCount >= 2 must suppress onSample", samples.isEmpty())
        }

        // Gate 4: before.acc > 2.5 suppresses sample
        run {
            val eng = PositionEngine(b, radio, particles = 300, seed = 7)
            val samples = ArrayList<RadioSample>()
            eng.onSample = { samples.add(it) }
            val t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS)
            eng.startAt(1, 10.5, 45.5, sd = 5.0) // acc ~ 7.0 > 2.5
            assertTrue(eng.pf.estimate().acc > PositionEngine.LEARN_MAX_ACC)
            eng.onWifi(t, zoneAFullScan())
            assertTrue("acc > 2.5 must suppress onSample", samples.isEmpty())
        }

        // Gate 5: scan disagrees with prior estimate (shifts floor after update: after.fi != before.fi)
        run {
            val eng = PositionEngine(b, radio, particles = 300, seed = 7)
            val samples = ArrayList<RadioSample>()
            eng.onSample = { samples.add(it) }
            val t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS)
            eng.startAt(1, 10.5, 45.5, sd = 0.5)
            assertTrue(eng.pf.estimate().acc <= PositionEngine.LEARN_MAX_ACC)
            val floor2Scan = zoneF2Bssids().associateWith { -60f }
            eng.onWifi(t, floor2Scan)
            assertEquals("Different-floor scan is not distance-gated", 0, eng.gated)
            assertEquals("Filter shifted to floor 2 after strong floor-2 scan", 1, eng.pf.estimate().fi)
            assertTrue("Disagreement between before and after estimate must suppress onSample", samples.isEmpty())
        }

        // Positive case: all gates satisfied => emits valid RadioSample agreeing within <= 1.5 m
        run {
            val eng = PositionEngine(b, radio, particles = 300, seed = 7)
            val samples = ArrayList<RadioSample>()
            eng.onSample = { samples.add(it) }
            val t = pumpSteps(eng, PositionEngine.LEARN_MIN_STEPS)
            eng.startAt(1, 10.5, 45.5, sd = 0.5)
            eng.onWifi(t, zoneAStrongScan(8, -60f))
            assertEquals(1, samples.size)
            val s = samples[0]
            assertEquals(t, s.tNs)
            assertEquals(1, s.floor)
            assertTrue(hypot(s.x - 10.5, s.y - 45.5) <= PositionEngine.LEARN_AGREE_M)
            assertEquals(8, s.ap.size)
        }
    }

    @Test
    fun positionEngineSpeedLimitsDisplayedPositionWalkingAndStanding() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()
        val zoneDScan = zoneDBssids().associateWith { -60f } // (10.5, 25.5), 20 m south along open west corridor

        // Walking speed cap (<= 2.2 m/s): standing == false
        run {
            val eng = PositionEngine(b, radio, particles = 300, seed = 7)
            eng.startAt(1, 10.5, 45.5, sd = 0.5)
            eng.onWifi(10_000_000_000L, zoneAFullScan())
            val fix1 = eng.fix!!
            assertFalse(fix1.standing)

            // Instantaneously teleport particle cloud 20 m south to (10.5, 25.5)
            eng.pf.initAt(1, 10.5, 25.5, sd = 0.5, offPrior = null)
            eng.onWifi(11_000_000_000L, zoneDScan) // dt = 1.0 s
            val fix2 = eng.fix!!

            assertTrue("Raw filter jumped near 25.5", abs(fix2.rawY - 25.5) < 2.0)
            val dispMove = hypot(fix2.x - fix1.x, fix2.y - fix1.y)
            assertTrue("Displayed walking move ($dispMove m) must be <= 2.2 m over 1 s", dispMove <= 2.2 + 1e-6)
            assertTrue("Displayed walking move ($dispMove m) should advance near 2.2 m cap", dispMove > 1.8)
        }

        // Standing speed cap (<= 0.3 m/s): standing == true
        run {
            val eng = PositionEngine(b, radio, particles = 300, seed = 7)
            // Feed 60 calm accel samples (|a| == 9.81, sd == 0 < 0.35, no steps) => standing == true
            for (i in 0 until 60) {
                eng.onAccel(1_000_000_000L + i * 20_000_000L, 0f, 0f, 9.81f)
            }
            assertTrue("Engine must detect standing state", eng.standing)

            eng.startAt(1, 10.5, 45.5, sd = 0.5)
            eng.onWifi(10_000_000_000L, zoneAFullScan())
            val fix1 = eng.fix!!
            assertTrue(fix1.standing)

            // Instantaneously teleport particle cloud 20 m south to (10.5, 25.5)
            eng.pf.initAt(1, 10.5, 25.5, sd = 0.5, offPrior = null)
            eng.onWifi(11_000_000_000L, zoneDScan) // dt = 1.0 s
            val fix2 = eng.fix!!

            assertTrue(fix2.standing)
            assertTrue("Raw filter jumped near 25.5", abs(fix2.rawY - 25.5) < 2.0)
            val dispMove = hypot(fix2.x - fix1.x, fix2.y - fix1.y)
            assertTrue("Displayed standing move ($dispMove m) must be <= 0.3 m over 1 s", dispMove <= 0.3 + 1e-6)
            assertTrue("Displayed standing move ($dispMove m) should advance near 0.3 m cap", dispMove > 0.2)
        }
    }

    // ------------------------------------------------------------------ 5. StepDetector

    @Test
    fun stepDetectorRejectsNonPositiveDtAndLargeGaps() {
        // Non-positive dt (dt == 0 repeated timestamp and dt < 0 backward timestamps)
        val sdZero = StepDetector()
        assertEquals(0L, sdZero.add(10_000_000_000L, 0f, 0f, 9.81f))
        for (i in 0 until 200) {
            val az = (9.81 + 4.0 * sin(2.0 * PI * 2.0 * i * 0.02)).toFloat()
            assertEquals("dt == 0 must be rejected", 0L, sdZero.add(10_000_000_000L, 0f, 0f, az))
        }

        val sdNeg = StepDetector()
        assertEquals(0L, sdNeg.add(10_000_000_000L, 0f, 0f, 9.81f))
        for (i in 1..200) {
            val az = (9.81 + 4.0 * sin(2.0 * PI * 2.0 * i * 0.02)).toFloat()
            assertEquals("dt < 0 must be rejected", 0L, sdNeg.add(10_000_000_000L - i * 10_000_000L, 0f, 0f, az))
        }

        // Large gaps (dt = 0.25 s > 0.2 s) must drop every sample and emit 0 steps
        val sdGap = StepDetector()
        var steps = 0
        for (i in 0 until 100) {
            val t = 1_000_000_000L + i * 250_000_000L // 0.25 s > 0.2 s
            val az = (9.81 + 4.0 * sin(2.0 * PI * 2.0 * (i * 0.25))).toFloat()
            if (sdGap.add(t, 0f, 0f, az) > 0L) steps++
        }
        assertEquals("Samples spaced > 0.2 s must produce zero steps", 0, steps)
    }

    @Test
    fun stepDetectorEnforcesMinGapAndHeightProminenceThresholds() {
        // 1. Valid 2 Hz walking sine wave (amplitude 2.5 m/s^2, 50 Hz, 6 s)
        val sdWalk = StepDetector()
        val walkSteps = ArrayList<Long>()
        for (i in 0 until 300) {
            val sec = i * 0.02
            val t = 1_000_000_000L + i * 20_000_000L
            val az = (9.81 + 2.5 * sin(2.0 * PI * 2.0 * sec)).toFloat()
            val st = sdWalk.add(t, 0f, 0f, az)
            if (st > 0L) walkSteps.add(st)
        }
        assertTrue("2 Hz walking wave must detect >= 8 steps (got ${walkSteps.size})", walkSteps.size >= 8)
        for (i in 1 until walkSteps.size) {
            assertTrue("Step gap must be >= 0.33 s", walkSteps[i] - walkSteps[i - 1] >= 330_000_000L)
        }

        // 2. Fast 4.5 Hz oscillation (period 0.222 s < MIN_GAP 0.33 s): MIN_GAP suppresses alternating peaks
        val sdFast = StepDetector()
        val fastSteps = ArrayList<Long>()
        for (i in 0 until 200) { // 4.0 s (~18 cycles)
            val sec = i * 0.02
            val t = 1_000_000_000L + i * 20_000_000L
            val az = (9.81 + 6.0 * sin(2.0 * PI * 4.5 * sec)).toFloat()
            val st = sdFast.add(t, 0f, 0f, az)
            if (st > 0L) fastSteps.add(st)
        }
        assertTrue("Fast wave should still detect gated steps", fastSteps.size in 4..10)
        for (i in 1 until fastSteps.size) {
            assertTrue(
                "MIN_GAP (0.33 s) violated: gap=${fastSteps[i] - fastSteps[i - 1]}",
                fastSteps[i] - fastSteps[i - 1] >= 330_000_000L,
            )
        }

        // 3. Below HEIGHT (0.5): 0.5 m/s^2 sine wave -> filtered peak ~ 0.35 < 0.5 => 0 steps
        val sdLowHeight = StepDetector()
        var lowHeightCount = 0
        for (i in 0 until 250) {
            val sec = i * 0.02
            val t = 1_000_000_000L + i * 20_000_000L
            val az = (9.81 + 0.5 * sin(2.0 * PI * 2.0 * sec)).toFloat()
            if (sdLowHeight.add(t, 0f, 0f, az) > 0L) lowHeightCount++
        }
        assertEquals("Wave below HEIGHT threshold must detect 0 steps", 0, lowHeightCount)

        // 4. Above HEIGHT (0.5) but below PROM (0.6): DC +1.0 + 0.35*sin -> filtered peak ~1.24, valley ~0.76, prom ~0.48 < 0.6
        val sdLowProm = StepDetector()
        var lowPromCount = 0
        for (i in 0 until 250) {
            val sec = i * 0.02
            val t = 1_000_000_000L + i * 20_000_000L
            val az = (9.81 + 1.0 + 0.35 * sin(2.0 * PI * 2.0 * sec)).toFloat()
            if (sdLowProm.add(t, 0f, 0f, az) > 0L) lowPromCount++
        }
        assertEquals("Wave above HEIGHT but below PROM must detect 0 steps", 0, lowPromCount)
    }

    @Test
    fun stepDetectorResetClearsStateAndAllowsEarlierTimestamps() {
        val sd = StepDetector()
        var firstCount = 0
        for (i in 0 until 200) {
            val t = 5_000_000_000L + i * 20_000_000L
            val az = (9.81 + 3.0 * sin(2.0 * PI * 2.0 * (i * 0.02))).toFloat()
            if (sd.add(t, 0f, 0f, az) > 0L) firstCount++
        }
        assertTrue(firstCount >= 5)

        sd.reset()

        // Restart at an earlier timestamp (1 s < previous lastStep ~ 8.5 s)
        var secondCount = 0
        for (i in 0 until 200) {
            val t = 1_000_000_000L + i * 20_000_000L
            val az = (9.81 + 3.0 * sin(2.0 * PI * 2.0 * (i * 0.02))).toFloat()
            if (sd.add(t, 0f, 0f, az) > 0L) secondCount++
        }
        assertEquals("Fresh walk after reset() must match initial walk", firstCount, secondCount)
    }

    // ------------------------------------------------------------------ 6. ScanScheduler

    @Test
    fun scanSchedulerUnthrottledModeIsContinuousAndRespectsPending() {
        val b = buildSyntheticBuilding()
        val eng = PositionEngine(b, buildSyntheticRadioMap())
        val sched = ScanScheduler(throttled = false)

        val t0 = 10_000_000_000L
        assertEquals(Int.MAX_VALUE, sched.slots(t0))
        assertTrue(sched.want(t0, eng))
        assertEquals("continuous", sched.reason)

        // Accepted request enters pending state for PENDING_NS (6 s)
        sched.requested(t0, ok = true)
        assertTrue(sched.pending)
        assertFalse("Pending request must suppress want() before PENDING_NS", sched.want(t0 + ScanScheduler.PENDING_NS - 1L, eng))
        assertTrue("Pending timeout at PENDING_NS must re-allow want()", sched.want(t0 + ScanScheduler.PENDING_NS, eng))
        assertEquals("continuous", sched.reason)

        // failed() and result() clear pending immediately
        sched.requested(t0 + 10_000_000_000L, ok = true)
        assertTrue(sched.pending)
        sched.failed(t0 + 11_000_000_000L)
        assertFalse(sched.pending)
        assertTrue(sched.want(t0 + 11_000_000_000L, eng))

        // Rejected startScan (ok = false) does not set pending or consume a window slot
        val beforeWindow = sched.inWindow(t0 + 12_000_000_000L)
        sched.requested(t0 + 12_000_000_000L, ok = false)
        assertFalse(sched.pending)
        assertEquals(beforeWindow, sched.inWindow(t0 + 12_000_000_000L))
    }

    @Test
    fun scanSchedulerThrottledSlidingWindowExhaustionAndRecovery() {
        val b = buildSyntheticBuilding()
        val eng = PositionEngine(b, buildSyntheticRadioMap())
        val sched = ScanScheduler(throttled = true, maxInWindow = 4, windowNs = 120_000_000_000L)

        val t0 = 10_000_000_000L
        assertEquals(4, sched.slots(t0))

        // Spend all 4 slots across [t0, t0 + 15 s]
        for (k in 0 until 4) {
            val reqT = t0 + k * 5_000_000_000L
            assertTrue("Slot $k must be allowed", sched.want(reqT, eng))
            assertEquals("start", sched.reason)
            sched.requested(reqT, ok = true)
            sched.result(reqT + 1_000_000_000L)
        }

        // Window exhausted: slots == 0 and want() returns false up to t0 + 119.999 s
        assertEquals(4, sched.inWindow(t0 + 20_000_000_000L))
        assertEquals(0, sched.slots(t0 + 20_000_000_000L))
        assertFalse(sched.want(t0 + 20_000_000_000L, eng))
        assertFalse(sched.want(t0 + 119_999_999_999L, eng))

        // At exact t0 + 120 s, oldest request slides out => 1 slot freed
        val tRecover = t0 + 120_000_000_000L
        assertEquals(3, sched.inWindow(tRecover))
        assertEquals(1, sched.slots(tRecover))
        assertTrue("Sliding window recovery must re-enable want()", sched.want(tRecover, eng))
        assertEquals("start", sched.reason)
    }

    @Test
    fun scanSchedulerReserveProtectsLastSlotForWalkingAndSpreadChecks() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()
        val eng = PositionEngine(b, radio, particles = 200, seed = 7)
        eng.startAt(1, 10.5, 45.5, sd = 0.5)
        eng.onWifi(10_000_000_000L, zoneAFullScan())

        val sched = ScanScheduler(throttled = true)
        sched.want(10_000_000_000L, eng) // latches firstFixNs = 10 s
        // Consume 3 of 4 slots -> free == 1 == RESERVE
        for (reqS in longArrayOf(40L, 50L, 60L)) {
            sched.requested(reqS * 1_000_000_000L, ok = true)
            sched.result((reqS + 1L) * 1_000_000_000L)
        }

        // At t = 130 s: past SETTLE_S (20 s), since = 69 s >= STAND_PERIOD_S (60 s), free == 1 == RESERVE
        val tCheck = 130_000_000_000L
        assertEquals(1, sched.slots(tCheck))
        assertFalse("Standing scan must respect RESERVE when free == 1", sched.want(tCheck, eng))

        // Force wide bimodal cloud (acc ~ 55 > LOST_ACC = 25) and emit fix without changing lastStepNs
        for (i in 0 until eng.pf.n) {
            eng.pf.fi[i] = 0
            eng.pf.px[i] = if (i % 2 == 0) 2.5 else 57.5
            eng.pf.py[i] = if (i % 2 == 0) 2.5 else 57.5
            eng.pf.w[i] = 1.0 / eng.pf.n
        }
        eng.onWifi(62_000_000_000L, mapOf("99:99:99:00:00:01" to -60f))
        assertTrue("Cloud accuracy must exceed LOST_ACC", eng.fix!!.acc > sched.LOST_ACC)
        assertFalse("Spread scan must also respect RESERVE when free == 1", sched.want(tCheck, eng))

        // Contrast with free == 2 > RESERVE: spread scan IS allowed
        val schedFree2 = ScanScheduler(throttled = true)
        schedFree2.want(10_000_000_000L, eng)
        schedFree2.requested(40_000_000_000L, ok = true)
        schedFree2.requested(50_000_000_000L, ok = true)
        schedFree2.result(115_000_000_000L) // since = 15 s (>= LOST_GAP_S 12 s, < STAND_PERIOD_S 60 s)
        assertEquals(2, schedFree2.slots(tCheck))
        assertTrue(schedFree2.want(tCheck, eng))
        assertEquals("spread", schedFree2.reason)

        // Walking with recent step (< 3 s ago) IS allowed to use the reserved slot (WALK_RESERVE == 0)
        pumpSteps(eng, targetSteps = 2, startNs = 128_000_000_000L)
        assertTrue(eng.lastStepNs > 0L && tCheck - eng.lastStepNs in 0L until 3_000_000_000L)
        assertTrue("Walking scan may use last slot (WALK_RESERVE = 0)", sched.want(tCheck, eng))
        assertEquals("walk", sched.reason)
    }

    @Test
    fun scanSchedulerBarometerNearConnectorPrioritizesFloorScan() {
        val b = buildSyntheticBuilding()
        val radio = buildSyntheticRadioMap()

        // Helper: feed gradual -0.7 hPa drop starting at 50 s into eng.onPressure until baro.last fires
        fun triggerBaroEvent(eng: PositionEngine) {
            var t = 50_000_000_000L
            for (k in 0..8) {
                eng.onPressure(t, 1013.0)
                t += 500_000_000L
            }
            for (k in 1..42) {
                eng.onPressure(t, 1013.0 - 0.035 * (k * 0.5))
                t += 500_000_000L
            }
            assertNotNull("Expected barometer event to fire", eng.baro.last)
        }

        // Case 1: Standing near Stair 101 (10.5, 10.5) with ONLY the reserved slot left (free == 1)
        val engNear = PositionEngine(b, radio, particles = 200, seed = 7)
        engNear.startAt(1, 10.5, 10.5, sd = 0.5)
        engNear.onWifi(10_000_000_000L, zoneSBssids().associateWith { -60f })
        assertNotNull(b.connNear(engNear.fix!!.floor, engNear.fix!!.rawX, engNear.fix!!.rawY, 20.0))

        val schedNear = ScanScheduler(throttled = true)
        schedNear.want(10_000_000_000L, engNear) // firstFixNs = 10 s
        for (reqS in longArrayOf(40L, 50L, 60L)) {
            schedNear.requested(reqS * 1_000_000_000L, ok = true)
            schedNear.result((reqS + 1L) * 1_000_000_000L) // lastResultNs = 61 s
        }
        triggerBaroEvent(engNear)
        val tBaro = engNear.baro.last!!.tNs
        assertTrue(tBaro > schedNear.lastResultNs)
        val tCheckNear = tBaro + 1_000_000_000L
        assertEquals(1, schedNear.slots(tCheckNear))
        assertTrue("Barometer event near stair must trigger immediate floor scan", schedNear.want(tCheckNear, engNear))
        assertEquals("floor", schedNear.reason)
        // Same barometer event must not re-trigger once seen
        assertFalse("Seen barometer event must not re-trigger floor scan", schedNear.want(tCheckNear + 1_000_000_000L, engNear))

        // Case 2: Standing away from all connectors (10.5, 45.5 — 35 m > CONN_R 20 m): hand heat ignored
        val engFar = PositionEngine(b, radio, particles = 200, seed = 7)
        engFar.startAt(1, 10.5, 45.5, sd = 0.5)
        engFar.onWifi(10_000_000_000L, zoneAFullScan())
        assertNull(b.connNear(engFar.fix!!.floor, engFar.fix!!.rawX, engFar.fix!!.rawY, 20.0))

        val schedFar = ScanScheduler(throttled = true)
        schedFar.want(10_000_000_000L, engFar)
        for (reqS in longArrayOf(40L, 50L, 60L)) {
            schedFar.requested(reqS * 1_000_000_000L, ok = true)
            schedFar.result((reqS + 1L) * 1_000_000_000L)
        }
        triggerBaroEvent(engFar)
        val tCheckFar = engFar.baro.last!!.tNs + 1_000_000_000L
        assertFalse("Barometer event away from connectors must NOT trigger floor scan", schedFar.want(tCheckFar, engFar))
    }

    // ------------------------------------------------------------------ 7. Vertical & WalkAxis

    @Test
    fun verticalCostLengthAndStepsFormulas() {
        val h = 5.1 // floor 1 (0.0) -> floor 2 (5.1): round(5.1 / 3.0) = 2 flights
        assertEquals(30.0, Vertical.steps(h), 1e-9)
        assertEquals(30.0, Vertical.steps(-h), 1e-9)
        assertEquals(0.0, Vertical.steps(0.0), 1e-9)

        // Length walked
        assertEquals(0.0, Vertical.length("lift", 0.0, h), 1e-9)
        assertEquals(2.0 * h, Vertical.length("escalator", 0.0, h), 1e-9)
        assertEquals(2.0 * h + Vertical.LANDING * 2.0, Vertical.length("stair", 0.0, h), 1e-9)
        assertEquals(Vertical.length("stair", 0.0, h), Vertical.length("stair", h, 0.0), 1e-9)
        // Minimum 1 flight landing even for small height (< 1.5 m)
        assertEquals(2.0 * 1.0 + Vertical.LANDING * 1.0, Vertical.length("stair", 0.0, 1.0), 1e-9)

        // Time cost
        val liftCost = Vertical.LIFT_WAIT + Vertical.LIFT_DOORS + h / Vertical.LIFT_V + Vertical.LIFT_ACC
        assertEquals(liftCost, Vertical.cost("lift", 0.0, h), 1e-9)
        assertEquals(liftCost, Vertical.cost("lift", h, 0.0), 1e-9)

        val escCost = h / Vertical.ESC_V + 3.0 + Vertical.TRANSFER
        assertEquals(escCost, Vertical.cost("escalator", 0.0, h), 1e-9)
        assertEquals(escCost, Vertical.cost("escalator", h, 0.0), 1e-9)

        val stairUp = h / Vertical.STAIR_UP + Vertical.LANDING * 2.0 / Router.WALK + Vertical.TRANSFER
        val stairDown = h / Vertical.STAIR_DOWN + Vertical.LANDING * 2.0 / Router.WALK + Vertical.TRANSFER
        assertEquals(stairUp, Vertical.cost("stair", 0.0, h), 1e-9)
        assertEquals(stairDown, Vertical.cost("stair", h, 0.0), 1e-9)
        assertTrue("Climbing stairs must cost more time than descending", stairUp > stairDown)
    }

    @Test
    fun walkAxisEstimatesStraightWalkAnglesRejectsStillOrTurningAndResets() {
        fun feedStraightWalk(wa: WalkAxis, psiTrue: Double, startNs: Long = 1_000_000_000L) {
            // Identity quaternion (phone facing North, yaw = 0): world accel == phone accel.
            // Vertical oscillation az ~ sin(w*t); forward accel aFwd ~ cos(w*t) correlates with d(az)/dt > 0.
            val omega = 2.0 * PI * 2.0
            for (i in 0 until 300) { // 6 s at 50 Hz
                val sec = i * 0.02
                val tNs = startNs + i * 20_000_000L
                val aFwd = 2.0 * cos(omega * sec)
                val a0 = aFwd * sin(psiTrue)
                val a1 = aFwd * cos(psiTrue)
                val a2 = 9.81 + 2.5 * sin(omega * sec)
                wa.add(tNs, a0, a1, a2, 0.0, 0.0, 0.0, 1.0, 0.0)
            }
        }

        // 1. Straight walk North (psi = 0, yaw = 0 => hand ~ 0)
        val waNorth = WalkAxis()
        feedStraightWalk(waNorth, psiTrue = 0.0)
        assertTrue("Expected >= 3 windows (got ${waNorth.windows})", waNorth.windows >= 3)
        assertFalse(waNorth.hand.isNaN())
        assertTrue("Expected high consistency (got ${waNorth.consistency})", waNorth.consistency > 0.9)
        assertTrue(
            "Expected hand ~ 0 rad (got ${waNorth.hand})",
            abs(Orientation.wrap(waNorth.hand - 0.0)) < 0.15,
        )

        // 2. Straight walk East while holding phone North (psi = +PI/2 => hand ~ +PI/2)
        val waEast = WalkAxis()
        feedStraightWalk(waEast, psiTrue = PI / 2.0)
        assertTrue(waEast.windows >= 3)
        assertTrue(
            "Expected hand ~ +PI/2 (got ${waEast.hand})",
            abs(Orientation.wrap(waEast.hand - PI / 2.0)) < 0.15,
        )

        // 3. Straight walk Southwest (psi = -3*PI/4): exercises off-diagonal eigenvector & c < 0 sign flip
        val waSw = WalkAxis()
        val sw = -3.0 * PI / 4.0
        feedStraightWalk(waSw, psiTrue = sw)
        assertTrue(waSw.windows >= 3)
        assertTrue(
            "Expected hand ~ -3*PI/4 (got ${waSw.hand})",
            abs(Orientation.wrap(waSw.hand - sw)) < 0.15,
        )

        // 4. reset() clears all accumulated state
        waNorth.reset()
        assertEquals(0, waNorth.windows)
        assertTrue(waNorth.hand.isNaN())
        assertEquals(0.0, waNorth.consistency, 1e-12)

        // 5. Standing still (zero vertical oscillation) produces 0 windows and hand == NaN
        val waStill = WalkAxis()
        for (i in 0 until 200) {
            waStill.add(1_000_000_000L + i * 20_000_000L, 0.0, 0.0, 9.81, 0.0, 0.0, 0.0, 1.0, 0.0)
        }
        assertEquals(0, waStill.windows)
        assertTrue(waStill.hand.isNaN())

        // 6. Turning inside window (yaw sweeping 1.2 rad/s => resultant length < STRAIGHT 0.97) rejected
        val waTurn = WalkAxis()
        val omega = 2.0 * PI * 2.0
        for (i in 0 until 250) {
            val sec = i * 0.02
            val tNs = 1_000_000_000L + i * 20_000_000L
            val yaw = Orientation.wrap(1.2 * sec)
            waTurn.add(tNs, 0.0, 2.0 * cos(omega * sec), 9.81 + 2.5 * sin(omega * sec), 0.0, 0.0, 0.0, 1.0, yaw)
        }
        assertEquals("Turning walk must not accumulate straight-walk windows", 0, waTurn.windows)
        assertTrue(waTurn.hand.isNaN())
    }
}
