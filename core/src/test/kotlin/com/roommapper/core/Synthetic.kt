package com.roommapper.core

import java.util.Random
import kotlin.math.*

/** Samples surface points like a depth sensor would (noise + incomplete coverage) in a rotated/translated world frame. */
class SyntheticScene(val yawDeg: Double = 0.0, val offset: Vec3 = Vec3(0.0, 0.0, 0.0), val noise: Double = 0.008, seed: Long = 1) {
    val rnd = Random(seed)
    val acc = PointAccumulator(0.04)
    private val yaw = Math.toRadians(yawDeg)
    val step = 0.025

    fun add(x: Double, y: Double, z: Double, repeat: Int = 2) {
        val r = rot(Vec2(x, z), yaw)
        repeat(repeat) {
            acc.add(r.x + offset.x + rnd.nextGaussian() * noise, y + offset.y + rnd.nextGaussian() * noise, r.z + offset.z + rnd.nextGaussian() * noise)
        }
    }

    fun world(x: Double, z: Double): Vec2 { val r = rot(Vec2(x, z), yaw); return Vec2(r.x + offset.x, r.z + offset.z) }

    /** Planar patch: origin + a*u + b*v, u in [0,la], v in [0,lb]; skip(u,v) removes samples. */
    fun patch(o: Vec3, a: Vec3, la: Double, b: Vec3, lb: Double, skip: (Double, Double) -> Boolean = { _, _ -> false }) {
        var u = 0.0
        while (u <= la) { var v = 0.0
            while (v <= lb) { if (!skip(u, v)) { val p = o + a * u + b * v; add(p.x, p.y, p.z) }; v += step }
            u += step }
    }

    fun box(cx: Double, cz: Double, w: Double, d: Double, y0: Double, y1: Double, solid: Boolean = true) {
        val X = Vec3(1.0, 0.0, 0.0); val Y = Vec3(0.0, 1.0, 0.0); val Z = Vec3(0.0, 0.0, 1.0)
        val x0 = cx - w / 2; val z0 = cz - d / 2
        patch(Vec3(x0, y1, z0), X, w, Z, d) // top
        if (solid) {
            patch(Vec3(x0, y0, z0), X, w, Y, y1 - y0); patch(Vec3(x0, y0, z0 + d), X, w, Y, y1 - y0)
            patch(Vec3(x0, y0, z0), Z, d, Y, y1 - y0); patch(Vec3(x0 + w, y0, z0), Z, d, Y, y1 - y0)
        } else for ((lx, lz) in listOf(0.0 to 0.0, w - 0.05 to 0.0, 0.0 to d - 0.05, w - 0.05 to d - 0.05))
            patch(Vec3(x0 + lx, y0, z0 + lz), Y, y1 - y0, X, 0.05)
    }
}

/** Rectangular room [0,W]x[0,D] with floor at y=0, ceiling at H, one door on wall z=0 and a window on wall x=W. */
fun rectRoom(s: SyntheticScene, W: Double, D: Double, H: Double, doorU: Double = 1.5, withCorridor: Boolean = true) {
    val X = Vec3(1.0, 0.0, 0.0); val Y = Vec3(0.0, 1.0, 0.0); val Z = Vec3(0.0, 0.0, 1.0)
    s.patch(Vec3(0.0, 0.0, 0.0), X, W, Z, D)                                    // floor
    s.patch(Vec3(0.0, H, 0.0), X, W, Z, D, skip = { u, v -> (u * 7 + v * 3).toInt() % 3 != 0 }) // sparse ceiling
    // wall z=0 with door [doorU, doorU+0.9] x [0, 2.04]
    s.patch(Vec3(0.0, 0.0, 0.0), X, W, Y, H, skip = { u, v -> u in doorU..doorU + 0.9 && v < 2.04 })
    s.patch(Vec3(0.0, 0.0, D), X, W, Y, H)                                      // wall z=D
    s.patch(Vec3(0.0, 0.0, 0.0), Z, D, Y, H)                                    // wall x=0
    // wall x=W with window z in [1.2, 2.4], y in [0.9, 2.1]
    s.patch(Vec3(W, 0.0, 0.0), Z, D, Y, H, skip = { u, v -> u in 1.2..2.4 && v in 0.9..2.1 })
    if (withCorridor) { // what you see through the door: far wall of a corridor 2m behind
        s.patch(Vec3(doorU - 0.3, 0.0, -2.0), X, 1.5, Y, 2.4)
        s.patch(Vec3(doorU - 0.3, 0.0, -2.0), X, 1.5, Z, 2.0)
    }
}
