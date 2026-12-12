package com.roommapper.core

import kotlinx.serialization.json.*
import kotlin.math.*

/** One AI-detected opening lifted onto a wall: bounds in wall coordinates (u along wall, v above floor). */
data class OpeningObs(val kind: OpeningKind, val wallIndex: Int, val u0: Double, val u1: Double, val v0: Double, val v1: Double, val score: Double)

/** A world-space ray (origin + unit direction). */
data class Ray(val o: Vec3, val d: Vec3)

/** Rays through the centre and the four edge midpoints of a 2D detection box. */
data class BoxRays(val center: Ray, val left: Ray, val right: Ray, val top: Ray, val bottom: Ray)

/**
 * Post-scan refinement with semantic observations (from an AI model run on recorded keyframes).
 * Openings are lifted by intersecting viewing rays with the reconstructed wall planes (independent of depth quality,
 * which matters for glass and closed doors); objects are fused via [SemanticMap] tracks.
 */
object SemanticRefiner {
    data class Hit(val wall: Int, val u: Double, val v: Double, val t: Double)

    fun rayToWall(room: CapturedRoom, r: Ray, preferWall: Int? = null): Hit? {
        var best: Hit? = null
        for ((i, w) in room.walls.withIndex()) {
            if (preferWall != null && i != preferWall) continue
            val n = Vec3(w.normal.x, 0.0, w.normal.z); val d = Vec3(w.dir.x, 0.0, w.dir.z)
            val den = r.d.dot(n); if (abs(den) < 1e-4) continue
            val t = (Vec3(w.start.x, 0.0, w.start.z) - Vec3(r.o.x, 0.0, r.o.z)).dot(n) / den
            if (t <= 0.1 || t > 30) continue
            val hit = r.o + r.d * t
            val u = (hit - Vec3(w.start.x, hit.y, w.start.z)).dot(d); val v = hit.y - room.floorY
            if (u < -0.2 || u > w.length + 0.2 || v < -0.2 || v > w.height + 0.2) continue
            if (best == null || t < best.t) best = Hit(i, u, v, t)
        }
        return best
    }

    fun observeOpening(room: CapturedRoom, kind: OpeningKind, rays: BoxRays, score: Double): OpeningObs? {
        val c = rayToWall(room, rays.center) ?: return null
        val l = rayToWall(room, rays.left, c.wall); val r = rayToWall(room, rays.right, c.wall)
        val t = rayToWall(room, rays.top, c.wall); val b = rayToWall(room, rays.bottom, c.wall)
        val (dw, dh) = if (kind == OpeningKind.WINDOW) 1.2 to 1.2 else 0.9 to 2.04
        var u0 = if (l != null && r != null) min(l.u, r.u) else c.u - dw / 2
        var u1 = if (l != null && r != null) max(l.u, r.u) else c.u + dw / 2
        var v0 = if (t != null && b != null) min(t.v, b.v) else c.v - dh / 2
        var v1 = if (t != null && b != null) max(t.v, b.v) else c.v + dh / 2
        val wall = room.walls[c.wall]
        u0 = u0.coerceIn(0.0, wall.length); u1 = u1.coerceIn(0.0, wall.length)
        v0 = v0.coerceIn(0.0, wall.height); v1 = v1.coerceIn(0.0, wall.height)
        if (kind != OpeningKind.WINDOW && v0 < 0.35) v0 = 0.0 // doors reach the floor
        if (u1 - u0 < 0.25 || v1 - v0 < 0.25) return null
        return OpeningObs(kind, c.wall, u0, u1, v0, v1, score)
    }

