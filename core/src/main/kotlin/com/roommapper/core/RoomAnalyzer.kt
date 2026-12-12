package com.roommapper.core

import java.util.Random
import kotlin.math.*

data class AnalyzerParams(
    val cell: Double = 0.05,
    val bandHeight: Double = 0.25,
    val ransacIterations: Int = 400,
    val lineTol: Double = 0.06,
    val minWallLength: Double = 0.6,
    val maxGap: Double = 2.4,
    val maxWalls: Int = 32,
    val snapTolDeg: Double = 7.0,
    val cornerReach: Double = 1.2,
    val rasterCell: Double = 0.06,
    val minObjectFootprint: Double = 0.3,
    val minObjectHeight: Double = 0.3,
    val minObjectVoxels: Int = 30,
    val seed: Long = 7,
)

/**
 * Parametric room reconstruction from a fused world-frame point cloud (+Y up):
 * floor/ceiling levels -> wall line extraction (RANSAC) -> Manhattan snapping -> corner closure ->
 * openings (door / window / passage) -> object boxes with categories.
 */
class RoomAnalyzer(private val p: AnalyzerParams = AnalyzerParams()) {

    // ---------------------------------------------------------------- public API
    fun analyze(
        ps: PointSet,
        semantics: List<SemanticMap.Track> = emptyList(),
        id: String = "room",
        name: String = "Room",
        now: Long = 0L,
    ): CapturedRoom? {
        if (ps.size < 200) return null
        val (floor, ceil) = findLevels(ps) ?: return null
        val rawWalls = extractWalls(ps, floor, ceil)
        if (rawWalls.isEmpty()) return null
        val snapped = refineWithPoints(dropInnerParallel(snapOrientation(rawWalls)), ps, floor, ceil)
        val (loopWalls, polygon) = closeLoop(snapped) ?: buildLoop(closeCorners(snapped))
        val h = ceil - floor
        val walls = loopWalls.mapIndexed { i, s ->
            val base = Wall("wall-$i", s.a, s.b, h)
            val (ops, cov) = detectOpenings(ps, base, floor)
            base.copy(openings = ops, coverage = cov,
                confidence = if (cov >= 0.75) Confidence.HIGH else if (cov >= 0.45) Confidence.MEDIUM else Confidence.LOW)
        }
        val objs = detectObjects(ps, walls, polygon, floor, ceil, semantics)
        return CapturedRoom(id, name, floor, ceil, walls, objs, polygon, polygon.size >= 3, now)
    }

    // ---------------------------------------------------------------- levels
    internal fun findLevels(ps: PointSet): Pair<Double, Double>? {
        var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
        for (y in ps.y) { lo = min(lo, y); hi = max(hi, y) }
        if (hi - lo < 1.0f) return null
        val bin = 0.02
        val nb = ((hi - lo) / bin).toInt() + 1
        val hist = DoubleArray(nb)
        for (y in ps.y) hist[((y - lo) / bin).toInt().coerceIn(0, nb - 1)] += 1.0
        val sm = DoubleArray(nb) { i -> var s = 0.0; for (k in -2..2) s += hist.getOrElse(i + k) { 0.0 }; s }
        val peaks = ArrayList<Int>()
        for (i in 0 until nb) {
            var isMax = sm[i] > 0
            for (k in -6..6) { val j = i + k; if (j in 0 until nb && j != i && (sm[j] > sm[i] || (sm[j] == sm[i] && j < i))) { isMax = false; break } }
            if (isMax) peaks.add(i)
        }
        if (peaks.isEmpty()) return null
        val maxMass = peaks.maxOf { sm[it] }
        val floorPk = peaks.firstOrNull { sm[it] >= 0.15 * maxMass } ?: return null
        val floorY0 = lo + (floorPk + 0.5) * bin
        // refine floor: mean of points within 4cm
        var s = 0.0; var n = 0
        for (y in ps.y) if (abs(y - floorY0) < 0.04) { s += y; n++ }
        val floorY = if (n > 0) s / n else floorY0
        val ceilPk = peaks.lastOrNull { lo + (it + 0.5) * bin >= floorY + 2.0 && sm[it] >= 0.04 * maxMass }
        val ceilY = if (ceilPk != null) {
            val c0 = lo + (ceilPk + 0.5) * bin
            var s2 = 0.0; var n2 = 0
            for (y in ps.y) if (abs(y - c0) < 0.04) { s2 += y; n2++ }
            if (n2 > 0) s2 / n2 else c0
        } else {
            val ys = ps.y.filter { it > floorY + 1.0 }.sorted()
            if (ys.isEmpty()) floorY + 2.5 else (ys[(ys.size * 0.98).toInt().coerceAtMost(ys.size - 1)].toDouble()).coerceIn(floorY + 2.0, floorY + 4.5)
        }
        if (ceilY - floorY < 1.8) return null
        return floorY to ceilY
    }

    // ---------------------------------------------------------------- walls
    internal class Seg(var a: Vec2, var b: Vec2, val inliers: List<Vec2>, val snapped: Boolean = false) {
        val dir get() = (b - a).norm()
        val len get() = a.dist(b)
    }

