package com.roommapper.core

import kotlin.math.floor

/** Immutable snapshot of voxel centroids. [w] = accumulated confidence weight (number of observations). */
class PointSet(val x: FloatArray, val y: FloatArray, val z: FloatArray, val w: FloatArray) {
    val size get() = x.size
}

/**
 * Voxel-hash point fusion with primitive open addressing (thread-safe).
 * World frame must be gravity-aligned with +Y up (ARCore world frame is).
 */
class PointAccumulator(val voxel: Double = 0.04) {
    private var cap = 1 shl 16
    private var keys = LongArray(cap) { EMPTY }
    private var sx = FloatArray(cap); private var sy = FloatArray(cap); private var sz = FloatArray(cap)
    private var sw = FloatArray(cap)
    var count = 0; private set
    var totalAdded = 0L; private set
    private val inv = 1.0 / voxel

    @Synchronized
    fun add(px: Double, py: Double, pz: Double, weight: Float = 1f) {
        if (!(px.isFinite() && py.isFinite() && pz.isFinite()) || weight <= 0f) return
        val ix = floor(px * inv).toLong(); val iy = floor(py * inv).toLong(); val iz = floor(pz * inv).toLong()
        if (ix !in -LIM until LIM || iy !in -LIM until LIM || iz !in -LIM until LIM) return
        val key = ((ix + LIM) shl 42) or ((iy + LIM) shl 21) or (iz + LIM)
        if ((count + 1) * 10 > cap * 7) grow()
        val slot = find(key)
        if (keys[slot] == EMPTY) { keys[slot] = key; count++ }
        sx[slot] += (px * weight).toFloat(); sy[slot] += (py * weight).toFloat(); sz[slot] += (pz * weight).toFloat()
        sw[slot] += weight
        totalAdded++
    }

    private fun find(key: Long): Int {
        var h = (key * -0x61c8864680b583ebL ushr 20).toInt() and (cap - 1)
        while (keys[h] != EMPTY && keys[h] != key) h = (h + 1) and (cap - 1)
        return h
    }

    private fun grow() {
        val ok = keys; val ox = sx; val oy = sy; val oz = sz; val ow = sw; val oc = cap
        cap = oc * 2
        keys = LongArray(cap) { EMPTY }; sx = FloatArray(cap); sy = FloatArray(cap); sz = FloatArray(cap); sw = FloatArray(cap)
        for (i in 0 until oc) if (ok[i] != EMPTY) {
            val s = find(ok[i]); keys[s] = ok[i]; sx[s] = ox[i]; sy[s] = oy[i]; sz[s] = oz[i]; sw[s] = ow[i]
        }
    }

    @Synchronized
    fun clear() {
        java.util.Arrays.fill(keys, EMPTY); java.util.Arrays.fill(sx, 0f); java.util.Arrays.fill(sy, 0f)
        java.util.Arrays.fill(sz, 0f); java.util.Arrays.fill(sw, 0f); count = 0; totalAdded = 0
    }

    /** Voxel centroids with weight >= [minWeight]. */
    @Synchronized
    fun snapshot(minWeight: Float = 1f): PointSet {
        var n = 0
        for (i in 0 until cap) if (keys[i] != EMPTY && sw[i] >= minWeight) n++
        val x = FloatArray(n); val y = FloatArray(n); val z = FloatArray(n); val w = FloatArray(n)
        var k = 0
        for (i in 0 until cap) if (keys[i] != EMPTY && sw[i] >= minWeight) {
            x[k] = sx[i] / sw[i]; y[k] = sy[i] / sw[i]; z[k] = sz[i] / sw[i]; w[k] = sw[i]; k++
        }
        return PointSet(x, y, z, w)
    }

    private companion object { const val EMPTY = Long.MIN_VALUE; const val LIM = 1L shl 20 }
}
