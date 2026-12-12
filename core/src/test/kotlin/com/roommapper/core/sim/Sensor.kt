package com.roommapper.core.sim

import com.roommapper.core.*
import java.util.Random
import kotlin.math.*

class Cam(val w: Int = 80, val h: Int = 45, hfovDeg: Double = 80.0) {
    val fx = (w / 2.0) / tan(Math.toRadians(hfovDeg / 2)); val fy = fx; val cx = w / 2.0; val cy = h / 2.0
}

class PoseState(val pos: Vec3, val yaw: Double, val pitch: Double) {
    /** Column-major camera-to-world (x right, y up, -z forward). */
    fun matrix(): FloatArray {
        val f = Vec3(cos(pitch) * cos(yaw), sin(pitch), cos(pitch) * sin(yaw))
        val right = Vec3(-f.z, 0.0, f.x).norm(); val back = f * -1.0; val up = back.cross(right).norm()
        return floatArrayOf(right.x.toFloat(), right.y.toFloat(), right.z.toFloat(), 0f, up.x.toFloat(), up.y.toFloat(), up.z.toFloat(), 0f,
            back.x.toFloat(), back.y.toFloat(), back.z.toFloat(), 0f, pos.x.toFloat(), pos.y.toFloat(), pos.z.toFloat(), 1f)
    }
}

/** Ray-cast depth + surface info for one camera pose. */
class Rendered(val z: FloatArray, val kind: Array<SurfKind?>, val tex: FloatArray)

object Renderer {
    fun render(house: House, cam: Cam, pose: PoseState): Rendered {
        val m = pose.matrix(); val n = cam.w * cam.h
        val z = FloatArray(n) { Float.NaN }; val kind = arrayOfNulls<SurfKind>(n); val tex = FloatArray(n)
        val o = pose.pos
        for (y in 0 until cam.h) for (x in 0 until cam.w) {
            val xc = (x - cam.cx) / cam.fx; val yc = -(y - cam.cy) / cam.fy
            val dx = m[0] * xc + m[4] * yc - m[8]; val dy = m[1] * xc + m[5] * yc - m[9]; val dz = m[2] * xc + m[6] * yc - m[10]
            var best = Double.POSITIVE_INFINITY; var bk: SimBox? = null
            for (b in house.boxes) { val t = b.hit(o.x, o.y, o.z, dx, dy, dz); if (t < best) { best = t; bk = b } }
            if (bk != null) { val i = y * cam.w + x; z[i] = best.toFloat(); kind[i] = bk.kind; tex[i] = bk.texture.toFloat() }
        }
        return Rendered(z, kind, tex)
    }
}

object Sensors {
    class ArDepth(val mm: ShortArray, val conf: ByteArray)

    /** ARCore depth-from-motion look-alike: texture-dependent holes, range-dependent noise, glass dropouts, flying pixels. */
    fun arcore(r: Rendered, cam: Cam, rnd: Random): ArDepth {
        val n = cam.w * cam.h; val mm = ShortArray(n); val conf = ByteArray(n)
        val d = FloatArray(n) { r.z[it] }
        for (i in 0 until n) {
            var dd = d[i]; if (dd.isNaN()) continue
            val k = r.kind[i]!!
            if (k == SurfKind.GLASS) { if (rnd.nextDouble() < 0.85) continue; dd = 7f + rnd.nextFloat() }
            val pValid = (0.12 + 0.88 * r.tex[i]).coerceIn(0.0, 1.0) * (if (dd > 5f) 0.5 else 1.0) * (if (dd < 0.3f) 0.0 else 1.0)
            if (rnd.nextDouble() > pValid) continue
            // flying pixels at depth discontinuities
            val x = i % cam.w; val y = i / cam.w
            val nb = listOfNotNull(if (x + 1 < cam.w) d[i + 1] else null, if (y + 1 < cam.h) d[i + cam.w] else null)
            for (e in nb) if (!e.isNaN() && abs(e - dd) > 0.1f * dd && rnd.nextDouble() < 0.3) { dd = (dd + e) / 2; break }
            val sigma = dd * (0.008 + 0.006 * dd)
            mm[i] = ((dd + rnd.nextGaussian() * sigma) * 1000).roundToInt().coerceIn(1, 65535).toShort()
            conf[i] = (255 * min(1.0, 0.45 + r.tex[i])).roundToInt().toByte()
        }
        return ArDepth(mm, conf)
    }

