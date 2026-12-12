package com.roommapper.app.ml

import com.roommapper.app.ar.ImageUtil
import com.roommapper.app.data.Keyframe
import com.roommapper.core.*

/**
 * Post-scan AI pass: label the recorded keyframes with a vision model, lift each detection into the room
 * (openings via view-ray/wall intersection, objects via depth), fuse over views, and refine the parametric room.
 */
class PostProcessor(private val client: AiClient) {
    fun refine(
        structure: CapturedStructure, frames: List<Keyframe>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): CapturedStructure {
        val rooms = structure.rooms.toMutableList()
        val byRoom = frames.groupBy { it.roomIndex }
        var done = 0
        for ((ri, list) in byRoom) {
            if (ri !in rooms.indices) { done += list.size; continue }
            val room = rooms[ri]
            val obs = ArrayList<OpeningObs>(); val sem = SemanticMap()
            for (k in list) {
                val dets = client.detect(k.jpeg)
                val bw = (if (k.rotation == 90 || k.rotation == 270) k.srcH else k.srcW) / k.sub
                val bh = (if (k.rotation == 90 || k.rotation == 270) k.srcW else k.srcH) / k.sub
                for (d in dets) {
                    val kind = AiVision.OPENING_LABELS[d.label]
                    if (kind != null) {
                        fun ray(fx: Double, fy: Double): Ray {
                            val (sx, sy) = ImageUtil.toSourceImage((fx * bw).toFloat(), (fy * bh).toFloat(), k.rotation, k.srcW, k.srcH, k.sub)
                            val dx = sx * k.dw / k.srcW; val dy = sy * k.dh / k.srcH
                            val (o, dir) = DepthFusion.ray(dx, dy, k.fx, k.fy, k.cx, k.cy, k.pose)
                            return Ray(o, dir)
                        }
                        val cx = (d.x0 + d.x1) / 2; val cy = (d.y0 + d.y1) / 2
                        val rays = BoxRays(ray(cx, cy), ray(d.x0, cy), ray(d.x1, cy), ray(cx, d.y0), ray(cx, d.y1))
                        SemanticRefiner.observeOpening(room, kind, rays, d.score)?.let { obs.add(it) }
                    } else {
                        val cat = SemanticMap.fromAiLabel(d.label) ?: continue
                        val (sx, sy) = ImageUtil.toSourceImage((((d.x0 + d.x1) / 2) * bw).toFloat(), (((d.y0 + d.y1) / 2) * bh).toFloat(), k.rotation, k.srcW, k.srcH, k.sub)
                        val dx = (sx * k.dw / k.srcW).toInt().coerceIn(0, k.dw - 1); val dy = (sy * k.dh / k.srcH).toInt().coerceIn(0, k.dh - 1)
                        val depth = DepthFusion.sample(k.depth, k.dw, k.dh, k.rowStride, dx, dy, 3)
                        if (depth.isNaN() || depth > 7.0) continue
                        sem.add(Detection3D(cat, DepthFusion.unproject(dx.toFloat(), dy.toFloat(), depth.toFloat(), k.fx, k.fy, k.cx, k.cy, k.pose), d.score.toFloat()))
                    }
                }
                onProgress(++done, frames.size)
            }
            val tracks = sem.confirmed(1).filter { it.hits >= 2 || it.score >= 0.85 }
            rooms[ri] = SemanticRefiner.refine(room, obs, tracks)
        }
        return structure.copy(rooms = rooms)
    }
}
