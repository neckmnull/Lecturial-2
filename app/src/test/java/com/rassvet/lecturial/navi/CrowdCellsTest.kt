package com.rassvet.lecturial.navi

import com.gmcnav.navi.core.CrowdCells
import com.gmcnav.navi.core.Json
import com.gmcnav.navi.core.RadioSample
import com.gmcnav.navi.core.arr
import com.gmcnav.navi.core.dbl
import com.gmcnav.navi.core.int
import com.gmcnav.navi.core.obj
import java.util.Locale
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrowdCellsTest {
    private fun aps(count: Int = 5, rssi: Float = -70f) = (0 until count).associate {
        "aa:bb:cc:dd:ee:${it.toString(16).padStart(2, '0')}" to rssi
    }

    private fun sample(floor: Int = 1, x: Double = 12.2, y: Double = 34.2, ap: Map<String, Float> = aps()) =
        RadioSample(123456789L, floor, x, y, ap)

    private fun rows(cells: CrowdCells) = Json.parse(cells.export(Random(1))).arr().map { it.obj() }

    @Test fun aggregatesEachApByItsOwnCount() {
        val cells = CrowdCells()
        cells.add(sample(ap = aps(6, -70f)))
        cells.add(sample(x = 13.9, y = 35.9, ap = aps(5, -60f)))
        val row = rows(cells).single()
        assertEquals(2, row["n"].int())
        assertEquals(13.0, row["x"].dbl(), 0.0)
        assertEquals(35.0, row["y"].dbl(), 0.0)
        assertEquals(-65, row["ap"].obj().getValue("aa:bb:cc:dd:ee:00").int())
        assertEquals(-70, row["ap"].obj().getValue("aa:bb:cc:dd:ee:05").int())
    }

    @Test fun floorsAndCellBoundariesStaySeparate() {
        val cells = CrowdCells()
        repeat(2) {
            cells.add(sample(floor = 1, x = -0.1))
            cells.add(sample(floor = 2, x = -0.1))
            cells.add(sample(floor = 1, x = 0.0))
        }
        assertEquals(setOf(1 to -1.0, 2 to -1.0, 1 to 1.0),
            rows(cells).map { it["f"].int() to it["x"].dbl() }.toSet())
    }

    @Test fun ignoresNewCellsBeyondCapButKeepsUpdatingExistingOnes() {
        val cells = CrowdCells()
        repeat(401) { i -> repeat(2) { cells.add(sample(x = i * 2.0)) } }
        cells.add(sample(x = 0.0))
        val rows = rows(cells)
        assertEquals(400, rows.size)
        assertTrue(rows.none { it["x"].dbl() == 801.0 })
        assertEquals(3, rows.single { it["x"].dbl() == 1.0 }["n"].int())
        assertEquals(300, Json.parse(cells.export(Random(1), limit = 300)).arr().size)
    }

    @Test fun exportsSixtyStrongestMeans() {
        val cells = CrowdCells()
        val first = aps(61).toMutableMap().apply { this["aa:bb:cc:dd:ee:00"] = -100f }
        val second = aps(61).toMutableMap().apply { this["aa:bb:cc:dd:ee:00"] = -20f }
        cells.add(sample(ap = first))
        cells.add(sample(ap = second))
        val ap = rows(cells).single()["ap"].obj()
        assertEquals(60, ap.size)
        assertEquals(-60, ap.getValue("aa:bb:cc:dd:ee:00").int())
    }

    @Test fun capsScansToServerLimit() {
        val cells = CrowdCells()
        repeat(1001) { cells.add(sample()) }
        assertEquals(1000, rows(cells).single()["n"].int())
    }

    @Test fun dropExportedKeepsUnsentAndCollectingCells() {
        val cells = CrowdCells()
        repeat(2) {
            cells.add(sample(floor = 1))
            cells.add(sample(floor = 2))
        }
        cells.add(sample(floor = 3))
        val sent = Json.parse(cells.export(Random(1), limit = 1)).arr().single().obj()
        cells.dropExported()
        val remaining = Json.parse(cells.save()).arr().map { it.obj() }
        assertEquals(2, remaining.size)
        assertTrue(remaining.none { it["f"].int() == sent["f"].int() })
        assertEquals(1, remaining.single { it["f"].int() == 3 }["n"].int())
        val saved = cells.save()
        cells.dropExported()
        assertEquals(saved, cells.save())
        assertEquals(1, rows(cells).size)
    }

    @Test fun eachExportReplacesRememberedKeys() {
        val cells = CrowdCells()
        repeat(2) { cells.add(sample()) }
        cells.export(Random(1))
        cells.export(Random(1), limit = 0)
        cells.dropExported()
        assertEquals(1, rows(cells).size)
    }

    @Test fun clearForgetsExportedKeys() {
        val cells = CrowdCells()
        repeat(2) { cells.add(sample()) }
        cells.export(Random(1))
        cells.clear()
        cells.add(sample())
        cells.dropExported()
        assertFalse(cells.isEmpty)
    }

    @Test fun filtersInsufficientScansAndAccessPoints() {
        val cells = CrowdCells()
        cells.add(sample())
        repeat(2) { cells.add(sample(floor = 2, ap = aps(4))) }
        assertFalse(cells.isEmpty)
        assertEquals("[]", cells.export(Random(1)))
        repeat(2) { cells.add(sample(floor = 3)) }
        assertEquals(3, rows(cells).single()["f"].int())
        cells.clear()
        assertTrue(cells.isEmpty)
        assertEquals("[]", cells.save())
    }

    @Test fun exportsOnlyAnonymousFieldsAndEscapesKeys() {
        val cells = CrowdCells()
        val special = "quote\"slash\\line\n\t\r\u0001"
        repeat(2) { cells.add(sample(ap = aps() + (special to -67f))) }
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val row = rows(cells).single()
            assertEquals(setOf("f", "x", "y", "n", "ap"), row.keys)
            assertEquals(-67, row["ap"].obj().getValue(special).int())
            assertTrue(cells.export(Random(1)).contains("\"x\":13.0"))
            val restored = CrowdCells().apply { load(cells.save()) }
            assertEquals(cells.save(), restored.save())
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test fun shufflesCellsWithoutChangingTheirContents() {
        val cells = CrowdCells()
        repeat(20) { i -> repeat(2) { cells.add(sample(x = i * 2.0)) } }
        val first = cells.export(Random(1))
        val second = cells.export(Random(2))
        assertNotEquals(first, second)
        assertEquals(Json.parse(first).arr().toSet(), Json.parse(second).arr().toSet())
    }

    @Test fun saveLoadPreservesSumsCountsAndFurtherAggregation() {
        val cells = CrowdCells()
        cells.add(sample(ap = aps(6, -67.25f)))
        cells.add(sample(ap = aps(5, -70.5f)))
        cells.add(sample(floor = 2))
        val restored = CrowdCells().apply { load(cells.save()) }
        assertEquals(cells.save(), restored.save())
        val next = sample(ap = aps(6, -61.75f))
        cells.add(next)
        restored.add(next)
        assertEquals(cells.save(), restored.save())
        assertEquals(cells.export(Random(1)), restored.export(Random(1)))
    }

    @Test fun garbageOrInvalidStateClearsEverything() {
        val cells = CrowdCells()
        for (bad in listOf("garbage", "", "{}", "[null]", "[{\"f\":1}]",
            "[{\"f\":1,\"x\":0,\"y\":0,\"n\":2,\"ap\":{\"a\":[-70,0]}}]")) {
            cells.add(sample())
            cells.load(bad)
            assertTrue(cells.isEmpty)
        }
    }
}
