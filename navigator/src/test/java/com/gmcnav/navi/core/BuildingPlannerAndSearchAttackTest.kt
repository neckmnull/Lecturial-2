package com.gmcnav.navi.core

import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-3 attack-vector & robustness tests for `:navigator` core models:
 * `Sites` GPS accuracy spoofing, `Building` grid/affine/walked parsing,
 * `Categories` & `Search` service-room hiding & ReDoS resistance,
 * `PlanGate` cancellation, `Planner` closures & СКУД fallbacks,
 * `Guidance` anti-teleportation/jump/wrong-floor hysteresis, and `VoiceVariants`.
 *
 * Pure JVM (JUnit 4 + Kotlin stdlib only; zero Android dependencies).
 */
class BuildingPlannerAndSearchAttackTest {

    private fun shortGridBytes(g: ShortArray): ByteArray {
        val bb = ByteBuffer.allocate(g.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in g) bb.putShort(v)
        return bb.array()
    }

    private fun mapAssets(entries: Map<String, ByteArray>): AssetSource = AssetSource { path ->
        val data = entries[path] ?: throw FileNotFoundException(path)
        ByteArrayInputStream(data)
    }

    private inner class MiniBuildingEnv(
        val includeGeoSingular: Boolean = false,
        val walkedJson: String? = null,
    ) {
        val cols = 80
        val rows = 60
        val res = 0.3
        val x0 = 0.0
        val y1 = 18.0

        val b: Building
        val router: Router
        val planner: Planner
        val search: Search

        fun xOf(c: Int): Double = x0 + (c + 0.5) * res
        fun yOf(r: Int): Double = y1 - (r + 0.5) * res
        fun cell(r: Int, c: Int): Int = r * cols + c
        fun place(floor: Int, r: Int, c: Int, title: String = "P($floor,$r,$c)"): Place {
            val fi = b.fi(floor)
            return Place("point", title, Building.floorName(floor), floor, xOf(c), yOf(r), listOf(GridPt(fi, cell(r, c))))
        }

        init {
            val g1 = ShortArray(rows * cols)
            val g2 = ShortArray(rows * cols)

            fun fill(g: ShortArray, r0: Int, r1: Int, c0: Int, c1: Int, roomId: Int) {
                for (r in r0..r1) for (c in c0..c1) g[r * cols + c] = roomId.toShort()
            }

            // Floor 1:
            // Long straight corridor (rows 10..15, cols 4..68) -> room 101 (4..14), room 102 (15..55), room 103 (56..68)
            // Parallel south corridor (rows 32..37, cols 4..68) -> room 104
            // Vertical links at west (cols 6..10, rows 16..31) and east (cols 60..64, rows 16..31)
            fill(g1, 10, 15, 4, 14, 101)
            fill(g1, 10, 15, 15, 55, 102)
            fill(g1, 10, 15, 56, 68, 103)
            fill(g1, 32, 37, 4, 68, 104)
            fill(g1, 16, 31, 6, 10, 101)
            fill(g1, 16, 31, 60, 64, 103)

            // Restricted wing behind AccessLine 1 (col 69..75, room 105)
            fill(g1, 10, 15, 69, 76, 105)

            // Completely walled-off room 106 (rows 45..52, cols 50..60)
            fill(g1, 45, 52, 50, 60, 106)

            // Service / technical room 107 (Электрощитовая, num 1454)
            fill(g1, 45, 52, 10, 20, 107)

            // Outdoor territory (area > 100_000 -> ignored by footprint BFS)
            fill(g1, 0, 3, 0, 79, 199)

            // Floor 2: corridor (rows 10..15, cols 4..68) -> room 201
            fill(g2, 10, 15, 4, 68, 201)

            fun roomJs(id: Int, fl: Int, nums: List<String>, names: List<String>, r: Int, c: Int, area: Double = 50.0): String {
                val px = xOf(c); val py = yOf(r)
                val nJs = nums.joinToString(",") { jsonStr(it) }
                val mJs = names.joinToString(",") { jsonStr(it) }
                val lJs = if (nums.size == 1) "[[$px,$py]]" else "[]"
                return """{"id":$id,"floor":$fl,"nums":[$nJs],"names":[$mJs],"func":[],"zone":null,"area":$area,"pole":[$px,$py],"labels":$lJs,"reach":true,"anchor":[$r,$c],"void":false}"""
            }

            val roomsJs = listOf(
                roomJs(101, 1, listOf("101"), listOf("Альфа 5.4 · Аудитория"), 12, 8, 60.0),
                roomJs(102, 1, listOf("102"), listOf("Коридор северный"), 12, 35, 40.0),
                roomJs(103, 1, listOf("103"), listOf("Бета 4.1 · Зал"), 12, 62, 70.0),
                roomJs(104, 1, listOf("104"), listOf("Коридор южный"), 34, 35, 40.0),
                roomJs(105, 1, listOf("105"), listOf("Закрытая лаборатория"), 12, 73, 30.0),
                roomJs(106, 1, listOf("106"), listOf("Изолированная комната"), 48, 55, 25.0),
                roomJs(107, 1, listOf("1454"), listOf("Электрощитовая 0.4 кВ"), 48, 15, 18.0),
                roomJs(199, 1, emptyList(), listOf("Территория вокруг"), 1, 40, 250_000.0),
                roomJs(201, 2, listOf("201"), listOf("Кафе"), 12, 35, 80.0),
            ).joinToString(",")

            val c1x = xOf(62); val c1y = yOf(12)
            val c2x = xOf(8); val c2y = yOf(12)
            val connsJs = """
                {"id":1,"kind":"stair","name":"Лестница 1","floors":[1,2],"pos":{"1":[$c1x,$c1y,12,62],"2":[$c1x,$c1y,12,62]},"near":null,"bbox":null},
                {"id":2,"kind":"lift","name":"Лифт 2 (1000 кг)","floors":[1,2],"pos":{"1":[$c2x,$c2y,12,8],"2":[$c2x,$c2y,12,8]},"near":null,"bbox":null}
            """.trimIndent()

            val ax = xOf(69)
            val accessJs = """[{"id":1,"floor":1,"level":2,"name":"СКУД лаборатории","pts":[[$ax,${yOf(9)}],[$ax,${yOf(16)}]]}]"""
            val geoJs = if (includeGeoSingular) ""","geo":{"plan_to_lonlat":[[0.0,0.0],[0.0,0.0],[39.95,43.41]]}""" else ""

            val placesJson = """
                {
                  "title":"Mini Test Building",
                  "grid":{"x0":$x0,"y1":$y1,"res":$res,"cols":$cols,"rows":$rows},
                  "center":[${xOf(cols / 2)},${yOf(rows / 2)}],
                  "floors":[{"n":1,"elev":0.0,"name":"1 этаж"},{"n":2,"elev":4.2,"name":"2 этаж"}],
                  "rooms":[$roomsJs],
                  "doors":[],
                  "conn":[$connsJs],
                  "access":$accessJs,
                  "access_rooms":[]
                  $geoJs
                }
            """.trimIndent()

            val assets = mutableMapOf(
                "map/places.json" to placesJson.toByteArray(Charsets.UTF_8),
                "map/nav1.u16" to shortGridBytes(g1),
                "map/nav2.u16" to shortGridBytes(g2),
            )
            if (walkedJson != null) assets["map/walked.json"] = walkedJson.toByteArray(Charsets.UTF_8)

            b = Building(mapAssets(assets))
            router = Router(b)
            planner = Planner(b, router)
            search = Search(b)
        }
    }

