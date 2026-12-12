package com.roommapper.core

import kotlinx.serialization.Serializable
import kotlin.math.*

@Serializable
data class Vec2(val x: Double, val z: Double) {
    operator fun plus(o: Vec2) = Vec2(x + o.x, z + o.z)
    operator fun minus(o: Vec2) = Vec2(x - o.x, z - o.z)
    operator fun times(s: Double) = Vec2(x * s, z * s)
    fun dot(o: Vec2) = x * o.x + z * o.z
    fun cross(o: Vec2) = x * o.z - z * o.x
    fun len() = hypot(x, z)
    fun norm(): Vec2 { val l = len(); return if (l < 1e-12) Vec2(0.0, 0.0) else Vec2(x / l, z / l) }
    /** Left-hand perpendicular in the (x,z) plane. */
    fun perp() = Vec2(-z, x)
    fun dist(o: Vec2) = (this - o).len()
}

@Serializable
data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
    fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun len() = sqrt(dot(this))
    fun norm(): Vec3 { val l = len(); return if (l < 1e-12) Vec3(0.0, 0.0, 0.0) else Vec3(x / l, y / l, z / l) }
    val xz get() = Vec2(x, z)
}

/** Rotation about +Y by [yaw] radians, mapping local (x,z) to world (x,z): counter-clockwise seen from +Y is negative here, we use the plain 2D rotation on (x,z). */
fun rot(v: Vec2, a: Double): Vec2 { val c = cos(a); val s = sin(a); return Vec2(v.x * c - v.z * s, v.x * s + v.z * c) }

/** Minimal-area oriented rectangle. [center], [dir] (unit, along the long side), half extents. */
data class OrientedRect(val center: Vec2, val dir: Vec2, val halfLong: Double, val halfShort: Double) {
    val yaw get() = atan2(dir.z, dir.x)
}

object Geom {
    /** Total-least-squares line through weighted points. Returns (centroid, unit direction). */
    fun fitLine(pts: List<Vec2>, w: DoubleArray? = null): Pair<Vec2, Vec2> {
        var sw = 0.0; var mx = 0.0; var mz = 0.0
        for (i in pts.indices) { val wi = w?.get(i) ?: 1.0; sw += wi; mx += pts[i].x * wi; mz += pts[i].z * wi }
        mx /= sw; mz /= sw
        var sxx = 0.0; var szz = 0.0; var sxz = 0.0
        for (i in pts.indices) {
            val wi = w?.get(i) ?: 1.0
            val dx = pts[i].x - mx; val dz = pts[i].z - mz
            sxx += wi * dx * dx; szz += wi * dz * dz; sxz += wi * dx * dz
        }
        val th = 0.5 * atan2(2 * sxz, sxx - szz)
        return Vec2(mx, mz) to Vec2(cos(th), sin(th))
    }

    fun convexHull(points: List<Vec2>): List<Vec2> {
        val p = points.distinct().sortedWith(compareBy({ it.x }, { it.z }))
        if (p.size <= 2) return p
        fun cr(o: Vec2, a: Vec2, b: Vec2) = (a - o).cross(b - o)
        val lo = ArrayList<Vec2>()
        for (q in p) { while (lo.size >= 2 && cr(lo[lo.size - 2], lo[lo.size - 1], q) <= 0) lo.removeAt(lo.size - 1); lo.add(q) }
        val up = ArrayList<Vec2>()
        for (q in p.asReversed()) { while (up.size >= 2 && cr(up[up.size - 2], up[up.size - 1], q) <= 0) up.removeAt(up.size - 1); up.add(q) }
        lo.removeAt(lo.size - 1); up.removeAt(up.size - 1)
        return lo + up
    }

    /** Minimum-area bounding rectangle (rotating over hull edges). */
    fun minAreaRect(points: List<Vec2>): OrientedRect {
        val hull = convexHull(points)
        if (hull.size < 3) {
            val c = hull.fold(Vec2(0.0, 0.0)) { a, b -> a + b } * (1.0 / max(1, hull.size))
            return OrientedRect(c, Vec2(1.0, 0.0), 0.01, 0.01)
        }
        var best: OrientedRect? = null; var bestA = Double.MAX_VALUE
        for (i in hull.indices) {
            val e = (hull[(i + 1) % hull.size] - hull[i]).norm()
            val n = e.perp()
            var minU = 1e18; var maxU = -1e18; var minV = 1e18; var maxV = -1e18
            for (q in hull) { val u = q.dot(e); val v = q.dot(n); minU = min(minU, u); maxU = max(maxU, u); minV = min(minV, v); maxV = max(maxV, v) }
            val a = (maxU - minU) * (maxV - minV)
            if (a < bestA) {
                bestA = a
                val cu = (minU + maxU) / 2; val cv = (minV + maxV) / 2
                val c = e * cu + n * cv
                val hu = (maxU - minU) / 2; val hv = (maxV - minV) / 2
                best = if (hu >= hv) OrientedRect(c, e, hu, hv) else OrientedRect(c, n, hv, hu)
            }
        }
        return best!!
    }

    fun polygonArea(poly: List<Vec2>): Double {
        var a = 0.0
        for (i in poly.indices) a += poly[i].cross(poly[(i + 1) % poly.size])
        return a / 2 // >0 for CCW in the (x,z) plane (x right, z up in the cross-product sense)
    }

    fun pointInPolygon(p: Vec2, poly: List<Vec2>): Boolean {
        var inside = false; var j = poly.size - 1
        for (i in poly.indices) {
            val a = poly[i]; val b = poly[j]
            if ((a.z > p.z) != (b.z > p.z) && p.x < (b.x - a.x) * (p.z - a.z) / (b.z - a.z) + a.x) inside = !inside
            j = i
        }
        return inside
    }

    /** Intersection of infinite lines (p + t d) and (q + s e); null if (nearly) parallel. */
    /** Proper (crossing) intersection of segments a-b and c-d. */
    fun segmentsIntersect(a: Vec2, b: Vec2, c: Vec2, d: Vec2): Boolean {
        val d1 = (b - a).cross(c - a); val d2 = (b - a).cross(d - a)
        val d3 = (d - c).cross(a - c); val d4 = (d - c).cross(b - c)
        return d1 * d2 < -1e-9 && d3 * d4 < -1e-9
    }

    fun intersect(p: Vec2, d: Vec2, q: Vec2, e: Vec2): Vec2? {
        val den = d.cross(e)
        if (abs(den) < 1e-9) return null
        val t = (q - p).cross(e) / den
        return p + d * t
    }

    fun angleDiffMod(a: Double, b: Double, period: Double): Double {
        var d = (a - b) % period
        if (d > period / 2) d -= period
        if (d < -period / 2) d += period
        return d
    }
}
