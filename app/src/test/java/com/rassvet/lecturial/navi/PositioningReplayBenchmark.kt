package com.rassvet.lecturial.navi

import com.gmcnav.navi.core.Building
import com.gmcnav.navi.core.CrowdCells
import com.gmcnav.navi.core.FileAssets
import com.gmcnav.navi.core.PositionEngine
import com.gmcnav.navi.core.RadioMap
import com.gmcnav.navi.core.ReplayIndex
import com.gmcnav.navi.core.ReplayPart
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Replays the NTU calibration walks (session 20261027_111902, 26 parts) through the positioning engine and scores it
 * against the walker's marks. The recordings are not in git: set LECTURIAL_REPLAY_DIR or keep them in
 * not_a_lecturial_file/app/build_data/replay; without them the test is skipped.
 *
 * honest: fingerprints recorded within ±90 s of the evaluated moment are hidden, so a place is recognised only from
 * other visits. Position error is measured after every Wi-Fi scan (as the original harness did); heading error after
 * every step while the truth moves ≥ 1 m within ±1 s. Results: app/build/validation/positioning.md.
 */
class PositioningReplayBenchmark {
    private val assets = File("../navigator/src/main/assets")
    private val replayDir = File(System.getenv("LECTURIAL_REPLAY_DIR") ?: "../not_a_lecturial_file/app/build_data/replay")

    class Stat {
        val err = ArrayList<Double>(); var floorOk = 0
        val head = ArrayList<Double>(); var jumps = 0; var minutes = 0.0
        var reseeds = 0; var floorResets = 0; var gated = 0
        /** crowd-learning samples: position error vs the truth (wrong floor counted separately) */
        val learnErr = ArrayList<Double>(); var learnWrongFloor = 0
        fun add(o: Stat) { err += o.err; floorOk += o.floorOk; head += o.head; jumps += o.jumps; minutes += o.minutes; learnErr += o.learnErr; learnWrongFloor += o.learnWrongFloor; reseeds += o.reseeds; floorResets += o.floorResets; gated += o.gated }
        fun q(l: List<Double>, p: Double) = if (l.isEmpty()) Double.NaN else l.sorted()[((l.size - 1) * p).toInt()]
        fun row(name: String) = String.format(Locale.US, "| %-34s | %5d | %5.1f | %5.1f | %5.1f %% | %5.0f° | %5.0f° | %4.2f | %3d | %3d | %3d |",
            name, err.size, q(err, 0.5), q(err, 0.9), 100.0 * floorOk / maxOf(1, err.size), q(head, 0.5), q(head, 0.9),
            jumps / maxOf(1e-9, minutes), reseeds, floorResets, gated)
    }

    private data class PartResult(val stat: Stat, val crowdJson: String?)

    private fun runPart(building: Building, rp: ReplayPart, mode: String, honest: Boolean, seed: Long, crowd: CrowdCells? = null): Stat {
        val radio = RadioMap().apply { loadPacked(File(assets, "radio/wifi.json").readText()) }
        val eng = PositionEngine(building, radio, null, pdr = mode != "knn", seed = seed, useRadio = mode != "pdr")
        // "throttled": Android's default limit, our own scan once per 30 s (LiveSource); free system scans are not modelled
        val throttled = mode == "throttled"
        var lastScan = Long.MIN_VALUE / 2
        val sid = radio.sessions.indexOf(rp.session)
        var now = 0L
        if (honest) eng.exclude = { p -> p.session == sid && abs(p.tMs - now / 1_000_000) < 90_000 }
        val st = Stat()
        eng.onSample = { smp ->
            crowd?.add(smp)
            val gt = rp.truth(smp.tNs)
            if (gt != null && !gt.outdoor) { if (gt.floor != smp.floor) st.learnWrongFloor++ else st.learnErr.add(hypot(smp.x - gt.x, smp.y - gt.y)) }
        }
        var started = mode != "pdr"
        var lastX = Double.NaN; var lastY = Double.NaN; var lastF = 0; var lastFixT = -1L
        for (ev in rp.events()) {
            now = ev.t
            if (!started && rp.markT.isNotEmpty() && ev.t >= rp.markT[0]) { eng.startAt(rp.markFloor[0], rp.markX[0], rp.markY[0], 1.0); started = true }
            // a dropped scan is still a scoring moment, so both modes are measured at the same times
            val dropped = throttled && ev.kind == 3 && ev.t - lastScan < 30_000_000_000L
            if (!dropped) { if (ev.kind == 3) lastScan = ev.t; rp.feed(ev, eng) }
            if (!started) continue
            val f = eng.fix ?: continue
            if (f.tNs != lastFixT) {
                lastFixT = f.tNs
                if (!lastX.isNaN() && lastF == f.floor && hypot(f.x - lastX, f.y - lastY) > 5.0) st.jumps++
                lastX = f.x; lastY = f.y; lastF = f.floor
                if (f.source == "pdr" && !f.heading.isNaN()) {
                    val a = rp.truth(f.tNs - 1_000_000_000L); val z = rp.truth(f.tNs + 1_000_000_000L)
                    if (a != null && z != null && !a.outdoor && a.floor == z.floor && hypot(z.x - a.x, z.y - a.y) >= 1.0) {
                        val truthHeading = atan2(z.x - a.x, z.y - a.y)
                        var d = abs(f.heading - truthHeading) % (2 * PI); if (d > PI) d = 2 * PI - d
                        st.head.add(Math.toDegrees(d))
                    }
                }
            }
            if (ev.kind != 3) continue
            val gt = rp.truth(ev.t) ?: continue
            if (gt.outdoor) continue
            st.err.add(hypot(f.x - gt.x, f.y - gt.y)); if (f.floor == gt.floor) st.floorOk++
        }
        st.minutes = (rp.t1 - rp.t0) / 60e9
        st.reseeds = eng.reseeds; st.floorResets = eng.floorResets; st.gated = eng.gated
        return st
    }

