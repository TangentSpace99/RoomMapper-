package com.roommapper.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.CRC32
import kotlin.math.*

object Units {
    fun format(m: Double, imperial: Boolean): String {
        if (!imperial) return String.format(Locale.US, "%.2f m", m)
        val totalIn = (m / 0.0254).roundToInt()
        return "${totalIn / 12}'${totalIn % 12}\""
    }
    fun area(m2: Double, imperial: Boolean) = if (imperial) String.format(Locale.US, "%.0f ft²", m2 * 10.7639) else String.format(Locale.US, "%.1f m²", m2)
}

private fun f(v: Float) = String.format(Locale.US, "%.5f", v)
private fun d(v: Double) = String.format(Locale.US, "%.4f", v)

object ObjExporter {
    /** Returns (obj, mtl). */
    fun export(scene: SceneMesh, mtlName: String = "room.mtl"): Pair<String, String> {
        val o = StringBuilder("# RoomMapper\nmtllib $mtlName\n"); val m = StringBuilder()
        var base = 1
        val seen = HashSet<String>()
        for (n in scene.nodes) {
            val mat = "mat_" + n.color.joinToString("_") { (it * 100).roundToInt().toString() }
            if (seen.add(mat)) m.append("newmtl $mat\nKd ${f(n.color[0])} ${f(n.color[1])} ${f(n.color[2])}\nd ${f(n.color[3])}\n\n")
            o.append("o ${n.name}\nusemtl $mat\n")
            for (i in 0 until n.positions.size / 3) o.append("v ${f(n.positions[i * 3])} ${f(n.positions[i * 3 + 1])} ${f(n.positions[i * 3 + 2])}\n")
            for (i in 0 until n.positions.size / 3) o.append("vn ${f(n.normals[i * 3])} ${f(n.normals[i * 3 + 1])} ${f(n.normals[i * 3 + 2])}\n")
            for (t in 0 until n.indices.size / 3) {
                val a = n.indices[t * 3] + base; val b = n.indices[t * 3 + 1] + base; val c = n.indices[t * 3 + 2] + base
                o.append("f $a//$a $b//$b $c//$c\n")
            }
            base += n.positions.size / 3
        }
        return o.toString() to m.toString()
    }
}