    private fun ckey(ix: Int, iz: Int) = (ix.toLong() shl 32) xor (iz.toLong() and 0xffffffffL)

    internal fun extractWalls(ps: PointSet, floor: Double, ceil: Double): List<Seg> {
        val h = ceil - floor
        val bandStart = 0.25
        val nb = max(1, floor((h - 0.1 - bandStart) / p.bandHeight).toInt())
        val upperFrom = floor + max(1.9, h - 0.5)
        val masks = HashMap<Long, IntArray>() // [bandMask, upper]
        val inv = 1.0 / p.cell
        for (i in 0 until ps.size) {
            val y = ps.y[i] - floor
            if (y < bandStart || y > h - 0.05) continue
            val ix = floor(ps.x[i] * inv).toInt(); val iz = floor(ps.z[i] * inv).toInt()
            val e = masks.getOrPut(ckey(ix, iz)) { IntArray(3) }
            val b = ((y - bandStart) / p.bandHeight).toInt()
            if (b < nb) e[0] = e[0] or (1 shl b)
            if (ps.y[i] >= upperFrom) e[1] = 1
            e[2] = ix; // unused
        }
        val cx = ArrayList<Double>(); val cz = ArrayList<Double>()
        val needHigh = ceil(0.7 * nb).toInt(); val needLow = max(3, ceil(0.45 * nb).toInt())
        for ((k, v) in masks) {
            val ix = (k shr 32).toInt(); val iz = k.toInt()
            val pc = Integer.bitCount(v[0])
            if (pc >= needHigh || (v[1] == 1 && pc >= needLow)) { cx.add((ix + 0.5) * p.cell); cz.add((iz + 0.5) * p.cell) }
        }
        val n = cx.size
        if (n < 10) return emptyList()
        val X = cx.toDoubleArray(); val Z = cz.toDoubleArray()
        val alive = BooleanArray(n) { true }
        var aliveCount = n
        val rnd = Random(p.seed)
        val out = ArrayList<Seg>()
        val minInl = max(8, (p.minWallLength / p.cell * 0.5).toInt())
        var attempts = 0
        while (out.size < p.maxWalls && aliveCount >= minInl && attempts++ < p.maxWalls * 3) {
            val idx = IntArray(aliveCount); var k = 0
            for (i in 0 until n) if (alive[i]) idx[k++] = i
            var bestCnt = 0; var bpx = 0.0; var bpz = 0.0; var bdx = 1.0; var bdz = 0.0
            repeat(p.ransacIterations) {
                val a = idx[rnd.nextInt(idx.size)]; val b = idx[rnd.nextInt(idx.size)]
                val dx = X[b] - X[a]; val dz = Z[b] - Z[a]; val l = hypot(dx, dz)
                if (l < 0.4) return@repeat
                val ux = dx / l; val uz = dz / l
                var c = 0
                for (j in idx) { if (abs((X[j] - X[a]) * -uz + (Z[j] - Z[a]) * ux) <= p.lineTol) c++ }
                if (c > bestCnt) { bestCnt = c; bpx = X[a]; bpz = Z[a]; bdx = ux; bdz = uz }
            }
            if (bestCnt < minInl) break
            // refine
            var px = bpx; var pz = bpz; var dx = bdx; var dz = bdz
            var inl: List<Int> = emptyList()
            for (it in 0 until 4) {
                val tol = p.lineTol + 0.01
                inl = idx.filter { abs((X[it] - px) * -dz + (Z[it] - pz) * dx) <= tol }
                if (inl.size < 4) break
                val (c, d) = Geom.fitLine(inl.map { Vec2(X[it], Z[it]) })
                px = c.x; pz = c.z; dx = d.x; dz = d.z
            }
            if (inl.size < 4) break
            // project, split in runs separated by gaps > maxGap
            val ts = inl.map { (X[it] - px) * dx + (Z[it] - pz) * dz to it }.sortedBy { it.first }
            val runs = ArrayList<List<Pair<Double, Int>>>()
            var cur = ArrayList<Pair<Double, Int>>()
            for (e in ts) { if (cur.isNotEmpty() && e.first - cur.last().first > p.maxGap) { runs.add(cur); cur = ArrayList() }; cur.add(e) }
            if (cur.isNotEmpty()) runs.add(cur)
            val c0 = Vec2(px, pz); val d0 = Vec2(dx, dz)
            for (r in runs) {
                val span = r.last().first - r.first().first
                if (span >= p.minWallLength && r.size >= 0.35 * span / p.cell) {
                    out.add(Seg(c0 + d0 * r.first().first, c0 + d0 * r.last().first, r.map { Vec2(X[it.second], Z[it.second]) }))
                }
                val t0 = r.first().first - 0.1; val t1 = r.last().first + 0.1
                for (i in idx) if (alive[i]) {
                    val t = (X[i] - px) * dx + (Z[i] - pz) * dz
                    if (t in t0..t1 && abs((X[i] - px) * -dz + (Z[i] - pz) * dx) <= 0.1) { alive[i] = false; aliveCount-- }
                }
            }
            for (i in inl) if (alive[i]) { alive[i] = false; aliveCount-- }
        }
        return out
    }