    // -------------------------------------------------------------------------
    // 1. Sites GPS Accuracy Spoofing & Antipodal Floating-Point Boundaries
    // -------------------------------------------------------------------------

    @Test
    fun `Sites detect caps the fix accuracy`() {
        val sites = Sites.parse(
            """{"sites":[{"id":"gmc","title":"НТУ, корпус","prefix":"","lon":39.95090,"lat":43.41441,"radius_m":300}]}""",
        )
        assertEquals(1, sites.size)

        // Moscow (~1360 km away) with normal GPS accuracy (15 m) is outside campus.
        val moscowNormal = Sites.detect(sites, lat = 55.7558, lon = 37.6173, accM = 15.0)
        assertNull("Moscow with normal accuracy must be outside", moscowNormal.site)
        assertTrue(moscowNormal.distM > 1_300_000.0)

        // Fixed: the accuracy counts up to Sites.MAX_ACC_M, a broken one as 0.
        val nySpoofed = Sites.detect(sites, lat = 40.7128, lon = -74.0060, accM = 20_000_000.0)
        assertNull("A huge accuracy must not put New York inside the campus", nySpoofed.site)

        val infAcc = Sites.detect(sites, lat = -33.8688, lon = 151.2093, accM = Double.POSITIVE_INFINITY)
        assertNull("+Infinity accuracy must not put Sydney inside the campus", infAcc.site)

        // NaN accuracy at the campus itself: counted as 0, still inside.
        val nanAcc = Sites.detect(sites, lat = 43.41441, lon = 39.95090, accM = Double.NaN)
        assertNotNull(nanAcc.site)

        // Antipodal great-circle distance sanity.
        val antipodal = Sites.dist(0.0, 0.0, 0.0, 180.0)
        assertTrue("Antipodal distance is ~half Earth circumference or finite", antipodal.isFinite() && antipodal > 20_000_000.0)
    }