object GlbExporter {
    fun export(scene: SceneMesh): ByteArray {
        val bin = ByteArrayOutputStream()
        fun align() { while (bin.size() % 4 != 0) bin.write(0) }
        val bufferViews = StringBuilder(); val accessors = StringBuilder(); val meshes = StringBuilder()
        val materials = StringBuilder(); val nodes = StringBuilder(); val nodeIdx = StringBuilder()
        var bv = 0; var ac = 0
        for ((ni, n) in scene.nodes.withIndex()) {
            val nv = n.positions.size / 3
            // positions
            align(); val posOff = bin.size()
            val bb = ByteBuffer.allocate(n.positions.size * 4).order(ByteOrder.LITTLE_ENDIAN); n.positions.forEach { bb.putFloat(it) }; bin.write(bb.array())
            align(); val nrmOff = bin.size()
            val nb = ByteBuffer.allocate(n.normals.size * 4).order(ByteOrder.LITTLE_ENDIAN); n.normals.forEach { nb.putFloat(it) }; bin.write(nb.array())
            align(); val idxOff = bin.size()
            val ib = ByteBuffer.allocate(n.indices.size * 4).order(ByteOrder.LITTLE_ENDIAN); n.indices.forEach { ib.putInt(it) }; bin.write(ib.array())
            val mn = FloatArray(3) { Float.MAX_VALUE }; val mx = FloatArray(3) { -Float.MAX_VALUE }
            for (i in 0 until nv) for (k in 0..2) { mn[k] = min(mn[k], n.positions[i * 3 + k]); mx[k] = max(mx[k], n.positions[i * 3 + k]) }
            if (ni > 0) { bufferViews.append(","); accessors.append(","); meshes.append(","); materials.append(","); nodes.append(","); nodeIdx.append(",") }
            bufferViews.append("""{"buffer":0,"byteOffset":$posOff,"byteLength":${n.positions.size * 4},"target":34962},{"buffer":0,"byteOffset":$nrmOff,"byteLength":${n.normals.size * 4},"target":34962},{"buffer":0,"byteOffset":$idxOff,"byteLength":${n.indices.size * 4},"target":34963}""")
            accessors.append("""{"bufferView":$bv,"componentType":5126,"count":$nv,"type":"VEC3","min":[${mn.joinToString(",") { f(it) }}],"max":[${mx.joinToString(",") { f(it) }}]},{"bufferView":${bv + 1},"componentType":5126,"count":$nv,"type":"VEC3"},{"bufferView":${bv + 2},"componentType":5125,"count":${n.indices.size},"type":"SCALAR"}""")
            meshes.append("""{"name":"${n.name}","primitives":[{"attributes":{"POSITION":$ac,"NORMAL":${ac + 1}},"indices":${ac + 2},"material":$ni}]}""")
            val alpha = if (n.color[3] < 1f) ""","alphaMode":"BLEND"""" else ""
            materials.append("""{"name":"m$ni","doubleSided":true,"pbrMetallicRoughness":{"baseColorFactor":[${f(n.color[0])},${f(n.color[1])},${f(n.color[2])},${f(n.color[3])}],"metallicFactor":0,"roughnessFactor":0.9}$alpha}""")
            nodes.append("""{"name":"${n.name}","mesh":$ni${if (n.extras.isNotEmpty()) ""","extras":{"category":"${n.extras}"}""" else ""}}""")
            nodeIdx.append(ni)
            bv += 3; ac += 3
        }
        align()
        val json = """{"asset":{"version":"2.0","generator":"RoomMapper"},"scene":0,"scenes":[{"nodes":[$nodeIdx]}],"nodes":[$nodes],"meshes":[$meshes],"materials":[$materials],"accessors":[$accessors],"bufferViews":[$bufferViews],"buffers":[{"byteLength":${bin.size()}}]}"""
        var jb = json.toByteArray(Charsets.UTF_8)
        val pad = (4 - jb.size % 4) % 4
        jb += ByteArray(pad) { ' '.code.toByte() }
        val total = 12 + 8 + jb.size + 8 + bin.size()
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x46546C67).putInt(2).putInt(total)
        out.putInt(jb.size).putInt(0x4E4F534A).put(jb)
        out.putInt(bin.size()).putInt(0x004E4942).put(bin.toByteArray())
        return out.array()
    }
}

object UsdzExporter {
    fun usda(scene: SceneMesh): String {
        val s = StringBuilder("#usda 1.0\n(\n    defaultPrim = \"Room\"\n    metersPerUnit = 1\n    upAxis = \"Y\"\n    doc = \"RoomMapper\"\n)\n\ndef Xform \"Room\"\n{\n")
        for (n in scene.nodes) {
            val name = n.name.replace(Regex("[^A-Za-z0-9_]"), "_").let { if (it.first().isDigit()) "_$it" else it }
            s.append("    def Mesh \"$name\"\n    {\n")
            s.append("        int[] faceVertexCounts = [${(0 until n.indices.size / 3).joinToString(",") { "3" }}]\n")
            s.append("        int[] faceVertexIndices = [${n.indices.joinToString(",")}]\n")
            s.append("        point3f[] points = [${(0 until n.positions.size / 3).joinToString(",") { "(${f(n.positions[it * 3])}, ${f(n.positions[it * 3 + 1])}, ${f(n.positions[it * 3 + 2])})" }}]\n")
            s.append("        normal3f[] normals = [${(0 until n.normals.size / 3).joinToString(",") { "(${f(n.normals[it * 3])}, ${f(n.normals[it * 3 + 1])}, ${f(n.normals[it * 3 + 2])})" }}] (interpolation = \"vertex\")\n")
            s.append("        uniform token subdivisionScheme = \"none\"\n")
            s.append("        color3f[] primvars:displayColor = [(${f(n.color[0])}, ${f(n.color[1])}, ${f(n.color[2])})]\n")
            s.append("        float[] primvars:displayOpacity = [${f(n.color[3])}]\n")
            if (n.extras.isNotEmpty()) s.append("        custom string roommapper:category = \"${n.extras}\"\n")
            s.append("        uniform bool doubleSided = true\n    }\n")
        }
        s.append("}\n")
        return s.toString()
    }

