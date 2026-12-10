package com.rassvet.lecturial.model

import com.rassvet.lecturial.data.local.WallpaperFieldCache
import com.rassvet.lecturial.data.local.encodeAppDisplayOptions
import com.rassvet.lecturial.data.local.encodeBuiltInThemeOverrides
import com.rassvet.lecturial.data.local.encodeCustomThemes
import com.rassvet.lecturial.data.local.parseAppDisplayOptions
import com.rassvet.lecturial.data.local.parseBuiltInThemeOverrides
import com.rassvet.lecturial.data.local.parseCustomThemes
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-5 binary deserialization, 32-bit integer wraparound, Float.NaN crash chain,
 * and appearance/motif parser pwn tests:
 * - `A11-1`: [WallpaperFieldCache] `n = 0` & `n = -4` squaring bypass escaping `read()` ->
 *   uncaught `ArithmeticException` (`/ by zero`) and `ArrayIndexOutOfBoundsException` in [WallpaperPatterns.render],
 *   plus `65536 * 65536 == 0` 32-bit wraparound and `sizePx` overflow.
 * - `A11-2`: [parseMotif] & [WallpaperMotif.plusStroke] allowing `Float.NaN` past `coerceIn(0f, 1f)` ->
 *   uncaught `IllegalArgumentException: Cannot round NaN value` in `MotifTiles.kt:62`, plus single-stroke
 *   `MAX_POINTS` (`3000`) bypass in `parseMotif()`.
 * - Theme/widget display option parser hardening (`parseCustomThemes`, `parseBuiltInThemeOverrides`,
 *   `parseAppDisplayOptions`, `widgetSizeDp`, `parseThemeColor`).
 *
 * Pure JVM (zero Android framework stubs).
 */
class WallpaperMotifAndFieldPwnTest {

    private fun invokeCacheRead(file: File): PatternField? {
        val m = WallpaperFieldCache::class.java.getDeclaredMethod("read", File::class.java)
        m.isAccessible = true
        return m.invoke(WallpaperFieldCache, file) as PatternField?
    }

    private fun tempBinFile(writer: DataOutputStream.() -> Unit): File {
        val file = Files.createTempFile("wallpaper-pwn-", ".bin").toFile()
        file.deleteOnExit()
        DataOutputStream(file.outputStream().buffered()).use(writer)
        return file
    }

    // ------------------------------------------------------------------ A11-1a: n = 0 binary cache bypass -> / by zero

    @Test
    fun wallpaperFieldCache_zeroDimensionFileIsRefused() {
        val poison = tempBinFile {
            writeInt(0)
            writeFloat(0f)
        }
        try {
            assertNull("A11-1a fixed: n=0 is refused", invokeCacheRead(poison))
        } finally {
            poison.delete()
        }
    }

    @Test
    fun wallpaperFieldCache_negativeDimensionIsRefused() {
        val poison = tempBinFile {
            writeInt(-4)
            writeFloat(0.5f)
            repeat(16) { writeFloat(0.25f) }
            repeat(16) { writeFloat(0.5f) }
        }
        try {
            assertNull("A11-1b fixed: n=-4 is refused", invokeCacheRead(poison))
        } finally {
            poison.delete()
        }
    }

    @Test
    fun patternField_32BitWraparound65536SquaredEqualsZeroAndSizePxOverflow() {
        val nWrap = 65536
        assertEquals("0x10000 * 0x10000 wraps to 0 in 32-bit signed Int", 0, nWrap * nWrap)

        // Direct construction allocates gradX = FloatArray(0) and crashes inside init at gradX[0]
        assertThrows(ArrayIndexOutOfBoundsException::class.java) {
            PatternField(nWrap, FloatArray(0), 0f, null, FloatArray(0))
        }

        // WallpaperFieldCache.read catches the init crash for n=65536 and returns null
        val wrapFile = tempBinFile {
            writeInt(nWrap)
            writeFloat(0f)
        }
        try {
            assertNull(invokeCacheRead(wrapFile))
        } finally {
            wrapFile.delete()
        }

        val validField = WallpaperPatterns.field(LinePattern.Waves, density = 1.0f, seed = 42)
        // Negative sizePx = -4 squares to +16, silently returning a zero-filled 16-byte array without validation!
        val negOut = WallpaperPatterns.render(validField, sizePx = -4, lineWidthPx = 1.5f)
        assertEquals(16, negOut.size)
        assertTrue(negOut.all { it == 0.toByte() })

        // 46341 * 46341 overflows signed 32-bit Int to -2147479015 -> NegativeArraySizeException
        assertTrue(46341 * 46341 < 0)
        assertThrows(NegativeArraySizeException::class.java) {
            WallpaperPatterns.render(validField, sizePx = 46341, lineWidthPx = 1.5f)
        }
    }

