package com.gmcnav.navi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.hypot

/**
 * Unit and security tests for СКУД physical access control, closures/cancellation,
 * search & category privacy, guidance/maneuvers/voice/sites, and Replay binary parsing.
 */
class RoutingAccessAndReplaySecurityTest {

    // ------------------------------------------------------------------ synthetic 2-floor building fixture

    private class SyntheticEnv {
        val cols = 100
        val rows = 80
        val res = 0.3
        val x0 = 0.0
        val y1 = 24.0

        val b: Building
        val router: Router
        val planner: Planner
        val search: Search

        fun xOf(c: Int): Double = x0 + (c + 0.5) * res
        fun yOf(r: Int): Double = y1 - (r + 0.5) * res
        fun cell(r: Int, c: Int): Int = r * cols + c
        fun pt(fi: Int, r: Int, c: Int): GridPt = GridPt(fi, cell(r, c))

        fun place(floor: Int, r: Int, c: Int, title: String = "Pt($floor,$r,$c)"): Place {
            val fi = b.fi(floor)
            return Place("point", title, Building.floorName(floor), floor, xOf(c), yOf(r), listOf(GridPt(fi, cell(r, c))))
        }

        init {
            val g1 = ShortArray(rows * cols)
            val g2 = ShortArray(rows * cols)

            fun fill(g: ShortArray, r0: Int, r1: Int, c0: Int, c1: Int, roomId: Int) {
                for (r in r0..r1) for (c in c0..c1) g[r * cols + c] = roomId.toShort()
            }

            // Floor 1 public skeleton:
            // West Lobby (101 Кафе), North Corridor (102), South Corridor (103), East Hall (104 Альфа 5.4)
            fill(g1, 10, 65, 4, 14, 101)
            fill(g1, 10, 15, 15, 59, 102)
            fill(g1, 50, 55, 15, 59, 103)
            fill(g1, 10, 65, 60, 70, 104)

            // Restricted Wing A: public approach (cols 71..80, AccessLine 1 at col 80) -> Room 105 (cols 81..92)
            fill(g1, 10, 15, 71, 80, 104)
            fill(g1, 10, 15, 81, 92, 105)

            // Restricted AccessRoom 106 (Серверная, level 2) with doorway at cols 71..74
            fill(g1, 28, 31, 71, 74, 106)
            fill(g1, 26, 33, 75, 92, 106)

            // Separate Restricted AccessRoom 107 (Архив закрытый, level 2) separated by walls + public East Hall
            fill(g1, 40, 43, 71, 74, 107)
            fill(g1, 38, 45, 75, 92, 107)

            // One-way exit wing: public vestibule cols 71..77 (AccessLine 2 one_way="exit" at col 77, exit_dir=[-1,0]) -> Room 108
            fill(g1, 50, 55, 71, 77, 104)
            fill(g1, 50, 55, 78, 92, 108)

            // Scheduled AccessLine 3 wing: public vestibule south of South Corridor (rows 56..61, cols 26..31) -> Room 109
            fill(g1, 56, 61, 26, 31, 103)
            fill(g1, 62, 72, 24, 34, 109)

            // Chamber D1 (isolated): 45-degree diagonal level-2 AccessLine 4 dividing Room 110
            fill(g1, 24, 34, 22, 32, 110)

            // Chamber D2 (isolated): checkerboard diagonal corner test (NW=112 public, SE=113 public, NE/SW=111 level-2 AccessRoom)
            fill(g1, 24, 28, 40, 44, 112)
            fill(g1, 29, 33, 45, 49, 113)
            fill(g1, 24, 28, 45, 49, 111)
            fill(g1, 29, 33, 40, 44, 111)

            // Technical / service rooms on Floor 1
            fill(g1, 62, 68, 41, 47, 114) // 1356 Электрощитовая
            fill(g1, 62, 68, 50, 56, 115) // 1570 Кладовая инвентаря

            // Floor 2: Gallery (201, connects to Stair 1 at (12, 65)) + East Hall (202, connects to Lift 2 at (52, 65))
            fill(g2, 10, 15, 10, 70, 201)
            fill(g2, 16, 55, 60, 70, 202)

            fun roomJson(
                id: Int, floor: Int, nums: List<String>, names: List<String>,
                rPole: Int, cPole: Int, area: Double = 40.0, func: List<String> = emptyList(),
            ): String {
                val numsJs = nums.joinToString(",") { jsonStr(it) }
                val namesJs = names.joinToString(",") { jsonStr(it) }
                val funcJs = func.joinToString(",") { jsonStr(it) }
                val px = xOf(cPole); val py = yOf(rPole)
                val labelsJs = if (nums.size == 1) "[[$px,$py]]" else "[]"
                return """{"id":$id,"floor":$floor,"nums":[$numsJs],"names":[$namesJs],"func":[$funcJs],"zone":null,"area":$area,"pole":[$px,$py],"labels":$labelsJs,"reach":true,"anchor":[$rPole,$cPole],"void":false}"""
            }

            val roomsJson = listOf(
                roomJson(101, 1, listOf("101"), listOf("Кафе"), 35, 9, 55.0),
                roomJson(102, 1, listOf("102"), listOf("Коридор северный"), 12, 36, 25.0),
                roomJson(103, 1, listOf("103"), listOf("Коридор южный"), 52, 36, 25.0),
                roomJson(104, 1, listOf("1454"), listOf("Альфа 5.4 · Аудитория"), 35, 65, 60.0),
                roomJson(105, 1, listOf("105"), listOf("Лаборатория СКУД"), 12, 86, 22.0),
                roomJson(106, 1, listOf("106"), listOf("Серверная"), 29, 85, 30.0),
                roomJson(107, 1, listOf("107"), listOf("Архив закрытый"), 41, 85, 30.0),
                roomJson(108, 1, listOf("108"), listOf("Запасной выход"), 52, 85, 24.0),
                roomJson(109, 1, listOf("109"), listOf("Учебный офис"), 66, 28, 32.0),
                roomJson(110, 1, listOf("110"), listOf("Зал диагональный"), 29, 27, 12.0),
                roomJson(111, 1, listOf("111"), listOf("Закрытый сектор"), 26, 47, 10.0),
                roomJson(112, 1, listOf("112"), listOf("Открытый угол А"), 26, 42, 6.0),
                roomJson(113, 1, listOf("113"), listOf("Открытый угол Б"), 31, 47, 6.0),
                roomJson(114, 1, listOf("1356"), listOf("Электрощитовая"), 65, 44, 14.0),
                roomJson(115, 1, listOf("1570"), listOf("Кладовая инвентаря"), 65, 53, 14.0),
                roomJson(201, 2, listOf("201"), listOf("Галерея 2 этажа"), 12, 35, 35.0),
                roomJson(202, 2, listOf("202"), listOf("Холл 2 этажа"), 35, 65, 40.0),
            ).joinToString(",")

            val doorsJson = listOf(
                """{"id":1,"floor":1,"x":${xOf(4)},"y":${yOf(20)},"rooms":[101],"ext":true,"size":1.5}""",
                """{"id":2,"floor":1,"x":${xOf(44)},"y":${yOf(68)},"rooms":[114],"ext":true,"size":1.2}""",
                """{"id":3,"floor":1,"x":${xOf(80)},"y":${yOf(12)},"rooms":[104,105],"ext":false,"size":1.5,"access":2,"access_line":1}""",
            ).joinToString(",")

            val connJson = listOf(
                """{"id":1,"kind":"stair","name":"Лестница 1","floors":[1,2],"pos":{"1":[${xOf(65)},${yOf(12)},12,65],"2":[${xOf(65)},${yOf(12)},12,65]}}""",
                """{"id":2,"kind":"lift","name":"Лифт 1 (1000 кг)","floors":[1,2],"pos":{"1":[${xOf(65)},${yOf(52)},52,65],"2":[${xOf(65)},${yOf(52)},52,65]}}""",
            ).joinToString(",")

            val accessJson = listOf(
                // Line 1: vertical level-2 barrier at col 80 (rows 10..15)
                """{"id":1,"floor":1,"level":2,"name":"СКУД Лаборатория","pts":[[${xOf(80)},${yOf(15)}],[${xOf(80)},${yOf(10)}]]}""",
                // Line 2: one_way="exit" barrier at col 77 (rows 50..55), free going west (-x) out of Room 108
                """{"id":2,"floor":1,"level":2,"name":"Турникет выход","pts":[[${xOf(77)},${yOf(55)}],[${xOf(77)},${yOf(50)}]],"one_way":"exit","exit_dir":[-1.0,0.0]}""",
                // Line 3: scheduled horizontal barrier at row 61 (cols 26..31), open Mon-Thu 11:00-13:00 MSK
                """{"id":3,"floor":1,"level":2,"name":"СКУД Учебный офис","pts":[[${xOf(26)},${yOf(61)}],[${xOf(31)},${yOf(61)}]],"schedule":[{"days":[1,2,3,4],"start":"11:00","end":"13:00"}]}""",
                // Line 4: 45-degree diagonal level-2 barrier across Room 110
                """{"id":4,"floor":1,"level":2,"name":"Диагональный СКУД","pts":[[${xOf(32)},${yOf(24)}],[${xOf(22)},${yOf(34)}]]}""",
            ).joinToString(",")

            val accessRoomsJson = listOf(
                """{"floor":1,"room":106,"level":2,"name":"Серверная","line":0,"area":30.0}""",
                """{"floor":1,"room":107,"level":2,"name":"Архив закрытый","line":0,"area":30.0}""",
                """{"floor":1,"room":111,"level":2,"name":"Закрытый сектор","line":0,"area":10.0}""",
            ).joinToString(",")

            val placesJson = """{
                "title":"Синтетический корпус",
                "grid":{"x0":$x0,"y1":$y1,"res":$res,"cols":$cols,"rows":$rows},
                "center":[15.0,12.0],
                "floors":[
                    {"n":1,"elev":0.0,"name":"1 этаж"},
                    {"n":2,"elev":4.0,"name":"2 этаж"}
                ],
                "rooms":[$roomsJson],
                "doors":[$doorsJson],
                "conn":[$connJson],
                "access":[$accessJson],
                "access_rooms":[$accessRoomsJson]
            }""".trimIndent()

            fun shortsToLeBytes(sa: ShortArray): ByteArray {
                val bb = ByteBuffer.allocate(sa.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                bb.asShortBuffer().put(sa)
                return bb.array()
            }

            val assets = mapOf(
                "map/places.json" to placesJson.toByteArray(Charsets.UTF_8),
                "map/nav1.u16" to shortsToLeBytes(g1),
                "map/nav2.u16" to shortsToLeBytes(g2),
            )
            val src = AssetSource { path ->
                val data = assets[path] ?: throw FileNotFoundException(path)
                ByteArrayInputStream(data)
            }
            b = Building(src)
            router = Router(b)
            planner = Planner(b, router)
            search = Search(b)
        }
    }