    /** USDZ = uncompressed zip whose file data starts on 64-byte boundaries. */
    fun export(scene: SceneMesh, fileName: String = "room.usda"): ByteArray {
        val data = usda(scene).toByteArray(Charsets.UTF_8)
        val name = fileName.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        fun w16(v: Int) { out.write(v and 0xff); out.write((v shr 8) and 0xff) }
        fun w32(v: Long) { w16((v and 0xffff).toInt()); w16(((v shr 16) and 0xffff).toInt()) }
        val crc = CRC32().apply { update(data) }.value
        var extra = (64 - (30 + name.size) % 64) % 64
        if (extra in 1..3) extra += 64
        w32(0x04034b50); w16(20); w16(0); w16(0); w16(0); w16(0x21)
        w32(crc); w32(data.size.toLong()); w32(data.size.toLong()); w16(name.size); w16(extra)
        out.write(name)
        if (extra > 0) { w16(0x1986); w16(extra - 4); repeat(extra - 4) { out.write(0) } }
        check(out.size() % 64 == 0)
        out.write(data)
        val cdStart = out.size()
        w32(0x02014b50); w16(20); w16(20); w16(0); w16(0); w16(0); w16(0x21)
        w32(crc); w32(data.size.toLong()); w32(data.size.toLong()); w16(name.size); w16(0); w16(0); w16(0); w16(0); w32(0); w32(0)
        out.write(name)
        val cdSize = out.size() - cdStart
        w32(0x06054b50); w16(0); w16(0); w16(1); w16(1); w32(cdSize.toLong()); w32(cdStart.toLong()); w16(0)
        return out.toByteArray()
    }
}