    internal fun snapOrientation(segs: List<Seg>): List<Seg> {
        var sr = 0.0; var si = 0.0; var total = 0.0
        for (s in segs) { val th = atan2(s.dir.z, s.dir.x); sr += s.len * cos(4 * th); si += s.len * sin(4 * th); total += s.len }
        if (total <= 0) return segs
        val phi = atan2(si, sr) / 4
        val tol = Math.toRadians(p.snapTolDeg)
        var near = 0.0
        for (s in segs) if (abs(Geom.angleDiffMod(atan2(s.dir.z, s.dir.x), phi, PI / 2)) < tol) near += s.len
        if (near / total < 0.6) return segs
        return segs.map { s ->
            val th = atan2(s.dir.z, s.dir.x)
            val r = Geom.angleDiffMod(th, phi, PI / 2)
            if (abs(r) >= tol) s else {
                val snapped = th - r
                val d = Vec2(cos(snapped), sin(snapped))
                val nrm = d.perp()
                val off = s.inliers.sumOf { it.dot(nrm) } / s.inliers.size
                val mid = (s.a + s.b) * 0.5
                val t0 = (s.a - mid).dot(d); val t1 = (s.b - mid).dot(d)
                val base = nrm * off + d * mid.dot(d)
                Seg(base + d * t0, base + d * t1, s.inliers, true)
            }
        }
    }

    private fun distToSeg(q: Vec2, a: Vec2, b: Vec2): Double {
        val ab = b - a; val l2 = ab.dot(ab)
        val t = if (l2 < 1e-12) 0.0 else ((q - a).dot(ab) / l2).coerceIn(0.0, 1.0)
        return q.dist(a + ab * t)
    }

    /**
     * Tall furniture against a wall produces a second, parallel 'wall' in front of the real one.
     * Drop the shorter line that lies on the same side of the room centre but closer to it.
     */
    internal fun dropInnerParallel(segs: List<Seg>): List<Seg> {
        if (segs.size < 3) return segs
        val cen = segs.fold(Vec2(0.0, 0.0)) { a, s -> a + (s.a + s.b) * 0.5 } * (1.0 / segs.size)
        val drop = HashSet<Int>()
        for (i in segs.indices) for (j in segs.indices) {
            if (i == j || i in drop || j in drop) continue
            val si = segs[i]; val sj = segs[j]
            if (abs(si.dir.cross(sj.dir)) > 0.087) continue
            val n = sj.dir.perp()
            val offJ = (sj.a - si.a).dot(n)             // si -> sj plane distance (sj is the 'outer' candidate)
            val dI = (si.a - cen).dot(n); val dJ = (sj.a - cen).dot(n)
            if (abs(offJ) !in 0.12..0.85 || dI * dJ <= 0 || abs(dJ) <= abs(dI)) continue
            val t0 = max(min((si.a - sj.a).dot(sj.dir), (si.b - sj.a).dot(sj.dir)), 0.0)
            val t1 = min(max((si.a - sj.a).dot(sj.dir), (si.b - sj.a).dot(sj.dir)), sj.len)
            if (t1 - t0 >= 0.5 * si.len && si.len <= 0.9 * sj.len) drop.add(i)
        }
        return segs.filterIndexed { i, _ -> i !in drop }
    }

    /**
     * Sub-centimetre wall planes: re-fit each wall on the fused 3D points in a thin band around it
     * (above clutter height), using robust trimming; keeps snapped directions, refits free ones.
     */
    internal fun refineWithPoints(segs: List<Seg>, ps: PointSet, floor: Double, ceil: Double): List<Seg> {
        val y0 = floor + 0.4; val y1 = ceil - 0.3
        return segs.map { s ->
            var d = s.dir; var n = d.perp(); var off = (s.a).dot(n)
            val tA = s.a.dot(d); val tB = s.b.dot(d)
            for (iter in 0 until 3) {
                val band = if (iter == 0) 0.08 else 0.045
                val perp = ArrayList<Double>(); val ts = ArrayList<Double>(); val pts = ArrayList<Vec2>()
                for (i in 0 until ps.size) {
                    val y = ps.y[i]; if (y < y0 || y > y1) continue
                    val q = Vec2(ps.x[i].toDouble(), ps.z[i].toDouble())
                    val t = q.dot(d); if (t < tA - 0.1 || t > tB + 0.1) continue
                    val e = q.dot(n) - off
                    if (abs(e) <= band) { perp.add(q.dot(n)); ts.add(t); pts.add(q) }
                }
                if (perp.size < 30) break
                perp.sort(); off = perp[perp.size / 2]
                if (!s.snapped && iter < 2) {
                    val (c, dd) = Geom.fitLine(pts)
                    d = if (dd.dot(d) >= 0) dd else dd * -1.0; n = d.perp(); off = c.dot(n)
                }
            }
            val a = d * s.a.dot(d) + n * off
            val b = d * s.b.dot(d) + n * off
            Seg(a, b, s.inliers, s.snapped)
        }
    }