    private fun moscowMs(year: Int, month1Based: Int, day: Int, hour: Int, minute: Int): Long {
        val c = Calendar.getInstance(TimeZone.getTimeZone("Europe/Moscow"))
        c.clear()
        c.set(year, month1Based - 1, day, hour, minute, 0)
        return c.timeInMillis
    }

    // ------------------------------------------------------------------ 1. СКУД Physical Access Control

    @Test
    fun skudLevel2AccessLineBlocksBasicUserAndAllowsExtendedUser() {
        val env = SyntheticEnv()
        val start = listOf(env.pt(0, 12, 8))
        val goal = listOf(env.pt(0, 12, 86))

        assertEquals(2, env.router.accessAt(0, env.cell(12, 80)))
        assertEquals(1, env.router.accessLineAt(0, env.cell(12, 80))?.id)

        env.router.userLevel = 1
        assertNull("Basic user (level 1) must NOT cross level-2 AccessLine", env.router.route(RouteQuery(start, goal)))

        env.router.userLevel = 2
        val raw = env.router.route(RouteQuery(start, goal))
        assertNotNull("Extended user (level 2) must route across level-2 AccessLine", raw)
        assertEquals(env.cell(12, 86), raw!!.states.last() % env.b.n)
    }

    @Test
    fun skudLevel2AccessRoomBlocksBasicUserAndAllowsExtendedUser() {
        val env = SyntheticEnv()
        val start = listOf(env.pt(0, 29, 65))
        val goal = listOf(env.pt(0, 29, 85))

        assertEquals(2, env.router.accessAt(0, env.cell(29, 85)))

        env.router.userLevel = 1
        assertNull("Basic user (level 1) must NOT enter level-2 AccessRoom", env.router.route(RouteQuery(start, goal)))

        env.router.userLevel = 2
        val raw = env.router.route(RouteQuery(start, goal))
        assertNotNull("Extended user (level 2) must enter level-2 AccessRoom", raw)
        assertEquals(env.cell(29, 85), raw!!.states.last() % env.b.n)
    }

    @Test
    fun skudDiagonalAccessLineHasNoDiagonalLeak() {
        val env = SyntheticEnv()
        val nw = listOf(env.pt(0, 25, 23))
        val se = listOf(env.pt(0, 33, 31))

        assertEquals(0, env.router.accessAt(0, env.cell(25, 23)))
        assertEquals(0, env.router.accessAt(0, env.cell(33, 31)))

        env.router.userLevel = 1
        assertNull("Level-1 user must NOT leak diagonally across 45-deg AccessLine (NW->SE)", env.router.route(RouteQuery(nw, se)))
        assertNull("Level-1 user must NOT leak diagonally across 45-deg AccessLine (SE->NW)", env.router.route(RouteQuery(se, nw)))

        env.router.userLevel = 2
        assertNotNull("Level-2 user must cross 45-deg AccessLine", env.router.route(RouteQuery(nw, se)))
    }

    @Test
    fun skudDiagonalCornerBetweenTwoAccessRoomQuadrantsHasNoDiagonalLeak() {
        val env = SyntheticEnv()
        val cornerNw = listOf(env.pt(0, 28, 44))
        val cornerSe = listOf(env.pt(0, 29, 45))
        val deepNw = listOf(env.pt(0, 26, 42))
        val deepSe = listOf(env.pt(0, 31, 47))

        assertEquals(0, env.router.accessAt(0, env.cell(28, 44)))
        assertEquals(0, env.router.accessAt(0, env.cell(29, 45)))
        assertEquals(2, env.router.accessAt(0, env.cell(28, 45)))
        assertEquals(2, env.router.accessAt(0, env.cell(29, 44)))

        env.router.userLevel = 1
        assertNull("Must NOT cut diagonally across two level-2 AccessRoom corner cells", env.router.route(RouteQuery(cornerNw, cornerSe)))
        assertNull("Must NOT route diagonally between public quadrants across AccessRoom corner", env.router.route(RouteQuery(deepNw, deepSe)))

        env.router.userLevel = 2
        assertNotNull("Level-2 user must pass through corner", env.router.route(RouteQuery(cornerNw, cornerSe)))
    }

    @Test
    fun skudOneWayExitAllowsExitForBasicUserAndBlocksReverseEntry() {
        val env = SyntheticEnv()
        val inside108 = listOf(env.pt(0, 52, 85))
        val publicHall = listOf(env.pt(0, 52, 65))

        env.router.userLevel = 1
        // Room 108 interior is unrestricted, so startExempt is empty — exit relies strictly on one_way="exit"
        assertTrue("startExempt must be empty inside Room 108", env.router.startExempt(inside108).isEmpty())

        // Direct step check along exitDir [-1, 0] vs reverse [+1, 0]
        assertFalse("Stepping west along exitDir must be free", env.router.stepRestricted(env.cell(52, 78), env.cell(52, 77)))
        assertTrue("Stepping east against exitDir must be restricted", env.router.stepRestricted(env.cell(52, 76), env.cell(52, 77)))

        // Full A* path checks
        assertNotNull("Basic user must be allowed to EXIT along exitDir", env.router.route(RouteQuery(inside108, publicHall)))
        assertNull("Basic user must be BLOCKED entering in reverse direction", env.router.route(RouteQuery(publicHall, inside108)))

        // Extended user (level 2) can enter in reverse direction
        env.router.userLevel = 2
        assertNotNull("Extended user must be allowed to enter across one_way exit line", env.router.route(RouteQuery(publicHall, inside108)))
    }

    @Test
    fun startExemptAllowsExitingRestrictedRoomWithoutUnlockingOtherRestrictedRooms() {
        val env = SyntheticEnv()
        val startIn106 = listOf(env.pt(0, 29, 85))
        val publicHall = listOf(env.pt(0, 29, 65))
        val otherAccessRoom107 = listOf(env.pt(0, 41, 85))
        val otherLineRoom105 = listOf(env.pt(0, 12, 86))

        env.router.userLevel = 1
        val exempt = env.router.startExempt(startIn106)
        assertTrue("Own restricted room cell must be exempt", env.router.sid(0, env.cell(29, 85)) in exempt)
        assertFalse("Separate restricted room 107 must NOT be exempt", env.router.sid(0, env.cell(41, 85)) in exempt)
        assertFalse("Separate AccessLine 1 must NOT be exempt", env.router.sid(0, env.cell(12, 80)) in exempt)

        assertNotNull("Starting inside restricted room 106 must allow routing OUT to public hall", env.router.route(RouteQuery(startIn106, publicHall)))
        assertNull("Starting inside restricted room 106 must NOT unlock restricted room 107", env.router.route(RouteQuery(startIn106, otherAccessRoom107)))
        assertNull("Starting inside restricted room 106 must NOT unlock AccessLine 1", env.router.route(RouteQuery(startIn106, otherLineRoom105)))
    }