    @Test
    fun wallpaperPatterns_allGeneratorsProduceFinitePeriodicFieldsAndValidAlphaMasks() {
        for (pattern in listOf(LinePattern.Fingerprint, LinePattern.Topography, LinePattern.Waves)) {
            val f = WallpaperPatterns.field(pattern, density = 0.8f, seed = 1337)
            assertTrue(f.n >= 64)
            assertEquals(f.n * f.n, f.values.size)
            assertTrue(f.values.all { it.isFinite() })
            assertTrue(f.arrival.all { it.isFinite() && it in 0f..1f })
            val mask = WallpaperPatterns.render(f, sizePx = 32, lineWidthPx = 1.5f)
            val arr = WallpaperPatterns.renderArrival(f, sizePx = 32)
            assertEquals(32 * 32, mask.size)
            assertEquals(32 * 32, arr.size)
        }
        val maze = WallpaperPatterns.maze(density = 0.5f, seed = 7, steps = 40)
        assertTrue(maze.n in 48..220)
        assertTrue(maze.values.all { it.isFinite() })
        assertEquals(32 * 32, WallpaperPatterns.render(maze, sizePx = 32, lineWidthPx = 1.5f).size)
    }

    // ------------------------------------------------------------------ A11-2a: Float.NaN bypasses coerceIn -> MotifTiles crash

    @Test
    fun parseMotifAndPlusStroke_dropNaNPoints() {
        // A11-2a fixed: NaN points are dropped, the length stays finite.
        assertTrue(parseMotif("NaN,0.5 0.5,0.5").fitted().length.isFinite())
        val fromStroke = WallpaperMotif().plusStroke(listOf(MotifPoint(Float.NaN, 0.5f), MotifPoint(0.2f, 0.3f)))
        assertTrue(fromStroke.fitted().length.isFinite())

        assertTrue(parseMotif("Infinity,0.5 -Infinity,0.5").fitted().length.isFinite())
    }

    @Test
    fun parseMotif_enforcesMaxPointsLikePlusStroke() {
        val singleStrokeRaw = (0 until 4_500).joinToString(" ") { i -> val t = (i % 100) / 100f; "$t,$t" }
        assertTrue(parseMotif(singleStrokeRaw).pointCount <= WallpaperMotif.MAX_POINTS)
        val viaApi = WallpaperMotif().plusStroke((0 until 4_500).map { i -> MotifPoint((i % 100) / 100f, ((i / 100) % 100) / 100f) })
        assertTrue(viaApi.pointCount <= WallpaperMotif.MAX_POINTS)
    }

    @Test
    fun motifGeometryAndThemeColorHelpers_handleNegativeTurnsAndMalformedHex() {
        val pt = MotifPoint(0.2f, 0.7f)
        assertEquals(pt, pt.turned(0))
        assertEquals(pt.turned(3), pt.turned(-1))
        assertEquals(pt.turned(3), pt.turned(-5))
        assertEquals(0, pinwheelTurns(0, 0))
        assertEquals(1, pinwheelTurns(0, 1))
        assertEquals(2, pinwheelTurns(1, 1))
        assertEquals(3, pinwheelTurns(1, 0))

        assertEquals(0xFF112233.toInt(), parseThemeColor("#112233"))
        assertEquals(0x80112233.toInt(), parseThemeColor("80112233"))
        assertNull(parseThemeColor("#12345"))
        assertNull(parseThemeColor("#GGGGGG"))
        assertEquals("#112233", themeColorHex(0x80112233.toInt()))
    }