    internal fun closeCorners(segs: List<Seg>): List<Seg> {
        val moves = HashMap<Pair<Int, Int>, Vec2>()
        for (i in segs.indices) for (end in 0..1) {
            val e = if (end == 0) segs[i].a else segs[i].b
            var best: Vec2? = null; var bestScore = Double.MAX_VALUE
            for (j in segs.indices) {
                if (j == i) continue
                if (abs(segs[i].dir.cross(segs[j].dir)) < 0.42) continue
                val x = Geom.intersect(segs[i].a, segs[i].dir, segs[j].a, segs[j].dir) ?: continue
                val de = x.dist(e); val dj = distToSeg(x, segs[j].a, segs[j].b)
                if (de > p.cornerReach || dj > p.cornerReach) continue
                // the extension must go outwards or be small (don't swallow the wall)
                if (de + dj < bestScore) { bestScore = de + dj; best = x }
            }
            if (best != null) moves[i to end] = best
        }
        return segs.mapIndexed { i, s -> Seg(moves[i to 0] ?: s.a, moves[i to 1] ?: s.b, s.inliers) }
    }

    /**
     * Global loop search on wall lines: depth-first over corner links (line intersections near the exit end of
     * one wall and on/near the next wall); picks the cycle with the most supported wall length minus a
     * penalty for bridged gaps. Dead-end stubs (e.g. a hallway seen through an open door) cannot close a
     * cycle and are dropped instead of capturing a corner; walls overshooting a T-junction are trimmed.
     */
    internal fun closeLoop(segs: List<Seg>): Pair<List<Seg>, List<Vec2>>? {
        val n = segs.size
        if (n < 3 || n > 24) return null
        val reach = max(p.cornerReach, 2.0)
        class Link(val j: Int, val ej: Int, val x: Vec2, val gap: Double)
        val links = Array(n) { Array(2) { ArrayList<Link>() } }
        for (i in 0 until n) for (ei in 0..1) {
            val e = if (ei == 0) segs[i].a else segs[i].b
            for (j in 0 until n) {
                if (j == i || abs(segs[i].dir.cross(segs[j].dir)) < 0.42) continue
                val x = Geom.intersect(segs[i].a, segs[i].dir, segs[j].a, segs[j].dir) ?: continue
                // x must lie beyond (or near) i's exit end, not inside i (that would reverse the wall)
                if ((x - e).dot(if (ei == 0) segs[i].dir * -1.0 else segs[i].dir) < -0.15) continue
                val gi = x.dist(e); if (gi > reach) continue
                val dj = distToSeg(x, segs[j].a, segs[j].b)
                if (dj > reach) continue
                val tj = (x - segs[j].a).dot(segs[j].dir)
                val inside = dj < 0.1 && tj > 0.2 && tj < segs[j].len - 0.2
                for (ej in 0..1) {
                    val entry = if (ej == 0) segs[j].a else segs[j].b
                    val ge = x.dist(entry)
                    if (inside) { if (ge < 0.5) continue } // keep >= 0.5 m of the wall after the junction
                    else if (ge > dj + 1e-6 && ge > 0.15 + dj) continue // outside: enter at the nearer end only
                    links[i][ei].add(Link(j, ej, x, gi + (if (inside) 0.0 else dj)))
                }
            }
        }
        // evidence for an edge = inliers of walls collinear with it (not of unrelated walls that merely pass nearby)
        val coll = Array(n) { i -> segs.filter { t -> abs(segs[i].dir.cross(t.dir)) < 0.087 && abs((t.a - segs[i].a).dot(segs[i].dir.perp())) < 0.12 }
            .flatMap { it.inliers }.distinct() }
        fun evaluate(c: List<Vec2>, sg: List<Int>): Double {
            val m = c.size
            for (i in 0 until m) for (k in i + 1 until m) { // simple polygon only
                if (k == i + 1 || (i == 0 && k == m - 1)) continue
                if (Geom.segmentsIntersect(c[i], c[(i + 1) % m], c[k], c[(k + 1) % m])) return Double.NEGATIVE_INFINITY
            }
            var tot = 0.0
            for (i in 0 until m) {
                val a = c[i]; val b = c[(i + 1) % m]; val len = a.dist(b)
                val ab = (b - a).norm(); val ev = coll[sg[i]].filter { distToSeg(it, a, b) <= 0.08 }.map { floor((it - a).dot(ab) / p.cell).toInt() }.distinct().size * p.cell
                tot += min(ev, len) - max(0.0, len - ev)
            }
            return tot
        }
        var best: List<Triple<Int, Int, Vec2>>? = null; var bestScore = 0.0; var budget = 400_000
        val used = BooleanArray(n)
        val path = ArrayList<Triple<Int, Int, Vec2>>() // (seg, entry end, entry corner)
        fun dfs(start: Int, startEntry: Int, cur: Int, exitEnd: Int, score: Double) {
            if (budget-- <= 0) return
            val cIn = path.last().third
            for (l in links[cur][exitEnd]) {
                val sc = score + cIn.dist(l.x) - 0.7 * l.gap
                if (l.j == start && l.ej == startEntry && path.size >= 3) {
                    val cand = ArrayList(path); cand[0] = Triple(start, startEntry, l.x)
                    val poly = cand.map { it.third }
                    if (abs(Geom.polygonArea(poly)) >= 1.0) { val v = evaluate(poly, cand.map { it.first }); if (v > bestScore) { bestScore = v; best = cand } }
                    continue
                }
                if (used[l.j] || l.j == start) continue
                used[l.j] = true; path.add(Triple(l.j, l.ej, l.x))
                dfs(start, startEntry, l.j, 1 - l.ej, sc)
                path.removeAt(path.size - 1); used[l.j] = false
            }
        }
        for (s in 0 until n) for (entry in 0..1) {
            used.fill(false); path.clear()
            used[s] = true; path.add(Triple(s, entry, if (entry == 0) segs[s].a else segs[s].b))
            dfs(s, entry, s, 1 - entry, 0.0)
        }
        val b = best ?: return null
        val m = b.size
        val out = ArrayList<Seg>()
        for (k in 0 until m) out.add(Seg(b[k].third, b[(k + 1) % m].third, segs[b[k].first].inliers))
        var loop: List<Seg> = out; var poly = out.map { it.a }
        if (Geom.polygonArea(poly) < 0) { loop = out.reversed().map { Seg(it.b, it.a, it.inliers) }; poly = loop.map { it.a } }
        return loop to poly
    }

