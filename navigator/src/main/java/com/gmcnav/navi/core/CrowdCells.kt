package com.gmcnav.navi.core

import java.util.Collections
import java.util.Random
import kotlin.math.floor
import kotlin.math.roundToInt

class CrowdCells {
    private data class Key(val floor: Int, val x: Int, val y: Int)
    private class Mean(var sum: Double, var count: Int)
    private class Cell(var n: Int = 0, val ap: MutableMap<String, Mean> = linkedMapOf())
    private val cells = linkedMapOf<Key, Cell>()
    private var exportedKeys = emptySet<Key>()

    val isEmpty: Boolean get() = cells.isEmpty()
    fun clear() {
        cells.clear()
        exportedKeys = emptySet()
    }

    fun dropExported() {
        exportedKeys.forEach { cells.remove(it) }
        exportedKeys = emptySet()
    }

    fun add(s: RadioSample) {
        if (!s.x.isFinite() || !s.y.isFinite()) return
        val key = Key(s.floor, floor(s.x / 2.0).toInt(), floor(s.y / 2.0).toInt())
        val cell = cells[key] ?: run {
            if (cells.size >= 400) return
            Cell().also { cells[key] = it }
        }
        // The server accepts at most 1000 scans per cell.
        if (cell.n >= 1000) return
        cell.n++
        for ((bssid, rssi) in s.ap) {
            if (!rssi.isFinite() || (cell.ap.size >= MAX_APS && bssid !in cell.ap)) continue
            val mean = cell.ap.getOrPut(bssid) { Mean(0.0, 0) }
            mean.sum += rssi.toDouble()
            mean.count++
        }
    }

    fun export(rnd: Random, limit: Int = 400): String {
        val ready = cells.entries.filter { it.value.n >= 2 && it.value.ap.size >= 5 }.toMutableList()
        Collections.shuffle(ready, rnd)
        val selected = ready.take(limit.coerceIn(0, 400))
        exportedKeys = selected.map { it.key }.toSet()
        return selected.joinToString(",", "[", "]") { (key, cell) ->
            val ap = cell.ap.entries.sortedByDescending { it.value.sum / it.value.count }.take(60)
                .joinToString(",", "{", "}") { (bssid, mean) ->
                    "${jsonStr(bssid)}:${(mean.sum / mean.count).roundToInt()}"
                }
            "{\"f\":${key.floor},\"x\":${key.x * 2.0 + 1},\"y\":${key.y * 2.0 + 1},\"n\":${cell.n},\"ap\":$ap}"
        }
    }

    fun save(): String = cells.entries.joinToString(",", "[", "]") { (key, cell) ->
        val ap = cell.ap.entries.joinToString(",", "{", "}") { (bssid, mean) ->
            "${jsonStr(bssid)}:[${mean.sum},${mean.count}]"
        }
        "{\"f\":${key.floor},\"x\":${key.x},\"y\":${key.y},\"n\":${cell.n},\"ap\":$ap}"
    }

    fun load(text: String) {
        clear()
        runCatching {
            val rows = Json.parse(text).arr()
            require(rows.size <= 400)
            for (row in rows) {
                val o = row.obj()
                val key = Key(integer(o["f"]), integer(o["x"]), integer(o["y"]))
                val cell = Cell(integer(o["n"]))
                require(cell.n in 1..1000 && key !in cells && o["ap"].obj().size <= MAX_APS)
                for ((bssid, value) in o["ap"].obj()) {
                    val pair = value.arr()
                    require(pair.size == 2)
                    val sum = pair[0].dbl()
                    val count = integer(pair[1])
                    require(sum.isFinite() && count in 1..cell.n)
                    cell.ap[bssid] = Mean(sum, count)
                }
                cells[key] = cell
            }
        }.onFailure { clear() }
    }

    private fun integer(value: Any?): Int {
        val number = value.dbl()
        require(number.isFinite() && number == number.toInt().toDouble())
        return number.toInt()
    }

    private companion object {
        /** Export sends the 60 strongest; more stored per cell is only memory (a busy hall sees hundreds of hotspots). */
        const val MAX_APS = 200
    }
}
