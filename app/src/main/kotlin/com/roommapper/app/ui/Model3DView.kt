package com.roommapper.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import com.roommapper.core.*
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Orbit viewer for the generated parametric model (painter's algorithm, flat shading). */
@Composable
fun Model3DView(rooms: List<CapturedRoom>, modifier: Modifier = Modifier) {
    val scene = remember(rooms) { MeshBuilder.build(rooms) }
    var yaw by remember { mutableFloatStateOf(0.7f) }
    var pitch by remember { mutableFloatStateOf(0.75f) }
    var zoom by remember { mutableFloatStateOf(1f) }
    val bounds = remember(scene) {
        var r = 1f; var cy = 1f
        var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (n in scene.nodes) for (i in 0 until n.positions.size / 3) {
            val x = n.positions[i * 3]; val y = n.positions[i * 3 + 1]; val z = n.positions[i * 3 + 2]
            r = max(r, sqrt(x * x + z * z)); minY = minOf(minY, y); maxY = maxOf(maxY, y)
        }
        if (minY <= maxY) cy = (minY + maxY) / 2
        r to cy
    }
    Canvas(modifier.fillMaxSize().pointerInput(Unit) {
        detectTransformGestures { _, pan, z, _ ->
            yaw += pan.x * 0.01f; pitch = (pitch + pan.y * 0.01f).coerceIn(0.05f, 1.5f); zoom = (zoom * z).coerceIn(0.4f, 5f)
        }
    }) {
        val (radius, cy) = bounds
        val cyaw = cos(yaw); val syaw = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
        val dist = radius * 3.2f / zoom
        val f = minOf(size.width, size.height) * 0.9f * dist / (radius * 2.2f) / 1f
        class Tri(val a: Offset, val b: Offset, val c: Offset, val depth: Float, val color: Color)
        val tris = ArrayList<Tri>()
        val light = floatArrayOf(0.35f, 0.8f, 0.45f)
        for (n in scene.nodes) {
            if (n.name.endsWith("Ceiling")) continue
            val isWall = n.name.contains("Wall_")
            val nrm = n.normals
            var i = 0
            while (i < n.indices.size) {
                val pr = FloatArray(9); val ok = BooleanArray(1) { true }
                var zc = 0f
                val vs = Array(3) { k ->
                    val idx = n.indices[i + k] * 3
                    val x = n.positions[idx]; val y = n.positions[idx + 1] - cy; val z = n.positions[idx + 2]
                    val x1 = x * cyaw - z * syaw; val z1 = x * syaw + z * cyaw
                    val y2 = y * cp - z1 * sp; val z2 = y * sp + z1 * cp
                    floatArrayOf(x1, y2, z2)
                }
                // face normal in view space
                val idx0 = n.indices[i] * 3
                val nx = nrm[idx0]; val ny = nrm[idx0 + 1]; val nz = nrm[idx0 + 2]
                val nx1 = nx * cyaw - nz * syaw; val nz1 = nx * syaw + nz * cyaw
                val ny2 = ny * cp - nz1 * sp; val nz2 = ny * sp + nz1 * cp
                // camera looks along +z in view space (objects at larger z are farther); facing camera when nz2 < 0
                val facing = nz2 < 0
                val shade = (0.45f + 0.55f * (nx * light[0] + ny * light[1] + nz * light[2]).coerceIn(0f, 1f))
                var alpha = n.color[3]
                if (isWall && facing) alpha = 0.10f // near walls become see-through so the interior is visible
                else if (!facing && !isWall) { i += 3; continue }
                val o = Array(3) { k -> val v = vs[k]; zc += v[2]; val s = f / (dist + v[2]); Offset(size.width / 2 + v[0] * s, size.height / 2 - v[1] * s) }
                tris.add(Tri(o[0], o[1], o[2], zc / 3f, Color(n.color[0] * shade, n.color[1] * shade, n.color[2] * shade, alpha)))
                i += 3
            }
        }
        tris.sortByDescending { it.depth }
        for (t in tris) {
            val path = Path().apply { moveTo(t.a.x, t.a.y); lineTo(t.b.x, t.b.y); lineTo(t.c.x, t.c.y); close() }
            drawPath(path, t.color)
        }
    }
}