    // -------------------------------------------------------------------------
    // 2. Building Binary Grid, Singular Affine Matrix & walked.json Boundaries
    // -------------------------------------------------------------------------

    @Test
    fun `Building computes footprint excluding huge outdoor room and parses Greek alpha codes`() {
        val env = MiniBuildingEnv()
        val fp = env.b.footprint
        // Footprint must cover the main building (rows 10..37), NOT outdoor room 199 (rows 0..3).
        assertTrue("Outdoor room 199 must be in outdoorRooms", 199 in env.b.outdoorRooms)
        assertTrue("Footprint top y1 must stay below outdoor strip", fp[3] < env.yOf(4))

        assertEquals("α5.4", env.b.alphaCode("Альфа 5.4 · Аудитория"))
        assertEquals("β4.1", env.b.alphaCode("Бета 4.1 · Зал"))
        assertEquals("α5.4 · Альфа 5.4 · 1454", env.b.labelTitle("1454", "Альфа 5.4"))
    }

    @Test
    fun `EMPIRICAL FINDING - Building throws BufferUnderflowException on truncated u16 grid and NaN on singular geo affine`() {
        val truncatedPlaces = """
            {
              "title":"Trunc",
              "grid":{"x0":0.0,"y1":3.0,"res":0.3,"cols":10,"rows":10},
              "center":[1.5,1.5],
              "floors":[{"n":1,"elev":0.0,"name":"1 этаж"}],
              "rooms":[],"doors":[],"conn":[]
            }
        """.trimIndent()
        val truncatedAssets = mapAssets(
            mapOf(
                "map/places.json" to truncatedPlaces.toByteArray(Charsets.UTF_8),
                "map/nav1.u16" to ByteArray(10), // expects 10*10*2 = 200 bytes
            ),
        )
        assertThrows(BufferUnderflowException::class.java) { Building(truncatedAssets) }

        // Singular affine matrix (det == 0.0) produces NaN in fromLonLat() and northHeading (Building.kt:351, 402).
        val singular = MiniBuildingEnv(includeGeoSingular = true)
        val pt = singular.b.fromLonLat(39.95, 43.41)
        assertTrue("Singular geo affine produces NaN/Infinity in fromLonLat", !pt[0].isFinite() || !pt[1].isFinite())
        assertTrue("Singular geo affine produces NaN in northHeading", singular.b.northHeading.isNaN())
    }

    @Test
    fun `Building walked lazy parser catches negative run index safely`() {
        val env = MiniBuildingEnv(walkedJson = """{"floors":{"1":[-5,10]}}""")
        // IndexOutOfBoundsException inside walked lazy is caught by Building.kt:260 -> returns empty BitSet.
        assertFalse(env.b.isWalked(0, 0))
    }

    // -------------------------------------------------------------------------
    // 3. Categories & Search: Service-Room Privacy, Homoglyphs & ReDoS Resistance
    // -------------------------------------------------------------------------

    @Test
    fun `Categories hides technical and private utility spaces while separating residential kitchens`() {
        for (tech in listOf("Электрощитовая 0.4 кВ", "Серверная", "Венткамера", "Кладовая инвентаря", "Узел связи")) {
            assertTrue("Must classify as technical: $tech", Categories.isTechnical(tech))
            assertTrue("Must classify as service: $tech", Categories.isService(tech))
            assertEquals("Technical room must have empty public category: $tech", "", Categories.of(tech))
        }
        assertEquals("", Categories.of("Санузел 202")) // private en-suite bathroom hidden
        assertEquals("", Categories.of("Санузел для персонала")) // staff-only hidden
        assertEquals("wc", Categories.of("Санузел женский"))
        assertEquals("", Categories.of("Кухня", residential = false))
        assertEquals("home", Categories.of("Кухня", residential = true))
    }

