package com.roommapper.core

import kotlin.math.*

/** One named, single-material triangle mesh (Y up, meters). */
class MeshNode(val name: String, val color: FloatArray, val positions: FloatArray, val indices: IntArray, val extras: String = "") {
    val normals: FloatArray by lazy {
        // flat per-vertex normals: each triangle has its own 3 vertices (see MeshBuilder), so accumulate normally
        val n = FloatArray(positions.size)
        var i = 0
        while (i < indices.size) {
            val a = indices[i] * 3; val b = indices[i + 1] * 3; val c = indices[i + 2] * 3
            val ux = positions[b] - positions[a]; val uy = positions[b + 1] - positions[a + 1]; val uz = positions[b + 2] - positions[a + 2]
            val vx = positions[c] - positions[a]; val vy = positions[c + 1] - positions[a + 1]; val vz = positions[c + 2] - positions[a + 2]
            var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
            val l = sqrt(nx * nx + ny * ny + nz * nz).let { if (it < 1e-12f) 1f else it }
            nx /= l; ny /= l; nz /= l
            for (k in intArrayOf(a, b, c)) { n[k] = nx; n[k + 1] = ny; n[k + 2] = nz }
            i += 3
        }
        n
    }
    val triangleCount get() = indices.size / 3
}

class SceneMesh(val nodes: List<MeshNode>)

object Palette {
    val WALL = floatArrayOf(0.90f, 0.89f, 0.86f, 1f)
    val FLOOR = floatArrayOf(0.62f, 0.52f, 0.42f, 1f)
    val CEILING = floatArrayOf(0.96f, 0.96f, 0.96f, 1f)
    val DOOR = floatArrayOf(0.55f, 0.36f, 0.2f, 1f)
    val WINDOW = floatArrayOf(0.55f, 0.75f, 0.95f, 0.5f)
    fun forCategory(c: Category): FloatArray = when (c) {
        Category.SOFA -> floatArrayOf(0.35f, 0.5f, 0.7f, 1f)
        Category.BED -> floatArrayOf(0.7f, 0.5f, 0.6f, 1f)
        Category.TABLE -> floatArrayOf(0.6f, 0.45f, 0.3f, 1f)
        Category.CHAIR -> floatArrayOf(0.75f, 0.6f, 0.3f, 1f)
        Category.STORAGE -> floatArrayOf(0.5f, 0.4f, 0.35f, 1f)
        Category.TELEVISION -> floatArrayOf(0.1f, 0.1f, 0.12f, 1f)
        Category.REFRIGERATOR, Category.WASHER_DRYER, Category.DISHWASHER -> floatArrayOf(0.8f, 0.82f, 0.85f, 1f)
        Category.TOILET, Category.SINK, Category.BATHTUB -> floatArrayOf(0.92f, 0.95f, 0.97f, 1f)
        else -> floatArrayOf(0.6f, 0.6f, 0.6f, 1f)
    }
}

/** Builds a parametric 3D model of rooms: floor, ceiling, walls with real openings, door/window leaves and object boxes. */
object MeshBuilder {
    private class Acc { val p = ArrayList<Float>(); val i = ArrayList<Int>()
        fun tri(a: Vec3, b: Vec3, c: Vec3, outward: Vec3?) {
            var (q, r) = b to c
            if (outward != null && (b - a).cross(c - a).dot(outward) < 0) { q = c; r = b }
            val base = p.size / 3
            for (v in listOf(a, q, r)) { p.add(v.x.toFloat()); p.add(v.y.toFloat()); p.add(v.z.toFloat()) }
            i.add(base); i.add(base + 1); i.add(base + 2)
        }
        fun quad(a: Vec3, b: Vec3, c: Vec3, d: Vec3, outward: Vec3?) { tri(a, b, c, outward); tri(a, c, d, outward) }
        /** Oriented box: center + orthonormal axes + full sizes. */
        fun box(c: Vec3, ax: Vec3, ay: Vec3, az: Vec3, sx: Double, sy: Double, sz: Double) {
            fun pt(i: Int, j: Int, k: Int) = c + ax * (i * sx / 2) + ay * (j * sy / 2) + az * (k * sz / 2)
            val s = intArrayOf(-1, 1)
            for (i in s) quad(pt(i, -1, -1), pt(i, 1, -1), pt(i, 1, 1), pt(i, -1, 1), ax * i.toDouble())
            for (j in s) quad(pt(-1, j, -1), pt(1, j, -1), pt(1, j, 1), pt(-1, j, 1), ay * j.toDouble())
            for (k in s) quad(pt(-1, -1, k), pt(1, -1, k), pt(1, 1, k), pt(-1, 1, k), az * k.toDouble())
        }
        fun node(name: String, color: FloatArray, extras: String = "") = MeshNode(name, color, p.toFloatArray(), i.toIntArray(), extras)
    }

    /** Ear-clipping triangulation of a simple polygon (any winding). Returns index triples. */
    fun triangulate(poly: List<Vec2>): List<IntArray> {
        val n = poly.size; if (n < 3) return emptyList()
        val idx = (0 until n).toMutableList()
        if (Geom.polygonArea(poly) < 0) idx.reverse()
        val out = ArrayList<IntArray>()
        var guard = 0
        while (idx.size > 3 && guard++ < n * n) {
            var clipped = false
            for (k in idx.indices) {
                val i0 = idx[(k + idx.size - 1) % idx.size]; val i1 = idx[k]; val i2 = idx[(k + 1) % idx.size]
                val a = poly[i0]; val b = poly[i1]; val c = poly[i2]
                if ((b - a).cross(c - b) <= 1e-12) continue
                val ear = idx.none { j -> j != i0 && j != i1 && j != i2 && inTri(poly[j], a, b, c) }
                if (ear) { out.add(intArrayOf(i0, i1, i2)); idx.removeAt(k); clipped = true; break }
            }
            if (!clipped) break
        }
        if (idx.size == 3) out.add(intArrayOf(idx[0], idx[1], idx[2]))
        return out
    }
    private fun inTri(p: Vec2, a: Vec2, b: Vec2, c: Vec2): Boolean {
        val d1 = (b - a).cross(p - a); val d2 = (c - b).cross(p - b); val d3 = (a - c).cross(p - c)
        return d1 >= -1e-9 && d2 >= -1e-9 && d3 >= -1e-9
    }

