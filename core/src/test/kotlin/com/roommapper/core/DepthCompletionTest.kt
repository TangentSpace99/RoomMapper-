package com.roommapper.core

import java.util.Random
import kotlin.math.*
import kotlin.test.*

class DepthCompletionTest {
    private val w = 160; private val h = 90; private val fx = 140f; private val fy = 140f; private val cx = 80f; private val cy = 45f

    /** Camera 1.2 m high; floor below the horizon; wall 5 m away on the left half, 2.5 m on the right half. */
    private fun truth(): FloatArray = FloatArray(w * h) { i ->
        val x = i % w; val y = i / w; val dv = y - cy
        val wall = if (x < 80) 5f else 2.5f
        if (dv > 3f) min(wall, 1.2f * fy / dv) else wall
    }

    private fun scene(arValidFrac: Double, hole: IntRange?, s0: Double = 1.8, t0: Double = 0.07, arNoise: Double = 0.015, seed: Long = 1): Triple<ShortArray, FloatArray, FloatArray> {
        val rnd = Random(seed); val d = truth()
        val ar = ShortArray(w * h); val rel = FloatArray(w * h)
        for (i in 0 until w * h) {
            // network: affine in inverse depth (unknown to the algorithm) + 1% noise
            rel[i] = (((1.0 / d[i]) - t0) / s0 * (1 + 0.01 * rnd.nextGaussian())).toFloat()
            val x = i % w; val y = i / w
            val inHole = hole != null && x in hole && y in 20..45
            if (!inHole && rnd.nextDouble() < arValidFrac) ar[i] = (d[i] * (1 + arNoise * rnd.nextGaussian()) * 1000).toInt().toShort()
        }
        return Triple(ar, rel, d)
    }

    @Test fun recoversAffineAndFillsBlankRegion() {
        val (ar, rel, d) = scene(0.35, hole = 50..74)
        val r = DepthCompletion.complete(ar, w, null, 0, rel, w, h)
        assertNotNull(r)
        assertEquals(1.8, r.scale, 0.08); assertEquals(0.07, r.shift, 0.02)
        assertTrue(r.inlierRatio > 0.9, "inliers ${r.inlierRatio}")
        var cnt = 0; var maxErr = 0.0
        for (y in 20..45) for (x in 50..74) { val i = y * w + x
            if (r.filled[i]) { cnt++; maxErr = max(maxErr, abs(r.depth[i] - d[i]) / d[i].toDouble()) } }
        assertTrue(cnt > 300, "filled pixels in the hole: $cnt")
        assertTrue(maxErr < 0.05, "max rel error $maxErr")
        // ARCore pixels are kept verbatim
        val i0 = (0 until w * h).first { ar[it].toInt() != 0 }
        assertEquals(ar[i0] * 0.001f, r.depth[i0], 1e-6f); assertFalse(r.filled[i0])
    }

    @Test fun doesNotInventFarFromRealDepth() {
        val (_, rel, d) = scene(0.0, hole = null)
        // ARCore valid only in the left 50 columns -> pixels far from them must stay empty
        val ar = ShortArray(w * h) { i -> if (i % w < 50) (d[i] * 1000).toInt().toShort() else 0 }
        val r = DepthCompletion.complete(ar, w, null, 0, rel, w, h)
        assertNotNull(r)
        assertTrue(r.depth[(h - 2) * w + (w - 2)].isNaN(), "far corner must not be filled")
        assertTrue(!r.depth[(h - 2) * w + 55].isNaN() && r.filled[(h - 2) * w + 55], "pixels within reach are filled")
    }

    @Test fun rejectsBadPolarityAndTooFewPixelsAndGarbage() {
        val (ar, rel, _) = scene(0.35, null)
        assertNull(DepthCompletion.complete(ar, w, null, 0, FloatArray(w * h) { -rel[it] }, w, h), "inverted network")
        val sparse = ShortArray(w * h).also { for (i in 0 until 100) it[i * 7] = 3000 }
        assertNull(DepthCompletion.complete(sparse, w, null, 0, rel, w, h), "too few ARCore pixels")
        val rnd = Random(9)
        assertNull(DepthCompletion.complete(ar, w, null, 0, FloatArray(w * h) { rnd.nextFloat() }, w, h), "uncorrelated network output")
    }

    @Test fun lowConfidenceArcoreIgnored() {
        val (ar, rel, _) = scene(0.5, null)
        val conf = ByteArray(w * h) { 10 }
        assertNull(DepthCompletion.complete(ar, w, conf, w, rel, w, h))
    }

    @Test fun filledPixelsIntegrateIntoWorld() {
        val (ar, rel, _) = scene(0.35, hole = 50..74)
        val r = DepthCompletion.complete(ar, w, null, 0, rel, w, h)!!
        val acc = PointAccumulator(0.04)
        val n = DepthFusion.integrateMetres(acc, r.depth, r.filled, w, h, fx, fy, cx, cy, Mat4.identity().also { it[13] = 1.5f })
        assertEquals(r.filled.count { it }, n)
        val ps = acc.snapshot(0.1f)
        assertTrue(ps.z.all { it < -2.3f && it > -5.3f }, "filled points lie on the scene surfaces")
        assertTrue(ps.size > 100) // hole region lies above the horizon -> wall
    }
}