    @Test
    fun accessScheduleParseOpenNowAndEffectiveRespectMoscowTimezone() {
        val parsed = Access.parseSchedule(
            Json.parse("""[{"days":[1,2,3,4],"start":"11:00","end":"13:00"},{"days":[1,2,3,4],"start":"14:00","end":"16:00"}]""")
        )
        assertEquals(2, parsed.size)
        assertEquals(setOf(1, 2, 3, 4), parsed[0].days)
        assertEquals(11 * 60, parsed[0].startMin)
        assertEquals(13 * 60, parsed[0].endMin)
        assertTrue(Access.parseSchedule(null).isEmpty())
        assertTrue(Access.parseSchedule("invalid").isEmpty())

        // 2026-10-12 is Monday, 2026-10-15 is Thursday, 2026-10-16 is Friday
        val mon1059 = moscowMs(2026, 10, 12, 10, 59)
        val mon1100 = moscowMs(2026, 10, 12, 11, 0)
        val mon1200 = moscowMs(2026, 10, 12, 12, 0)
        val thu1259 = moscowMs(2026, 10, 15, 12, 59)
        val thu1300 = moscowMs(2026, 10, 15, 13, 0)
        val fri1200 = moscowMs(2026, 10, 16, 12, 0)

        val singleWindow = listOf(parsed[0]) // Mon-Thu 11:00-13:00 MSK
        assertFalse(Access.openNow(singleWindow, mon1059))
        assertEquals(2, Access.effective(2, singleWindow, mon1059))

        assertTrue("Start boundary 11:00 MSK must be open", Access.openNow(singleWindow, mon1100))
        assertEquals(0, Access.effective(2, singleWindow, mon1100))

        assertTrue(Access.openNow(singleWindow, mon1200))
        assertEquals(0, Access.effective(2, singleWindow, mon1200))

        assertTrue(Access.openNow(singleWindow, thu1259))
        assertEquals(0, Access.effective(2, singleWindow, thu1259))

        assertFalse("End boundary 13:00 MSK must be closed (half-open [start, end))", Access.openNow(singleWindow, thu1300))
        assertEquals(2, Access.effective(2, singleWindow, thu1300))

        assertFalse("Friday 12:00 MSK must be closed", Access.openNow(singleWindow, fri1200))
        assertEquals(2, Access.effective(2, singleWindow, fri1200))

        // Verify Europe/Moscow offset explicitly: 08:30 UTC on Monday = 11:30 MSK (open), 11:30 UTC = 14:30 MSK (closed for 11-13 window)
        val utcCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear(); set(2026, Calendar.OCTOBER, 12, 8, 30, 0)
        }
        assertTrue("08:30 UTC == 11:30 MSK must be open", Access.openNow(singleWindow, utcCal.timeInMillis))
        utcCal.set(Calendar.HOUR_OF_DAY, 11) // 11:30 UTC == 14:30 MSK
        assertFalse("11:30 UTC == 14:30 MSK must be closed for 11-13 MSK window", Access.openNow(singleWindow, utcCal.timeInMillis))

        assertFalse(Access.openNow(emptyList(), mon1200))
        assertEquals(2, Access.effective(2, emptyList(), mon1200))

        // End-to-end Planner + Router.refreshSchedule integration on scheduled Room 109 (AccessLine 3)
        val env = SyntheticEnv()
        env.router.userLevel = 1
        env.router.rebuildAccess(thu1300) // closed
        assertFalse(env.router.refreshSchedule(thu1300))
        assertTrue(env.router.refreshSchedule(mon1200))
        assertFalse(env.router.refreshSchedule(mon1200))
        assertTrue(env.router.refreshSchedule(fri1200))

        val start = env.place(1, 52, 8, "Кафе")
        val office = env.place(1, 66, 28, "Учебный офис")

        env.planner.clock = { mon1200 }
        val openRoutes = env.planner.plan(start, office)
        assertTrue("During open window, route to scheduled office must succeed", openRoutes.isNotEmpty())
        assertNull("During open window, accessStop must be null", openRoutes[0].accessStop)
        assertEquals(env.cell(66, 28), openRoutes[0].states.last() % env.b.n)

        env.planner.clock = { fri1200 }
        val closedRoutes = env.planner.plan(start, office)
        assertEquals(1, closedRoutes.size)
        assertEquals(3, closedRoutes[0].accessStop?.id)
        val endRow = (closedRoutes[0].states.last() % env.b.n) / env.cols
        assertTrue("Closed scheduled fallback must stop north of row 61 (was row $endRow)", endRow < 61)
    }

    @Test
    fun plannerAccessFallbackStopsBeforeSkudLineWithoutCrossing() {
        val env = SyntheticEnv()
        env.router.userLevel = 1
        val start = env.place(1, 12, 8, "Старт")
        val destBehindLine1 = env.place(1, 12, 86, "Лаборатория СКУД")

        val routes = env.planner.plan(start, destBehindLine1)
        assertEquals(1, routes.size)
        val r = routes[0]
        assertNotNull("Route behind СКУД must report accessStop", r.accessStop)
        assertEquals(1, r.accessStop!!.id)
        assertFalse("СКУД fallback must not be marked unreachable", r.unreachable)
        assertEquals("До прохода СКУД", r.label)

        // Security invariant: no state in the fallback route may touch or cross the level-2 СКУД line at col 80
        for (st in r.states) {
            val fi = st / env.b.n
            val c = st % env.b.n
            assertTrue("Fallback state must be allowed for userLevel 1", env.router.accessAt(fi, c) <= 1)
            val col = c % env.cols
            assertTrue("Fallback must never reach or cross СКУД col 80 (got col $col)", col < 80)
        }
        val (_, endX, _) = r.pointAt(r.length)
        assertTrue("Fallback endpoint x=$endX must stop strictly before line x=${env.xOf(80)}", endX < env.xOf(80))

        // Also verify accessFallback when trying to enter in reverse across one_way="exit" line 2 (col 77)
        val hall = env.place(1, 52, 65, "Холл")
        val behindExit = env.place(1, 52, 85, "Запасной выход")
        val exitFallback = env.planner.plan(hall, behindExit)
        assertEquals(1, exitFallback.size)
        assertEquals(2, exitFallback[0].accessStop?.id)
        for (st in exitFallback[0].states) {
            val col = (st % env.b.n) % env.cols
            assertTrue("One-way exit fallback must never cross col 77 (got col $col)", col < 77)
        }
    }

    // ------------------------------------------------------------------ 2. Closures & Cancellation

    @Test
    fun corridorClosureForcesRerouteAndRemovalOrClearRestoresOriginalPath() {
        val env = SyntheticEnv()
        val start = env.place(1, 12, 8, "Запад")
        val goal = env.place(1, 12, 65, "Восток")

        val baseRoutes = env.planner.plan(start, goal)
        assertTrue(baseRoutes.isNotEmpty())
        val baseLen = baseRoutes[0].length
        // Baseline uses North Corridor (rows 10..15, y > yOf(20))
        assertTrue("Baseline fastest route should stay in North Corridor", baseRoutes[0].legs[0].ys.all { it > env.yOf(20) })

        // Seal North Corridor midpoint at (r=12, c=36) with radius 2.0 m
        val cx = env.xOf(36); val cy = env.yOf(12)
        val closure = env.planner.addClosure(floor = 1, x = cx, y = cy, radius = 2.0, title = "Перекрытие севера")

        val rerouted = env.planner.plan(start, goal)
        assertTrue("Reroute via South Corridor must exist", rerouted.isNotEmpty())
        val detour = rerouted[0]
        assertTrue("Detour must be significantly longer than blocked north corridor", detour.length > baseLen + 10.0)
        assertTrue("Detour must traverse South Corridor (y < yOf(45))", detour.legs[0].ys.any { it < env.yOf(45) })
        for (st in detour.states) {
            val c = st % env.b.n
            val px = env.xOf(c % env.cols); val py = env.yOf(c / env.cols)
            assertTrue("Rerouted path must not enter closed disc", hypot(px - cx, py - cy) >= 1.8)
        }

        // removeClosure restores North Corridor
        env.planner.removeClosure(closure.id)
        val restored = env.planner.plan(start, goal)
        assertTrue(restored.isNotEmpty())
        assertEquals(baseLen, restored[0].length, 0.5)
        assertTrue("Removing closure must restore North Corridor path", restored[0].legs[0].ys.all { it > env.yOf(20) })

        // clearClosures also restores North Corridor
        env.planner.addClosure(floor = 1, x = cx, y = cy, radius = 2.0)
        assertTrue(env.planner.plan(start, goal)[0].length > baseLen + 10.0)
        env.planner.clearClosures()
        assertEquals(baseLen, env.planner.plan(start, goal)[0].length, 0.5)
    }

