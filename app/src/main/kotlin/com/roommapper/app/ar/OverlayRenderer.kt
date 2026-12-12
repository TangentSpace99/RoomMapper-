package com.roommapper.app.ar

import android.opengl.GLES20
import com.roommapper.core.CapturedRoom
import com.roommapper.core.OpeningKind
import com.roommapper.core.PointSet
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.sin

/** Immutable overlay geometry: interleaved xyz + rgba. */
class OverlayData(val lines: FloatArray, val points: FloatArray) {
    companion object {
        val EMPTY = OverlayData(FloatArray(0), FloatArray(0))
        private const val STRIDE = 7

        fun build(rooms: List<CapturedRoom>, cloud: PointSet?): OverlayData {
            val l = ArrayList<Float>()
            fun seg(ax: Double, ay: Double, az: Double, bx: Double, by: Double, bz: Double, c: FloatArray) {
                l.add(ax.toFloat()); l.add(ay.toFloat()); l.add(az.toFloat()); l.addAll(c.toList())
                l.add(bx.toFloat()); l.add(by.toFloat()); l.add(bz.toFloat()); l.addAll(c.toList())
            }
            val white = floatArrayOf(1f, 1f, 1f, 0.95f); val door = floatArrayOf(1f, 0.6f, 0.1f, 1f)
            val win = floatArrayOf(0.3f, 0.7f, 1f, 1f); val obj = floatArrayOf(0.3f, 1f, 0.4f, 1f)
            for (r in rooms) {
                for (w in r.walls) {
                    val a = w.start; val b = w.end; val y0 = r.floorY; val y1 = r.ceilingY
                    seg(a.x, y0, a.z, b.x, y0, b.z, white); seg(a.x, y1, a.z, b.x, y1, b.z, white)
                    seg(a.x, y0, a.z, a.x, y1, a.z, white)
                    for (o in w.openings) {
                        val p = w.at(o.u0); val q = w.at(o.u1)
                        val c = if (o.kind == OpeningKind.WINDOW) win else door
                        val ya = y0 + o.v0; val yb = y0 + o.v1
                        seg(p.x, ya, p.z, q.x, ya, q.z, c); seg(p.x, yb, p.z, q.x, yb, q.z, c)
                        seg(p.x, ya, p.z, p.x, yb, p.z, c); seg(q.x, ya, q.z, q.x, yb, q.z, c)
                    }
                }
                for (o in r.objects) {
                    val ex = cos(o.yaw); val ez = sin(o.yaw); val nx = -ez; val nz = ex
                    val hy = o.height / 2
                    fun corner(i: Int, j: Int) = doubleArrayOf(o.center.x + ex * i * o.width / 2 + nx * j * o.depth / 2, o.center.z + ez * i * o.width / 2 + nz * j * o.depth / 2)
                    val cs = listOf(corner(1, 1), corner(1, -1), corner(-1, -1), corner(-1, 1))
                    for (k in 0..3) {
                        val a = cs[k]; val b = cs[(k + 1) % 4]
                        seg(a[0], o.center.y - hy, a[1], b[0], o.center.y - hy, b[1], obj)
                        seg(a[0], o.center.y + hy, a[1], b[0], o.center.y + hy, b[1], obj)
                        seg(a[0], o.center.y - hy, a[1], a[0], o.center.y + hy, a[1], obj)
                    }
                }
            }
            val pts = ArrayList<Float>()
            if (cloud != null) {
                val step = maxOf(1, cloud.size / 20000)
                var i = 0
                while (i < cloud.size) { pts.add(cloud.x[i]); pts.add(cloud.y[i]); pts.add(cloud.z[i]); pts.add(0.2f); pts.add(0.9f); pts.add(1f); pts.add(0.7f); i += step }
            }
            return OverlayData(l.toFloatArray(), pts.toFloatArray())
        }
    }
}

class OverlayRenderer {
    private var program = 0; private var aPos = 0; private var aCol = 0; private var uMvp = 0; private var uPoint = 0
    @Volatile var data: OverlayData = OverlayData.EMPTY

    fun init() {
        cachedFor = null
        program = GlUtil.program(
            "uniform mat4 uMvp; uniform float uPoint; attribute vec3 aPos; attribute vec4 aCol; varying vec4 vCol; void main(){ gl_Position = uMvp * vec4(aPos,1.0); gl_PointSize = uPoint; vCol = aCol; }",
            "precision mediump float; varying vec4 vCol; void main(){ gl_FragColor = vCol; }")
        aPos = GLES20.glGetAttribLocation(program, "aPos"); aCol = GLES20.glGetAttribLocation(program, "aCol")
        uMvp = GLES20.glGetUniformLocation(program, "uMvp"); uPoint = GLES20.glGetUniformLocation(program, "uPoint")
    }

    private fun direct(a: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }
    private var cachedFor: OverlayData? = null
    private var lineBuf: FloatBuffer? = null
    private var pointBuf: FloatBuffer? = null

    fun draw(mvp: FloatArray) {
        val d = data
        if (cachedFor !== d) { // re-upload only when the model changed (not every frame)
            lineBuf = if (d.lines.isEmpty()) null else direct(d.lines); pointBuf = if (d.points.isEmpty()) null else direct(d.points); cachedFor = d
        }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(program); GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        fun run(arr: FloatArray, buf: FloatBuffer?, mode: Int, size: Float) {
            if (arr.isEmpty() || buf == null) return
            val b = buf; val stride = 7 * 4
            b.position(0); GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, stride, b); GLES20.glEnableVertexAttribArray(aPos)
            b.position(3); GLES20.glVertexAttribPointer(aCol, 4, GLES20.GL_FLOAT, false, stride, b); GLES20.glEnableVertexAttribArray(aCol)
            GLES20.glUniform1f(uPoint, size)
            GLES20.glDrawArrays(mode, 0, arr.size / 7)
            GLES20.glDisableVertexAttribArray(aPos); GLES20.glDisableVertexAttribArray(aCol)
        }
        run(d.points, pointBuf, GLES20.GL_POINTS, 5f)
        GLES20.glLineWidth(4f)
        run(d.lines, lineBuf, GLES20.GL_LINES, 1f)
        GLES20.glDisable(GLES20.GL_BLEND)
    }
}