    /**
     * Merge observations into [room]. Openings need [minViews] agreeing views (or a single view with score >= [strongScore]).
     * [tracks] are fused 3D object detections.
     */
    fun refine(room: CapturedRoom, obs: List<OpeningObs>, tracks: List<SemanticMap.Track> = emptyList(), minViews: Int = 2, strongScore: Double = 0.85): CapturedRoom {
        val walls = room.walls.toMutableList()
        // --- openings: cluster per wall/kind by u overlap
        for ((wi, group) in obs.groupBy { it.wallIndex }) {
            var wall = walls[wi]
            val clusters = ArrayList<MutableList<OpeningObs>>()
            for (o in group.sortedBy { it.u0 }) {
                val c = clusters.firstOrNull { cl -> cl.first().kind == o.kind && iou(cl.map { it.u0 }.average(), cl.map { it.u1 }.average(), o.u0, o.u1) > 0.3 }
                if (c != null) c.add(o) else clusters.add(mutableListOf(o))
            }
            val ops = wall.openings.toMutableList()
            for (cl in clusters) {
                if (cl.size < minViews && cl.maxOf { it.score } < strongScore) continue
                val wsum = cl.sumOf { it.score }
                fun avg(f: (OpeningObs) -> Double) = cl.sumOf { f(it) * it.score } / wsum
                val u0 = avg { it.u0 }; val u1 = avg { it.u1 }; val v0 = avg { it.v0 }; val v1 = avg { it.v1 }
                var kind = cl.first().kind
                if (kind == OpeningKind.DOOR && (u1 - u0 > 1.4 || v1 - v0 > 2.6)) kind = OpeningKind.OPENING
                val idx = ops.indexOfFirst { overlap(it.u0, it.u1, u0, u1) >= 0.4 * min(it.width, u1 - u0) }
                if (idx >= 0) {
                    val e = ops[idx]
                    // keep depth-measured bounds, adopt the AI kind and raise confidence
                    ops[idx] = e.copy(kind = if (e.kind == kind) e.kind else kind, confidence = Confidence.HIGH)
                } else ops.add(Opening("", kind, u0, u1, v0, v1, if (cl.size >= minViews) Confidence.HIGH else Confidence.MEDIUM))
            }
            val sorted = ops.sortedBy { it.u0 }.mapIndexed { i, o -> o.copy(id = "${wall.id}-op$i") }
            wall = wall.copy(openings = sorted); walls[wi] = wall
        }
        // --- objects
        val objs = room.objects.toMutableList()
        val taken = HashSet<String>()
        for (t in tracks.sortedByDescending { it.score }) {
            val cat = t.category
            val idx = objs.indexOfFirst { o ->
                o.id !in taken && containsXz(o, t.pos.x, t.pos.z, 0.35) && t.pos.y >= o.center.y - o.height / 2 - 0.4 && t.pos.y <= o.center.y + o.height / 2 + 0.4
            }
            if (idx >= 0) { taken.add(objs[idx].id); objs[idx] = objs[idx].copy(category = cat, confidence = Confidence.HIGH) }
            else if (objs.none { hypot(it.center.x - t.pos.x, it.center.z - t.pos.z) < 0.5 }) {
                val (w, h, d) = SemanticMap.defaultSize(cat)
                val wall = walls.minByOrNull { distToWall(it, t.pos.x, t.pos.z) }
                val yaw = wall?.let { atan2(it.dir.z, it.dir.x) } ?: 0.0
                val cy = if (cat == Category.TELEVISION) t.pos.y else room.floorY + h / 2
                objs.add(RoomObject("obj-ai-${objs.size}", cat, Vec3(t.pos.x, cy, t.pos.z), w, h, d, yaw, Confidence.LOW))
            }
        }
        return room.copy(walls = walls, objects = objs)
    }

    private fun overlap(a0: Double, a1: Double, b0: Double, b1: Double) = max(0.0, min(a1, b1) - max(a0, b0))
    private fun iou(a0: Double, a1: Double, b0: Double, b1: Double): Double { val i = overlap(a0, a1, b0, b1); return i / ((a1 - a0) + (b1 - b0) - i) }
    private fun containsXz(o: RoomObject, x: Double, z: Double, m: Double): Boolean {
        val e = Vec2(cos(o.yaw), sin(o.yaw)); val r = Vec2(x - o.center.x, z - o.center.z)
        return abs(r.dot(e)) <= o.width / 2 + m && abs(r.dot(e.perp())) <= o.depth / 2 + m
    }
    private fun distToWall(w: Wall, x: Double, z: Double): Double {
        val p = Vec2(x, z); val t = ((p - w.start).dot(w.dir)).coerceIn(0.0, w.length); return p.dist(w.at(t))
    }
}

/** Prompt/parse protocol for the vision model used on keyframes after the scan. */
data class AiDet(val label: String, val x0: Double, val y0: Double, val x1: Double, val y1: Double, val score: Double)

object AiVision {
    val OPENING_LABELS = mapOf("door" to OpeningKind.DOOR, "window" to OpeningKind.WINDOW, "doorway" to OpeningKind.OPENING)

    fun prompt(): String = """
You analyse one photo taken inside a room during a 3D room scan. Find these items, including CLOSED doors and windows with curtains/blinds:
door (a door leaf or door frame), doorway (open passage without door), window, washer_dryer, bathtub, stairs, fireplace, stove, dishwasher, refrigerator, oven, sink, toilet, television, sofa, bed, table, chair, storage (wardrobe/shelf/cabinet/dresser).
Return ONLY a JSON array, no prose. Each element: {"label": <one of the labels above>, "box": [x0, y0, x1, y1], "confidence": <0..1>}.
Box coordinates are integers normalised to 0-1000 relative to image width/height (x right, y down) and must tightly enclose the whole visible item (for doors/windows: the full frame). Omit anything you are not reasonably sure about. Return [] if nothing applies.
""".trim()

    fun parse(text: String): List<AiDet> {
        val a = text.indexOf('['); val b = text.lastIndexOf(']')
        if (a < 0 || b <= a) return emptyList()
        val arr = try { Json.parseToJsonElement(text.substring(a, b + 1)).jsonArray } catch (t: Throwable) { return emptyList() }
        return arr.mapNotNull { e ->
            try {
                val o = e.jsonObject
                val box = o["box"]!!.jsonArray.map { it.jsonPrimitive.double / 1000.0 }
                if (box.size != 4 || box[2] <= box[0] || box[3] <= box[1]) return@mapNotNull null
                AiDet(o["label"]!!.jsonPrimitive.content.lowercase().trim(), box[0].coerceIn(0.0, 1.0), box[1].coerceIn(0.0, 1.0), box[2].coerceIn(0.0, 1.0), box[3].coerceIn(0.0, 1.0),
                    o["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.5)
            } catch (t: Throwable) { null }
        }
    }
}
