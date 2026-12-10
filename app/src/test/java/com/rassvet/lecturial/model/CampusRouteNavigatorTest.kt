package com.rassvet.lecturial.model

import com.gmcnav.navi.core.Building
import com.gmcnav.navi.core.FileAssets
import com.gmcnav.navi.core.Search
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * «Как пройти» against the built-in navigator's own map and search: a room the schedule leads to is either found as
 * exactly that room or not on the map at all (then the navigator says so), never another room.
 * The building data is not in git (tools/navi_pack.py): without a local copy the test is skipped.
 */
class CampusRouteNavigatorTest {
    private val assets = File("../navigator/src/main/assets")
    private val search by lazy { Search(Building(FileAssets(assets))) }

    @Before
    fun buildingData() = assumeTrue("no local building data", File(assets, "map/places.json").isFile)
    private val siteRooms = javaClass.classLoader!!.getResource("site_rooms.txt")!!.readText(Charsets.UTF_8)
        .lines().map { it.trim() }.filter { it.isNotEmpty() }

    @Test
    fun `a room is found as itself or not at all`() {
        val wrong = siteRooms.mapNotNull { site ->
            val query = campusRouteQuery(site) ?: return@mapNotNull null
            val top = search.query(query).firstOrNull() ?: return@mapNotNull null
            val code = top.title.lowercase().split(' ').first()
            if (code == query.lowercase()) null else "$site → $query → ${top.title}"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `most teaching rooms are on the map`() {
        val found = siteRooms.count { site -> campusRouteQuery(site)?.let { search.query(it).isNotEmpty() } == true }
        // 55 of the site's spellings when the map was taken in (Альфа 1.x, 2.x and 5.12.x aren't drawn on it).
        assertTrue("found $found", found >= 50)
    }
}
