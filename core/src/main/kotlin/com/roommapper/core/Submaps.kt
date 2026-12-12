package com.roommapper.core

/** Column-major 4x4 rigid-transform helpers (OpenGL / ARCore convention). */
object Mat4 {
    fun identity() = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f }

    fun mul(a: FloatArray, b: FloatArray): FloatArray {
        val r = FloatArray(16)
        for (c in 0..3) for (rw in 0..3) { var s = 0f; for (k in 0..3) s += a[k * 4 + rw] * b[c * 4 + k]; r[c * 4 + rw] = s }
        return r
    }

    /** Inverse of a rotation+translation matrix. */
    fun invertRigid(m: FloatArray): FloatArray {
        val r = identity()
        for (i in 0..2) for (j in 0..2) r[j * 4 + i] = m[i * 4 + j] // transpose rotation
        for (i in 0..2) r[12 + i] = -(r[i] * m[12] + r[4 + i] * m[13] + r[8 + i] * m[14])
        return r
    }

    fun apply(m: FloatArray, x: Float, y: Float, z: Float) = floatArrayOf(
        m[0] * x + m[4] * y + m[8] * z + m[12], m[1] * x + m[5] * y + m[9] * z + m[13], m[2] * x + m[6] * y + m[10] * z + m[14])
}

/**
 * Drift-robust map: depth is fused in the local frame of ARCore anchors ("submaps"). When ARCore corrects its
 * world estimate (loop closure), anchors move; [merged] re-projects every submap with the anchors' current poses,
 * so earlier geometry follows the correction instead of ghosting.
 */
class SubmapStore(private val voxel: Double = 0.04) {
    private class Sub(var pose: FloatArray) { val acc = PointAccumulator(0.04) }
    private val subs = LinkedHashMap<Int, Sub>()

    /** Local-frame accumulator of submap [id] (created with [anchorPose] if new). */
    @Synchronized fun accumulatorFor(id: Int, anchorPose: FloatArray): PointAccumulator =
        subs.getOrPut(id) { Sub(anchorPose.copyOf()) }.acc

    @Synchronized fun updatePoses(poses: Map<Int, FloatArray>) { for ((id, p) in poses) subs[id]?.pose = p.copyOf() }
    @Synchronized fun poseOf(id: Int): FloatArray? = subs[id]?.pose?.copyOf()
    @Synchronized fun clear() = subs.clear()
    @get:Synchronized val count: Int get() = subs.values.sumOf { it.acc.count }
    @get:Synchronized val totalAdded: Long get() = subs.values.sumOf { it.acc.totalAdded }

    fun merged(minWeight: Float = 2f): PointSet {
        val snap = synchronized(this) { subs.values.map { it.pose.copyOf() to it.acc } }
        val out = PointAccumulator(voxel)
        for ((pose, acc) in snap) {
            val ps = acc.snapshot(1f)
            for (i in 0 until ps.size) { val w = Mat4.apply(pose, ps.x[i], ps.y[i], ps.z[i]); out.add(w[0].toDouble(), w[1].toDouble(), w[2].toDouble(), ps.w[i]) }
        }
        return out.snapshot(minWeight)
    }
}