    /**
     * @param normalize shift so the first room's floor centroid is the origin and floor is y=0.
     */
    fun build(rooms: List<CapturedRoom>, normalize: Boolean = true): SceneMesh {
        val nodes = ArrayList<MeshNode>()
        val ref = rooms.firstOrNull()
        val shift = if (normalize && ref != null) {
            val pts = ref.walls.flatMap { listOf(it.start, it.end) }
            val c = if (pts.isEmpty()) Vec2(0.0, 0.0) else pts.fold(Vec2(0.0, 0.0)) { a, b -> a + b } * (1.0 / pts.size)
            Vec3(c.x, ref.floorY, c.z)
        } else Vec3(0.0, 0.0, 0.0)
        fun V(x: Double, y: Double, z: Double) = Vec3(x - shift.x, y - shift.y, z - shift.z)
        val multi = rooms.size > 1
        for ((ri, room) in rooms.withIndex()) {
            val pre = if (multi) "R${ri + 1}_" else ""
            if (room.floorPolygon.size >= 3) {
                val tris = triangulate(room.floorPolygon)
                val f = Acc(); val c = Acc()
                for (t in tris) {
                    val a = room.floorPolygon[t[0]]; val b = room.floorPolygon[t[1]]; val d = room.floorPolygon[t[2]]
                    f.tri(V(a.x, room.floorY, a.z), V(b.x, room.floorY, b.z), V(d.x, room.floorY, d.z), Vec3(0.0, 1.0, 0.0))
                    c.tri(V(a.x, room.ceilingY, a.z), V(b.x, room.ceilingY, b.z), V(d.x, room.ceilingY, d.z), Vec3(0.0, -1.0, 0.0))
                }
                nodes.add(f.node("${pre}Floor", Palette.FLOOR)); nodes.add(c.node("${pre}Ceiling", Palette.CEILING))
            }
            for ((wi, w) in room.walls.withIndex()) {
                val d = Vec3(w.dir.x, 0.0, w.dir.z); val up = Vec3(0.0, 1.0, 0.0); val n = Vec3(w.normal.x, 0.0, w.normal.z)
                val acc = Acc()
                fun rect(u0: Double, u1: Double, v0: Double, v1: Double) {
                    if (u1 - u0 < 1e-3 || v1 - v0 < 1e-3) return
                    // box extruded outward (-n): center offset by -thickness/2 so the inner face sits on the measured surface
                    val cen = Vec3(w.start.x, room.floorY, w.start.z) + d * ((u0 + u1) / 2) + up * ((v0 + v1) / 2) - n * (w.thickness / 2)
                    val cc = V(cen.x, cen.y, cen.z)
                    acc.box(cc, d, up, n, u1 - u0, v1 - v0, w.thickness)
                }
                val ops = w.openings.sortedBy { it.u0 }
                var u = 0.0
                for (o in ops) {
                    rect(u, o.u0, 0.0, w.height)
                    if (o.v0 > 0.0) rect(o.u0, o.u1, 0.0, o.v0)
                    if (o.v1 < w.height) rect(o.u0, o.u1, o.v1, w.height)
                    u = max(u, o.u1)
                }
                rect(u, w.length, 0.0, w.height)
                nodes.add(acc.node("${pre}Wall_$wi", Palette.WALL))
                for ((oi, o) in ops.withIndex()) {
                    val a = Acc()
                    val mid = Vec3(w.start.x, room.floorY, w.start.z) + d * ((o.u0 + o.u1) / 2) + up * ((o.v0 + o.v1) / 2) - n * (w.thickness / 2)
                    val cc = V(mid.x, mid.y, mid.z)
                    when (o.kind) {
                        OpeningKind.DOOR -> { // thin leaf pushed ~0 (closed door) -- drawn flush in the opening
                            a.box(cc, d, up, n, o.width, o.height, 0.04); nodes.add(a.node("${pre}Door_${wi}_$oi", Palette.DOOR, "door"))
                        }
                        OpeningKind.WINDOW -> { a.box(cc, d, up, n, o.width, o.height, 0.02); nodes.add(a.node("${pre}Window_${wi}_$oi", Palette.WINDOW, "window")) }
                        OpeningKind.OPENING -> {}
                    }
                }
            }
            for ((oi, o) in room.objects.withIndex()) {
                val e = Vec3(cos(o.yaw), 0.0, sin(o.yaw)); val up = Vec3(0.0, 1.0, 0.0); val z = Vec3(-e.z, 0.0, e.x)
                val a = Acc(); val cc = V(o.center.x, o.center.y, o.center.z)
                a.box(cc, e, up, z, o.width, o.height, o.depth)
                nodes.add(a.node("${pre}${o.category.label.replace(Regex("[^A-Za-z0-9]"), "")}_$oi", Palette.forCategory(o.category), o.category.name))
            }
        }
        return SceneMesh(nodes)
    }
}
