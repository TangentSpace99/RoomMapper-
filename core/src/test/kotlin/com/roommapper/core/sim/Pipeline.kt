package com.roommapper.core.sim

import com.roommapper.core.*
import java.util.Random
import kotlin.math.*

data class SimConfig(
    val mono: Boolean = false,
    val drift: Boolean = true,
    val loopClosure: Boolean = true,
    val posSigma: Double = 0.012, val yawSigmaDeg: Double = 0.35,
    val frameStride: Int = 1,
    val params: AnalyzerParams = AnalyzerParams(),
    val seed: Long = 1,
)

class SimRun(val house: House, val room: CapturedRoom?, val frames: Int, val monoUsed: Int, val monoFilled: Long, val ps: PointSet? = null)

object Pipeline {
    fun run(house: House, cfg: SimConfig): SimRun {
        val rnd = Random(house.seed * 31 + cfg.seed)
        val cam = Cam()
        val truth = Trajectory.plan(house, rnd)
        val est = if (cfg.drift) Trajectory.drift(truth, rnd, cfg.posSigma, cfg.yawSigmaDeg) else truth
        val store = SubmapStore(0.04)
        val anchors = HashMap<Int, Pair<FloatArray, FloatArray>>() // id -> (estPose, truePose)
        var cur = -1; var framesInAnchor = 0
        var monoUsed = 0; var monoFilled = 0L
        val naive = !cfg.loopClosure
        for (i in truth.indices step cfg.frameStride) {
            val r = Renderer.render(house, cam, truth[i])
            val ar = Sensors.arcore(r, cam, rnd)
            val camEst = est[i].matrix()
            if (naive) { // single world-frame map, no anchors
                val acc = store.accumulatorFor(0, Mat4.identity())
                integrate(acc, ar, cam, camEst, r, rnd, cfg, { monoUsed++ }, { monoFilled += it })
                continue
            }
            if (cur < 0 || ++framesInAnchor > 25) { cur++; framesInAnchor = 0; anchors[cur] = camEst to truth[i].matrix(); store.accumulatorFor(cur, camEst) }
            val local = Mat4.mul(Mat4.invertRigid(anchors[cur]!!.first), camEst)
            integrate(store.accumulatorFor(cur, anchors[cur]!!.first), ar, cam, local, r, rnd, cfg, { monoUsed++ }, { monoFilled += it })
        }
        if (!naive) { // loop closure: anchors snap to (nearly) true poses
            store.updatePoses(anchors.mapValues { (_, v) -> v.second.copyOf().also { it[12] += (rnd.nextGaussian() * 0.01).toFloat(); it[14] += (rnd.nextGaussian() * 0.01).toFloat() } })
        }
        val merged = store.merged(2f)
        val room = RoomAnalyzer(cfg.params).analyze(merged)
        return SimRun(house, room, truth.size, monoUsed, monoFilled, merged)
    }

    private fun integrate(acc: PointAccumulator, ar: Sensors.ArDepth, cam: Cam, pose: FloatArray, r: Rendered, rnd: Random, cfg: SimConfig, onMono: () -> Unit, onFill: (Int) -> Unit) {
        DepthFusion.integrate(acc, ar.mm, cam.w, cam.h, cam.w, ar.conf, cam.w, cam.fx.toFloat(), cam.fy.toFloat(), cam.cx.toFloat(), cam.cy.toFloat(), pose)
        if (cfg.mono) {
            val rel = Sensors.mono(r, cam, rnd)
            val res = DepthCompletion.complete(ar.mm, cam.w, ar.conf, cam.w, rel, cam.w, cam.h, DepthCompletion.Params(minArcorePixels = 150, fillRadius = 6))
            if (res != null) {
                onMono(); onFill(res.filled.count { it })
                DepthFusion.integrateMetres(acc, res.depth, res.filled, cam.w, cam.h, cam.fx.toFloat(), cam.fy.toFloat(), cam.cx.toFloat(), cam.cy.toFloat(), pose, 0.6f)
            }
        }
    }
}

/** Ground-truth scoring. */
class Metrics(
    val found: Boolean, val closed: Boolean, val wallsOk: Boolean, val areaErr: Double, val cornerMean: Double, val cornerMax: Double,
    val doorTp: Int, val doorGtOpen: Int, val doorFp: Int, val winTp: Int, val winGt: Int, val winFp: Int,
    val objTp: Int, val objGt: Int, val objFp: Int, val catOk: Int,
)