object SvgFloorPlan {
    fun render(rooms: List<CapturedRoom>, imperial: Boolean = false, pxPerM: Double = 100.0, showObjects: Boolean = true): String {
        val pts = rooms.flatMap { r -> r.walls.flatMap { listOf(it.start, it.end) } }
        if (pts.isEmpty()) return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"/>"
        val margin = 1.0
        val minX = pts.minOf { it.x } - margin; val minZ = pts.minOf { it.z } - margin
        val maxX = pts.maxOf { it.x } + margin; val maxZ = pts.maxOf { it.z } + margin
        fun X(x: Double) = (x - minX) * pxPerM
        fun Z(z: Double) = (z - minZ) * pxPerM
        val sb = StringBuilder()
        sb.append("""<svg xmlns="http://www.w3.org/2000/svg" width="${d((maxX - minX) * pxPerM)}" height="${d((maxZ - minZ) * pxPerM)}" viewBox="0 0 ${d((maxX - minX) * pxPerM)} ${d((maxZ - minZ) * pxPerM)}" font-family="sans-serif">""")
        sb.append("""<rect width="100%" height="100%" fill="#ffffff"/>""")
        for (r in rooms) {
            if (r.floorPolygon.size >= 3)
                sb.append("""<polygon points="${r.floorPolygon.joinToString(" ") { "${d(X(it.x))},${d(Z(it.z))}" }}" fill="#f3efe8" stroke="none"/>""")
            if (showObjects) for (o in r.objects) {
                val e = Vec2(cos(o.yaw), sin(o.yaw)); val n = e.perp(); val c = Vec2(o.center.x, o.center.z)
                val corners = listOf(1 to 1, 1 to -1, -1 to -1, -1 to 1).map { (a, b) -> c + e * (a * o.width / 2) + n * (b * o.depth / 2) }
                sb.append("""<polygon points="${corners.joinToString(" ") { "${d(X(it.x))},${d(Z(it.z))}" }}" fill="#d9d3c7" stroke="#8a8478" stroke-width="1.5"/>""")
                sb.append("""<text x="${d(X(c.x))}" y="${d(Z(c.z))}" font-size="11" fill="#555" text-anchor="middle" dominant-baseline="middle">${o.category.label}</text>""")
            }
            for (w in r.walls) {
                val t = w.thickness * pxPerM
                // draw wall as segments between openings, offset outward by half thickness
                val off = w.normal * (-w.thickness / 2)
                val ops = w.openings.sortedBy { it.u0 }
                var u = 0.0
                fun seg(a: Double, b: Double) { if (b - a < 1e-3) return
                    val p = w.at(a) + off; val q = w.at(b) + off
                    sb.append("""<line x1="${d(X(p.x))}" y1="${d(Z(p.z))}" x2="${d(X(q.x))}" y2="${d(Z(q.z))}" stroke="#222" stroke-width="${d(t)}" stroke-linecap="butt"/>""") }
                for (o in ops) { seg(u, o.u0); u = o.u1 }
                seg(u, w.length)
                for (o in ops) {
                    val p = w.at(o.u0) + off; val q = w.at(o.u1) + off
                    when (o.kind) {
                        OpeningKind.WINDOW -> sb.append("""<line x1="${d(X(p.x))}" y1="${d(Z(p.z))}" x2="${d(X(q.x))}" y2="${d(Z(q.z))}" stroke="#4a90d9" stroke-width="${d(t * 0.5)}"/>""")
                        OpeningKind.DOOR -> { // leaf + swing arc into the room
                            val hinge = w.at(o.u0) + off; val leafEnd = hinge + w.normal * o.width
                            val arcEnd = w.at(o.u1) + off
                            sb.append("""<line x1="${d(X(hinge.x))}" y1="${d(Z(hinge.z))}" x2="${d(X(leafEnd.x))}" y2="${d(Z(leafEnd.z))}" stroke="#222" stroke-width="2"/>""")
                            val sweep = if (w.dir.cross(w.normal) > 0) 1 else 0
                            sb.append("""<path d="M ${d(X(leafEnd.x))} ${d(Z(leafEnd.z))} A ${d(o.width * pxPerM)} ${d(o.width * pxPerM)} 0 0 ${1 - sweep} ${d(X(arcEnd.x))} ${d(Z(arcEnd.z))}" fill="none" stroke="#888" stroke-width="1" stroke-dasharray="4 3"/>""")
                        }
                        OpeningKind.OPENING -> {}
                    }
                }
                // dimension label, inside the room next to the wall
                val mid = w.at(w.length / 2) + w.normal * 0.35
                var ang = Math.toDegrees(atan2(w.dir.z, w.dir.x)); if (ang > 90 || ang < -90) ang += 180
                sb.append("""<text transform="translate(${d(X(mid.x))},${d(Z(mid.z))}) rotate(${d(ang)})" font-size="12" fill="#1a5fb4" text-anchor="middle" dominant-baseline="middle">${Units.format(w.length, imperial)}</text>""")
            }
            if (r.floorPolygon.size >= 3) {
                val c = r.floorPolygon.fold(Vec2(0.0, 0.0)) { a, b -> a + b } * (1.0 / r.floorPolygon.size)
                sb.append("""<text x="${d(X(c.x))}" y="${d(Z(c.z) - 16)}" font-size="16" font-weight="bold" fill="#222" text-anchor="middle">${esc(r.name)}</text>""")
                sb.append("""<text x="${d(X(c.x))}" y="${d(Z(c.z) + 4)}" font-size="13" fill="#444" text-anchor="middle">${Units.area(r.floorArea, imperial)}</text>""")
            }
        }
        sb.append("</svg>")
        return sb.toString()
    }
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

/** Minimal AutoCAD R12 ASCII DXF of the plan (millimetre units). */
object DxfExporter {
    fun export(rooms: List<CapturedRoom>): String {
        val s = StringBuilder("0\nSECTION\n2\nENTITIES\n")
        fun line(layer: String, a: Vec2, b: Vec2) {
            s.append("0\nLINE\n8\n$layer\n10\n${d(a.x * 1000)}\n20\n${d(-a.z * 1000)}\n30\n0.0\n11\n${d(b.x * 1000)}\n21\n${d(-b.z * 1000)}\n31\n0.0\n")
        }
        for (r in rooms) {
            for (w in r.walls) {
                var u = 0.0
                for (o in w.openings.sortedBy { it.u0 }) {
                    line("WALLS", w.at(u), w.at(o.u0)); u = o.u1
                    line(if (o.kind == OpeningKind.WINDOW) "WINDOWS" else "DOORS", w.at(o.u0), w.at(o.u1))
                }
                line("WALLS", w.at(u), w.at(w.length))
            }
            for (o in r.objects) {
                val e = Vec2(cos(o.yaw), sin(o.yaw)); val n = e.perp(); val c = Vec2(o.center.x, o.center.z)
                val cs = listOf(1 to 1, 1 to -1, -1 to -1, -1 to 1).map { (a, b) -> c + e * (a * o.width / 2) + n * (b * o.depth / 2) }
                for (i in 0..3) line("OBJECTS", cs[i], cs[(i + 1) % 4])
            }
        }
        s.append("0\nENDSEC\n0\nEOF\n")
        return s.toString()
    }
}

object Exporters {
    fun mesh(rooms: List<CapturedRoom>) = MeshBuilder.build(rooms)
}
