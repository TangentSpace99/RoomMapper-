package com.roommapper.core

import kotlin.math.*
import kotlin.test.*

class RefineTest {
    private fun scene(block: (SyntheticScene) -> Unit): CapturedRoom? {
        val s = SyntheticScene(); block(s); return RoomAnalyzer().analyze(s.acc.snapshot(1f))
    }

    @Test fun wardrobeDoesNotShiftWall() {
        val r = scene { s -> rectRoom(s, 5.0, 4.0, 2.6); s.box(2.0, 3.7, 1.8, 0.6, 0.0, 2.05) }!!
        assertTrue(r.closed); assertEquals(4, r.walls.size)
        assertEquals(20.0, r.floorArea, 0.5)
        assertTrue(r.objects.any { it.category == Category.STORAGE }, r.objects.toString())
    }

    @Test fun stairsBathtubWasher() {
        val st = scene { s -> rectRoom(s, 5.0, 4.0, 2.6)
            for (i in 0 until 5) s.box(3.6, 1.0 + 0.3 * i + 0.15, 1.0, 0.3, 0.0, 0.18 * (i + 1)) // 5 risers of 18 cm, 30 cm treads
        }!!
        assertEquals(Category.STAIRS, st.objects.single().category, st.objects.toString())
        val tub = scene { s -> rectRoom(s, 5.0, 4.0, 2.6); s.box(1.9, 3.65, 1.7, 0.7, 0.0, 0.55) }!!
        assertEquals(Category.BATHTUB, tub.objects.single().category, tub.objects.toString())
        val wm = scene { s -> rectRoom(s, 5.0, 4.0, 2.6); s.box(4.0, 3.68, 0.6, 0.6, 0.0, 0.88) }!!
        assertEquals(Category.WASHER_DRYER, wm.objects.single().category, wm.objects.toString())
    }

    @Test fun aiFindsClosedDoorAndWindowWithCurtains() {
        // closed door + curtained window: geometry sees only plain walls
        val s = SyntheticScene(); val X = Vec3(1.0, 0.0, 0.0); val Y = Vec3(0.0, 1.0, 0.0); val Z = Vec3(0.0, 0.0, 1.0)
        s.patch(Vec3(0.0, 0.0, 0.0), X, 5.0, Z, 4.0); s.patch(Vec3(0.0, 2.6, 0.0), X, 5.0, Z, 4.0, skip = { u, v -> (u * 7 + v * 3).toInt() % 3 != 0 })
        s.patch(Vec3(0.0, 0.0, 0.0), X, 5.0, Y, 2.6); s.patch(Vec3(0.0, 0.0, 4.0), X, 5.0, Y, 2.6)
        s.patch(Vec3(0.0, 0.0, 0.0), Z, 4.0, Y, 2.6); s.patch(Vec3(5.0, 0.0, 0.0), Z, 4.0, Y, 2.6)
        val room = RoomAnalyzer().analyze(s.acc.snapshot(1f))!!
        assertEquals(0, room.doors.size); assertEquals(0, room.windows.size)
        val wi = room.walls.indexOfFirst { abs(it.start.z) < 0.05 && abs(it.end.z) < 0.05 } // wall z=0
        val w = room.walls[wi]
        // two cameras looking at a door spanning u 1.5..2.4 (world x), v 0..2.04, on wall z=0
        fun ray(from: Vec3, to: Vec3) = Ray(from, (to - from).norm())
        fun rays(cam: Vec3, x0: Double, x1: Double, y0: Double, y1: Double): BoxRays {
            val z = w.start.z; val xm = (x0 + x1) / 2; val ym = (y0 + y1) / 2 + room.floorY
            return BoxRays(ray(cam, Vec3(xm, ym, z)), ray(cam, Vec3(x0, ym, z)), ray(cam, Vec3(x1, ym, z)), ray(cam, Vec3(xm, y1 + room.floorY, z)), ray(cam, Vec3(xm, y0 + room.floorY, z)))
        }
        val o1 = SemanticRefiner.observeOpening(room, OpeningKind.DOOR, rays(Vec3(1.5, room.floorY + 1.5, 3.5), 1.5, 2.4, 0.0, 2.04), 0.8)!!
        val o2 = SemanticRefiner.observeOpening(room, OpeningKind.DOOR, rays(Vec3(3.5, room.floorY + 1.4, 3.0), 1.5, 2.4, 0.0, 2.04), 0.7)!!
        val win = SemanticRefiner.observeOpening(room, OpeningKind.WINDOW, rays(Vec3(1.0, room.floorY + 1.4, 1.5), 1.0, 2.2, 0.9, 2.1).let { // window on wall x=5? use wall z=4 instead
            val zz = room.walls.first { abs(it.start.z - 4.0) < 0.05 && abs(it.end.z - 4.0) < 0.05 }.start.z
            val cam = Vec3(2.0, room.floorY + 1.4, 1.0)
            BoxRays(ray(cam, Vec3(1.6, room.floorY + 1.5, zz)), ray(cam, Vec3(1.0, room.floorY + 1.5, zz)), ray(cam, Vec3(2.2, room.floorY + 1.5, zz)), ray(cam, Vec3(1.6, room.floorY + 2.1, zz)), ray(cam, Vec3(1.6, room.floorY + 0.9, zz)))
        }, 0.9)!!
        val out = SemanticRefiner.refine(room, listOf(o1, o2, win), minViews = 2)
        assertEquals(1, out.doors.size, "door added"); assertEquals(1, out.windows.size, "strong single view window")
        val d = out.doors.single(); assertEquals(0.9, d.width, 0.12); assertEquals(0.0, d.v0, 1e-6); assertEquals(2.04, d.height, 0.12)
        val ww = out.windows.single(); assertEquals(1.2, ww.width, 0.12); assertEquals(0.9, ww.v0, 0.12)
        // a single weak view is ignored
        assertEquals(0, SemanticRefiner.refine(room, listOf(o1.copy(score = 0.5))).doors.size)
    }