    @Test
    fun connectorClosureAvoidsBlockedConnectorAndFallsBackToAlternativeConnector() {
        val env = SyntheticEnv()
        val start = env.place(1, 12, 8, "Этаж 1")
        val goal = env.place(2, 12, 25, "Этаж 2")

        // Baseline: Stair 1 (id = 1) is faster than Lift 2 (id = 2)
        val base = env.planner.plan(start, goal)
        assertTrue(base.isNotEmpty())
        assertEquals(1, base[0].connSteps.firstOrNull()?.conn?.id)

        // Block Stair 1 by connId
        env.planner.addClosure(floor = 1, x = env.xOf(65), y = env.yOf(12), radius = 0.0, connId = 1, title = "Лестница закрыта")
        val rerouted = env.planner.plan(start, goal)
        assertTrue("Multi-floor route via Lift 2 must still be found", rerouted.isNotEmpty())
        for (r in rerouted) {
            assertTrue("No route may use blocked connector 1", r.connSteps.none { it.conn?.id == 1 })
            assertEquals("Route must use Lift 2", 2, r.connSteps.firstOrNull()?.conn?.id)
        }

        // Clearing closures restores Stair 1
        env.planner.clearClosures()
        val restored = env.planner.plan(start, goal)
        assertEquals(1, restored[0].connSteps.firstOrNull()?.conn?.id)
    }

    @Test
    fun planGateBumpsTokenInvokesCancelAndCancelsInFlightRouterSearch() {
        val env = SyntheticEnv()
        var cancels = 0
        val gate = PlanGate { cancels++; env.router.gen++ }

        assertEquals(0, gate.token)
        assertTrue(gate.current(0))

        val t1 = gate.begin()
        assertEquals(1, t1)
        assertEquals(1, cancels)
        assertTrue(gate.current(t1))
        assertFalse(gate.current(0))

        try {
            env.router.myGen.set(env.router.gen)
            assertFalse("Active search must not be cancelled before next begin/close", env.router.cancelled())

            val t2 = gate.begin()
            assertEquals(2, t2)
            assertEquals(2, cancels)
            assertFalse("Prior token t1 must be invalidated by begin()", gate.current(t1))
            assertTrue(gate.current(t2))
            assertTrue("Prior search must observe router.cancelled() == true after begin()", env.router.cancelled())

            env.router.myGen.set(env.router.gen)
            assertFalse(env.router.cancelled())

            gate.close()
            assertEquals(3, gate.token)
            assertEquals(3, cancels)
            assertFalse("Token t2 must be invalidated by close()", gate.current(t2))
            assertTrue("Active search must observe router.cancelled() == true after close()", env.router.cancelled())
        } finally {
            env.router.myGen.remove()
        }
    }

    // ------------------------------------------------------------------ 3. Search & Categories Security/Privacy

    @Test
    fun categoriesDistinguishesTechnicalServiceResidentialKitchenPrivateWcAndStaffRooms() {
        // Technical rooms
        assertTrue(Categories.isTechnical("Электрощитовая"))
        assertTrue(Categories.isTechnical("Кладовая уборочного инвентаря"))
        assertTrue(Categories.isTechnical("Серверная"))
        assertTrue(Categories.isTechnical("Венткамера 3"))
        assertFalse(Categories.isTechnical("Кафе"))
        assertFalse(Categories.isTechnical("Коридор"))

        // Service = technical OR circulation
        assertTrue(Categories.isService("Электрощитовая"))
        assertTrue(Categories.isService("Коридор"))
        assertTrue(Categories.isService("Тамбур"))
        assertTrue(Categories.isService("Лифтовой холл"))
        assertFalse(Categories.isService("Кафе"))
        assertFalse(Categories.isService("Альфа 5.4 · Аудитория"))

        // Kitchen: back-of-house technical in non-residential buildings, public "home" in residential buildings
        assertTrue(Categories.isTechnical("Кухня", residential = false))
        assertTrue(Categories.isService("Кухня", residential = false))
        assertEquals("", Categories.of("Кухня", residential = false))

        assertFalse(Categories.isTechnical("Кухня", residential = true))
        assertFalse(Categories.isService("Кухня", residential = true))
        assertEquals("home", Categories.of("Кухня", residential = true))

        // Public WC vs private residential en-suite WC vs staff WC
        assertEquals("wc", Categories.of("Санузел мужской"))
        assertEquals("wc", Categories.of("Сан.узел женский"))
        assertEquals("wc", Categories.of("Туалет"))
        assertEquals("", Categories.of("Санузел 202", residential = true))
        assertEquals("", Categories.of("Сан.узел 305а", residential = true))
        assertEquals("", Categories.of("Санузел персонала"))
        assertEquals("", Categories.of("Туалет для сотрудников"))

        // Staff rooms hidden from all public categories
        assertEquals("", Categories.of("Кафе для персонала"))
        assertEquals("", Categories.of("Служебный буфет"))
        assertEquals("", Categories.of("Переговорная сотрудников"))

        // Public categories
        assertEquals("food", Categories.of("Кафе"))
        assertEquals("hall", Categories.of("Альфа 5.4 · Аудитория"))
        assertEquals("meet", Categories.of("Переговорная 1"))
        assertEquals("lab", Categories.of("Лаборатория робототехники"))
        assertEquals("home", Categories.of("Прачечная", residential = true))
    }

    @Test
    fun searchHidesTechnicalAndServiceRoomsFromWordQueriesButFindsExactRoomNumbersAndAliases() {
        val env = SyntheticEnv()

        // Technical / service rooms MUST NOT appear in general word searches
        assertTrue("General word query 'щитовая' must hide Электрощитовая", env.search.query("щитовая").isEmpty())
        assertTrue("General word query 'электрощитовая' must hide Электрощитовая", env.search.query("электрощитовая").isEmpty())
        assertTrue("General word query 'кладовая' must hide Кладовая", env.search.query("кладовая").isEmpty())
        assertTrue("General word query 'коридор' must hide service corridors", env.search.query("коридор").isEmpty())
        assertTrue("Partial number '135' must NOT leak technical room 1356", env.search.query("135").none { it.title.contains("1356") })

        // Exact room numbers MUST still find technical/service rooms
        val switchboard = env.search.query("1356")
        assertTrue("Exact room number '1356' must find Электрощитовая", switchboard.any { it.title.contains("1356") && it.service })
        val storage = env.search.query("1570")
        assertTrue("Exact room number '1570' must find Кладовая", storage.any { it.title.contains("1570") && it.service })

        // Public rooms found by name and synonym
        assertTrue(env.search.query("кафе").any { it.title.contains("Кафе") })
        assertTrue("Food synonym 'кофе' should match Кафе", env.search.query("кофе").any { it.title.contains("Кафе") })

        // Greek / Latin / Cyrillic alias search for «Альфа 5.4 · Аудитория» (room 1454)
        assertEquals("α5.4", env.b.alphaCode("Альфа 5.4 · Аудитория"))
        assertTrue("Greek query 'α5.4' must find room 1454", env.search.query("α5.4").any { it.title.contains("1454") })
        assertTrue("Latin alias 'a5.4' must find room 1454", env.search.query("a5.4").any { it.title.contains("1454") })
        assertTrue("Cyrillic alias 'а5.4' must find room 1454", env.search.query("а5.4").any { it.title.contains("1454") })
        assertTrue("Full Cyrillic query 'альфа 5.4' must find room 1454", env.search.query("альфа 5.4").any { it.title.contains("1454") })

        // Exterior door privacy: door into Электрощитовая (Door 2) must be excluded from public entrances
        val entrances = env.search.category("entrance")
        assertEquals("Only public Cafe exterior door should be indexed as entrance", 1, entrances.size)
        assertTrue(entrances[0].sub.contains("Кафе"))
    }

    // ------------------------------------------------------------------ 4. Guidance, Maneuvers, Voice & Sites

    @Test
    fun maneuverBuilderProducesStartTurnConnectorFinishSequence() {
        val env = SyntheticEnv()
        // Start in West Lobby (r=42, c=8) -> north 9 m -> right turn into North Corridor -> Stair 1 -> Floor 2 (r=12, c=25)
        val start = env.place(1, 42, 8, "Кафе")
        val goal = env.place(2, 12, 25, "Галерея 2 этажа")

        val routes = env.planner.plan(start, goal)
        assertTrue(routes.isNotEmpty())
        val ms = ManeuverBuilder.build(env.b, routes[0])

        assertTrue("Expected at least START, TURN, CONNECTOR, FINISH (got ${ms.map { it.type }})", ms.size >= 4)
        assertEquals(MType.START, ms.first().type)
        assertEquals(MType.FINISH, ms.last().type)

        val turnIdx = ms.indexOfFirst { it.isTurn }
        val connIdx = ms.indexOfFirst { it.type == MType.CONNECTOR }
        assertTrue("Expected a turn maneuver before connector", turnIdx in 1 until connIdx)
        assertEquals(MType.TURN_RIGHT, ms[turnIdx].type)
        assertEquals("stair", ms[connIdx].connKind)
        assertEquals(1, ms[connIdx].fromFloor)
        assertEquals(2, ms[connIdx].toFloor)
        assertTrue(ms[connIdx].up)

        // Strictly non-decreasing route distances
        for (i in 1 until ms.size) assertTrue(ms[i].s >= ms[i - 1].s)

        // Verify turn angle classification boundaries
        assertEquals(MType.TAKE_LEFT, ManeuverBuilder.classify(45.0))
        assertEquals(MType.TAKE_RIGHT, ManeuverBuilder.classify(-45.0))
        assertEquals(MType.TURN_LEFT, ManeuverBuilder.classify(90.0))
        assertEquals(MType.TURN_RIGHT, ManeuverBuilder.classify(-90.0))
        assertEquals(MType.HARD_LEFT, ManeuverBuilder.classify(140.0))
        assertEquals(MType.HARD_RIGHT, ManeuverBuilder.classify(-140.0))
    }

