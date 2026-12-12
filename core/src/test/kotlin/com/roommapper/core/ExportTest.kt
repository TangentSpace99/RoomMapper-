package com.roommapper.core

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.*

class ExportTest {
    private val room: CapturedRoom by lazy {
        val s = SyntheticScene(); rectRoom(s, 5.0, 4.0, 2.6)
        s.box(3.0, 2.0, 1.4, 0.8, 0.0, 0.75, solid = false)
        RoomAnalyzer().analyze(s.acc.snapshot(1f), name = "Living & Dining")!!
    }

    @Test fun json_roundtrip() {
        val back = CapturedRoom.fromJson(room.toJson())
        assertEquals(room, back)
        val st = CapturedStructure("s", "House", listOf(room, room))
        assertEquals(st, CapturedStructure.fromJson(st.toJson()))
    }

    @Test fun mesh_is_watertight_per_box_and_nonempty() {
        val m = MeshBuilder.build(listOf(room))
        assertTrue(m.nodes.any { it.name == "Floor" } && m.nodes.any { it.name.startsWith("Wall_") })
        assertTrue(m.nodes.any { it.name.startsWith("Door_") } && m.nodes.any { it.name.startsWith("Window_") })
        for (n in m.nodes) { assertTrue(n.indices.all { it in 0 until n.positions.size / 3 }); assertEquals(0, n.indices.size % 3) }
        // floor triangulation area == polygon area
        val fl = m.nodes.first { it.name == "Floor" }
        var a = 0.0
        for (t in 0 until fl.triangleCount) {
            val p = { i: Int -> Triple(fl.positions[fl.indices[t * 3 + i] * 3], fl.positions[fl.indices[t * 3 + i] * 3 + 1], fl.positions[fl.indices[t * 3 + i] * 3 + 2]) }
            val (a0, b0, c0) = Triple(p(0), p(1), p(2))
            a += kotlin.math.abs((b0.first - a0.first) * (c0.third - a0.third) - (c0.first - a0.first) * (b0.third - a0.third)) / 2
            // floor normal must face up
            assertTrue(fl.normals[fl.indices[t * 3] * 3 + 1] > 0.9f)
        }
        assertEquals(room.floorArea, a, 0.01)
    }

    @Test fun lShapeTriangulation() {
        val poly = listOf(Vec2(0.0, 0.0), Vec2(6.0, 0.0), Vec2(6.0, 2.0), Vec2(3.0, 2.0), Vec2(3.0, 4.0), Vec2(0.0, 4.0))
        val tris = MeshBuilder.triangulate(poly)
        assertEquals(4, tris.size)
        assertEquals(18.0, tris.sumOf { Geom.polygonArea(listOf(poly[it[0]], poly[it[1]], poly[it[2]])) }, 1e-9)
    }

    @Test fun glb_is_valid() {
        val b = GlbExporter.export(MeshBuilder.build(listOf(room)))
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x46546C67, bb.getInt(0)); assertEquals(2, bb.getInt(4)); assertEquals(b.size, bb.getInt(8))
        val jl = bb.getInt(12); assertEquals(0x4E4F534A, bb.getInt(16))
        val json = String(b, 20, jl)
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(json) // valid JSON
        assertTrue(parsed.toString().contains("accessors"))
        assertEquals(0, jl % 4)
        val binLen = bb.getInt(20 + jl); assertEquals(0x004E4942, bb.getInt(24 + jl))
        assertEquals(b.size, 28 + jl + binLen)
    }

    @Test fun usdz_is_aligned_stored_zip() {
        val b = UsdzExporter.export(MeshBuilder.build(listOf(room)))
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x04034b50, bb.getInt(0)); assertEquals(0, bb.getShort(8).toInt()) // stored
        val nl = bb.getShort(26).toInt(); val el = bb.getShort(28).toInt()
        assertEquals(0, (30 + nl + el) % 64)
        val zin = ZipInputStream(ByteArrayInputStream(b)); val e = zin.nextEntry
        assertEquals("room.usda", e.name)
        val text = String(zin.readBytes())
        assertTrue(text.startsWith("#usda 1.0")); assertTrue(text.contains("upAxis = \"Y\"")); assertTrue(text.contains("def Mesh"))
    }

    @Test fun svg_is_wellformed_xml_and_has_dimensions() {
        val svg = SvgFloorPlan.render(listOf(room))
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(svg.toByteArray()))
        assertTrue(svg.contains("Living &amp; Dining")); assertTrue(svg.contains("5.00 m"))
        assertEquals("16'5\"", Units.format(5.0, true))
    }

    @Test fun obj_and_dxf() {
        val (obj, mtl) = ObjExporter.export(MeshBuilder.build(listOf(room)))
        assertTrue(obj.contains("\nv ") && obj.contains("\nf ") && mtl.contains("newmtl"))
        val dxf = DxfExporter.export(listOf(room)); assertTrue(dxf.contains("WALLS") && dxf.trim().endsWith("EOF"))
    }

    @Test fun accumulatorGrowsAndAverages() {
        val a = PointAccumulator(0.04)
        repeat(200_000) { a.add(it * 0.05, 0.0, 0.0) }
        assertEquals(200_000, a.count)
        a.add(0.001, 0.0, 0.0); a.add(0.003, 0.0, 0.0)
        assertEquals(200_000, a.count)
    }
}