    /** Chain walls into the longest closed loop; returns CCW-directed walls and polygon, or all walls (inward-facing) if no loop. */
    internal fun buildLoop(segs: List<Seg>): Pair<List<Seg>, List<Vec2>> {
        val tol = 0.1
        var bestLoop: List<Seg>? = null; var bestPer = 0.0
        for (start in segs.indices) for (flip in 0..1) {
            val used = BooleanArray(segs.size)
            val loop = ArrayList<Seg>()
            val s0 = if (flip == 0) Seg(segs[start].a, segs[start].b, segs[start].inliers) else Seg(segs[start].b, segs[start].a, segs[start].inliers)
            used[start] = true; loop.add(s0)
            var cur = s0.b
            var closed = false
            while (loop.size <= segs.size) {
                if (loop.size >= 3 && cur.dist(s0.a) < tol) { closed = true; break }
                var pick = -1; var pickFlip = false; var pd = tol
                for (j in segs.indices) if (!used[j]) {
                    val da = segs[j].a.dist(cur); val db = segs[j].b.dist(cur)
                    if (da < pd) { pd = da; pick = j; pickFlip = false }
                    if (db < pd) { pd = db; pick = j; pickFlip = true }
                }
                if (pick < 0) break
                used[pick] = true
                loop.add(if (!pickFlip) Seg(segs[pick].a, segs[pick].b, segs[pick].inliers) else Seg(segs[pick].b, segs[pick].a, segs[pick].inliers))
                cur = loop.last().b
            }
            if (closed) { val per = loop.sumOf { it.len }; if (per > bestPer) { bestPer = per; bestLoop = loop } }
        }
        if (bestLoop != null) {
            var loop: List<Seg> = bestLoop
            var poly = loop.map { it.a }
            if (Geom.polygonArea(poly) < 0) {
                loop = loop.reversed().map { Seg(it.b, it.a, it.inliers) }
                poly = loop.map { it.a }
            }
            return loop to poly
        }
        // open outline: orient each wall towards the centroid of all wall midpoints
        val cen = segs.fold(Vec2(0.0, 0.0)) { acc, s -> acc + (s.a + s.b) * 0.5 } * (1.0 / segs.size)
        return segs.map { s -> if ((cen - s.a).dot(s.dir.perp()) >= 0) s else Seg(s.b, s.a, s.inliers) } to emptyList()
    }