    @Test
    fun guidanceEnforcesPdrBoundedProgressAndRequiresHoldBeforeAcceptingJumpAhead() {
        val env = SyntheticEnv()
        // Straight 21.9 m corridor route along row 12 from col 5 to col 78
        val raw = env.router.route(RouteQuery(listOf(env.pt(0, 12, 5)), listOf(env.pt(0, 12, 78))))!!
        val route = env.router.buildRoute(raw, "Прямой").apply { maneuvers = ManeuverBuilder.build(env.b, this) }
        val g = Guidance(env.b, route)

        val yCorridor = env.yOf(12)
        val east = Math.PI / 2

        // Initial fix at start (t = 1 s)
        val st0 = g.update(Fix(1_000_000_000L, 1, env.xOf(5), yCorridor, 3.0, east, "fused", steps = 0))
        assertEquals(0.0, st0.s, 0.05)
        assertFalse(st0.offRoute)

        // Single spoofed jump +16.5 m ahead (col 60) with 0 steps walked at t = 2 s
        val stJump1 = g.update(Fix(2_000_000_000L, 1, env.xOf(60), yCorridor, 3.0, east, "fused", steps = 0))
        assertTrue("Single spoofed jump must stay PDR-bounded (got s=${stJump1.s})", stJump1.s < 2.0)
        assertEquals(0, g.jumpsAccepted)
        assertFalse(stJump1.offRoute)

        // Second fix at t = 3 s (only 1 s elapsed < 2 s hold): still must NOT leap ahead
        val stJump2 = g.update(Fix(3_000_000_000L, 1, env.xOf(60), yCorridor, 3.0, east, "fused", steps = 0))
        assertTrue("Jump held < 2 s must remain PDR-bounded (got s=${stJump2.s})", stJump2.s < 3.5)
        assertEquals(0, g.jumpsAccepted)

        // Third fix at t = 4.2 s (>= 2 fixes AND >= 2 s hold): jump is accepted cleanly
        val stJump3 = g.update(Fix(4_200_000_000L, 1, env.xOf(60), yCorridor, 3.0, east, "fused", steps = 0))
        assertEquals(16.5, stJump3.s, 0.2)
        assertEquals(1, g.jumpsAccepted)
        assertFalse(stJump3.offRoute)

        // Transient single-fix spoof that reverts immediately must never trigger jump acceptance
        val g2 = Guidance(env.b, route)
        g2.update(Fix(1_000_000_000L, 1, env.xOf(5), yCorridor, 3.0, east, "fused", steps = 0))
        g2.update(Fix(2_000_000_000L, 1, env.xOf(60), yCorridor, 3.0, east, "fused", steps = 0))
        val stRevert = g2.update(Fix(5_000_000_000L, 1, env.xOf(6), yCorridor, 3.0, east, "fused", steps = 1))
        assertEquals(0, g2.jumpsAccepted)
        assertTrue("Reverted spoof must stay near start (got s=${stRevert.s})", stRevert.s < 3.0)
    }

    @Test
    fun guidanceDetectsOffRouteFarAndWrongFloorWithHoldThresholds() {
        val env = SyntheticEnv()
        val raw = env.router.route(RouteQuery(listOf(env.pt(0, 12, 5)), listOf(env.pt(0, 12, 78))))!!
        val route = env.router.buildRoute(raw, "Прямой").apply { maneuvers = ManeuverBuilder.build(env.b, this) }
        val east = Math.PI / 2

        // Part A: "far" off-route in South Corridor (12 m lateral deviation)
        val gFar = Guidance(env.b, route)
        gFar.update(Fix(1_000_000_000L, 1, env.xOf(5), env.yOf(12), 3.0, east, "fused", steps = 0))
        val f1 = gFar.update(Fix(2_000_000_000L, 1, env.xOf(20), env.yOf(52), 3.0, east, "fused", steps = 0))
        assertFalse("First off-route fix must not fire before 3 s hold", f1.offRoute)
        gFar.update(Fix(3_000_000_000L, 1, env.xOf(20), env.yOf(52), 3.0, east, "fused", steps = 0))
        gFar.update(Fix(4_000_000_000L, 1, env.xOf(20), env.yOf(52), 3.0, east, "fused", steps = 0))
        val fHeld = gFar.update(Fix(5_100_000_000L, 1, env.xOf(20), env.yOf(52), 3.0, east, "fused", steps = 0))
        assertTrue("Sustained lateral deviation must trigger offRoute", fHeld.offRoute)
        assertEquals("far", fHeld.offReason)
        assertTrue(fHeld.needReroute)

        // Rate-limited reroute: immediate next fix does not spam needReroute
        val fRate = gFar.update(Fix(6_000_000_000L, 1, env.xOf(20), env.yOf(52), 3.0, east, "fused", steps = 0))
        assertTrue(fRate.offRoute)
        assertFalse("needReroute must be rate-limited within 5 s", fRate.needReroute)

        // Part B: "floor" off-route (route is on floor 1, user consistently on floor 2)
        val gFloor = Guidance(env.b, route)
        gFloor.update(Fix(1_000_000_000L, 1, env.xOf(5), env.yOf(12), 3.0, east, "fused", steps = 0))
        val fl1 = gFloor.update(Fix(2_000_000_000L, 2, env.xOf(20), env.yOf(12), 3.0, east, "fused", steps = 0))
        assertFalse("Single wrong-floor fix must not trigger offRoute", fl1.offRoute)
        val fl2 = gFloor.update(Fix(4_000_000_000L, 2, env.xOf(20), env.yOf(12), 3.0, east, "fused", steps = 0))
        assertFalse("Wrong floor held < 5 s must not trigger offRoute", fl2.offRoute)
        val fl3 = gFloor.update(Fix(7_200_000_000L, 2, env.xOf(20), env.yOf(12), 3.0, east, "fused", steps = 0))
        assertTrue("Wrong floor held >= 5 s with >= 2 fixes must trigger offRoute", fl3.offRoute)
        assertEquals("floor", fl3.offReason)
        assertTrue(fl3.needReroute)
    }

    @Test
    fun voiceVariantsEnforcesOncePerDayRareOptionAndNoConsecutiveCharacterfulRepeat() {
        val json = """{
            "events": {
                "Arrival": [
                    {"key":"PedestrianRouteFinished","file":"0.mp3","w":0.5,"default":true},
                    {"key":"RouteFinished","file":"1.mp3","w":0.5},
                    {"key":"RouteFinished","file":"3.mp3","w":0.0,"rare":{"chance":1.0,"minRoute":150,"orFloorChange":true}}
                ]
            }
        }""".trimIndent()

        val vv = VoiceVariants(json, seed = 42L)
        var currentDay = "2026-10-28"
        vv.today = { currentDay }
        val rareCallbacks = ArrayList<Pair<String, String>>()
        vv.onRareUsed = { id, day -> rareCallbacks.add(id to day) }

        val rareRec = VPart.Rec("RouteFinished", "3.mp3")
        val charRec = VPart.Rec("RouteFinished", "1.mp3")

        // Route too short and no floor change -> rare option ineligible
        val shortPick = vv.pick("Arrival", routeLen = 50.0, floorChange = false)
        assertNotEquals("Short single-floor route must not trigger rare option", rareRec, shortPick)
        assertTrue(vv.rareDays.isEmpty())

        // Long route on 2026-10-28 -> rare option triggers once
        val longPick1 = vv.pick("Arrival", routeLen = 160.0, floorChange = false)
        assertEquals("Eligible long route with chance=1.0 must pick rare option", rareRec, longPick1)
        assertEquals("2026-10-28", vv.rareDays["RouteFinished/3.mp3"])
        assertEquals(listOf("RouteFinished/3.mp3" to "2026-10-28"), rareCallbacks)

        // Second eligible pick on the SAME day -> once-per-day blocks rare option
        val longPick2 = vv.pick("Arrival", routeLen = 250.0, floorChange = true)
        assertNotEquals("Rare option must NOT play twice on the same day", rareRec, longPick2)
        assertEquals(1, rareCallbacks.size)

        // Next day with short route + floorChange=true -> orFloorChange triggers rare option again
        currentDay = "2026-10-29"
        val nextDayPick = vv.pick("Arrival", routeLen = 20.0, floorChange = true)
        assertEquals("Rare option must be allowed again on the next day via orFloorChange", rareRec, nextDayPick)
        assertEquals("2026-10-29", vv.rareDays["RouteFinished/3.mp3"])
        assertEquals(2, rareCallbacks.size)

        // Non-default characterful option must NEVER play twice in a row
        var prev: VPart.Rec? = null
        for (i in 0 until 100) {
            val p = vv.pick("Arrival", routeLen = 200.0, floorChange = true)
            assertNotNull(p)
            assertNotEquals("Rare must not repeat on same day", rareRec, p)
            if (prev == charRec) assertNotEquals("Characterful option must never repeat consecutively", charRec, p)
            prev = p
        }
    }

