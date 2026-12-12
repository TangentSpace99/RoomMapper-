package com.roommapper.app.ar

import android.graphics.Bitmap
import android.media.Image

/** Raw copy of a YUV_420_888 image so conversion can happen off the GL thread. */
class YuvFrame(
    val width: Int, val height: Int,
    val y: ByteArray, val yRow: Int, val yPix: Int,
    val u: ByteArray, val uRow: Int, val uPix: Int,
    val v: ByteArray, val vRow: Int, val vPix: Int,
)

object ImageUtil {
    private fun bytes(b: java.nio.ByteBuffer): ByteArray { val a = ByteArray(b.remaining()); b.duplicate().get(a); return a }

    fun copy(img: Image): YuvFrame {
        val p = img.planes
        return YuvFrame(img.width, img.height, bytes(p[0].buffer), p[0].rowStride, p[0].pixelStride,
            bytes(p[1].buffer), p[1].rowStride, p[1].pixelStride, bytes(p[2].buffer), p[2].rowStride, p[2].pixelStride)
    }

    /**
     * Converts a YUV_420_888 camera image to an upright ARGB bitmap, subsampled by 2,
     * rotated clockwise by [rotation] degrees (0/90/180/270).
     */
    fun yuvToBitmap(img: YuvFrame, rotation: Int, sub: Int = 2): Bitmap {
        val w = img.width / sub; val h = img.height / sub
        val ow = if (rotation == 90 || rotation == 270) h else w
        val oh = if (rotation == 90 || rotation == 270) w else h
        val out = IntArray(ow * oh)
        for (y in 0 until h) for (x in 0 until w) {
            val sx = x * sub; val sy = y * sub
            val yy = img.y[sy * img.yRow + sx * img.yPix].toInt() and 0xFF
            val u = (img.u[(sy / 2) * img.uRow + (sx / 2) * img.uPix].toInt() and 0xFF) - 128
            val v = (img.v[(sy / 2) * img.vRow + (sx / 2) * img.vPix].toInt() and 0xFF) - 128
            val r = (yy + 1.402f * v).toInt().coerceIn(0, 255)
            val g = (yy - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
            val b = (yy + 1.772f * u).toInt().coerceIn(0, 255)
            val px = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            val (dx, dy) = when (rotation) {
                90 -> (h - 1 - y) to x
                180 -> (w - 1 - x) to (h - 1 - y)
                270 -> y to (w - 1 - x)
                else -> x to y
            }
            out[dy * ow + dx] = px
        }
        return Bitmap.createBitmap(out, ow, oh, Bitmap.Config.ARGB_8888)
    }

    /** Maps a point in the rotated bitmap back to full-resolution (unrotated) camera-image coordinates. */
    fun toSourceImage(xr: Float, yr: Float, rotation: Int, srcW: Int, srcH: Int, sub: Int = 2): Pair<Float, Float> {
        val w = (srcW / sub).toFloat(); val h = (srcH / sub).toFloat() // sub-sampled source dims
        val (x, y) = when (rotation) {
            90 -> yr to (h - 1 - xr)
            180 -> (w - 1 - xr) to (h - 1 - yr)
            270 -> (w - 1 - yr) to xr
            else -> xr to yr
        }
        return (x * sub) to (y * sub)
    }

    /** Upright nearest-neighbour ARGB bitmap of [outW]x[outH] straight from a camera Image (cheap enough for the GL thread). */
    fun toBitmapSized(img: Image, rotation: Int, outW: Int, outH: Int): Bitmap {
        val W = img.width.toFloat(); val H = img.height.toFloat()
        val uw = if (rotation == 90 || rotation == 270) H else W; val uh = if (rotation == 90 || rotation == 270) W else H
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yB = yP.buffer; val uB = uP.buffer; val vB = vP.buffer
        val out = IntArray(outW * outH)
        for (oy in 0 until outH) for (ox in 0 until outW) {
            val xr = (ox + 0.5f) * uw / outW; val yr = (oy + 0.5f) * uh / outH
            val (sx, sy) = when (rotation) { 90 -> yr to (H - xr); 180 -> (W - xr) to (H - yr); 270 -> (W - yr) to xr; else -> xr to yr }
            val ix = sx.toInt().coerceIn(0, img.width - 1); val iy = sy.toInt().coerceIn(0, img.height - 1)
            val yy = yB.get(iy * yP.rowStride + ix * yP.pixelStride).toInt() and 0xFF
            val u = (uB.get((iy / 2) * uP.rowStride + (ix / 2) * uP.pixelStride).toInt() and 0xFF) - 128
            val v = (vB.get((iy / 2) * vP.rowStride + (ix / 2) * vP.pixelStride).toInt() and 0xFF) - 128
            val r = (yy + 1.402f * v).toInt().coerceIn(0, 255); val g = (yy - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255); val b = (yy + 1.772f * u).toInt().coerceIn(0, 255)
            out[oy * outW + ox] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(out, outW, outH, Bitmap.Config.ARGB_8888)
    }

    /** Continuous map from full-resolution source-image coordinates to coordinates in the upright image (rotated clockwise by [rotation]). */
    fun sourceToUpright(x: Float, y: Float, rotation: Int, srcW: Int, srcH: Int): Pair<Float, Float> = when (rotation) {
        90 -> (srcH - y) to x
        180 -> (srcW - x) to (srcH - y)
        270 -> y to (srcW - x)
        else -> x to y
    }
}
