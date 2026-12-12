package com.roommapper.app.ar

import android.graphics.Bitmap
import android.media.Image

object ImageUtil {
    /**
     * Converts a YUV_420_888 camera image to an upright ARGB bitmap, subsampled by 2,
     * rotated clockwise by [rotation] degrees (0/90/180/270).
     */
    fun yuvToBitmap(img: Image, rotation: Int): Bitmap {
        val w = img.width / 2; val h = img.height / 2
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yB = yP.buffer; val uB = uP.buffer; val vB = vP.buffer
        val ow = if (rotation == 90 || rotation == 270) h else w
        val oh = if (rotation == 90 || rotation == 270) w else h
        val out = IntArray(ow * oh)
        for (y in 0 until h) for (x in 0 until w) {
            val sx = x * 2; val sy = y * 2
            val yy = yB.get(sy * yP.rowStride + sx * yP.pixelStride).toInt() and 0xFF
            val ci = (sy / 2) * uP.rowStride + (sx / 2) * uP.pixelStride
            val u = (uB.get(ci).toInt() and 0xFF) - 128
            val v = (vB.get((sy / 2) * vP.rowStride + (sx / 2) * vP.pixelStride).toInt() and 0xFF) - 128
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
    fun toSourceImage(xr: Float, yr: Float, rotation: Int, srcW: Int, srcH: Int): Pair<Float, Float> {
        val w = srcW / 2f; val h = srcH / 2f // half-res source dims
        val (x, y) = when (rotation) {
            90 -> yr to (h - 1 - xr)
            180 -> (w - 1 - xr) to (h - 1 - yr)
            270 -> (w - 1 - yr) to xr
            else -> xr to yr
        }
        return (x * 2) to (y * 2)
    }
}