class GuidanceTest {
    @Test fun priorities() {
        assertEquals(Instruction.TURN_ON_LIGHT, ScanGuidance.instruction(FrameSignals(light = 0.02, angularSpeed = 3.0)))
        assertEquals(Instruction.SLOW_DOWN, ScanGuidance.instruction(FrameSignals(angularSpeed = 2.0)))
        assertEquals(Instruction.MOVE_AWAY, ScanGuidance.instruction(FrameSignals(centerDepth = 0.3)))
        assertEquals(Instruction.MOVE_CLOSER, ScanGuidance.instruction(FrameSignals(centerDepth = 6.0)))
        assertEquals(Instruction.NORMAL, ScanGuidance.instruction(FrameSignals(centerDepth = 2.0, light = 0.5)))
        assertEquals(Instruction.MOVE_SIDEWAYS, ScanGuidance.instruction(FrameSignals(centerDepth = 2.0, lowParallax = true)))
    }
}

class DepthFusionTest {
    @Test fun backprojectsPlane() {
        val w = 160; val h = 120
        val depth = ShortArray(w * h) { 2000 }
        val acc = PointAccumulator(0.04)
        val pose = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f; it[13] = 1.5f } // camera at y=1.5, looking down -z
        val n = DepthFusion.integrate(acc, depth, w, h, w, null, 0, 100f, 100f, 80f, 60f, pose)
        assertTrue(n > 5000)
        val ps = acc.snapshot(1f)
        assertTrue(ps.z.all { kotlin.math.abs(it + 2.0f) < 0.05f })
        assertTrue(ps.y.max() > 1.5f && ps.y.min() < 1.5f) // image-up maps to world +Y
        assertEquals(2.0, DepthFusion.centerDepth(depth, w, h, w, null, 0), 1e-6)
    }
    @Test fun rejectsLowConfidenceAndFar() {
        val depth = ShortArray(100) { 8000 }; val acc = PointAccumulator()
        assertEquals(0, DepthFusion.integrate(acc, depth, 10, 10, 10, null, 0, 10f, 10f, 5f, 5f, FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f }))
        val d2 = ShortArray(100) { 1500 }; val conf = ByteArray(100) { 10 }
        assertEquals(0, DepthFusion.integrate(acc, d2, 10, 10, 10, conf, 10, 10f, 10f, 5f, 5f, FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f }))
    }
}

class SubmapTest {
    private fun trans(x: Float, y: Float, z: Float) = Mat4.identity().also { it[12] = x; it[13] = y; it[14] = z }

    @Test fun invertAndMul() {
        val m = floatArrayOf(0f, 1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 2f, 3f, 4f, 1f) // 90deg about z + translation
        val id = Mat4.mul(m, Mat4.invertRigid(m))
        for (i in 0 until 16) assertEquals(Mat4.identity()[i], id[i], 1e-5f)
    }

    @Test fun anchorCorrectionMovesEarlierGeometry() {
        val store = SubmapStore()
        val a0 = trans(0f, 0f, 0f); val a1 = trans(5f, 0f, 0f)
        repeat(3) {
            store.accumulatorFor(0, a0).add(1.0, 1.0, 1.0)
            store.accumulatorFor(1, a1).add(0.0, 1.0, 0.0)  // world (5,1,0) before correction
        }
        var m = store.merged(2f)
        assertEquals(2, m.size)
        assertTrue((0 until 2).any { kotlin.math.abs(m.x[it] - 5f) < 0.03f })
        store.updatePoses(mapOf(1 to trans(5.3f, 0f, -0.2f)))   // loop closure shifts submap 1
        m = store.merged(2f)
        assertTrue((0 until 2).any { kotlin.math.abs(m.x[it] - 5.3f) < 0.03f && kotlin.math.abs(m.z[it] + 0.2f) < 0.03f })
        assertEquals(6, store.totalAdded.toInt()); assertEquals(2, store.count)
    }
}
