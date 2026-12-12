package com.roommapper.core

import java.util.Random
import kotlin.math.*

/**
 * Fuses a learned single-image depth network (relative INVERSE depth, e.g. MiDaS) with ARCore metric depth:
 * per frame, robustly fit  1/d = s * rel + t  on pixels where ARCore is confident, then fill pixels ARCore has no
 * value for (textureless walls/floor) with the scaled prediction. Strict gates keep hallucinated geometry out.
 */
object DepthCompletion {
    class Result(
        /** Metric depth (metres) for every pixel (NaN where nothing is available). */
        val depth: FloatArray,
        /** True where the value comes from the network (filled), false where it is ARCore's own. */
        val filled: BooleanArray,
        val scale: Double, val shift: Double, val inlierRatio: Double, val rmsRel: Double,
    )

    data class Params(
        val minArcorePixels: Int = 400,
        val minInlierRatio: Double = 0.55,
        val maxRmsRel: Double = 0.08,        // RMS relative depth error of the fit on inliers
        val inlierRel: Double = 0.06,        // inlier threshold: 6% of depth
        val fillSlack: Double = 0.35,        // filled depth must be within this fraction of the median ARCore depth in the window
        val fillRadius: Int = 12,            // only fill within this many pixels of valid ARCore depth
        val minDepth: Double = 0.3, val maxDepth: Double = 6.0,
        val maxEdgeJump: Double = 0.08,      // skip pixels next to >8% depth jumps (flying pixels)
        val ransacIters: Int = 150, val seed: Long = 3,
    )