    @Test
    fun `Search hides service rooms from keyword queries resolves Latin lookalikes and resists ReDoS`() {
        val env = MiniBuildingEnv()

        // Service room 1454 (Электрощитовая) hidden from keyword search, found ONLY by exact room number.
        assertTrue(
            "Technical room must not appear for keyword 'электрощитовая'",
            env.search.query("электрощитовая").none { it.title.contains("1454") },
        )
        assertTrue(
            "Exact room number 1454 must still locate room",
            env.search.query("1454").any { it.title.contains("1454") },
        )

        // Latin lookalikes b4.1 / a5.4 resolve to Бета 4.1 / Альфа 5.4.
        assertTrue(env.search.query("b4.1").any { it.title.contains("β4.1") })
        assertTrue(env.search.query("a5.4").any { it.title.contains("α5.4") })

        // Floor filter extraction ("2 этаж кафе").
        val floor2Cafe = env.search.query("2 этаж кафе")
        assertTrue(floor2Cafe.isNotEmpty())
        assertTrue(floor2Cafe.all { it.floor == 2 })

        // ReDoS / hostile 10k-char input must finish quickly without exception.
        val t0 = System.nanoTime()
        val hostile = "a".repeat(5_000) + "(((1-07-06)))" + " этаж ".repeat(500)
        env.search.query(hostile)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Hostile 10k query took ${elapsedMs}ms (must be < 1000ms)", elapsedMs < 1_000L)
    }

    // -------------------------------------------------------------------------
    // 4. PlanGate, Planner Closures / СКУД Fallbacks, Guidance & VoiceVariants
    // -------------------------------------------------------------------------

    @Test
    fun `PlanGate invalidates stale planning tokens on begin and close`() {
        var cancelCalls = 0
        val gate = PlanGate { cancelCalls++ }
        val t1 = gate.begin()
        assertTrue(gate.current(t1))
        val t2 = gate.begin()
        assertFalse(gate.current(t1))
        assertTrue(gate.current(t2))
        gate.close()
        assertFalse(gate.current(t2))
        assertEquals(3, cancelCalls)
    }

    @Test
    fun `Planner respects user closures triggers SKUD accessFallback and marks walled-off room unreachable`() {
        val env = MiniBuildingEnv()
        env.router.userLevel = 1

        val start = env.place(1, 12, 8, "Старт")
        val endEast = env.place(1, 12, 62, "Восток")

        // Blocking north corridor forces route around the south corridor.
        val beforeRoutes = env.planner.plan(start, endEast)
        assertTrue(beforeRoutes.isNotEmpty())
        val closure = env.planner.addClosure(1, env.xOf(35), env.yOf(12), radius = 3.0)
        val detoured = env.planner.plan(start, endEast)
        assertTrue("Route around closure must exist via south corridor", detoured.isNotEmpty())
        assertTrue("Detour must avoid blocked north corridor cell", detoured.first().walk > beforeRoutes.first().walk)
        env.planner.removeClosure(closure.id)

        // Level-2 СКУД room (105) for level-1 user -> stops in front of barrier with accessStop != null.
        val restrictedGoal = env.place(1, 12, 74, "Лаборатория")
        val accessRoutes = env.planner.plan(start, restrictedGoal)
        assertEquals(1, accessRoutes.size)
        assertNotNull("Must stop at СКУД barrier", accessRoutes.single().accessStop)
        assertEquals("До прохода СКУД", accessRoutes.single().label)

        // Walled-off room (106) -> nearestFallback marks route unreachable = true.
        val walledGoal = env.place(1, 48, 55, "Изолированная")
        val walledRoutes = env.planner.plan(start, walledGoal)
        assertEquals(1, walledRoutes.size)
        assertTrue("Walled-off room must produce unreachable fallback", walledRoutes.single().unreachable)
    }

