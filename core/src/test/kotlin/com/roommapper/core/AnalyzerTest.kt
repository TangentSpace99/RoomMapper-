package com.roommapper.core

import kotlin.math.*
import kotlin.test.*

class AnalyzerTest {
    private fun analyze(s: SyntheticScene) = RoomAnalyzer().analyze(s.acc.snapshot(1f))

    @Test fun rectangularRoomAxisAligned() {
        val s = SyntheticScene(offset = Vec3(1.0, -1.4, 2.0))
        rectRoom(s, 5.0, 4.0, 2.6)
        val r = analyze(s)
        assertNotNull(r)
        assertTrue(r.closed, "outline closed")
        assertEquals(4, r.walls.size)
        assertEquals(2.6, r.height, 0.06)
        assertEquals(20.0, r.floorArea, 0.5)
        val lens = r.walls.map { it.length }.sorted()
        assertEquals(4.0, lens[0], 0.04); assertEquals(5.0, lens[3], 0.04)
        assertEquals(1, r.doors.size, "door"); assertEquals(1, r.windows.size, "window")
        val d = r.doors.first(); assertEquals(0.9, d.width, 0.15); assertEquals(2.04, d.height, 0.12)
        val w = r.windows.first(); assertEquals(1.2, w.width, 0.15); assertEquals(0.9, w.v0, 0.1); assertEquals(1.2, w.height, 0.15)
        assertTrue(Geom.polygonArea(r.floorPolygon) > 0, "CCW")
    }

    @Test fun rotatedRoom() {
        val s = SyntheticScene(yawDeg = 31.0, offset = Vec3(3.0, 0.2, -4.0))
        rectRoom(s, 6.0, 3.5, 2.5)
        val r = analyze(s)
        assertNotNull(r)
        assertTrue(r.closed); assertEquals(4, r.walls.size)
        assertEquals(21.0, r.floorArea, 0.6)
        // walls must be mutually orthogonal after snapping
        val a = r.walls[0].dir; val b = r.walls[1].dir
        assertEquals(0.0, abs(a.dot(b)), 0.01)
        assertEquals(1, r.doors.size); assertEquals(1, r.windows.size)
    }

    @Test fun furnitureDetected() {
        val s = SyntheticScene(offset = Vec3(0.0, 0.0, 0.0))
        rectRoom(s, 5.0, 4.0, 2.6)
        s.box(3.0, 2.0, 1.4, 0.8, 0.0, 0.75, solid = false)  // table (legs)
        s.box(1.2, 3.4, 2.0, 0.9, 0.0, 0.88)                  // sofa near wall
        s.box(0.4, 1.0, 0.5, 0.5, 0.0, 0.95)                  // chair-ish
        val r = analyze(s)!!
        assertTrue(r.closed)
        assertEquals(3, r.objects.size, r.objects.toString())
        val cats = r.objects.map { it.category }.toSet()
        assertTrue(Category.TABLE in cats, "table: $cats"); assertTrue(Category.SOFA in cats, "sofa: $cats")
        val t = r.objects.first { it.category == Category.TABLE }
        assertEquals(1.4, max(t.width, t.depth), 0.12); assertEquals(0.75, t.height, 0.08)
        assertEquals(3.0, t.center.x, 0.1); assertEquals(2.0, t.center.z, 0.1)
    }

    @Test fun lShapedRoom() {
        val s = SyntheticScene()
        val X = Vec3(1.0, 0.0, 0.0); val Y = Vec3(0.0, 1.0, 0.0); val Z = Vec3(0.0, 0.0, 1.0); val H = 2.5
        // L: [0,6]x[0,4] minus [3,6]x[2,4]
        s.patch(Vec3(0.0, 0.0, 0.0), X, 6.0, Z, 2.0); s.patch(Vec3(0.0, 0.0, 2.0), X, 3.0, Z, 2.0)
        s.patch(Vec3(0.0, H, 0.0), X, 6.0, Z, 2.0, skip = { u, v -> (u * 7 + v * 3).toInt() % 3 != 0 })
        s.patch(Vec3(0.0, 0.0, 0.0), X, 6.0, Y, H)           // z=0
        s.patch(Vec3(6.0, 0.0, 0.0), Z, 2.0, Y, H)           // x=6
        s.patch(Vec3(3.0, 0.0, 2.0), X, 3.0, Y, H)           // z=2 (inner)
        s.patch(Vec3(3.0, 0.0, 2.0), Z, 2.0, Y, H)           // x=3 (inner)
        s.patch(Vec3(0.0, 0.0, 4.0), X, 3.0, Y, H)           // z=4
        s.patch(Vec3(0.0, 0.0, 0.0), Z, 4.0, Y, H)           // x=0
        val r = analyze(s)!!
        assertTrue(r.closed, "closed"); assertEquals(6, r.walls.size)
        assertEquals(18.0, r.floorArea, 0.5)
    }

    @Test fun emptyOrTinyInput() {
        assertNull(RoomAnalyzer().analyze(PointAccumulator().snapshot()))
    }
}

class RobustnessTest {
    @Test fun noisyPartialScan() {
        val s = SyntheticScene(yawDeg = 12.0, offset = Vec3(-2.0, 0.7, 5.0), noise = 0.018, seed = 5)
        val X = Vec3(1.0, 0.0, 0.0); val Y = Vec3(0.0, 1.0, 0.0); val Z = Vec3(0.0, 0.0, 1.0)
        val W = 4.6; val D = 3.8; val H = 2.7
        s.patch(Vec3(0.0, 0.0, 0.0), X, W, Z, D, skip = { u, v -> u > 3.5 && v > 2.5 })     // floor, missing corner
        s.patch(Vec3(0.0, 0.0, 0.0), X, W, Y, H, skip = { u, _ -> u in 3.0..3.6 })          // wall z=0 with unscanned strip
        s.patch(Vec3(0.0, 0.0, D), X, W, Y, H)
        s.patch(Vec3(0.0, 0.0, 0.0), Z, D, Y, H)
        s.patch(Vec3(W, 0.0, 0.0), Z, D, Y, H)
        s.patch(Vec3(0.0, H, 0.0), X, W, Z, D, skip = { u, v -> (u * 5 + v * 3).toInt() % 4 != 0 })
        // stray noise through "windows"
        repeat(300) { s.add(s.rnd.nextDouble() * 10 - 3, s.rnd.nextDouble() * 3, 8 + s.rnd.nextDouble() * 5, 1) }
        s.box(2.3, 1.9, 1.6, 0.9, 0.0, 0.74, solid = false)
        val r = RoomAnalyzer().analyze(s.acc.snapshot(2f))
        assertNotNull(r)
        assertTrue(r.closed, "closed")
        assertEquals(4, r.walls.size)
        assertEquals(W * D, r.floorArea, 0.9)
        assertEquals(H, r.height, 0.1)
        assertEquals(1, r.objects.size, r.objects.toString())
    }
}