    @Test
    fun voicePlannerFiltersPromptsByVoiceModeOffImportantAndAll() {
        val leg = Leg(0, 1, doubleArrayOf(0.0, 50.0), doubleArrayOf(0.0, 0.0), doubleArrayOf(0.0, 50.0))
        val route = Route("Тест", 42.0, 50.0, listOf(leg), emptyList(), IntArray(0))
        route.maneuvers = listOf(
            Maneuver(MType.START, 0.0, 0, 1, 0.0, 0.0),
            Maneuver(MType.FINISH, 50.0, 0, 1, 50.0, 0.0),
        )

        fun state(tSec: Long, s: Double, confident: Boolean = true, offRoute: Boolean = false): GuidanceState =
            GuidanceState(
                tNs = tSec * 1_000_000_000L, s = s, fi = 0, x = s, y = 0.0, heading = Math.PI / 2,
                lateral = 0.0, next = route.maneuvers[1], after = null,
                dist = (50.0 - s).coerceAtLeast(0.0), remaining = (50.0 - s).coerceAtLeast(0.0),
                timeLeft = (50.0 - s).coerceAtLeast(0.0) / Router.WALK, speed = 0.0,
                offRoute = offRoute, needReroute = false, arrived = false, acc = 3.0, confident = confident,
            )

        // 1) VoiceMode.OFF suppresses every prompt (urgent and non-urgent)
        val vpOff = VoicePlanner(VoiceMode.OFF)
        assertTrue(vpOff.onStart(route, 1_000_000_000L).isEmpty())
        assertTrue(vpOff.onReroute(10_000_000_000L).isEmpty())
        assertTrue(vpOff.update(route, state(15, 25.0)).isEmpty())
        assertTrue(vpOff.update(route, state(30, 47.0)).isEmpty())
        assertTrue(vpOff.log.isEmpty())

        // 2) VoiceMode.IMPORTANT emits urgent prompts (start, finish), drops non-urgent pre-announcement ("far")
        val vpImp = VoicePlanner(VoiceMode.IMPORTANT)
        val impStart = vpImp.onStart(route, 1_000_000_000L)
        assertEquals(1, impStart.size)
        assertTrue(impStart[0].urgent)
        assertTrue("Non-urgent 25 m pre-announcement must be filtered in IMPORTANT mode", vpImp.update(route, state(15, 25.0)).isEmpty())
        val impFinish = vpImp.update(route, state(30, 47.0))
        assertEquals(1, impFinish.size)
        assertEquals("finish", impFinish[0].tag)
        assertTrue(impFinish[0].urgent)

        // 3) VoiceMode.ALL emits both non-urgent pre-announcement and urgent finish, while staying silent off-route / unconfident
        val vpAll = VoicePlanner(VoiceMode.ALL)
        assertEquals(1, vpAll.onStart(route, 1_000_000_000L).size)
        assertTrue("Must stay silent when offRoute=true", vpAll.update(route, state(10, 25.0, offRoute = true)).isEmpty())
        assertTrue("Must stay silent when confident=false", vpAll.update(route, state(12, 25.0, confident = false)).isEmpty())
        val allFar = vpAll.update(route, state(15, 25.0))
        assertEquals(1, allFar.size)
        assertEquals("far:1", allFar[0].tag)
        assertFalse(allFar[0].urgent)
        assertTrue("Same stage must not fire twice", vpAll.update(route, state(16, 26.0)).isEmpty())
        val allFinish = vpAll.update(route, state(30, 47.0))
        assertEquals(1, allFinish.size)
        assertEquals("finish", allFinish[0].tag)
    }

    @Test
    fun sitesParseDistAndDetectRespectRadiusMarginAndAccuracy() {
        val sitesJson = """{
            "sites": [
                {"id":"gmc","title":"НТУ «Сириус», Олимпийский пр., 1","prefix":"","lon":39.9500,"lat":43.4140,"radius_m":500.0},
                {"id":"rekordov15","title":"Рекордов, 15","prefix":"rekordov15/","lon":39.9700,"lat":43.4000,"radius_m":120.0},
                {"id":"campus","title":"Кампус Альфа, Сочи","lon":39.9900,"lat":43.4200,"radius_m":200.0}
            ]
        }""".trimIndent()

        val sites = Sites.parse(sitesJson)
        assertEquals(3, sites.size)
        assertEquals("НТУ", sites[0].short)
        assertEquals("Рекордов 15", sites[1].short)
        assertEquals("Кампус Альфа", sites[2].short)
        assertEquals("", sites[2].prefix)

        // Great-circle distance properties
        assertEquals(0.0, Sites.dist(43.4140, 39.9500, 43.4140, 39.9500), 1e-6)
        val oneDegLatM = Sites.dist(43.0, 39.95, 44.0, 39.95)
        assertEquals(111_195.0, oneDegLatM, 50.0)
        assertEquals(
            Sites.dist(43.4140, 39.9500, 43.4000, 39.9700),
            Sites.dist(43.4000, 39.9700, 43.4140, 39.9500),
            1e-6,
        )

        // Helper: 1 metre north in latitude on sphere R = 6_371_000 m
        val degPerM = 180.0 / (Math.PI * 6_371_000.0)
        val lat0 = 43.4140; val lon0 = 39.9500

        // Inside gmc footprint circle -> detected, distM = 0
        val inside = Sites.detect(sites, lat0, lon0, accM = 0.0)
        assertEquals("gmc", inside.site?.id)
        assertEquals("gmc", inside.nearest?.id)
        assertEquals(0.0, inside.distM, 1e-6)

        // 200 m beyond radius (500 + 200 = 700 m from center) -> inside MARGIN_M (250 m)
        val withinMargin = Sites.detect(sites, lat0 + 700.0 * degPerM, lon0, accM = 0.0)
        assertEquals("gmc", withinMargin.site?.id)
        assertEquals(200.0, withinMargin.distM, 1.0)

        // 300 m beyond radius (500 + 300 = 800 m from center) -> outside MARGIN_M when accM = 0
        val outside = Sites.detect(sites, lat0 + 800.0 * degPerM, lon0, accM = 0.0)
        assertNull("300 m beyond radius with 0 accuracy must be outside site", outside.site)
        assertEquals("gmc", outside.nearest?.id)
        assertEquals(300.0, outside.distM, 1.0)

        // Accuracy margin: 300 m - 60 m = 240 m <= 250 m -> detected; 300 m - 40 m = 260 m > 250 m -> null
        val rescuedByAcc = Sites.detect(sites, lat0 + 800.0 * degPerM, lon0, accM = 60.0)
        assertEquals("Accuracy margin should pull 300 m fix inside MARGIN_M", "gmc", rescuedByAcc.site?.id)
        val stillOutside = Sites.detect(sites, lat0 + 800.0 * degPerM, lon0, accM = 40.0)
        assertNull("40 m accuracy is insufficient for 300 m edge distance", stillOutside.site)

        // Empty site list
        val none = Sites.detect(emptyList(), lat0, lon0)
        assertNull(none.site)
        assertNull(none.nearest)

        // PrefixAssets path prepending
        var seenPath = ""
        val pref = PrefixAssets(AssetSource { p -> seenPath = p; ByteArrayInputStream(ByteArray(0)) }, "rekordov15/")
        pref.open("map/places.json").close()
        assertEquals("rekordov15/map/places.json", seenPath)
    }

    // ------------------------------------------------------------------ 5. ReplayPart & ReplayIndex Binary Parser Security