object Score {
    fun evaluate(run: SimRun): Metrics {
        val h = run.house; val r = run.room
        if (r == null) return Metrics(false, false, false, 1.0, Double.NaN, Double.NaN, 0, h.openings.count { it.kind == OpeningKind.DOOR && !it.closed }, 0, 0, h.openings.count { it.kind == OpeningKind.WINDOW }, 0, 0, h.objects.size, 0, 0)
        val poly = r.floorPolygon
        val areaErr = if (poly.size >= 3) abs(r.floorArea - h.area) / h.area else 1.0
        val ce = if (poly.size >= 3) h.poly.map { g -> poly.minOf { it.dist(g) } } else emptyList()
        fun gtCenter(o: GtOpening): Vec2 { val a = h.poly[o.edge]; val b = h.poly[(o.edge + 1) % h.poly.size]; return a + (b - a).norm() * ((o.u0 + o.u1) / 2) }
        fun recCenters(k: OpeningKind) = r.walls.flatMap { w -> w.openings.filter { it.kind == k }.map { w.at((it.u0 + it.u1) / 2) } }
        val gtDoors = h.openings.filter { it.kind == OpeningKind.DOOR }; val gtWins = h.openings.filter { it.kind == OpeningKind.WINDOW }
        val recDoors = recCenters(OpeningKind.DOOR) + recCenters(OpeningKind.OPENING); val recWins = recCenters(OpeningKind.WINDOW)
        val doorTp = gtDoors.filter { !it.closed }.count { g -> recDoors.any { it.dist(gtCenter(g)) < 0.5 } }
        val doorFp = recDoors.count { c -> gtDoors.none { gtCenter(it).dist(c) < 0.6 } }
        val winTp = gtWins.count { g -> recWins.any { it.dist(gtCenter(g)) < 0.6 } }
        val winFp = recWins.count { c -> gtWins.none { gtCenter(it).dist(c) < 0.8 } }
        var oTp = 0; var cat = 0; val used = HashSet<String>()
        for (g in h.objects) {
            val m = r.objects.filter { it.id !in used }.minByOrNull { Vec2(it.center.x, it.center.z).dist(Vec2(g.center.x, g.center.z)) }
            if (m != null && Vec2(m.center.x, m.center.z).dist(Vec2(g.center.x, g.center.z)) < 0.6) { oTp++; used.add(m.id); if (m.category == g.category) cat++ }
        }
        return Metrics(true, r.closed, r.walls.size == h.poly.size, areaErr, ce.average().let { if (ce.isEmpty()) Double.NaN else it }, ce.maxOrNull() ?: Double.NaN,
            doorTp, gtDoors.count { !it.closed }, doorFp, winTp, gtWins.size, winFp, oTp, h.objects.size, r.objects.size - oTp, cat)
    }

    fun report(title: String, ms: List<Metrics>): String {
        fun rate(a: Int, b: Int) = if (b == 0) "n/a" else "%.0f%%".format(100.0 * a / b)
        val f = ms.filter { it.found }
        val sb = StringBuilder("== $title (${ms.size} houses) ==\n")
        sb.append("room found %s, outline closed %s, wall count exact %s\n".format(rate(f.size, ms.size), rate(ms.count { it.closed }, ms.size), rate(ms.count { it.wallsOk }, ms.size)))
        val ae = f.map { it.areaErr }.sorted(); val cm = f.map { it.cornerMean }.filter { !it.isNaN() }
        sb.append("area error median %.1f%%  p90 %.1f%%   corner error mean %.1f cm  max-corner p90 %.1f cm\n".format(100 * ae.getOrElse(ae.size / 2) { 0.0 }, 100 * ae.getOrElse((ae.size * 0.9).toInt().coerceAtMost(ae.size - 1)) { 0.0 }, 100 * (cm.average().takeIf { !it.isNaN() } ?: 0.0),
            100 * (f.map { it.cornerMax }.filter { !it.isNaN() }.sorted().let { l -> l.getOrElse((l.size * 0.9).toInt().coerceAtMost(maxOf(0, l.size - 1))) { 0.0 } })))
        sb.append("open doors: recall %s, false positives %d | windows: recall %s, FP %d\n".format(rate(ms.sumOf { it.doorTp }, ms.sumOf { it.doorGtOpen }), ms.sumOf { it.doorFp }, rate(ms.sumOf { it.winTp }, ms.sumOf { it.winGt }), ms.sumOf { it.winFp }))
        sb.append("objects: recall %s, FP %d, category accuracy of matched %s\n".format(rate(ms.sumOf { it.objTp }, ms.sumOf { it.objGt }), ms.sumOf { it.objFp }, rate(ms.sumOf { it.catOk }, ms.sumOf { it.objTp })))
        return sb.toString()
    }
}