    @Test
    fun replayNtuSession() {
        assumeTrue("recordings not found at $replayDir", File(replayDir, "index.json").isFile)
        // the NTU map and radio map are not in git either (encrypted pack, LKS sign-in): only on a developer machine
        assumeTrue("building data not found at $assets", File(assets, "radio/wifi.json").isFile)
        val building = Building(FileAssets(assets))
        val idx = ReplayIndex(File(replayDir, "index.json").readText())
        // part 13: outdoors / parking with 1–9 APs per scan, scored separately in the original harness
        val sel = idx.parts.filter { it.marks >= 3 && it.part != 13 }
        val parts = sel.associate { it.part to ReplayPart(File(replayDir, it.file.removePrefix("replay/")).readBytes(), idx.bssids, idx.cellKeys) }
        val pool = Executors.newFixedThreadPool(2)
        val hdr = "| config | n | median m | p90 m | floor ok | head med | head p90 | jumps/min | reseeds | floor resets | gated |\n|---|---|---|---|---|---|---|---|---|---|---|\n"
        val sb = StringBuilder("# Positioning replay (NTU, ${parts.size} parts)\n\n").append(hdr)
        val learn = StringBuilder("\n## Crowd-learning samples (labelled scans the phone would send)\n\n" +
            "| config | n | per min | err median m | err p90 m | > 8 m | wrong floor |\n|---|---|---|---|---|---|---|\n")
        val per = StringBuilder("\n## Per part: fused, honest\n\n").append(hdr)
        val crowdSamples = sortedMapOf<Int, String>()
        try {
            for ((name, mode, honest) in listOf(
                Triple("Fused (Wi-Fi + PDR + grid + baro), honest", "fused", true),
                Triple("Fused, one scan per 30 s, honest", "throttled", true),
                Triple("PDR only from the first mark", "pdr", false),
                Triple("Wi-Fi only (kNN), honest", "knn", true),
            )) {
                // four particle-filter seeds per part: one seed alone moves the totals by ±1–2 m between otherwise equal engines
                val futures = parts.flatMap { (pn, rp) -> listOf(11L, 101L, 211L, 307L).map { sd ->
                    pn to pool.submit<PartResult> {
                        // Each worker owns its cells; only the first honest fused seed contributes.
                        val crowd = if (mode == "fused" && honest && sd == 11L) CrowdCells() else null
                        val stat = runPart(building, rp, mode, honest, sd + pn, crowd)
                        PartResult(stat, crowd?.export(Random(pn.toLong())))
                    }
                } }
                val total = Stat()
                val even = Stat()
                for ((pn, fu) in futures) {
                    val result = fu.get()
                    val s = result.stat
                    total.add(s)
                    if (pn % 2 == 0) even.add(s)
                    result.crowdJson?.let { crowdSamples[pn] = it }
                    if (mode == "fused" || mode == "throttled") per.append(s.row("$mode part $pn")).append('\n')
                }
                sb.append(total.row(name)).append('\n')
                println("BENCH $mode ${total.row(name)}")
                if (mode == "fused" || mode == "throttled") {
                    val evenName = if (mode == "fused") "Fused, honest, even parts" else "Fused, one scan per 30 s, even parts"
                    sb.append(even.row(evenName)).append('\n')
                }
                if (mode != "knn") learn.append(String.format(Locale.US, "| %-34s | %4d | %4.1f | %5.1f | %5.1f | %4.1f %% | %3d |\n", name, total.learnErr.size,
                    total.learnErr.size / total.minutes, total.q(total.learnErr, 0.5), total.q(total.learnErr, 0.9),
                    100.0 * total.learnErr.count { it > 8 } / maxOf(1, total.learnErr.size), total.learnWrongFloor))
            }
        } finally {
            pool.shutdownNow()
        }
        val out = File("build/validation").also { it.mkdirs() }
        out.resolve("positioning.md").writeText(sb.append(learn).append(per).toString())
        out.resolve("crowd_samples.json").writeText(crowdSamples.entries.joinToString(",", "{", "}\n") { (pn, cells) -> "\"$pn\":$cells" })
    }
}
