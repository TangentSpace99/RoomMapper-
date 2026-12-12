package com.roommapper.core.sim

import com.roommapper.core.*
import java.util.Random
import kotlin.math.*

enum class SurfKind { WALL, FLOOR, CEILING, DOOR_LEAF, GLASS, BEHIND, FURNITURE, OUTSIDE }

/** Oriented box: local x along (cos yaw, sin yaw), local z along its perpendicular. */
class SimBox(val c: Vec3, val hx: Double, val hy: Double, val hz: Double, val yaw: Double, val kind: SurfKind, val texture: Double) {
    private val cs = cos(yaw); private val sn = sin(yaw)
    /** Ray (o + t d), returns smallest t > 1e-4 or +inf. */
    fun hit(ox: Double, oy: Double, oz: Double, dx: Double, dy: Double, dz: Double): Double {
        val rx = ox - c.x; val rz = oz - c.z
        // world -> local (inverse rotation)
        val lox = rx * cs + rz * sn; val loz = -rx * sn + rz * cs; val loy = oy - c.y
        val ldx = dx * cs + dz * sn; val ldz = -dx * sn + dz * cs
        var t0 = 1e-4; var t1 = Double.MAX_VALUE
        fun slab(o: Double, d: Double, h: Double): Boolean {
            if (abs(d) < 1e-12) return o in -h..h
            var a = (-h - o) / d; var b = (h - o) / d; if (a > b) { val t = a; a = b; b = t }
            t0 = max(t0, a); t1 = min(t1, b); return t0 <= t1
        }
        if (!slab(lox, ldx, hx) || !slab(loy, dy, hy) || !slab(loz, ldz, hz)) return Double.POSITIVE_INFINITY
        return t0
    }
}

data class GtOpening(val edge: Int, val u0: Double, val u1: Double, val v0: Double, val v1: Double, val kind: OpeningKind, val closed: Boolean)
data class GtObject(val category: Category, val center: Vec3, val w: Double, val h: Double, val d: Double, val yaw: Double)

class House(val poly: List<Vec2>, val height: Double, val openings: List<GtOpening>, val objects: List<GtObject>, val boxes: List<SimBox>, val seed: Long) {
    val area get() = abs(Geom.polygonArea(poly))
    fun edgeLen(i: Int) = poly[i].dist(poly[(i + 1) % poly.size])
}

object HouseGen {
    private fun footprint(rnd: Random): List<Vec2> {
        val w = 2.8 + rnd.nextDouble() * 4.0; val d = 2.6 + rnd.nextDouble() * 3.2
        return if (rnd.nextDouble() < 0.3) { // L shape: cut a corner
            val cw = w * (0.3 + rnd.nextDouble() * 0.25); val cd = d * (0.3 + rnd.nextDouble() * 0.25)
            listOf(Vec2(0.0, 0.0), Vec2(w, 0.0), Vec2(w, d - cd), Vec2(w - cw, d - cd), Vec2(w - cw, d), Vec2(0.0, d))
        } else listOf(Vec2(0.0, 0.0), Vec2(w, 0.0), Vec2(w, d), Vec2(0.0, d))
    }