    /** Emulated MiDaS-class output: affine in inverse depth with unknown s,t, low-frequency error, soft edges; some frames are garbage. */
    fun mono(r: Rendered, cam: Cam, rnd: Random): FloatArray {
        val n = cam.w * cam.h
        if (rnd.nextDouble() < 0.08) return FloatArray(n) { rnd.nextFloat() } // failure frame
        val s0 = 0.5 + rnd.nextDouble() * 2.5; val t0 = rnd.nextDouble() * 0.1 * s0
        val gx = 5; val gy = 4; val grid = DoubleArray(gx * gy) { rnd.nextGaussian() * 0.03 }
        val raw = FloatArray(n)
        for (i in 0 until n) {
            val dd = if (r.z[i].isNaN()) 8f else if (r.kind[i] == SurfKind.GLASS) 7f else r.z[i]
            val x = (i % cam.w) / (cam.w - 1.0) * (gx - 1); val y = (i / cam.w) / (cam.h - 1.0) * (gy - 1)
            val x0 = min(x.toInt(), gx - 2); val y0 = min(y.toInt(), gy - 2); val ax = x - x0; val ay = y - y0
            val lf = grid[y0 * gx + x0] * (1 - ax) * (1 - ay) + grid[y0 * gx + x0 + 1] * ax * (1 - ay) + grid[(y0 + 1) * gx + x0] * (1 - ax) * ay + grid[(y0 + 1) * gx + x0 + 1] * ax * ay
            raw[i] = ((((1.0 / dd) - t0) / s0) * (1 + lf + 0.01 * rnd.nextGaussian())).toFloat()
        }
        // 3x3 blur = soft depth edges
        val out = FloatArray(n)
        for (y in 0 until cam.h) for (x in 0 until cam.w) { var s = 0f; var c = 0
            for (dy in -1..1) for (dx in -1..1) { val xx = x + dx; val yy = y + dy; if (xx in 0 until cam.w && yy in 0 until cam.h) { s += raw[yy * cam.w + xx]; c++ } }
            out[y * cam.w + x] = s / c }
        return out
    }
}

object Trajectory {
    /** Walk the room: stand in front of each wall (3 positions per wall), sweep yaw, tilt to ceiling/floor, return to start. */
    fun plan(house: House, rnd: Random): List<PoseState> {
        val poly = house.poly; val n = poly.size
        val stops = ArrayList<Vec2>(); val faces = ArrayList<Double>()
        fun blocked(p: Vec2) = house.objects.any { o -> val e = Vec2(cos(o.yaw), sin(o.yaw)); val r = p - Vec2(o.center.x, o.center.z)
            abs(r.dot(e)) < o.w / 2 + 0.3 && abs(r.dot(e.perp())) < o.d / 2 + 0.3 }
        for (e in 0 until n) {
            val a = poly[e]; val b = poly[(e + 1) % n]; val dir = (b - a).norm(); val nrm = dir.perp(); val L = a.dist(b)
            for (f in doubleArrayOf(0.2, 0.5, 0.8)) {
                var p: Vec2? = null
                for (off in doubleArrayOf(1.4, 1.0, 0.7)) { val q = a + dir * (L * f) + nrm * off
                    if (Geom.pointInPolygon(q, poly) && !blocked(q)) { p = q; break } }
                if (p != null) { stops.add(p); faces.add(atan2(-nrm.z, -nrm.x)) }
            }
        }
        val out = ArrayList<PoseState>()
        val hgt = 1.3 + rnd.nextDouble() * 0.2
        fun at(p: Vec2, yaw: Double, pitch: Double) = out.add(PoseState(Vec3(p.x, hgt, p.z), yaw, pitch))
        val order = stops + stops.first(); val face = faces + faces.first()
        for (i in order.indices) {
            val p = order[i]
            if (i > 0) { val q = order[i - 1]; val head = atan2(p.z - q.z, p.x - q.x); for (k in 1..4) at(q + (p - q) * (k / 5.0), head, 0.0) }
            if (i == order.lastIndex) { at(p, face[i], 0.0); break }
            for (dyaw in doubleArrayOf(-50.0, -25.0, 0.0, 25.0, 50.0)) at(p, face[i] + Math.toRadians(dyaw), Math.toRadians(rnd.nextDouble() * 6 - 3))
            at(p, face[i], Math.toRadians(35.0)); at(p, face[i], Math.toRadians(-35.0))
            // turn around and look across the room (guided scans ask for this): furniture + far walls
            for (dyaw in doubleArrayOf(-45.0, 0.0, 45.0)) at(p, face[i] + PI + Math.toRadians(dyaw), Math.toRadians(-12.0))
            at(p, face[i] + PI, Math.toRadians(-35.0))
        }
        return out
    }

    /** VIO-style drift: random-walk position/yaw error growing with travelled distance. Returns estimated poses. */
    fun drift(truth: List<PoseState>, rnd: Random, posSigmaPerSqrtM: Double, yawSigmaDegPerSqrtM: Double): List<PoseState> {
        var ex = 0.0; var ey = 0.0; var ez = 0.0; var eyaw = 0.0
        val out = ArrayList<PoseState>()
        for (i in truth.indices) {
            if (i > 0) { val ds = truth[i].pos.let { (it - truth[i - 1].pos).len() } + 0.15 * abs(truth[i].yaw - truth[i - 1].yaw)
                val s = sqrt(ds)
                ex += rnd.nextGaussian() * posSigmaPerSqrtM * s; ey += rnd.nextGaussian() * posSigmaPerSqrtM * 0.3 * s; ez += rnd.nextGaussian() * posSigmaPerSqrtM * s
                eyaw += Math.toRadians(rnd.nextGaussian() * yawSigmaDegPerSqrtM * s) }
            val t = truth[i]; out.add(PoseState(Vec3(t.pos.x + ex, t.pos.y + ey, t.pos.z + ez), t.yaw + eyaw, t.pitch))
        }
        return out
    }
}
