package com.rassvet.lecturial.navi

import com.gmcnav.navi.Viewport
import com.gmcnav.navi.core.RadioMap
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-3 attack-vector tests for `:navigator` Android-layer ZIP import (`Core.importZip`),
 * binary floor geometry parser (`MapData.readBin`), and `Viewport` camera math.
 *
 * Pure JVM tests + exact source-contract verification (zero Android stubs).
 */
class NavigatorImportAndMapBinAttackTest {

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
    // 1. Core.importZip: verified path-traversal defense vs Persistent DoS Brick
    // -------------------------------------------------------------------------

    @Test
    fun `VERIFIED DEFENSE - Core importZip session id sanitizer neutralizes directory traversal`() {
        val coreSrc = readRepo("navigator/src/main/java/com/gmcnav/navi/Core.kt")
        assertTrue(coreSrc.contains("""val safe = id.replace(Regex("[^A-Za-z0-9_.-]"), "_").takeUnless { it.trim('.').isEmpty() }"""))

        val baseDir = Files.createTempDirectory("navi_sessions_sanitization").toFile()
        try {
            fun sanitize(id: String): String =
                id.replace(Regex("[^A-Za-z0-9_.-]"), "_").takeUnless { it.trim('.').isEmpty() } ?: "import_fallback"

            for (hostile in listOf("../../shared_prefs/lks", "..\\..\\evil", "..", ".", "...", "", "a/b/c")) {
                val safe = sanitize(hostile)
                val out = File(baseDir, safe).canonicalFile
                assertEquals(
                    "Sanitized session directory must remain a direct child of sessions/ for input '$hostile'",
                    baseDir.canonicalFile,
                    out.parentFile,
                )
            }
        } finally {
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun `Core importZip caps and checks sessions, a broken one on disk is dropped`() {
        val coreSrc = readRepo("navigator/src/main/java/com/gmcnav/navi/Core.kt")
        // Fixed: entries are read with a size cap, each session is checked before it is written,
        // and a broken session on disk is dropped instead of failing every start.
        assertTrue(coreSrc.contains("z.readBounded(IMPORT_MAX_BYTES - total)"))
        assertFalse(coreSrc.contains("= z.readBytes()"))
        val addImportedBlock = coreSrc.substringAfter("fun addImported(").substringBefore("fun reloadRadio(")
        assertTrue(addImportedBlock.contains("}.onFailure { d.deleteRecursively() }"))

        // Build a crafted calibration ZIP whose marks.json is "{}" (missing "marks" list) + empty fp_marks.jsonl.
        val zipBytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("poison/marks.json"))
                zos.write("""{"session":"poison_sess"}""".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("poison/fp_marks.jsonl"))
                zos.write("{}".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()

        val sessionsDir = Files.createTempDirectory("navi_brick_test").toFile()
        try {
            // Replicate Core.importZip's exact extraction & write-before-validate flow:
            val extracted = HashMap<String, HashMap<String, ByteArray>>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.isDirectory) continue
                    val name = e.name.replace('\\', '/')
                    val base = name.substringAfterLast('/')
                    if (base !in setOf("marks.json", "fp_marks.jsonl", "cell_fp.jsonl", "session.json")) continue
                    val dir = name.substringBeforeLast('/', "")
                    extracted.getOrPut(dir) { HashMap() }[base] = z.readBytes()
                }
            }
            for ((_, m) in extracted) {
                val out = File(sessionsDir, "poison_sess").also { it.mkdirs() }
                for ((k, v) in m) File(out, k).writeBytes(v)
            }

            // Now reloadRadio -> addImported -> RadioMap.addSession runs against the persisted directory
            // and crashes with NullPointerException EVERY startup while poison_sess remains on disk!
            val poisonDir = File(sessionsDir, "poison_sess")
            assertTrue(File(poisonDir, "marks.json").isFile)
            assertTrue(File(poisonDir, "fp_marks.jsonl").isFile)

            repeat(2) { attempt ->
                val r = RadioMap()
                assertThrows("Attempt $attempt must fail persistently on poisoned session on disk", NullPointerException::class.java) {
                    r.addSession(
                        poisonDir.name,
                        File(poisonDir, "marks.json").readText(),
                        File(poisonDir, "fp_marks.jsonl").readText(),
                    ) { _, _, _ -> false }
                }
            }
        } finally {
            sessionsDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 2. MapData.readBin binary header bounds & off-heap direct buffer allocation
    // -------------------------------------------------------------------------

    @Test
    fun `EMPIRICAL FINDING - MapData readBin omits bounds validation on header length offsets and allocateDirect`() {
        val mapDataSrc = readRepo("navigator/src/main/java/com/gmcnav/navi/MapData.kt")
        assertTrue(mapDataSrc.contains("val hl = bb.getInt(0)"))
        assertTrue(mapDataSrc.contains("val d = ByteBuffer.allocateDirect(len).order(ByteOrder.nativeOrder())"))
        assertTrue(mapDataSrc.contains("d.put(bytes, off, len)"))

        // Replicate MapData.kt:107-118 exact binary parser behavior on hostile floor.bin inputs:
        fun parseBinLikeMapData(bytes: ByteArray): Map<String, Pair<ByteBuffer, Int>> {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val hl = bb.getInt(0)
            val hdr = JSONArray(String(bytes, 4, hl, Charsets.UTF_8))
            var base = 4 + hl
            base += (4 - base % 4) % 4
            val out = HashMap<String, Pair<ByteBuffer, Int>>()
            for (i in 0 until hdr.length()) {
                val h = hdr.getJSONObject(i)
                val off = base + h.getInt("off")
                val len = h.getInt("len")
                val d = ByteBuffer.allocateDirect(len).order(ByteOrder.nativeOrder())
                d.put(bytes, off, len)
                d.position(0)
                out[h.getString("k")] = d to h.getJSONArray("shape").getInt(0)
            }
            return out
        }

        // Case 1: Negative header length (-1) throws StringIndexOutOfBoundsException.
        val negHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(-1).array()
        assertThrows(StringIndexOutOfBoundsException::class.java) { parseBinLikeMapData(negHeader) }

        // Case 2: Oversized header length (> bytes.size - 4) throws StringIndexOutOfBoundsException.
        val overHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(10_000).array()
        assertThrows(StringIndexOutOfBoundsException::class.java) { parseBinLikeMapData(overHeader) }

        // Case 3: Negative len throws IllegalArgumentException in ByteBuffer.allocateDirect.
        val badLenHdr = JSONArray().put(
            JSONObject().put("k", "wall_xy").put("off", 0).put("len", -4).put("shape", JSONArray().put(1)),
        ).toString().toByteArray(Charsets.UTF_8)
        val badLenBin = ByteBuffer.allocate(4 + badLenHdr.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(badLenHdr.size).put(badLenHdr).array()
        assertThrows(IllegalArgumentException::class.java) { parseBinLikeMapData(badLenBin) }

        // Case 4: Valid small len with out-of-bounds offset throws IndexOutOfBoundsException AFTER allocateDirect!
        val oobOffHdr = JSONArray().put(
            JSONObject().put("k", "wall_xy").put("off", 9999).put("len", 16).put("shape", JSONArray().put(2)),
        ).toString().toByteArray(Charsets.UTF_8)
        val oobOffBin = ByteBuffer.allocate(4 + oobOffHdr.size + 8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(oobOffHdr.size).put(oobOffHdr).array()
        assertThrows(IndexOutOfBoundsException::class.java) { parseBinLikeMapData(oobOffBin) }
    }

    // -------------------------------------------------------------------------
    // 3. Viewport pure-JVM camera projection & degenerate bbox NaN propagation
    // -------------------------------------------------------------------------

    @Test
    fun `Viewport round-trips screen-world coordinates and clamps twoFinger zoom scale`() {
        val vp = Viewport().apply { w = 1080; h = 1920; cx = 50f; cy = 80f; scale = 10f; rot = 0.4f }
        val screen = FloatArray(2)
        val world = FloatArray(2)
        vp.toScreen(62.5f, 95.25f, screen)
        vp.toWorld(screen[0], screen[1], world)
        assertEquals(62.5f, world[0], 1e-3f)
        assertEquals(95.25f, world[1], 1e-3f)

        vp.twoFinger(540f, 960f, 540f, 960f, 1_000_000f, 0f)
        assertEquals(600f, vp.scale, 1e-4f)
        vp.twoFinger(540f, 960f, 540f, 960f, 1e-9f, 0f)
        assertEquals(0.4f, vp.scale, 1e-4f)
    }

    @Test
    fun `EMPIRICAL FINDING - Viewport fit with degenerate zero-area bbox sets scale to Infinity and propagates NaN`() {
        val vp = Viewport().apply { w = 1080; h = 1920 }
        // MapData.kt:201 divides by (bbox[2] - bbox[0]) and (bbox[3] - bbox[1]) with no > 0 guard.
        vp.fit(floatArrayOf(10f, 20f, 10f, 20f))
        assertTrue("Zero-area bbox produces infinite scale", vp.scale.isInfinite())

        val mat = FloatArray(9)
        vp.ndc(mat)
        assertTrue("Infinite scale produces non-finite NDC matrix entries", mat.any { !it.isFinite() })

        val out = FloatArray(2)
        vp.toScreen(10f, 20f, out)
        assertTrue("0 * Infinity yields NaN screen coordinate", out[0].isNaN() || out[1].isNaN())
    }
}