    fun generate(seed: Long, closedDoorProb: Double = 0.4, furnitureCount: IntRange = 2..6): House {
        val rnd = Random(seed)
        val poly = footprint(rnd); val H = 2.4 + rnd.nextDouble() * 0.6
        val n = poly.size
        val boxes = ArrayList<SimBox>(); val ops = ArrayList<GtOpening>()
        val wallTex = DoubleArray(n) { 0.15 + rnd.nextDouble() * 0.75 }
        // openings: door(s) + window(s) on distinct long-enough edges
        val edges = (0 until n).filter { poly[it].dist(poly[(it + 1) % n]) > 1.8 }.shuffled(rnd)
        val doorEdges = edges.take(1 + if (rnd.nextDouble() < 0.4) 1 else 0)
        for (e in doorEdges) {
            val L = poly[e].dist(poly[(e + 1) % n]); val w = 0.8 + rnd.nextDouble() * 0.2
            val u0 = 0.4 + rnd.nextDouble() * (L - w - 0.8)
            ops.add(GtOpening(e, u0, u0 + w, 0.0, 2.0 + rnd.nextDouble() * 0.1, OpeningKind.DOOR, rnd.nextDouble() < closedDoorProb))
        }
        for (e in edges.filter { it !in doorEdges }.take(1 + rnd.nextInt(2))) {
            val L = poly[e].dist(poly[(e + 1) % n]); val w = 0.8 + rnd.nextDouble() * 1.0
            if (L < w + 0.8) continue
            val u0 = 0.4 + rnd.nextDouble() * (L - w - 0.8); val sill = 0.8 + rnd.nextDouble() * 0.2
            ops.add(GtOpening(e, u0, u0 + w, sill, sill + 1.0 + rnd.nextDouble() * 0.3, OpeningKind.WINDOW, false))
        }
        val thick = 0.12
        fun wallBox(e: Int, u0: Double, u1: Double, v0: Double, v1: Double, kind: SurfKind, tex: Double, th: Double = thick, shift: Double = 0.0) {
            if (u1 - u0 < 1e-3 || v1 - v0 < 1e-3) return
            val a = poly[e]; val b = poly[(e + 1) % n]; val dir = (b - a).norm(); val nrm = dir.perp()
            val cen = a + dir * ((u0 + u1) / 2) - nrm * (th / 2 + shift)
            boxes.add(SimBox(Vec3(cen.x, (v0 + v1) / 2, cen.z), (u1 - u0) / 2, (v1 - v0) / 2, th / 2, atan2(dir.z, dir.x), kind, tex))
        }
        for (e in 0 until n) {
            val L = poly[e].dist(poly[(e + 1) % n]); val eo = ops.filter { it.edge == e }.sortedBy { it.u0 }
            var u = 0.0
            for (o in eo) {
                wallBox(e, u, o.u0, 0.0, H, SurfKind.WALL, wallTex[e]); u = o.u1
                if (o.v0 > 0) wallBox(e, o.u0, o.u1, 0.0, o.v0, SurfKind.WALL, wallTex[e])
                if (o.v1 < H) wallBox(e, o.u0, o.u1, o.v1, H, SurfKind.WALL, wallTex[e])
                val a = poly[e]; val dir = (poly[(e + 1) % n] - a).norm(); val nrm = dir.perp()
                if (o.kind == OpeningKind.DOOR) {
                    if (o.closed) wallBox(e, o.u0, o.u1, 0.0, o.v1, SurfKind.DOOR_LEAF, 0.35, th = 0.04, shift = 0.03)
                    else { // see-through: a short corridor behind the door
                        val c0 = a + dir * o.u0 - nrm * 0.0; val c1 = a + dir * o.u1
                        val back = nrm * -2.2
                        val mid = (c0 + c1) * 0.5 + back
                        boxes.add(SimBox(Vec3(mid.x, 1.2, mid.z), (o.u1 - o.u0) / 2 + 0.3, 1.2, 0.05, atan2(dir.z, dir.x), SurfKind.BEHIND, 0.6))
                        for (s in intArrayOf(-1, 1)) { val side = (if (s < 0) c0 else c1) + dir * (0.3 * s) + back * 0.5
                            boxes.add(SimBox(Vec3(side.x, 1.2, side.z), 1.1, 1.2, 0.05, atan2(dir.z, dir.x) + PI / 2, SurfKind.BEHIND, 0.6)) }
                    }
                } else { // window glass + backdrop
                    wallBox(e, o.u0, o.u1, o.v0, o.v1, SurfKind.GLASS, 0.0, th = 0.02, shift = 0.05)
                    val mid = a + dir * ((o.u0 + o.u1) / 2) - nrm * 7.0
                    boxes.add(SimBox(Vec3(mid.x, 1.5, mid.z), 12.0, 4.0, 0.1, atan2(dir.z, dir.x), SurfKind.OUTSIDE, 0.5))
                }
            }
            wallBox(e, u, L, 0.0, H, SurfKind.WALL, wallTex[e])
        }
        val xs = poly.map { it.x }; val zs = poly.map { it.z }
        val cx = (xs.min() + xs.max()) / 2; val cz = (zs.min() + zs.max()) / 2
        boxes.add(SimBox(Vec3(cx, -0.05, cz), (xs.max() - xs.min()) / 2 + 0.2, 0.05, (zs.max() - zs.min()) / 2 + 0.2, 0.0, SurfKind.FLOOR, 0.45))
        boxes.add(SimBox(Vec3(cx, H + 0.05, cz), (xs.max() - xs.min()) / 2 + 0.2, 0.05, (zs.max() - zs.min()) / 2 + 0.2, 0.0, SurfKind.CEILING, 0.25))

        // furniture
        val objs = ArrayList<GtObject>()
        class Spec(val cat: Category, val w: ClosedFloatingPointRange<Double>, val h: Double, val d: ClosedFloatingPointRange<Double>, val wall: Boolean)
        val catalog = listOf(
            Spec(Category.SOFA, 1.8..2.2, 0.85, 0.85..0.95, true), Spec(Category.TABLE, 1.1..1.7, 0.75, 0.7..0.9, false),
            Spec(Category.BED, 1.9..2.1, 0.5, 1.5..1.7, true), Spec(Category.STORAGE, 0.9..1.6, 2.0, 0.5..0.6, true),
            Spec(Category.CHAIR, 0.45..0.55, 0.9, 0.45..0.55, false), Spec(Category.BATHTUB, 1.6..1.8, 0.55, 0.7..0.8, true),
            Spec(Category.WASHER_DRYER, 0.58..0.62, 0.85, 0.58..0.62, true))
        val want = furnitureCount.first + rnd.nextInt(furnitureCount.last - furnitureCount.first + 1)
        var tries = 0
        fun inside(p: Vec2) = Geom.pointInPolygon(p, poly)
        while (objs.size < want && tries++ < 200) {
            val sp = catalog[rnd.nextInt(catalog.size)]
            val w = sp.w.start + rnd.nextDouble() * (sp.w.endInclusive - sp.w.start); val d = sp.d.start + rnd.nextDouble() * (sp.d.endInclusive - sp.d.start)
            var yaw: Double; var c: Vec2
            if (sp.wall) {
                val e = rnd.nextInt(n); val L = poly[e].dist(poly[(e + 1) % n]); if (L < w + 0.6) continue
                val a = poly[e]; val dir = (poly[(e + 1) % n] - a).norm(); val nrm = dir.perp()
                val u = w / 2 + 0.2 + rnd.nextDouble() * (L - w - 0.4)
                c = a + dir * u + nrm * (d / 2 + 0.01); yaw = atan2(dir.z, dir.x)
            } else {
                c = Vec2(cx + (rnd.nextDouble() - 0.5) * (xs.max() - xs.min()) * 0.7, cz + (rnd.nextDouble() - 0.5) * (zs.max() - zs.min()) * 0.7)
                yaw = if (rnd.nextDouble() < 0.7) 0.0 else rnd.nextDouble() * PI
            }
            val e = Vec2(cos(yaw), sin(yaw)); val nn = e.perp()
            val corners = listOf(1 to 1, 1 to -1, -1 to 1, -1 to -1).map { (a, b) -> c + e * (a * w / 2) + nn * (b * d / 2) }
            if (!corners.all { inside(it) }) continue
            val r = hypot(w, d) / 2
            if (objs.any { Vec2(it.center.x, it.center.z).dist(c) < r + hypot(it.w, it.d) / 2 + 0.15 }) continue
            // keep doors usable: no furniture within 0.9 m of door centers
            if (ops.any { o -> o.kind == OpeningKind.DOOR && run { val a = poly[o.edge]; val dr = (poly[(o.edge + 1) % n] - a).norm(); val m = a + dr * ((o.u0 + o.u1) / 2) + dr.perp() * 0.5; m.dist(c) < r + 0.9 } }) continue
            objs.add(GtObject(sp.cat, Vec3(c.x, sp.h / 2, c.z), w, sp.h, d, yaw))
        }
        for (o in objs) {
            val tex = 0.7
            fun add(dx: Double, dz: Double, hx: Double, hy: Double, hz: Double, yc: Double) {
                val e = Vec2(cos(o.yaw), sin(o.yaw)); val p = Vec2(o.center.x, o.center.z) + e * dx + e.perp() * dz
                boxes.add(SimBox(Vec3(p.x, yc, p.z), hx, hy, hz, o.yaw, SurfKind.FURNITURE, tex))
            }
            when (o.category) {
                Category.TABLE -> { add(0.0, 0.0, o.w / 2, 0.025, o.d / 2, o.h - 0.025)
                    for (sx in intArrayOf(-1, 1)) for (sz in intArrayOf(-1, 1)) add(sx * (o.w / 2 - 0.05), sz * (o.d / 2 - 0.05), 0.03, (o.h - 0.05) / 2, 0.03, (o.h - 0.05) / 2) }
                Category.CHAIR -> { add(0.0, 0.0, o.w / 2, 0.225, o.d / 2, 0.225); add(0.0, -o.d / 2 + 0.03, o.w / 2, 0.225, 0.03, 0.675) }
                else -> add(0.0, 0.0, o.w / 2, o.h / 2, o.d / 2, o.h / 2)
            }
        }
        return House(poly, H, ops, objs, boxes, seed)
    }
}