    @Test
    fun widgetSizeDpAndWidgetLook_handleAdversarialDimensionsAndClampOutOfRangeOptions() {
        // Portrait chooses tallest aspect (height/width), landscape chooses widest (width/height)
        val sizes = listOf(180f to 300f, 340f to 160f, -10f to 200f, 0f to 0f)
        assertEquals(180 to 300, widgetSizeDp(portrait = true, exactSizes = sizes, 0, 0, 0, 0))
        assertEquals(340 to 160, widgetSizeDp(portrait = false, exactSizes = sizes, 0, 0, 0, 0))
        // All invalid dimensions fall back to 180x110 default
        assertEquals(180 to 110, widgetSizeDp(portrait = true, exactSizes = listOf(Float.NaN to 100f), -5, 0, -1, 0))

        val extremeApp = AppDisplayOptions(
            outerPaddingDp = 999,
            horizontalPaddingDp = -50,
            verticalPaddingDp = 500,
            itemSpacingDp = 500,
            titleTextSizeSp = 999,
            secondaryTextSizeSp = -10,
            letterSpacingPercent = 100,
            titleMaxLines = 99,
        )
        val look = WidgetLook.fromApp(extremeApp)
        assertTrue(look.outerPaddingDp in 0..24)
        assertTrue(look.horizontalPaddingDp in 0..24)
        assertTrue(look.verticalPaddingDp in 0..16)
        assertTrue(look.itemSpacingDp in 0..12)
        assertTrue(look.titleTextSizeSp in 9..18)
        assertTrue(look.secondaryTextSizeSp in 7..14)
        assertTrue(look.letterSpacingPercent in -5..10)
        assertTrue(look.titleMaxLines in 1..4)
    }

    @Test
    fun userPreferencesJsonParsers_resistCorruptedTypesAndPreserveValidEntries() {
        // Custom themes: skips null/blank/non-int entries without crashing
        val rawCustom = """[null, {"id":"","name":"x"}, {"id":"c1","name":"BadInt","primary":"not-int"}, {"id":"c2","name":"Good","primary":1,"secondary":2,"tertiary":3,"background":4,"surface":5,"onSurface":6}]"""
        val custom = parseCustomThemes(rawCustom)
        assertEquals(1, custom.size)
        assertEquals("c2", custom.first().id)
        assertEquals(custom, parseCustomThemes(encodeCustomThemes(custom)))

        // Built-in theme overrides: ignores Custom theme and malformed items
        val rawOverrides = """[null, {"theme":"custom","primary":1,"secondary":2,"tertiary":3,"background":4,"surface":5,"onSurface":6}, {"theme":"${AppTheme.default.storageId}","isDark":true,"primary":10,"secondary":20,"tertiary":30,"background":40,"surface":50,"onSurface":60}]"""
        val overrides = parseBuiltInThemeOverrides(rawOverrides)
        assertEquals(1, overrides.size)
        assertEquals(AppTheme.default, overrides.first().theme)
        assertEquals(overrides, parseBuiltInThemeOverrides(encodeBuiltInThemeOverrides(overrides)))

        // AppDisplayOptions: clamps out-of-range ints and round-trips
        val rawOpts = """{"outerPaddingDp":999,"tileOpacityPercent":-50,"backgroundLineDensityPercent":500,"backgroundStyle":"unknown","backgroundMotif":"NaN,0.5 0.5,0.5"}"""
        val opts = parseAppDisplayOptions(rawOpts)
        assertEquals(32, opts.outerPaddingDp)
        assertEquals(0, opts.tileOpacityPercent)
        assertEquals(150, opts.backgroundLineDensityPercent)
        assertEquals(AppBackgroundStyle.default, opts.backgroundStyle)
        // A NaN motif in DataStore JSON no longer survives into AppDisplayOptions.
        assertTrue(opts.backgroundMotif.fitted().length.isFinite())

        val cleanOpts = AppDisplayOptions(backgroundStyle = AppBackgroundStyle.Waves, tileOpacityPercent = 80)
        assertEquals(cleanOpts, parseAppDisplayOptions(encodeAppDisplayOptions(cleanOpts)))
    }
}
