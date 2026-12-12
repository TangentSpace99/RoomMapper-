package com.roommapper.app.data

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.roommapper.core.*
import java.io.File

data class StructureSummary(val id: String, val name: String, val rooms: Int, val area: Double, val objects: Int, val modified: Long)

/** JSON file store in app-private storage. */
class RoomStore(context: Context) {
    private val dir = File(context.filesDir, "scans").apply { mkdirs() }
    private fun file(id: String) = File(dir, "$id.json")

    fun save(s: CapturedStructure) { file(s.id).writeText(s.toJson()) }
    fun load(id: String): CapturedStructure? = try { CapturedStructure.fromJson(file(id).readText()) } catch (t: Throwable) { null }
    fun delete(id: String) { file(id).delete(); File(dir, "$id.kf").deleteRecursively() }
    fun list(): List<StructureSummary> = (dir.listFiles() ?: emptyArray()).mapNotNull { f ->
        try {
            val s = CapturedStructure.fromJson(f.readText())
            StructureSummary(s.id, s.name, s.rooms.size, s.rooms.sumOf { it.floorArea }, s.rooms.sumOf { it.objects.size }, f.lastModified())
        } catch (t: Throwable) { null }
    }.sortedByDescending { it.modified }
}

enum class ExportFormat(val ext: String, val mime: String, val label: String) {
    USDZ("usdz", "model/vnd.usdz+zip", "USDZ (Apple Quick Look, Reality Composer)"),
    GLB("glb", "model/gltf-binary", "GLB (glTF 3D model)"),
    OBJ("obj", "text/plain", "OBJ + MTL (zip-free, OBJ only)"),
    SVG("svg", "image/svg+xml", "SVG floor plan"),
    DXF("dxf", "image/vnd.dxf", "DXF (CAD floor plan)"),
    JSON("json", "application/json", "JSON (parametric room data)");

    fun render(name: String, rooms: List<CapturedRoom>, imperial: Boolean): ByteArray = when (this) {
        USDZ -> UsdzExporter.export(MeshBuilder.build(rooms))
        GLB -> GlbExporter.export(MeshBuilder.build(rooms))
        OBJ -> ObjExporter.export(MeshBuilder.build(rooms)).first.toByteArray()
        SVG -> SvgFloorPlan.render(rooms, imperial).toByteArray()
        DXF -> DxfExporter.export(rooms).toByteArray()
        JSON -> CapturedStructure("export", name, rooms).toJson().toByteArray()
    }
}

object ShareHelper {
    fun share(context: Context, name: String, rooms: List<CapturedRoom>, format: ExportFormat, imperial: Boolean) {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val safe = name.replace(Regex("[^A-Za-z0-9_-]+"), "_").ifBlank { "room" }
        val f = File(dir, "$safe.${format.ext}")
        f.writeBytes(format.render(name, rooms, imperial))
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = format.mime; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(i, "Export ${format.ext.uppercase()}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