    private fun leLongs(vararg values: Long): ByteArray =
        ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach { putLong(it) } }.array()

    private fun leFloats(vararg values: Float): ByteArray =
        ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach { putFloat(it) } }.array()

    private fun leInts(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach { putInt(it) } }.array()

    private fun leShorts(vararg values: Short): ByteArray =
        ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach { putShort(it) } }.array()

    private fun buildReplayBlob(
        session: String,
        part: Int,
        t0: Long,
        t1: Long,
        arrays: List<Pair<String, ByteArray>>,
        degraded: List<Pair<Long, Long>> = emptyList(),
        arrayOverrides: Map<String, Pair<Int, Int>> = emptyMap(),
    ): ByteArray {
        val payload = ByteArrayOutputStream()
        val entries = ArrayList<String>()
        for ((k, data) in arrays) {
            val off = payload.size()
            payload.write(data)
            val pad = (4 - payload.size() % 4) % 4
            for (i in 0 until pad) payload.write(0)
            val (o, l) = arrayOverrides[k] ?: (off to data.size)
            entries.add("""{"k":${jsonStr(k)},"off":$o,"len":$l}""")
        }
        val degJs = degraded.joinToString(",") { "[${it.first},${it.second}]" }
        val hdrJson = """{"session":${jsonStr(session)},"part":$part,"t0":$t0,"t1":$t1,"degraded":[$degJs],"arrays":[${entries.joinToString(",")}]}"""
        val hdrBytes = hdrJson.toByteArray(Charsets.UTF_8)
        val hdrPad = (4 - (4 + hdrBytes.size) % 4) % 4

        val out = ByteArrayOutputStream()
        out.write(leInts(hdrBytes.size))
        out.write(hdrBytes)
        out.write(ByteArray(hdrPad))
        out.write(payload.toByteArray())
        return out.toByteArray()
    }

    private fun assertThrowsException(label: String, block: () -> Unit) {
        try {
            block()
            fail("Expected exception for malformed input: $label")
        } catch (_: Exception) {
            // Expected clean failure
        }
    }

    @Test
    fun replayPartParsesValidBinaryEventsScansCellsAndGroundTruthInterpolation() {
        val bssids = listOf("aa:bb:cc:00:00:01", "aa:bb:cc:00:00:02")
        val cellKeys = listOf("lte:100:1", "lte:100:2")

        val s = 1_000_000_000L
        val blob = buildReplayBlob(
            session = "sec_sess",
            part = 2,
            t0 = 1 * s,
            t1 = 80 * s,
            degraded = listOf(10 * s to 12 * s),
            arrays = listOf(
                "acc_t" to leLongs(2 * s, 6 * s),
                "acc" to leFloats(0.1f, 0.2f, 9.8f, 0.3f, 0.4f, 9.7f),
                "q_t" to leLongs(2 * s), // same timestamp as acc_t[0] -> kind 0 must precede kind 1
                "q" to leFloats(0f, 0f, 0f, 1f),
                "r_t" to leLongs(4 * s),
                "r" to leFloats(0f, 0f, 0.707f, 0.707f),
                "p_t" to leLongs(5 * s),
                "p" to leFloats(1013.25f),
                "scan_t" to leLongs(3 * s, 7 * s),
                "scan_off" to leInts(0, 2, 3),
                "ap_idx" to leInts(0, 1, 0),
                "ap_rssi" to byteArrayOf((-55).toByte(), (-72).toByte(), (-60).toByte()),
                "cell_t" to leLongs(3 * s), // same timestamp as scan_t[0] -> kind 3 must precede kind 4
                "cell_off" to leInts(0, 2),
                "cell_idx" to leInts(0, 1),
                "cell_dbm" to leShorts((-85).toShort(), (-102).toShort()),
                "mark_t" to leLongs(10 * s, 20 * s, 60 * s, 70 * s),
                "mark" to leFloats(
                    1f, 10f, 20f, // mark 0: floor 1, (10, 20)
                    1f, 20f, 40f, // mark 1: floor 1, (20, 40) (10 s gap)
                    1f, 30f, 60f, // mark 2: floor 1, (30, 60) (40 s gap > 30 s default maxGapNs)
                    2f, 30f, 60f, // mark 3: floor 2, (30, 60) (floor transition)
                ),
                "mark_id" to leInts(1, 2, 3, 4),
                "mark_out" to byteArrayOf(0, 0, 1, 0),
            ),
        )

        val rp = ReplayPart(blob, bssids, cellKeys)
        assertEquals("sec_sess", rp.session)
        assertEquals(2, rp.part)
        assertEquals(1 * s, rp.t0)
        assertEquals(80 * s, rp.t1)
        assertEquals(1, rp.degraded.size)
        assertEquals(10 * s, rp.degraded[0][0])
        assertEquals(12 * s, rp.degraded[0][1])

        // Wi-Fi scans and cell responses
        assertEquals(2, rp.scans.size)
        assertEquals(-55f, rp.scans[0]["aa:bb:cc:00:00:01"]!!, 1e-4f)
        assertEquals(-72f, rp.scans[0]["aa:bb:cc:00:00:02"]!!, 1e-4f)
        assertEquals(-60f, rp.scans[1]["aa:bb:cc:00:00:01"]!!, 1e-4f)
        assertEquals(1, rp.cells.size)
        assertEquals(-85f, rp.cells[0]["lte:100:1"]!!, 1e-4f)
        assertEquals(-102f, rp.cells[0]["lte:100:2"]!!, 1e-4f)

        // Events sorted by (t, kind)
        val events = rp.events()
        assertEquals(8, events.size)
        for (i in 1 until events.size) {
            val prev = events[i - 1]; val cur = events[i]
            assertTrue("Events must be sorted by (t, kind)", prev.t < cur.t || (prev.t == cur.t && prev.kind <= cur.kind))
        }
        assertEquals(2 * s, events[0].t); assertEquals(0, events[0].kind) // acc before q
        assertEquals(2 * s, events[1].t); assertEquals(1, events[1].kind)
        assertEquals(3 * s, events[2].t); assertEquals(3, events[2].kind) // scan before cell
        assertEquals(3 * s, events[3].t); assertEquals(4, events[3].kind)

        // Ground-truth linear interpolation, boundaries, maxGapNs cutoff, and floor-change cutoff
        assertNull("Before first mark must return null", rp.truth(5 * s))
        assertNull("After last mark must return null", rp.truth(75 * s))

        val gtExact = rp.truth(10 * s)!!
        assertEquals(1, gtExact.floor); assertEquals(10.0, gtExact.x, 1e-6); assertEquals(20.0, gtExact.y, 1e-6)
        assertFalse(gtExact.outdoor); assertEquals(1, gtExact.markId)

        val gtQuarter = rp.truth(12_500_000_000L)!!
        assertEquals(1, gtQuarter.floor); assertEquals(12.5, gtQuarter.x, 1e-6); assertEquals(25.0, gtQuarter.y, 1e-6)
        assertEquals(1, gtQuarter.markId)

        val gtThreeQuarter = rp.truth(17_500_000_000L)!!
        assertEquals(17.5, gtThreeQuarter.x, 1e-6); assertEquals(35.0, gtThreeQuarter.y, 1e-6)
        assertEquals(2, gtThreeQuarter.markId)

        assertNull("40 s gap must return null under default 30 s maxGapNs", rp.truth(40 * s))
        val gtWideGap = rp.truth(40 * s, maxGapNs = 50 * s)!!
        assertEquals(25.0, gtWideGap.x, 1e-6); assertEquals(50.0, gtWideGap.y, 1e-6)
        assertTrue("Outdoor flag ORs endpoint outdoor flags", gtWideGap.outdoor)

        assertNull("Cross-floor interval between mark 2 (floor 1) and mark 3 (floor 2) must return null", rp.truth(65 * s))
    }

    @Test
    fun replayPartRejectsCorruptedAndTruncatedBinaryBlobsCleanly() {
        val bssids = listOf("aa:bb:cc:00:00:01")
        val cells = listOf("lte:1")

        // 1. Empty and short (< 4-byte) buffers
        assertThrowsException("empty buffer") { ReplayPart(ByteArray(0), bssids, cells) }
        assertThrowsException("3-byte buffer") { ReplayPart(ByteArray(3), bssids, cells) }

        // 2. Negative header lengths
        assertThrowsException("hl = -1") { ReplayPart(leInts(-1) + ByteArray(16), bssids, cells) }
        assertThrowsException("hl = Int.MIN_VALUE") { ReplayPart(leInts(Int.MIN_VALUE) + ByteArray(16), bssids, cells) }

        // 3. Huge header lengths exceeding buffer size
        assertThrowsException("hl = Int.MAX_VALUE") { ReplayPart(leInts(Int.MAX_VALUE) + ByteArray(16), bssids, cells) }
        assertThrowsException("hl = 4096 on 20-byte blob") { ReplayPart(leInts(4096) + ByteArray(16), bssids, cells) }

        // 4. Truncated JSON inside header
        val badJson = "{\"session\":\"s\"".toByteArray(Charsets.UTF_8)
        assertThrowsException("truncated JSON header") { ReplayPart(leInts(badJson.size) + badJson, bssids, cells) }

        // 5. Out-of-bounds array offset
        val oobOffsetBlob = buildReplayBlob(
            "s", 0, 0L, 1L,
            arrays = listOf("acc_t" to leLongs(1L)),
            arrayOverrides = mapOf("acc_t" to (99_999 to 8)),
        )
        assertThrowsException("out-of-bounds array offset") { ReplayPart(oobOffsetBlob, bssids, cells) }

        // 6. Out-of-bounds array length
        val oobLenBlob = buildReplayBlob(
            "s", 0, 0L, 1L,
            arrays = listOf("acc_t" to leLongs(1L)),
            arrayOverrides = mapOf("acc_t" to (0 to 99_999)),
        )
        assertThrowsException("out-of-bounds array length") { ReplayPart(oobLenBlob, bssids, cells) }

        // 7. Negative array length
        val negLenBlob = buildReplayBlob(
            "s", 0, 0L, 1L,
            arrays = listOf("acc_t" to leLongs(1L)),
            arrayOverrides = mapOf("acc_t" to (0 to -8)),
        )
        assertThrowsException("negative array length") { ReplayPart(negLenBlob, bssids, cells) }

        // 8. Out-of-bounds BSSID index in ap_idx
        val badApIdxBlob = buildReplayBlob(
            "s", 0, 0L, 10L,
            arrays = listOf(
                "scan_t" to leLongs(1L),
                "scan_off" to leInts(0, 1),
                "ap_idx" to leInts(99), // bssids has size 1
                "ap_rssi" to byteArrayOf((-60).toByte()),
            ),
        )
        assertThrowsException("out-of-bounds ap_idx") { ReplayPart(badApIdxBlob, bssids, cells) }

        // 9. Truncated mark coordinates (2 timestamps in mark_t, only 3 floats in mark instead of 6)
        val truncMarkBlob = buildReplayBlob(
            "s", 0, 0L, 10L,
            arrays = listOf(
                "mark_t" to leLongs(1L, 2L),
                "mark" to leFloats(1f, 2f, 3f),
                "mark_id" to leInts(1, 2),
            ),
        )
        assertThrowsException("truncated mark float payload") { ReplayPart(truncMarkBlob, bssids, cells) }

        // 10. Truncated scan_off array (missing end sentinel)
        val truncScanOffBlob = buildReplayBlob(
            "s", 0, 0L, 10L,
            arrays = listOf(
                "scan_t" to leLongs(1L, 2L),
                "scan_off" to leInts(0),
                "ap_idx" to leInts(0),
                "ap_rssi" to byteArrayOf((-50).toByte()),
            ),
        )
        assertThrowsException("truncated scan_off") { ReplayPart(truncScanOffBlob, bssids, cells) }
    }

    @Test
    fun replayPartNegativeOffsetAndMisalignedLenEmpiricalCharacterization() {
        val bssids = listOf("aa:bb:cc:00:00:01")
        val cells = listOf("lte:1")

        // EMPIRICAL FINDING (v1.15.2 untouched engine): Replay.kt:35-36 (`ReplayPart.buf`) computes
        // `val off = base + o["off"].int()` without validating `relOff >= 0`, so a negative relative offset
        // silently aliases and parses header/padding bytes as sensor data instead of throwing.
        val negRelOffBlob = buildReplayBlob(
            "s", 0, 0L, 1L,
            arrays = listOf("acc_t" to leLongs(1L)),
            arrayOverrides = mapOf("acc_t" to (-8 to 8)),
        )
        val hl = ByteBuffer.wrap(negRelOffBlob).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
        var base = 4 + hl
        base += (4 - base % 4) % 4
        val expectedAliasedLong = ByteBuffer.wrap(negRelOffBlob, base - 8, 8).order(ByteOrder.LITTLE_ENDIAN).long

        val aliased = ReplayPart(negRelOffBlob, bssids, cells)
        assertEquals(1, aliased.accT.size)
        assertNotEquals("Negative relative offset aliases header/padding instead of payload 1L", 1L, aliased.accT[0])
        assertEquals(expectedAliasedLong, aliased.accT[0])

        // EMPIRICAL FINDING (v1.15.2 untouched engine): Replay.kt:38-41 (`longs`/`floats`/`ints`/`shorts`)
        // uses integer division `b.remaining() / 8`, silently dropping trailing bytes on misaligned lengths.
        val misalignedLenBlob = buildReplayBlob(
            "s", 0, 0L, 1L,
            arrays = listOf("acc_t" to leLongs(1L)),
            arrayOverrides = mapOf("acc_t" to (0 to 5)),
        )
        val misaligned = ReplayPart(misalignedLenBlob, bssids, cells)
        assertEquals(0, misaligned.accT.size)
    }

    @Test
    fun routerNearestReachableConnectorLandingEmpiricalCharacterization() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): Router.kt:708 (`nearestReachable`) traverses
        // connector edges via `edges[state]?.forEach { ... push(e.to) }` without checking `blocked[ts]`
        // or `accessLevel[ts] > userLevel` (unlike `route()` at Router.kt:654). When `startExempt` is
        // non-empty, `nearestInArea()` returns -1 (Router.kt:516), causing `Planner.nearestFallback` to
        // rely on `nearestReachable()`.

        // Case 1: Floor-2 stair landing cell (12, 65) is user-blocked
        val envBlocked = SyntheticEnv()
        envBlocked.router.userLevel = 1
        envBlocked.router.block(fi = 1, x = envBlocked.xOf(65), y = envBlocked.yOf(12), radius = 1.0)
        assertFalse(envBlocked.router.walkable(1, envBlocked.cell(12, 65)))

        val qBlocked = RouteQuery(
            starts = listOf(envBlocked.pt(0, 29, 85)), // inside restricted Room 106 -> non-empty startExempt
            goals = listOf(envBlocked.pt(1, 12, 25)),
            allow = setOf("stair"),
        )
        assertTrue(envBlocked.router.startExempt(qBlocked.starts).isNotEmpty())
        assertNull("A* route() properly rejects blocked connector landing at Router.kt:654", envBlocked.router.route(qBlocked))
        assertEquals(-1, envBlocked.router.nearestInArea(qBlocked))

        val nearestBlocked = envBlocked.router.nearestReachable(qBlocked)
        assertEquals(1 * envBlocked.b.n + envBlocked.cell(12, 65), nearestBlocked)
        assertFalse("nearestReachable() returned a user-blocked landing cell", envBlocked.router.walkable(1, nearestBlocked % envBlocked.b.n))

        // Case 2: Floor-2 stair landing cell (12, 65) is gated by a level-2 СКУД AccessLine
        val envSkud = SyntheticEnv()
        envSkud.router.userLevel = 1
        envSkud.b.access.add(
            AccessLine(
                id = 99, floor = 2, level = 2, name = "СКУД 2 этаж",
                xs = doubleArrayOf(envSkud.xOf(65), envSkud.xOf(65)),
                ys = doubleArrayOf(envSkud.yOf(15), envSkud.yOf(10)),
            )
        )
        envSkud.router.rebuildAccess()
        assertEquals(2, envSkud.router.accessAt(1, envSkud.cell(12, 65)))

        val qSkud = RouteQuery(
            starts = listOf(envSkud.pt(0, 29, 85)), // inside restricted Room 106 -> non-empty startExempt
            goals = listOf(envSkud.pt(1, 12, 25)),
            allow = setOf("stair"),
        )
        assertNull("A* route() properly rejects СКУД-restricted connector landing at Router.kt:654", envSkud.router.route(qSkud))
        assertEquals(-1, envSkud.router.nearestInArea(qSkud))

        val nearestSkud = envSkud.router.nearestReachable(qSkud)
        assertEquals("nearestReachable() pushes restricted Floor-2 landing cell and reaches Floor-2 goal", 1, nearestSkud / envSkud.b.n)
        assertEquals(envSkud.cell(12, 25), nearestSkud % envSkud.b.n)
    }

    @Test
    fun replayIndexParsesValidJsonAndRejectsMalformedJson() {
        val validJson = """{
            "bssids": ["aa:bb:cc:00:00:01", "aa:bb:cc:00:00:02"],
            "cell_keys": ["lte:100:1"],
            "parts": [
                {"session":"sessA","part":0,"file":"replay/sessA/part00.bin","dur_s":120,"marks":4,"scans":10,"cells":5,"floors":[1,2],"degraded":true},
                {"session":"sessB","part":1,"file":"replay/sessB/part01.bin","dur_s":60,"marks":2,"scans":3,"floors":[1]}
            ]
        }""".trimIndent()

        val idx = ReplayIndex(validJson)
        assertEquals(listOf("aa:bb:cc:00:00:01", "aa:bb:cc:00:00:02"), idx.bssids)
        assertEquals(listOf("lte:100:1"), idx.cellKeys)
        assertEquals(2, idx.parts.size)
        assertEquals("sessA", idx.parts[0].session)
        assertEquals(0, idx.parts[0].part)
        assertEquals(120, idx.parts[0].durS)
        assertEquals(5, idx.parts[0].cells)
        assertEquals(listOf(1, 2), idx.parts[0].floors)
        assertTrue(idx.parts[0].degraded)

        // Optional fields default cleanly
        assertEquals(0, idx.parts[1].cells)
        assertFalse(idx.parts[1].degraded)

        // Optional cell_keys omitted
        val noCells = ReplayIndex("""{"bssids":[],"parts":[]}""")
        assertTrue(noCells.cellKeys.isEmpty())
        assertTrue(noCells.parts.isEmpty())

        // Malformed / missing required fields fail cleanly
        assertThrowsException("truncated JSON") { ReplayIndex("""{"bssids":[""") }
        assertThrowsException("missing parts") { ReplayIndex("""{"bssids":["a"]}""") }
        assertThrowsException("missing bssids") { ReplayIndex("""{"parts":[]}""") }
    }
}
