package com.roommapper.core

import kotlin.math.*

/** Aligns rooms scanned in separate AR sessions (different world frames) by matching doors/openings. */
object StructureMerger {
    data class Candidate(val yaw: Double, val tx: Double, val tz: Double, val dy: Double, val score: Double, val overlap: Double)

    private fun xf(p: Vec2, yaw: Double, tx: Double, tz: Double): Vec2 { val r = rot(p, yaw); return Vec2(r.x + tx, r.z + tz) }

    fun transform(room: CapturedRoom, c: Candidate): CapturedRoom = transform(room, c.yaw, c.tx, c.tz, c.dy)

    fun transform(room: CapturedRoom, yaw: Double, tx: Double, tz: Double, dy: Double): CapturedRoom = room.copy(
        floorY = room.floorY + dy, ceilingY = room.ceilingY + dy,
        walls = room.walls.map { it.copy(start = xf(it.start, yaw, tx, tz), end = xf(it.end, yaw, tx, tz)) },
        objects = room.objects.map { val p = xf(Vec2(it.center.x, it.center.z), yaw, tx, tz); it.copy(center = Vec3(p.x, it.center.y + dy, p.z), yaw = it.yaw + yaw) },
        floorPolygon = room.floorPolygon.map { xf(it, yaw, tx, tz) },
    )

    /** Candidate placements of [b] relative to [a] (best first); each joins one door/opening of b to one of a. */
    fun align(a: CapturedRoom, b: CapturedRoom, wallGap: Double = 0.12): List<Candidate> {
        if (a.floorPolygon.size < 3 || b.floorPolygon.size < 3) return emptyList()
        val out = ArrayList<Candidate>()
        for (wa in a.walls) for (oa in wa.openings) {
            if (oa.kind == OpeningKind.WINDOW) continue
            val pa = wa.at((oa.u0 + oa.u1) / 2); val outA = wa.normal * -1.0
            for (wb in b.walls) for (ob in wb.openings) {
                if (ob.kind == OpeningKind.WINDOW) continue
                val dw = abs(oa.width - ob.width); if (dw > 0.3) continue
                val pb = wb.at((ob.u0 + ob.u1) / 2)
                val yaw = atan2(outA.z, outA.x) - atan2(wb.normal.z, wb.normal.x)
                val rb = rot(pb, yaw); val shifted = pa + outA * wallGap
                val c0 = Candidate(yaw, shifted.x - rb.x, shifted.z - rb.z, a.floorY - b.floorY, 0.0, 0.0)
                val polyB = b.floorPolygon.map { xf(it, c0.yaw, c0.tx, c0.tz) }
                val ov = overlap(a.floorPolygon, polyB)
                if (ov > 0.1) continue
                out.add(c0.copy(score = dw + 3 * ov, overlap = ov))
            }
        }
        return out.sortedBy { it.score }
    }

    /** Fraction of the smaller polygon's area inside the other (grid sampled). */
    private fun overlap(p: List<Vec2>, q: List<Vec2>): Double {
        val all = p + q
        val x0 = all.minOf { it.x }; val x1 = all.maxOf { it.x }; val z0 = all.minOf { it.z }; val z1 = all.maxOf { it.z }
        var inP = 0; var inQ = 0; var both = 0
        var x = x0
        while (x <= x1) { var z = z0
            while (z <= z1) { val v = Vec2(x, z); val a = Geom.pointInPolygon(v, p); val b = Geom.pointInPolygon(v, q)
                if (a) inP++; if (b) inQ++; if (a && b) both++; z += 0.15 }
            x += 0.15 }
        val m = min(inP, inQ); return if (m == 0) 0.0 else both.toDouble() / m
    }

    /** Merge two structures from different sessions; null if no door pair yields a non-overlapping placement. */
    fun mergeStructures(a: CapturedStructure, b: CapturedStructure, id: String, name: String): CapturedStructure? {
        var best: Candidate? = null
        for (ra in a.rooms) for (rb in b.rooms) align(ra, rb).firstOrNull()?.let { if (best == null || it.score < best!!.score) best = it }
        val c = best ?: return null
        return CapturedStructure(id, name, a.rooms + b.rooms.map { transform(it, c).copy(id = it.id + "-m") })
    }
}