    // ---------------------------------------------------------------- openings
    internal fun detectOpenings(ps: PointSet, w: Wall, floor: Double): Pair<List<Opening>, Double> {
        val rc = p.rasterCell
        val L = w.length; val H = w.height
        val y0 = 0.06 // raster starts above the floor surface so floor points do not mask door gaps
        val nu = ceil(L / rc).toInt(); val nv = ceil((H - y0) / rc).toInt()
        if (nu < 4 || nv < 8) return emptyList<Opening>() to 0.0
        val occ = Array(nu) { BooleanArray(nv) }
        val d = w.dir; val n = w.normal
        val behind = IntArray(nu)
        for (i in 0 until ps.size) {
            val rx = ps.x[i] - w.start.x; val rz = ps.z[i] - w.start.z
            val t = rx * d.x + rz * d.z; if (t < 0 || t >= L) continue
            val s = rx * n.x + rz * n.z
            val y = ps.y[i] - floor
            val u = (t / rc).toInt()
            if (abs(s) <= 0.12) { if (y >= y0 && y < H) occ[u][((y - y0) / rc).toInt().coerceIn(0, nv - 1)] = true }
            else if (s < -0.2 && s > -4.0 && y in 0.3..1.7) behind[u]++
        }
        // drop isolated cells, then 3x3 closing to fill pinholes
        val clean = Array(nu) { u -> BooleanArray(nv) { v ->
            occ[u][v] && (-1..1).any { du -> (-1..1).any { dv -> (du != 0 || dv != 0) && occ.getOrNull(u + du)?.getOrNull(v + dv) == true } } } }
        val dil = Array(nu) { u -> BooleanArray(nv) { v -> (-1..1).any { du -> (-1..1).any { dv -> clean.getOrNull(u + du)?.getOrNull(v + dv) == true } } } }
        val cl = Array(nu) { u -> BooleanArray(nv) { v -> (-1..1).all { du -> (-1..1).all { dv ->
            val uu = u + du; val vv = v + dv
            if (uu !in 0 until nu || vv !in 0 until nv) true else dil[uu][vv] } } } }
        var occCount = 0
        for (u in 0 until nu) for (v in 0 until nv) if (cl[u][v]) occCount++
        val frac0 = occCount.toDouble() / (nu * nv)
        if (frac0 < 0.3) return emptyList<Opening>() to frac0
        val comp = Array(nu) { IntArray(nv) { -1 } }
        val found = ArrayList<Opening>()
        var openCells = 0
        val dq = ArrayDeque<Int>()
        for (u0 in 0 until nu) for (v0 in 0 until nv) {
            if (cl[u0][v0] || comp[u0][v0] >= 0) continue
            var cnt = 0; var minU = u0; var maxU = u0; var minV = v0; var maxV = v0
            comp[u0][v0] = 1; dq.add(u0 * nv + v0)
            while (dq.isNotEmpty()) {
                val c = dq.removeFirst(); val u = c / nv; val v = c % nv; cnt++
                minU = min(minU, u); maxU = max(maxU, u); minV = min(minV, v); maxV = max(maxV, v)
                for ((du, dv) in DIRS4) { val uu = u + du; val vv = v + dv
                    if (uu in 0 until nu && vv in 0 until nv && !cl[uu][vv] && comp[uu][vv] < 0) { comp[uu][vv] = 1; dq.add(uu * nv + vv) } }
            }
            val bw = (maxU - minU + 1) * rc; val bh = (maxV - minV + 1) * rc
            val fill = cnt.toDouble() / ((maxU - minU + 1) * (maxV - minV + 1))
            if (cnt < 10 || fill < 0.8) continue
            val touchesFloor = minV == 0; val touchesTop = maxV == nv - 1
            val atWallEnd = minU == 0 || maxU == nu - 1
            fun ringOcc(): Double {
                var tot = 0; var occd = 0
                for (u in minU - 1..maxU + 1) for (v in minV - 1..maxV + 1) {
                    if (u in minU..maxU && v in minV..maxV) continue
                    if (u !in 0 until nu || v !in 0 until nv) continue
                    tot++; if (cl[u][v]) occd++
                }
                return if (tot == 0) 0.0 else occd.toDouble() / tot
            }
            val sideOcc = { uc: Int ->
                if (uc !in 0 until nu) 1.0 else {
                    var t = 0; var o = 0
                    for (v in max(0, minV)..min(nv - 1, (1.6 / rc).toInt())) { t++; if (cl[uc][v]) o++ }
                    if (t == 0) 1.0 else o.toDouble() / t
                }
            }
            if (touchesFloor) {
                val dw = bw; val dh = bh
                if (dw < 0.5 || dw > 4.0 || dh + y0 < 1.6) continue
                val bounded = (atWallEnd || (sideOcc(minU - 1) > 0.6 && sideOcc(maxU + 1) > 0.6))
                if (!bounded) continue
                var ev = 0; for (u in minU..maxU) ev += behind[u]
                // no see-through evidence: accept only a clean, fully bounded, door-sized hole
                if (ev < 8 && !(dw in 0.6..1.3 && dh + y0 >= 1.8 && !touchesTop && ringOcc() >= 0.85)) continue
                val kind = if (touchesTop || dw > 1.4 || dh > 2.6) OpeningKind.OPENING else OpeningKind.DOOR
                found.add(Opening("", kind, minU * rc, (maxU + 1) * rc, 0.0, if (touchesTop) H else y0 + (maxV + 1) * rc,
                    if (ev > 40) Confidence.HIGH else if (ev >= 8) Confidence.MEDIUM else Confidence.LOW))
                openCells += cnt
            } else if (!touchesTop && !atWallEnd) {
                if (bw < 0.3 || bw > 3.2 || bh < 0.3 || bh > 2.0 || y0 + minV * rc < 0.25 || fill < 0.85) continue
                if (ringOcc() < 0.7) continue
                found.add(Opening("", OpeningKind.WINDOW, minU * rc, (maxU + 1) * rc, y0 + minV * rc, y0 + (maxV + 1) * rc, Confidence.MEDIUM))
                openCells += cnt
            }
        }
        val cov = (occCount.toDouble() / max(1, nu * nv - openCells)).coerceIn(0.0, 1.0)
        val sorted = found.sortedBy { it.u0 }.mapIndexed { i, o -> o.copy(id = "${w.id}-op$i") }
        return sorted to cov
    }

    // ---------------------------------------------------------------- objects
    private class Cluster(val pts: ArrayList<Int> = ArrayList())

