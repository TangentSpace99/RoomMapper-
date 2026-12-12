package com.roommapper.app.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import com.roommapper.core.*
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Pan/zoomable 2D floor plan with wall dimensions, door swings, windows and labelled furniture. */
@Composable
fun PlanView(rooms: List<CapturedRoom>, imperial: Boolean, modifier: Modifier = Modifier) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    Canvas(modifier.fillMaxSize().pointerInput(Unit) {
        detectTransformGestures { _, p, z, _ -> zoom = (zoom * z).coerceIn(0.5f, 8f); pan += p }
    }) {
        val pts = rooms.flatMap { r -> r.walls.flatMap { listOf(it.start, it.end) } }
        if (pts.isEmpty()) return@Canvas
        val minX = pts.minOf { it.x }; val maxX = pts.maxOf { it.x }; val minZ = pts.minOf { it.z }; val maxZ = pts.maxOf { it.z }
        val pad = 70f
        val base = min((size.width - 2 * pad) / (maxX - minX).toFloat().coerceAtLeast(0.5f), (size.height - 2 * pad) / (maxZ - minZ).toFloat().coerceAtLeast(0.5f))
        val s = base * zoom
        fun px(x: Double, z: Double) = Offset(((x - minX).toFloat()) * s + pad + pan.x + (size.width - 2 * pad - (maxX - minX).toFloat() * base) / 2 * 0f,
            ((z - minZ).toFloat()) * s + pad + pan.y)
        fun p(v: Vec2) = px(v.x, v.z)
        val txt = Paint().apply { isAntiAlias = true; textAlign = Paint.Align.CENTER }
        for (r in rooms) {
            if (r.floorPolygon.size >= 3) {
                val path = Path(); r.floorPolygon.forEachIndexed { i, v -> val o = p(v); if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y) }; path.close()
                drawPath(path, Color(0xFF2A3139))
            }
            for (o in r.objects) {
                val e = Vec2(cos(o.yaw), sin(o.yaw)); val n = e.perp(); val c = Vec2(o.center.x, o.center.z)
                val cs = listOf(1 to 1, 1 to -1, -1 to -1, -1 to 1).map { (a, b) -> p(c + e * (a * o.width / 2) + n * (b * o.depth / 2)) }
                val path = Path(); cs.forEachIndexed { i, q -> if (i == 0) path.moveTo(q.x, q.y) else path.lineTo(q.x, q.y) }; path.close()
                drawPath(path, Color(0xFF4A5560)); drawPath(path, Color(0xFF9AA7B4), style = Stroke(2f))
                drawIntoCanvas { cv -> txt.color = android.graphics.Color.WHITE; txt.textSize = 11 * density * 1f; val q = p(c); cv.nativeCanvas.drawText(o.category.label, q.x, q.y + 4f, txt) }
            }
            for (w in r.walls) {
                val off = w.normal * (-w.thickness / 2); val t = (w.thickness * s).coerceAtLeast(4f)
                val ops = w.openings.sortedBy { it.u0 }
                var u = 0.0
                fun seg(a: Double, b: Double) { if (b - a > 1e-3) drawLine(Color(0xFFE8ECF0), p(w.at(a) + off), p(w.at(b) + off), strokeWidth = t) }
                for (o in ops) { seg(u, o.u0); u = o.u1 }
                seg(u, w.length)
                for (o in ops) when (o.kind) {
                    OpeningKind.WINDOW -> drawLine(Color(0xFF5AA9FF), p(w.at(o.u0) + off), p(w.at(o.u1) + off), strokeWidth = t * 0.5f)
                    OpeningKind.DOOR -> {
                        val hinge = w.at(o.u0) + off
                        drawLine(Color(0xFFFFB86B), p(hinge), p(hinge + w.normal * o.width), strokeWidth = 3f)
                        drawLine(Color(0xFFFFB86B).copy(alpha = 0.5f), p(hinge + w.normal * o.width), p(w.at(o.u1) + off), strokeWidth = 2f)
                    }
                    OpeningKind.OPENING -> {}
                }
                val mid = p(w.at(w.length / 2) + w.normal * 0.3)
                var ang = Math.toDegrees(atan2(w.dir.z, w.dir.x)).toFloat(); if (ang > 90 || ang < -90) ang += 180f
                drawIntoCanvas { cv ->
                    txt.color = 0xFF7CB7FF.toInt(); txt.textSize = 12 * density
                    cv.nativeCanvas.save(); cv.nativeCanvas.rotate(ang, mid.x, mid.y)
                    cv.nativeCanvas.drawText(Units.format(w.length, imperial), mid.x, mid.y, txt); cv.nativeCanvas.restore()
                }
            }
            if (r.floorPolygon.size >= 3) {
                val c = r.floorPolygon.fold(Vec2(0.0, 0.0)) { a, b -> a + b } * (1.0 / r.floorPolygon.size)
                val q = p(c)
                drawIntoCanvas { cv ->
                    txt.color = android.graphics.Color.WHITE; txt.typeface = Typeface.DEFAULT_BOLD; txt.textSize = 16 * density
                    cv.nativeCanvas.drawText(r.name, q.x, q.y - 26f, txt)
                    txt.typeface = Typeface.DEFAULT; txt.textSize = 13 * density
                    cv.nativeCanvas.drawText(Units.area(r.floorArea, imperial), q.x, q.y - 4f, txt)
                }
            }
        }
    }
}
