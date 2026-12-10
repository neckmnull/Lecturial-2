package com.gmcnav.navi.core

import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-4 sensor-fusion, maneuver-builder, and Wi-Fi scan-scheduler security & robustness tests:
 * - [StepDetector]: permanent `Float.NaN` IIR poisoning (`A9-4a`), `Float` squaring overflow (`A9-4b`),
 *   early-timestamp sentinel collision (`A9-4c`), and gap filtering.
 * - [Vertical] & [VerticalTracker]: `pressure(Double.NaN)` range-check bypass (`A9-4d`),
 *   `accel(Double.NaN)` permanent poisoning with no `reset()` (`A9-4e`), and lift ride state-machine verification.
 * - [WalkAxis]: continuous 50 Hz stream `Double.NaN` poisoning (`A9-4f`), turn rejection, and convergence.
 * - [ManeuverBuilder] & [ScanScheduler]: turn classification boundaries, zero-length leg interpolation,
 *   sliding-window budget enforcement, and bounded request queue.
 *
 * Pure JVM (JUnit 4 + Kotlin stdlib only; zero Android dependencies).
 */
class SensorsManeuversAndWalkAxisAttackTest {

    private fun shortArrayToLeBytes(grid: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(grid.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.asShortBuffer().put(grid)
        return buf.array()
    }

    private fun buildLiftBuilding(): Building {
        val cols = 60
        val rows = 60
        val grid1 = ShortArray(rows * cols)
        val grid2 = ShortArray(rows * cols)
        for (r in 1 until rows - 1) {
            for (c in 1 until cols - 1) {
                grid1[r * cols + c] = 1
                grid2[r * cols + c] = 2
            }
        }
        val placesJson = """
            {
              "title": "Lift Sensor Test Building",
              "grid": {"x0": 0.0, "y1": 60.0, "res": 1.0, "cols": 60, "rows": 60},
              "center": [30.0, 30.0],
              "floors": [
                {"n": 1, "elev": 0.0, "name": "1 этаж"},
                {"n": 2, "elev": 5.1, "name": "2 этаж"}
              ],
              "rooms": [
                {"id": 1, "floor": 1, "nums": ["101"], "names": ["Floor 1"], "func": ["hall"], "zone": null, "area": 2000.0, "pole": [30.5, 30.5]},
                {"id": 2, "floor": 2, "nums": ["201"], "names": ["Floor 2"], "func": ["hall"], "zone": null, "area": 2000.0, "pole": [30.5, 30.5]}
              ],
              "doors": [],
              "conn": [
                {"id": 102, "kind": "lift", "name": "Лифт 1", "floors": [1, 2], "pos": {"1": [48.5, 10.5, 49, 48], "2": [48.5, 10.5, 49, 48]}}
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

    private fun countStepsOnCleanWave(detector: StepDetector, startNs: Long, durationSec: Int = 5): List<Long> {
        val out = ArrayList<Long>()
        val dtNs = 20_000_000L // 50 Hz
        val samples = durationSec * 50
        for (i in 0 until samples) {
            val t = startNs + i * dtNs
            val sec = i * 0.02
            val az = (9.81 + 2.5 * sin(2.0 * PI * 2.0 * sec)).toFloat()
            val s = detector.add(t, 0f, 0f, az)
            if (s != 0L) out.add(s)
        }
        return out
    }

    // ------------------------------------------------------------------ StepDetector (A9-4a, A9-4b, A9-4c)

    @Test
    fun stepDetector_cleanWalkingWaveDetectsSpacedSteps() {
        val det = StepDetector()
        val steps = countStepsOnCleanWave(det, startNs = 1_000_000_000L, durationSec = 5)
        assertTrue("Expected at least 6 steps over 5s at 2 Hz, got ${steps.size}", steps.size >= 6)
        for (i in 1 until steps.size) {
            assertTrue(
                "Consecutive steps must respect MIN_GAP (330 ms)",
                steps[i] - steps[i - 1] >= 330_000_000L,
            )
        }
    }

    @Test
    fun stepDetector_singleNaNSampleIsDropped() {
        val det = StepDetector()
        val before = countStepsOnCleanWave(det, startNs = 1_000_000_000L, durationSec = 3)
        assertTrue(before.size >= 3)

        // A9-4a fixed: a NaN sample is dropped, steps keep coming.
        det.add(4_020_000_000L, Float.NaN, 0f, 9.81f)
        val afterPoison = countStepsOnCleanWave(det, startNs = 4_040_000_000L, durationSec = 10)
        assertTrue("A NaN sample must not stop step detection", afterPoison.size >= 5)

        det.reset()
        val afterReset = countStepsOnCleanWave(det, startNs = 15_000_000_000L, durationSec = 4)
        assertTrue("reset() restores step detection", afterReset.size >= 5)
    }

    @Test
    fun stepDetector_floatMaxValueIsDropped() {
        val det = StepDetector()
        det.add(1_000_000_000L, 0f, 0f, 9.81f)
        // A9-4b fixed: the magnitude is computed in Double and an absurd sample is dropped.
        det.add(1_020_000_000L, Float.MAX_VALUE, 0f, 0f)
        val afterOverflow = countStepsOnCleanWave(det, startNs = 1_040_000_000L, durationSec = 6)
        assertTrue("An overflowing sample must not stop step detection", afterOverflow.size >= 5)
    }

    @Test
    fun stepDetector_earlyTimestampNearZeroProducesNegativeStepAndRejectsInvalidDt() {
        val det = StepDetector()
        // Rejects non-positive dt and >0.2s gaps without crashing
        assertEquals(0L, det.add(1_000_000_000L, 0f, 0f, 9.81f))
        assertEquals(0L, det.add(1_000_000_000L, 0f, 0f, 15f)) // dt == 0
        assertEquals(0L, det.add(900_000_000L, 0f, 0f, 15f))   // dt < 0
        assertEquals(0L, det.add(2_000_000_000L, 0f, 0f, 15f)) // dt = 1.1s > 0.2s

        // FINDING A9-4c: When timestamps start at 0L, a peak before DELAY (100_000_000L) yields step = candT - DELAY < 0L!
        val early = StepDetector()
        val results = ArrayList<Long>()
        val dtNs = 10_000_000L // 100 Hz
        for (i in 0..40) {
            val t = i * dtNs
            val az = when {
                i == 0 -> 9.81f
                i in 1..2 -> 25.0f   // sharp early impulse -> filtered peak around t ~ 40-50 ms (< 100 ms DELAY)
                i in 3..10 -> 2.0f   // deep valley confirming peak
                else -> 16.0f        // rise triggering candidate emission
            }
            val r = early.add(t, 0f, 0f, az)
            if (r != 0L) results.add(r)
        }
        assertTrue("Expected a negative returned step timestamp when candT < DELAY, got $results", results.any { it < 0L })
    }

    // ------------------------------------------------------------------ Vertical & VerticalTracker (A9-4d, A9-4e)

    @Test
    fun vertical_costLengthAndStepsInvariants() {
        assertEquals(0.0, Vertical.length("lift", 0.0, 10.2), 1e-9)
        assertTrue(Vertical.cost("stair", 0.0, 5.1) > Vertical.cost("stair", 5.1, 0.0))
        assertTrue(Vertical.cost("lift", 0.0, 5.1) > Vertical.LIFT_WAIT + Vertical.LIFT_DOORS)
        assertEquals(2.0 * 5.1, Vertical.length("escalator", 0.0, 5.1), 1e-9)
        assertEquals(5.1 / Vertical.RISER, Vertical.steps(5.1), 1e-9)
    }

    @Test
    fun verticalTracker_pressureNaNIsDropped() {
        val b = buildLiftBuilding()
        val vt = VerticalTracker(b)

        // Finite out-of-range pressures are properly ignored
        vt.pressure(1_000_000_000L, 799.9)
        vt.pressure(1_500_000_000L, 1100.1)
        vt.pressure(2_000_000_000L, Double.POSITIVE_INFINITY)
        assertTrue(vt.heightAt(2_000_000_000L).isNaN())

        // Valid baseline reading
        vt.pressure(3_000_000_000L, 1013.25)
        assertFalse(vt.heightAt(3_000_000_000L).isNaN())

        // A9-4d fixed: a NaN pressure is dropped.
        vt.pressure(4_000_000_000L, Double.NaN)
        assertFalse(vt.heightAt(4_000_000_000L).isNaN())
    }

    private fun runSyntheticLiftRide(vt: VerticalTracker, startNs: Long, est: ParticleFilter.Est): VerticalTracker.Transit? {
        var t = startNs
        val dtNs = 20_000_000L
        var fired: VerticalTracker.Transit? = null
        fun pump(count: Int, az: Double) {
            repeat(count) {
                val tr = vt.accel(t, az, est)
                if (tr != null) fired = tr
                t += dtNs
            }
        }
        // Standing baseline (2.0 s)
        pump(100, 9.81)
        // Upward acceleration push (+0.85 m/s^2 for 1.2 s -> v ~ 1.0 m/s)
        pump(60, 9.81 + 0.85)
        // Cruise at constant speed (4.5 s -> z ~ 4.5..5.2 m)
        pump(225, 9.81)
        // Deceleration stop push (-0.85 m/s^2 for 1.2 s)
        pump(60, 9.81 - 0.85)
        // Settle quiet (1.0 s) -> phase 3 completes and fires floor 2 transit
        pump(50, 9.81)
        return fired
    }

    @Test
    fun verticalTracker_accelDetectsLiftRideAndSurvivesNaN() {
        val b = buildLiftBuilding()
        val atLift = ParticleFilter.Est(
            fi = b.fi(1),
            x = 48.5,
            y = 10.5,
            acc = 2.0,
            floorProb = doubleArrayOf(1.0, 0.0),
            off = 0.0,
            offConc = 1.0,
            kMean = 1.0,
        )

        val clean = VerticalTracker(b)
        val transit = runSyntheticLiftRide(clean, startNs = 5_000_000_000L, est = atLift)
        assertNotNull("Clean synthetic lift ride must detect floor 1 -> 2 transit", transit)
        assertEquals(1, transit!!.fromFloor)
        assertEquals(listOf(2), transit.to)
        assertEquals(1, clean.rides)

        // A9-4e fixed: a NaN sample in accel() is dropped, the next ride is still seen.
        val poisoned = VerticalTracker(b)
        poisoned.accel(3_000_000_000L, 9.81, atLift)
        poisoned.accel(3_020_000_000L, Double.NaN, atLift)
        val afterPoison = runSyntheticLiftRide(poisoned, startNs = 5_000_000_000L, est = atLift)
        assertNotNull("A NaN sample must not disable lift detection", afterPoison)
        assertEquals(1, poisoned.rides)
    }

    // ------------------------------------------------------------------ WalkAxis (A9-4f)

    private fun pumpWalkAxis(wa: WalkAxis, startNs: Long, durationSec: Int, yawRateRadPerSec: Double = 0.0) {
        val dtNs = 20_000_000L // 50 Hz
        val omega = 2.0 * PI * 1.8
        for (i in 0 until durationSec * 50) {
            val t = startNs + i * dtNs
            val sec = i * 0.02
            val a1 = 2.5 * cos(omega * sec) // forward swing (+Y) correlated with d(az)/dt
            val a2 = 9.81 + 2.5 * sin(omega * sec)
            val yaw = yawRateRadPerSec * sec
            wa.add(t, 0.0, a1, a2, 0.0, 0.0, 0.0, 1.0, yaw)
        }
    }

    @Test
    fun walkAxis_convergesOnStraightWalkRejectsTurnsAndSurvivesNaN() {
        val clean = WalkAxis()
        pumpWalkAxis(clean, startNs = 1_000_000_000L, durationSec = 6)
        assertTrue("Expected >= 3 valid walking windows, got ${clean.windows}", clean.windows >= 3)
        assertFalse("WalkAxis hand angle must converge to finite value", clean.hand.isNaN())
        assertTrue("Smoothed consistency must exceed 0.7", clean.consistency > 0.7)

        // Rapid turning violates STRAIGHT=0.97 threshold -> rejected
        val turning = WalkAxis()
        pumpWalkAxis(turning, startNs = 1_000_000_000L, durationSec = 5, yawRateRadPerSec = 1.2)
        assertEquals(0, turning.windows)
        assertTrue(turning.hand.isNaN())

        // A9-4f fixed: a NaN sample is dropped, so walking along +X still gives hand = +PI/2.
        val poisonedX = WalkAxis()
        poisonedX.add(1_000_000_000L, 0.0, 0.0, 9.81, 0.0, 0.0, 0.0, 1.0, 0.0)
        poisonedX.add(1_020_000_000L, Double.NaN, 0.0, 9.81, 0.0, 0.0, 0.0, 1.0, 0.0)
        val omega = 2.0 * PI * 1.8
        for (i in 0 until 6 * 50) {
            val t = 1_040_000_000L + i * 20_000_000L
            val sec = i * 0.02
            // True walk is strictly along +X (a0 = +2.5*cos, a1 = 0 -> true psi = +PI/2)
            poisonedX.add(t, 2.5 * cos(omega * sec), 0.0, 9.81 + 2.5 * sin(omega * sec), 0.0, 0.0, 0.0, 1.0, 0.0)
        }
        assertTrue(poisonedX.windows >= 3)
        assertTrue("Expected hand = +PI/2, got ${poisonedX.hand}", abs(poisonedX.hand - PI / 2) < 0.05)

        // A sample with yaw = NaN is dropped too, so the smoother stays finite.
        val poisonedYaw = WalkAxis()
        poisonedYaw.add(1_000_000_000L, 0.0, 0.0, 9.81, 0.0, 0.0, 0.0, 1.0, Double.NaN)
        pumpWalkAxis(poisonedYaw, startNs = 1_020_000_000L, durationSec = 6)
        assertFalse(poisonedYaw.hand.isNaN())
        assertFalse(poisonedYaw.consistency.isNaN())
    }

    // ------------------------------------------------------------------ ManeuverBuilder & ScanScheduler

    @Test
    fun maneuverBuilder_classifyBoundariesAndZeroLengthLegSafety() {
        assertEquals(MType.TAKE_LEFT, ManeuverBuilder.classify(40.0))
        assertEquals(MType.TAKE_RIGHT, ManeuverBuilder.classify(-45.0))
        assertEquals(MType.TURN_LEFT, ManeuverBuilder.classify(60.0))
        assertEquals(MType.TURN_RIGHT, ManeuverBuilder.classify(-90.0))
        assertEquals(MType.HARD_LEFT, ManeuverBuilder.classify(125.0))
        assertEquals(MType.HARD_RIGHT, ManeuverBuilder.classify(-150.0))

        val dupLeg = Leg(
            fi = 0,
            floor = 1,
            xs = doubleArrayOf(0.0, 0.0, 10.0),
            ys = doubleArrayOf(0.0, 0.0, 0.0),
            ss = doubleArrayOf(0.0, 0.0, 10.0),
        )
        val pt0 = ManeuverBuilder.pointOnLeg(dupLeg, 0.0)
        val ptMid = ManeuverBuilder.pointOnLeg(dupLeg, 5.0)
        assertEquals(0.0, pt0[0], 1e-9)
        assertEquals(5.0, ptMid[0], 1e-9)

        val liftUp = Maneuver(MType.CONNECTOR, 10.0, 0, 1, 8.0, 12.0, connKind = "lift", fromFloor = 1, toFloor = 3)
        assertEquals("ya_lift_up", liftUp.icon)
        assertEquals("Поднимитесь на лифте на 3 этаж", liftUp.connText())
        val uturnRight = Maneuver(MType.UTURN, 12.0, 0, 1, 8.0, 12.0, angle = -175.0)
        assertEquals("ya_uturn_right", uturnRight.icon)
    }

    @Test
    fun scanScheduler_enforcesSlidingWindowPendingDebounceAndBoundedQueue() {
        val b = buildLiftBuilding()
        val eng = PositionEngine(b, RadioMap())
        val sched = ScanScheduler(throttled = true, maxInWindow = 4, windowNs = 120_000_000_000L)

        val t0 = 10_000_000_000L
        assertTrue(sched.want(t0, eng))
        assertEquals("start", sched.reason)
        sched.requested(t0, ok = true)

        // While pending (< 6s PENDING_NS), want() suppresses duplicate scan requests
        assertFalse(sched.want(t0 + 2_000_000_000L, eng))
        sched.result(t0 + 2_500_000_000L)

        // Exhaust remaining 3 slots in the 120s window
        for (i in 1..3) {
            val ti = t0 + i * 10_000_000_000L
            assertTrue(sched.want(ti, eng))
            sched.requested(ti, ok = true)
            sched.result(ti + 1_000_000_000L)
        }
        assertEquals(0, sched.slots(t0 + 40_000_000_000L))
        assertFalse("Must refuse scan when 4/2min budget is exhausted", sched.want(t0 + 50_000_000_000L, eng))

        // After window expires (t0 + 121s), slot frees up again
        assertTrue(sched.slots(t0 + 121_000_000_000L) >= 1)

        // Unthrottled scheduler caps internal req deque at 64 entries across 200 requests
        val unthrottled = ScanScheduler(throttled = false)
        for (i in 0 until 200) {
            unthrottled.requested(t0 + i * 1_000_000_000L, ok = true)
        }
        assertTrue("req deque must stay bounded <= 64", unthrottled.inWindow(t0 + 200_000_000_000L) <= 64)
    }
}