    @Test
    fun `Guidance bounds single-fix teleportation accepts held forward jumps once and enforces wrong-floor hold`() {
        val env = MiniBuildingEnv()
        val start = env.place(1, 12, 6)
        val end = env.place(1, 12, 66) // ~18 m straight corridor
        val route = env.planner.plan(start, end).first()
        val guidance = Guidance(env.b, route)

        // Initial fix at start (steps = 0).
        val st0 = guidance.update(Fix(1_000_000_000L, 1, env.xOf(6), env.yOf(12), 2.5, Math.PI / 2, "wifi", moving = true, steps = 0))
        assertFalse(st0.offRoute)
        assertEquals(0.0, st0.s, 0.5)

        // Single teleporting Wi-Fi fix 15 m ahead with 0 steps: PDR maxAdv (~1.3m) blocks immediate jump!
        val stTeleport1 = guidance.update(Fix(2_000_000_000L, 1, env.xOf(56), env.yOf(12), 2.5, Math.PI / 2, "wifi", moving = true, steps = 0))
        assertTrue("Single glitch fix must be bounded by maxAdv (was ${stTeleport1.s})", stTeleport1.s < 3.0)
        assertEquals(0, guidance.jumpsAccepted)

        // Second fix at same 15m ahead spot >= 2s later: jump accepted cleanly with single recursion (no StackOverflow).
        val stTeleport2 = guidance.update(Fix(4_500_000_000L, 1, env.xOf(56), env.yOf(12), 2.5, Math.PI / 2, "wifi", moving = true, steps = 0))
        assertEquals(1, guidance.jumpsAccepted)
        assertTrue("Held forward jump accepted cleanly (s=${stTeleport2.s})", stTeleport2.s > 12.0)

        // Wrong floor: 1st fix does not fire offRoute immediately; holding >= 5s (FLOOR_HOLD_NS) triggers offReason="floor".
        val wf1 = guidance.update(Fix(5_000_000_000L, 2, env.xOf(30), env.yOf(12), 2.5, 0.0, "wifi", moving = false, steps = 0))
        assertFalse("Single wrong-floor fix must wait for FLOOR_HOLD_NS", wf1.offRoute)
        val wf2 = guidance.update(Fix(11_000_000_000L, 2, env.xOf(30), env.yOf(12), 2.5, 0.0, "wifi", moving = false, steps = 0))
        assertTrue("Sustained wrong floor must trigger offRoute", wf2.offRoute)
        assertEquals("floor", wf2.offReason)
        assertTrue(wf2.needReroute)

        // Immediate follow-up within REROUTE_MIN_NS (5s) must suppress duplicate reroute request.
        val wf3 = guidance.update(Fix(12_000_000_000L, 2, env.xOf(30), env.yOf(12), 2.5, 0.0, "wifi", moving = false, steps = 0))
        assertFalse("Reroute must be rate-limited by REROUTE_MIN_NS", wf3.needReroute)
    }

    @Test
    fun `VoiceVariants enforces once-per-day rare prompts handles non-positive weights and Phrases formats distances`() {
        val json = """
            {
              "events": {
                "Arrival": [
                  {"key":"PedestrianRouteFinished","file":"0.mp3","w":0.7,"default":true,"text":"вы пришли"},
                  {"key":"PedestrianRouteFinished","file":"1.mp3","w":0.3,"text":"вы на месте"},
                  {"key":"PedestrianRouteFinished","file":"zero.mp3","w":0.0},
                  {"key":"PedestrianRouteFinished","file":"neg.mp3","w":-5.0},
                  {"key":"PedestrianRouteFinished","file":"rare.mp3","w":0.0,"rare":{"chance":1.0,"minRoute":10.0,"orFloorChange":false},"text":"редкая фраза"}
                ]
              }
            }
        """.trimIndent()
        val variants = VoiceVariants(json, seed = 42L)
        variants.today = { "2026-12-10" }

        // First pick on routeLen >= 10m triggers rare option (chance=1.0) and records rareDays.
        val first = variants.pick("Arrival", routeLen = 25.0)
        assertEquals("rare.mp3", first?.file)
        assertEquals("2026-12-10", variants.rareDays["PedestrianRouteFinished/rare.mp3"])

        // Subsequent picks same day never repeat rare.mp3, never pick zero/negative weight, and never repeat characterful 1.mp3 twice in a row.
        var prevFile = first!!.file
        repeat(40) {
            val next = variants.pick("Arrival", routeLen = 25.0)!!
            assertTrue("Must not pick rare twice in one day", next.file != "rare.mp3")
            assertTrue("Must not pick zero/negative weight", next.file in setOf("0.mp3", "1.mp3"))
            if (prevFile == "1.mp3") assertEquals("Characterful option must not repeat twice in a row", "0.mp3", next.file)
            prevFile = next.file
        }

        // Phrases helper boundary checks
        assertEquals(5, Phrases.roundDist(1.0))
        assertEquals(30, Phrases.roundDist(28.0))
        assertEquals(150, Phrases.roundDist(140.0))
        assertEquals(listOf("100", "20", "5"), Phrases.numberKeys(125))
        assertEquals("Meter", Phrases.meterKey(21))
        assertEquals("Meters", Phrases.meterKey(11))
        assertEquals("Meters2_4", Phrases.meterKey(24))
    }
}
