package com.roommapper.core

import kotlin.math.abs
import kotlin.math.sqrt

/** Backprojects ARCore depth images into the world frame and fuses them into a [PointAccumulator]. */
object DepthFusion {
    /**
     * @param depth DEPTH16 samples (unsigned millimetres; ARCore's depth image uses all 16 bits), row-major with [rowStride] shorts per row.
     * @param conf optional 8-bit confidence (255 = best) with [confStride] bytes per row; null = accept all.
     * @param fx,fy,cx,cy intrinsics already scaled to the depth image resolution (x right, y down).
     * @param pose column-major 4x4 camera-to-world matrix (ARCore Camera.pose: x right, y up, -z forward).
     * @return number of points added.
     */
    fun integrate(
        acc: PointAccumulator, depth: ShortArray, w: Int, h: Int, rowStride: Int,
        conf: ByteArray?, confStride: Int,
        fx: Float, fy: Float, cx: Float, cy: Float, pose: FloatArray,
        minConf: Int = 100, minDepth: Float = 0.25f, maxDepth: Float = 5.0f, maxSamples: Int = 25000,
    ): Int {
        val step = maxOf(1, sqrt((w * h).toDouble() / maxSamples).toInt())
        var n = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val d = (depth[y * rowStride + x].toInt() and 0xFFFF) * 0.001f
                if (d in minDepth..maxDepth && (conf == null || (conf[y * confStride + x].toInt() and 0xFF) >= minConf)) {
                    val xc = (x - cx) * d / fx; val yc = -(y - cy) * d / fy; val zc = -d
                    val wx = pose[0] * xc + pose[4] * yc + pose[8] * zc + pose[12]
                    val wy = pose[1] * xc + pose[5] * yc + pose[9] * zc + pose[13]
                    val wz = pose[2] * xc + pose[6] * yc + pose[10] * zc + pose[14]
                    // weight falls with range (depth noise grows ~quadratically)
                    acc.add(wx.toDouble(), wy.toDouble(), wz.toDouble(), if (d < 3f) 1f else 0.7f)
                    n++
                }
                x += step
            }
            y += step
        }
        return n
    }

    /** Median valid depth (m) of the central ninth of the image; NaN if no valid samples. */
    fun centerDepth(depth: ShortArray, w: Int, h: Int, rowStride: Int, conf: ByteArray?, confStride: Int, minConf: Int = 100): Double {
        val v = ArrayList<Float>()
        for (y in h / 3 until 2 * h / 3 step 2) for (x in w / 3 until 2 * w / 3 step 2) {
            val d = (depth[y * rowStride + x].toInt() and 0xFFFF) * 0.001f
            if (d > 0.1f && (conf == null || (conf[y * confStride + x].toInt() and 0xFF) >= minConf)) v.add(d)
        }
        if (v.isEmpty()) return Double.NaN
        v.sort(); return v[v.size / 2].toDouble()
    }

    /** Depth (m) at a depth-image pixel using the median of a small window; NaN if invalid. */
    fun sample(depth: ShortArray, w: Int, h: Int, rowStride: Int, px: Int, py: Int, radius: Int = 2): Double {
        val v = ArrayList<Float>()
        for (y in (py - radius).coerceAtLeast(0)..(py + radius).coerceAtMost(h - 1)) for (x in (px - radius).coerceAtLeast(0)..(px + radius).coerceAtMost(w - 1)) {
            val d = (depth[y * rowStride + x].toInt() and 0xFFFF) * 0.001f
            if (d > 0.1f) v.add(d)
        }
        if (v.isEmpty()) return Double.NaN
        v.sort(); return v[v.size / 2].toDouble()
    }

    /** Unproject one depth pixel to world coordinates. */
    fun unproject(px: Float, py: Float, d: Float, fx: Float, fy: Float, cx: Float, cy: Float, pose: FloatArray): Vec3 {
        val xc = (px - cx) * d / fx; val yc = -(py - cy) * d / fy; val zc = -d
        return Vec3(
            (pose[0] * xc + pose[4] * yc + pose[8] * zc + pose[12]).toDouble(),
            (pose[1] * xc + pose[5] * yc + pose[9] * zc + pose[13]).toDouble(),
            (pose[2] * xc + pose[6] * yc + pose[10] * zc + pose[14]).toDouble())
    }

    /** World-space ray (origin, unit direction) through a depth-image pixel. */
    fun ray(px: Float, py: Float, fx: Float, fy: Float, cx: Float, cy: Float, pose: FloatArray): Pair<Vec3, Vec3> {
        val o = Vec3(pose[12].toDouble(), pose[13].toDouble(), pose[14].toDouble())
        val p = unproject(px, py, 1f, fx, fy, cx, cy, pose)
        return o to (p - o).norm()
    }

    /**
     * Integrate a dense metric depth map (metres, NaN = none); only pixels with [mask] set (or all if null).
     * Used for network-filled pixels, typically with a lower [weight] than raw ARCore depth.
     */
    fun integrateMetres(
        acc: PointAccumulator, depth: FloatArray, mask: BooleanArray?, w: Int, h: Int,
        fx: Float, fy: Float, cx: Float, cy: Float, pose: FloatArray, weight: Float = 0.6f,
    ): Int {
        var n = 0
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (mask != null && !mask[i]) continue
            val d = depth[i]; if (d.isNaN()) continue
            val xc = (x - cx) * d / fx; val yc = -(y - cy) * d / fy; val zc = -d
            acc.add((pose[0] * xc + pose[4] * yc + pose[8] * zc + pose[12]).toDouble(), (pose[1] * xc + pose[5] * yc + pose[9] * zc + pose[13]).toDouble(),
                (pose[2] * xc + pose[6] * yc + pose[10] * zc + pose[14]).toDouble(), weight)
            n++
        }
        return n
    }
}
