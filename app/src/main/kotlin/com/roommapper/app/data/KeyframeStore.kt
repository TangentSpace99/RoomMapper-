package com.roommapper.app.data

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** A recorded camera frame (upright JPEG) with the depth image, intrinsics and pose needed to lift 2D detections into 3D. */
class Keyframe(
    val roomIndex: Int, val jpeg: ByteArray, val rotation: Int, val srcW: Int, val srcH: Int,
    val depth: ShortArray, val dw: Int, val dh: Int, val rowStride: Int,
    val fx: Float, val fy: Float, val cx: Float, val cy: Float, val pose: FloatArray,
    val anchorId: Int = -1, val localPose: FloatArray? = null, val sub: Int = 1,
) {
    fun withWorldPose(p: FloatArray) = Keyframe(roomIndex, jpeg, rotation, srcW, srcH, depth, dw, dh, rowStride, fx, fy, cx, cy, p, anchorId, localPose, sub)
}

class KeyframeStore(context: Context) {
    private val root = File(context.filesDir, "scans")
    private fun dir(id: String) = File(root, "$id.kf")

    fun save(id: String, frames: List<Keyframe>) {
        val d = dir(id).apply { deleteRecursively(); mkdirs() }
        frames.forEachIndexed { i, k ->
            File(d, "$i.jpg").writeBytes(k.jpeg)
            DataOutputStream(File(d, "$i.bin").outputStream().buffered()).use { o ->
                o.writeInt(k.roomIndex); o.writeInt(k.sub); o.writeInt(k.rotation); o.writeInt(k.srcW); o.writeInt(k.srcH)
                o.writeInt(k.dw); o.writeInt(k.dh); o.writeInt(k.rowStride)
                o.writeFloat(k.fx); o.writeFloat(k.fy); o.writeFloat(k.cx); o.writeFloat(k.cy)
                k.pose.forEach { o.writeFloat(it) }
                k.depth.forEach { o.writeShort(it.toInt()) }
            }
        }
    }

    fun count(id: String) = dir(id).listFiles { f -> f.extension == "bin" }?.size ?: 0
    fun delete(id: String) { dir(id).deleteRecursively() }

    fun load(id: String): List<Keyframe> {
        val d = dir(id)
        return (0 until count(id)).mapNotNull { i ->
            try {
                DataInputStream(File(d, "$i.bin").inputStream().buffered()).use { s ->
                    val room = s.readInt(); val sub = s.readInt(); val rot = s.readInt(); val sw = s.readInt(); val sh = s.readInt()
                    val dw = s.readInt(); val dh = s.readInt(); val rs = s.readInt()
                    val fx = s.readFloat(); val fy = s.readFloat(); val cx = s.readFloat(); val cy = s.readFloat()
                    val pose = FloatArray(16) { s.readFloat() }
                    val depth = ShortArray(dh * rs) { s.readShort() }
                    Keyframe(room, File(d, "$i.jpg").readBytes(), rot, sw, sh, depth, dw, dh, rs, fx, fy, cx, cy, pose, -1, null, sub)
                }
            } catch (t: Throwable) { null }
        }
    }
}