    internal fun detectObjects(
        ps: PointSet, walls: List<Wall>, polygon: List<Vec2>, floor: Double, ceil: Double,
        sem: List<SemanticMap.Track>,
    ): List<RoomObject> {
        val g = 0.1; val inv = 1 / g
        val cells = HashMap<Triple<Int, Int, Int>, Cluster>()
        for (i in 0 until ps.size) {
            val y = ps.y[i] - floor
            if (y < 0.1 || y > ceil - floor - 0.2) continue
            val q = Vec2(ps.x[i].toDouble(), ps.z[i].toDouble())
            var nearWall = false
            for (w in walls) {
                val t = (q - w.start).dot(w.dir)
                if (t >= -0.3 && t <= w.length + 0.3 && abs((q - w.start).dot(w.normal)) <= 0.13) { nearWall = true; break }
            }
            if (nearWall) continue
            if (polygon.size >= 3 && !Geom.pointInPolygon(q, polygon)) continue
            cells.getOrPut(Triple(floor(q.x * inv).toInt(), floor(y * inv).toInt(), floor(q.z * inv).toInt())) { Cluster() }.pts.add(i)
        }
        // connected components over 26-neighbourhood
        val seen = HashSet<Triple<Int, Int, Int>>()
        val clusters = ArrayList<List<Int>>()
        for (k in cells.keys) {
            if (!seen.add(k)) continue
            val stack = ArrayDeque<Triple<Int, Int, Int>>(); stack.add(k)
            val pts = ArrayList<Int>()
            while (stack.isNotEmpty()) {
                val c = stack.removeLast(); pts.addAll(cells[c]!!.pts)
                for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                    if (dx == 0 && dy == 0 && dz == 0) continue
                    val nk = Triple(c.first + dx, c.second + dy, c.third + dz)
                    if (nk in cells && seen.add(nk)) stack.add(nk)
                }
            }
            if (pts.size >= p.minObjectVoxels) clusters.add(pts)
        }
        val wallAngles = walls.map { atan2(it.dir.z, it.dir.x) }
        class Box(val cx: Double, val cz: Double, val w: Double, val d: Double, val yaw: Double, val yMin: Double, val yMax: Double, val n: Int, val lower: Double, val steps: Int)
        val boxes = ArrayList<Box>()
        for (c in clusters) {
            val xz = c.map { Vec2(ps.x[it].toDouble(), ps.z[it].toDouble()) }
            val ys = c.map { ps.y[it].toDouble() }
            val rect = Geom.minAreaRect(xz)
            var yaw = rect.yaw
            if (wallAngles.isNotEmpty()) {
                val near = wallAngles.minBy { abs(Geom.angleDiffMod(yaw, it, PI / 2)) }
                val r = Geom.angleDiffMod(yaw, near, PI / 2)
                if (abs(r) < Math.toRadians(12.0)) yaw = yaw - r
            }
            val e = Vec2(cos(yaw), sin(yaw)); val nn = e.perp()
            var u0 = 1e18; var u1 = -1e18; var v0 = 1e18; var v1 = -1e18
            for (q in xz) { val u = q.dot(e); val v = q.dot(nn); u0 = min(u0, u); u1 = max(u1, u); v0 = min(v0, v); v1 = max(v1, v) }
            // points within 13 cm of a wall were removed as 'wall': grow the box back to the wall surface
            for ((axis, isU) in listOf(e to true, nn to false)) for (sgn in intArrayOf(1, -1)) {
                for (wl in walls) {
                    if (abs(wl.dir.dot(axis)) > 0.05) continue
                    val pw = wl.start.dot(axis)
                    val face = if (isU) (if (sgn > 0) u1 else u0) else (if (sgn > 0) v1 else v0)
                    val gap = if (sgn > 0) pw - face else face - pw
                    val tc = (Vec2((u0 + u1) / 2, 0.0).let { ctr0 -> e * ctr0.x + nn * ((v0 + v1) / 2) } - wl.start).dot(wl.dir)
                    if (gap in -0.05..0.25 && tc in 0.0..wl.length) {
                        if (isU) { if (sgn > 0) u1 = pw else u0 = pw } else { if (sgn > 0) v1 = pw else v0 = pw }
                        break
                    }
                }
            }
            val w = u1 - u0; val dd = v1 - v0
            val yMin = ys.min(); val yMax = ys.max()
            if (max(w, dd) < p.minObjectFootprint || yMax - floor < p.minObjectHeight) continue
            if (yMin - floor > 1.6) continue // hanging fixture, not furniture
            val ctr = e * ((u0 + u1) / 2) + nn * ((v0 + v1) / 2)
            val mid = yMin + 0.5 * (yMax - yMin)
            val axis = if (w >= dd) e else nn
            boxes.add(Box(ctr.x, ctr.z, w, dd, yaw, yMin, yMax, c.size, ys.count { it < mid }.toDouble() / ys.size, stairSteps(xz, ys, axis, floor)))
        }
        val usedTracks = HashSet<SemanticMap.Track>()
        val objects = ArrayList<RoomObject>()
        for ((i, b) in boxes.withIndex()) {
            val grounded = b.yMin - floor <= 0.35
            val bottom = if (grounded) floor else b.yMin
            val h = b.yMax - bottom
            // semantic vote
            val votes = HashMap<Category, Double>()
            for (t in sem) {
                val rel = (Vec2(t.pos.x, t.pos.z) - Vec2(b.cx, b.cz))
                val e = Vec2(cos(b.yaw), sin(b.yaw))
                val lu = abs(rel.dot(e)); val lv = abs(rel.dot(e.perp()))
                if (lu <= b.w / 2 + 0.35 && lv <= b.d / 2 + 0.35 && t.pos.y >= bottom - 0.4 && t.pos.y <= b.yMax + 0.4) {
                    votes.merge(t.category, t.score, Double::plus); usedTracks.add(t)
                }
            }
            val cat = votes.maxByOrNull { it.value }?.key ?: guess(b.w, h, b.d, grounded, nearWallDist(Vec2(b.cx, b.cz), b.w, b.d, b.yaw, walls) <= 0.25, b.lower, b.steps)
            val conf = if (votes.isNotEmpty() && b.n >= 50) Confidence.HIGH else if (b.n >= 150) Confidence.HIGH else if (b.n >= 60) Confidence.MEDIUM else Confidence.LOW
            objects.add(RoomObject("obj-$i", cat, Vec3(b.cx, bottom + h / 2, b.cz), b.w, h, b.d, b.yaw, conf))
        }
        // detections without geometry (e.g. wall-mounted TV)
        var k = objects.size
        for (t in sem) {
            if (t in usedTracks) continue
            if (objects.any { Vec2(it.center.x, it.center.z).dist(Vec2(t.pos.x, t.pos.z)) < 0.5 }) continue
            val (w, h, d) = SemanticMap.defaultSize(t.category)
            val wall = walls.minByOrNull { distToSeg(Vec2(t.pos.x, t.pos.z), it.start, it.end) }
            val yaw = if (wall != null) atan2(wall.dir.z, wall.dir.x) else 0.0
            val cy = if (t.category == Category.TELEVISION) t.pos.y else floor + h / 2
            objects.add(RoomObject("obj-${k++}", t.category, Vec3(t.pos.x, cy, t.pos.z), w, h, d, yaw, Confidence.LOW))
        }
        return objects
    }

    /** Number of consistent 0.10–0.26 m height changes along [axis] (stair risers). */
    internal fun stairSteps(xz: List<Vec2>, ys: List<Double>, axis: Vec2, floor: Double): Int {
        val bins = java.util.TreeMap<Int, Double>()
        for (i in xz.indices) { val b = floor(xz[i].dot(axis) / 0.1).toInt(); bins.merge(b, ys[i] - floor) { a, c -> max(a, c) } }
        if (bins.size < 4) return 0
        var up = 0; var down = 0; var prev: Double? = null
        for (v in bins.values) { prev?.let { val d = v - it; if (d in 0.10..0.26) up++ else if (d in -0.26..-0.10) down++ }; prev = v }
        return if (min(up, down) <= 1) max(up, down) else 0
    }

    private fun nearWallDist(c: Vec2, w: Double, d: Double, yaw: Double, walls: List<Wall>): Double {
        val e = Vec2(cos(yaw), sin(yaw)); val nn = e.perp()
        val corners = listOf(1 to 1, 1 to -1, -1 to 1, -1 to -1).map { (a, b) -> c + e * (a * w / 2) + nn * (b * d / 2) }
        var best = 1e9
        for (wl in walls) for (q in corners + c) best = min(best, abs((q - wl.start).dot(wl.normal)).let { if (((q - wl.start).dot(wl.dir)) in -0.2..wl.length + 0.2) it else 1e9 })
        return best
    }

    internal fun guess(w: Double, h: Double, d: Double, grounded: Boolean, nearWall: Boolean, lower: Double, steps: Int = 0): Category {
        val long = max(w, d); val short = min(w, d)
        if (!grounded) return if (long >= 0.5) Category.STORAGE else Category.OTHER
        val hollow = lower < 0.22 // little mass in the lower half: legs under a top
        return when {
            steps >= 3 && h >= 0.5 && long >= 0.7 -> Category.STAIRS
            h in 0.4..0.7 && long in 1.4..1.95 && short in 0.65..0.88 && nearWall && lower > 0.25 -> Category.BATHTUB
            h in 0.8..0.95 && long in 0.5..0.75 && short in 0.5..0.75 && abs(long - short) < 0.1 && nearWall && lower > 0.3 -> Category.WASHER_DRYER
            h in 0.6..0.86 && long * short >= 0.25 && hollow -> Category.TABLE
            h in 0.3..0.8 && long >= 1.7 && short >= 0.9 -> Category.BED
            h in 0.8..1.15 && long in 1.3..3.2 && short in 0.65..1.15 -> Category.SOFA
            h in 0.35..1.2 && long <= 0.7 && short >= 0.3 -> Category.CHAIR
            h >= 0.5 && long >= 0.4 && (nearWall || h >= 1.0) -> Category.STORAGE
            h in 0.6..0.86 && long * short >= 0.25 -> Category.TABLE
            else -> Category.OTHER
        }
    }

    private companion object { val DIRS4 = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1) }
}