    /**
     * @param arMm DEPTH16 millimetres ([w]*[h], row stride [rowStride] shorts); 0 = invalid
     * @param conf optional 0..255 confidence, row stride [confStride]
     * @param rel network output resampled to the depth grid ([w]*[h], higher = closer)
     */
    fun complete(
        arMm: ShortArray, rowStride: Int, conf: ByteArray?, confStride: Int,
        rel: FloatArray, w: Int, h: Int, p: Params = Params(), minConf: Int = 100,
    ): Result? {
        val n = w * h
        val ar = FloatArray(n) { Float.NaN }
        var valid = 0
        for (y in 0 until h) for (x in 0 until w) {
            val d = (arMm[y * rowStride + x].toInt() and 0xFFFF) * 0.001f
            val ok = d in p.minDepth.toFloat()..p.maxDepth.toFloat() && (conf == null || (conf[y * confStride + x].toInt() and 0xFF) >= minConf)
            if (ok) { ar[y * w + x] = d; valid++ }
        }
        if (valid < p.minArcorePixels) return null

        // ---- robust affine fit in inverse-depth space
        val xs = DoubleArray(valid); val ys = DoubleArray(valid); val ds = DoubleArray(valid)
        var k = 0
        for (i in 0 until n) if (!ar[i].isNaN() && rel[i].isFinite()) { xs[k] = rel[i].toDouble(); ys[k] = 1.0 / ar[i]; ds[k] = ar[i].toDouble(); k++ }
        if (k < p.minArcorePixels) return null
        val rnd = Random(p.seed)
        val sortedX = xs.copyOf(k).also { it.sort() }
        val range = sortedX[(k * 0.95).toInt().coerceAtMost(k - 1)] - sortedX[(k * 0.05).toInt()]
        if (range < 1e-9) return null
        // a valid fit needs inliers spread over a good part of the network's value range (not one cluster)
        fun inliers(s: Double, t: Double): Int {
            var c = 0; var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
            for (i in 0 until k) { val inv = s * xs[i] + t
                if (inv > 1e-3 && abs(1.0 / inv - ds[i]) <= p.inlierRel * ds[i]) { c++; lo = min(lo, xs[i]); hi = max(hi, xs[i]) } }
            return if (hi - lo >= 0.3 * range) c else 0
        }
        var bestS = 0.0; var bestT = 0.0; var best = -1
        repeat(p.ransacIters) {
            val a = rnd.nextInt(k); val b = rnd.nextInt(k)
            if (abs(xs[a] - xs[b]) < 0.2 * range) return@repeat
            val s = (ys[a] - ys[b]) / (xs[a] - xs[b]); val t = ys[a] - s * xs[a]
            if (s <= 0) return@repeat
            val c = inliers(s, t); if (c > best) { best = c; bestS = s; bestT = t }
        }
        if (best <= 0) return null
        // refit on inliers (least squares in inverse-depth space), twice
        for (r in 0 until 2) {
            var sw = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
            for (i in 0 until k) { val inv = bestS * xs[i] + bestT
                if (inv > 1e-3 && abs(1.0 / inv - ds[i]) <= p.inlierRel * ds[i]) { sw += 1; sx += xs[i]; sy += ys[i]; sxx += xs[i] * xs[i]; sxy += xs[i] * ys[i] } }
            val den = sw * sxx - sx * sx
            if (sw < 10 || abs(den) < 1e-12) return null
            bestS = (sw * sxy - sx * sy) / den; bestT = (sy - bestS * sx) / sw
        }
        if (bestS <= 0) return null // wrong polarity: network not usable for this frame
        var inl = 0; var se = 0.0
        for (i in 0 until k) { val inv = bestS * xs[i] + bestT
            if (inv > 1e-3) { val e = (1.0 / inv - ds[i]) / ds[i]; if (abs(e) <= p.inlierRel) { inl++; se += e * e } } }
        val ratio = inl.toDouble() / k; val rms = if (inl > 0) sqrt(se / inl) else 1.0
        if (ratio < p.minInlierRatio || rms > p.maxRmsRel) return null

        // ---- dense depth; fill only near valid ARCore pixels (integral image of validity)
        val dense = FloatArray(n) { Float.NaN }
        for (i in 0 until n) {
            if (rel[i].isFinite()) { val inv = bestS * rel[i] + bestT; if (inv > 1e-3) { val d = 1.0 / inv; if (d in p.minDepth..p.maxDepth) dense[i] = d.toFloat() } }
        }
        val integ = IntArray((w + 1) * (h + 1))
        for (y in 0 until h) { var row = 0; for (x in 0 until w) { row += if (ar[y * w + x].isNaN()) 0 else 1; integ[(y + 1) * (w + 1) + x + 1] = integ[y * (w + 1) + x + 1] + row } }
        fun nearValid(x: Int, y: Int): Boolean {
            val x0 = max(0, x - p.fillRadius); val x1 = min(w - 1, x + p.fillRadius); val y0 = max(0, y - p.fillRadius); val y1 = min(h - 1, y + p.fillRadius)
            return integ[(y1 + 1) * (w + 1) + x1 + 1] - integ[y0 * (w + 1) + x1 + 1] - integ[(y1 + 1) * (w + 1) + x0] + integ[y0 * (w + 1) + x0] > 0
        }
        val out = FloatArray(n) { Float.NaN }; val filled = BooleanArray(n)
        val nbr = ArrayList<Float>()
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (!ar[i].isNaN()) { out[i] = ar[i]; continue }
            val d = dense[i]; if (d.isNaN() || !nearValid(x, y)) continue
            // reject pixels beside strong depth discontinuities (the network blurs edges)
            var edge = false
            for ((dx, dy) in NB) { val xx = x + dx; val yy = y + dy
                if (xx in 0 until w && yy in 0 until h) { val e = dense[yy * w + xx]; if (!e.isNaN() && abs(e - d) > p.maxEdgeJump * d) { edge = true; break } } }
            if (edge) continue
            // consistency with local metric depth: a hole is only plausibly the same surface set as its neighbours
            // (glass / see-through regions read very differently in the network and must stay empty)
            nbr.clear()
            for (yy in max(0, y - p.fillRadius)..min(h - 1, y + p.fillRadius) step 2) for (xx in max(0, x - p.fillRadius)..min(w - 1, x + p.fillRadius) step 2) {
                val a = ar[yy * w + xx]; if (!a.isNaN()) nbr.add(a) }
            if (nbr.isEmpty()) continue
            nbr.sort(); val med = nbr[nbr.size / 2]
            if (abs(d - med) > p.fillSlack * med) continue
            out[i] = d; filled[i] = true
        }
        return Result(out, filled, bestS, bestT, ratio, rms)
    }
    private val NB = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 2 to 0, -2 to 0, 0 to 2, 0 to -2)
}