    @Test fun aiCategoriesOverrideAndAdd() {
        val r = scene { s -> rectRoom(s, 5.0, 4.0, 2.6); s.box(3.0, 2.0, 1.4, 0.8, 0.0, 0.88) }!!
        val t1 = SemanticMap.Track(Category.FIREPLACE, Vec3(0.2, 0.5, 2.0), 1.5, 3)
        val t2 = SemanticMap.Track(Category.BED, Vec3(3.0, 0.4, 2.0), 1.5, 3)
        val out = SemanticRefiner.refine(r, emptyList(), listOf(t1, t2))
        assertEquals(Category.BED, out.objects.first { abs(it.center.x - 3.0) < 0.3 }.category)
        assertTrue(out.objects.any { it.category == Category.FIREPLACE })
    }

    @Test fun parseModelOutput() {
        val txt = "Sure!\n```json\n[{\"label\":\"Door\",\"box\":[100,200,300,950],\"confidence\":0.9},{\"label\":\"x\",\"box\":[5,5,1,1]},{\"label\":\"window\",\"box\":[400,100,700,500]}]\n```"
        val d = AiVision.parse(txt)
        assertEquals(2, d.size); assertEquals("door", d[0].label); assertEquals(0.3, d[0].x1, 1e-9); assertEquals(0.5, d[1].score, 1e-9)
        assertTrue(AiVision.parse("no json").isEmpty())
    }

    @Test fun mergesRoomsThroughDoor() {
        val sa = SyntheticScene(); rectRoom(sa, 5.0, 4.0, 2.6, doorU = 1.5)
        val a = RoomAnalyzer().analyze(sa.acc.snapshot(1f), id = "a", name = "A")!!
        val sb = SyntheticScene(yawDeg = 40.0, offset = Vec3(7.0, 0.3, -2.0)); rectRoom(sb, 3.0, 3.0, 2.6, doorU = 1.0)
        val b = RoomAnalyzer().analyze(sb.acc.snapshot(1f), id = "b", name = "B")!!
        assertEquals(1, a.doors.size); assertEquals(1, b.doors.size)
        val c = StructureMerger.align(a, b)
        assertTrue(c.isNotEmpty()); val m = StructureMerger.transform(b, c.first())
        val cen = m.floorPolygon.fold(Vec2(0.0, 0.0)) { x, y -> x + y } * (1.0 / m.floorPolygon.size)
        assertTrue(cen.z < -0.5, "B lies beyond A's door wall: $cen")
        assertEquals(a.floorY, m.floorY, 1e-6)
        assertEquals(9.0, m.floorArea, 0.4)
        val da = a.walls.flatMap { w -> w.openings.filter { it.kind == OpeningKind.DOOR }.map { w.at((it.u0 + it.u1) / 2) } }.single()
        val dbm = m.walls.flatMap { w -> w.openings.filter { it.kind == OpeningKind.DOOR }.map { w.at((it.u0 + it.u1) / 2) } }.single()
        assertEquals(0.12, da.dist(dbm), 0.08)
    }

    @Test fun mergeStructuresAndRejectNoDoors() {
        val sa = SyntheticScene(); rectRoom(sa, 5.0, 4.0, 2.6)
        val a = RoomAnalyzer().analyze(sa.acc.snapshot(1f), id = "a")!!
        val sb = SyntheticScene(yawDeg = -75.0, offset = Vec3(1.0, 0.0, 9.0)); rectRoom(sb, 3.0, 3.0, 2.6, doorU = 1.0)
        val b = RoomAnalyzer().analyze(sb.acc.snapshot(1f), id = "b")!!
        val m = StructureMerger.mergeStructures(CapturedStructure("1", "A", listOf(a)), CapturedStructure("2", "B", listOf(b)), "3", "A+B")
        assertNotNull(m); assertEquals(2, m.rooms.size)
        assertNull(StructureMerger.mergeStructures(CapturedStructure("1", "A", listOf(a.copy(walls = a.walls.map { it.copy(openings = emptyList()) }))), CapturedStructure("2", "B", listOf(b)), "x", "x"))
    }
}
