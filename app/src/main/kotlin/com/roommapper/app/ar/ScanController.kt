package com.roommapper.app.ar

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.roommapper.app.data.Keyframe
import com.roommapper.app.data.KeyframeStore
import com.roommapper.app.data.RoomStore
import com.roommapper.app.ml.AiSettings
import com.roommapper.app.ml.FurnitureDetector
import com.roommapper.app.ml.MonoDepth
import com.roommapper.app.ml.MonoDepthModel
import com.roommapper.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class ScanUiState(
    val arStatus: ArStatus = ArStatus.CHECKING,
    val arMessage: String? = null,
    val depthSupported: Boolean = true,
    val detectorReady: Boolean = false,
    val tracking: Boolean = false,
    val instruction: Instruction = Instruction.NORMAL,
    val hints: List<String> = emptyList(),
    val points: Int = 0,
    val room: CapturedRoom? = null,
    val completedRooms: List<CapturedRoom> = emptyList(),
    val monoState: String = "off",
    val monoFill: Int = 0,
    val busy: Boolean = false,
    val savedId: String? = null,
    val error: String? = null,
)

/** Fuses depth, runs the live room analysis and owns the scan session state. */
class ScanController(private val app: Application) : AndroidViewModel(app), ScanSink {
    val profile = DeviceProfile.detect(app)
    private val submaps = SubmapStore(0.04)
    @Volatile private var anchorPoses: Map<Int, FloatArray> = emptyMap()
    private val allAnchorPoses = java.util.concurrent.ConcurrentHashMap<Int, FloatArray>()
    private val semantics = SemanticMap()
    private val analyzer = RoomAnalyzer()
    private val store = RoomStore(app)
    private val kfStore = KeyframeStore(app)
    private val frames = ArrayList<Keyframe>()
    private var lastKfPose: FloatArray? = null
    @Volatile private var lastKfMs = 0L
    private val busyKf = AtomicBoolean(false)
    private val monoExec = Executors.newSingleThreadExecutor()
    private val busyMono = AtomicBoolean(false)
    private var mono: MonoDepth? = null
    @Volatile private var monoFailed = false
    @Volatile private var lastMonoMs = 0L
    private val aiSettings = AiSettings(app)
    @Volatile private var monoReady = MonoDepthModel.isReady(app)
    private val worker = Executors.newSingleThreadExecutor()
    private val busyDepth = AtomicBoolean(false)
    private val busyDetect = AtomicBoolean(false)
    private val detector: FurnitureDetector? by lazy { FurnitureDetector(app, profile.gpuDetector).takeIf { it.ready } }
    @Volatile private var lastDetectMs = 0L
    @Volatile private var depthSupported = true
    private var pendingInstr = Instruction.NORMAL; private var pendingCount = 0

    override val overlay = OverlayRenderer()
    private val _state = MutableStateFlow(ScanUiState())
    val state: StateFlow<ScanUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.Default) {
            _state.update { it.copy(detectorReady = detector != null) }
            var lastAdded = -1L
            while (isActive) {
                delay(profile.analysisIntervalMs)
                monoReady = MonoDepthModel.isReady(app)
                if (!monoReady || !aiSettings.monoDepth) _state.update { it.copy(monoState = if (!monoReady) "no model" else "off") }
                val added = submaps.totalAdded
                if (added == lastAdded || submaps.count < 300) continue
                lastAdded = added
                val cloud = submaps.merged(2f)
                val room = analyzer.analyze(cloud, semantics.confirmed(2), "live", "Room ${_state.value.completedRooms.size + 1}", System.currentTimeMillis())
                overlay.data = OverlayData.build(_state.value.completedRooms + listOfNotNull(room), cloud)
                _state.update { it.copy(room = room, points = submaps.count, hints = ScanGuidance.completeness(room)) }
            }
        }
    }

    // ---------------------------------------------------------------- ScanSink
    override fun onArStatus(s: ArStatus, depthSupported: Boolean, message: String?) {
        this.depthSupported = depthSupported
        _state.update { it.copy(arStatus = s, depthSupported = depthSupported, arMessage = message) }
    }

    override fun onAnchorPoses(poses: Map<Int, FloatArray>) {
        submaps.updatePoses(poses); allAnchorPoses.putAll(poses)
    }

    @Volatile private var lowParallax = false
    private val posHist = ArrayDeque<FloatArray>() // t(ms), x, y, z

    override fun onSignals(sig: FrameSignals) {
        val s = sig.copy(lowParallax = lowParallax)
        var ins = ScanGuidance.instruction(s)
        if (!s.tracking && ins == Instruction.NORMAL) ins = Instruction.LOW_TEXTURE
        // debounce: switch only after 4 consecutive agreeing samples
        if (ins == pendingInstr) pendingCount++ else { pendingInstr = ins; pendingCount = 1 }
        _state.update { cur -> if (pendingCount >= 4 || cur.instruction == ins) cur.copy(tracking = s.tracking, instruction = ins) else cur.copy(tracking = s.tracking) }
    }

    override fun onDepth(f: DepthFrame) {
        val now = System.currentTimeMillis().toFloat()
        posHist.addLast(floatArrayOf(now, f.pose[12], f.pose[13], f.pose[14]))
        while (posHist.size > 1 && now - posHist.first()[0] > 4000f) posHist.removeFirst()
        lowParallax = posHist.size > 20 && now - posHist.first()[0] > 3000f && posHist.let { h ->
            var maxD = 0f
            for (p in h) { val dx = p[1] - h.first()[1]; val dy = p[2] - h.first()[2]; val dz = p[3] - h.first()[3]; maxD = maxOf(maxD, dx * dx + dy * dy + dz * dz) }
            maxD < 0.04f }
        if (!busyDepth.compareAndSet(false, true)) return
        worker.execute {
            try { DepthFusion.integrate(submaps.accumulatorFor(f.anchorId, f.anchorPose), f.depth, f.w, f.h, f.rowStride, f.conf, f.confStride, f.fx, f.fy, f.cx, f.cy, f.localPose) }
            finally { busyDepth.set(false) }
        }
    }

    override fun onFeaturePoints(xyzc: FloatArray) {
        worker.execute {
            var i = 0
            while (i + 3 < xyzc.size) { if (xyzc[i + 3] >= 0.3f) submaps.accumulatorFor(-1, Mat4.identity()).add(xyzc[i].toDouble(), xyzc[i + 1].toDouble(), xyzc[i + 2].toDouble(), 1f); i += 4 }
        }
    }

    override fun wantsDetection(nowMs: Long): Boolean =
        detector != null && nowMs - lastDetectMs > profile.detectIntervalMs && !busyDetect.get()

    override fun onDetectionInput(d: DetectionInput) {
        if (!busyDetect.compareAndSet(false, true)) return
        lastDetectMs = System.currentTimeMillis()
        worker.execute {
            try {
                val det = detector ?: return@execute
                for (r in det.detect(ImageUtil.yuvToBitmap(d.yuv, d.rotation, 2))) {
                    val (sx, sy) = ImageUtil.toSourceImage(r.cx, r.cy, d.rotation, d.srcW, d.srcH)
                    val f = d.depth
                    val dx = (sx * f.w / d.srcW).toInt().coerceIn(0, f.w - 1); val dy = (sy * f.h / d.srcH).toInt().coerceIn(0, f.h - 1)
                    val depth = DepthFusion.sample(f.depth, f.w, f.h, f.rowStride, dx, dy, 3)
                    if (depth.isNaN() || depth > 6.0) continue
                    val p = DepthFusion.unproject(dx.toFloat(), dy.toFloat(), depth.toFloat(), f.fx, f.fy, f.cx, f.cy, f.pose)
                    semantics.add(Detection3D(r.category, p, r.score))
                }
            } finally { busyDetect.set(false) }
        }
    }

    // ---- learned depth: fill ARCore depth holes (textureless walls/floors) with a scaled MiDaS prediction
    override fun wantsMono(nowMs: Long): Boolean =
        !monoFailed && profile.monoIntervalMs != Long.MAX_VALUE && aiSettings.monoDepth && monoReady &&
            nowMs - lastMonoMs > profile.monoIntervalMs && !busyMono.get()

    override fun onMono(m: MonoInput) {
        if (!busyMono.compareAndSet(false, true)) return
        lastMonoMs = System.currentTimeMillis()
        monoExec.execute {
            try {
                val net = mono ?: try { MonoDepth(app).also { mono = it } } catch (t: Throwable) { monoFailed = true; _state.update { it.copy(monoState = "error") }; return@execute }
                val f = m.depth
                val relNet = net.infer(m.bitmap)
                val rel = FloatArray(f.w * f.h)
                val n = net.size
                val uw = if (m.rotation == 90 || m.rotation == 270) m.srcH else m.srcW
                val uh = if (m.rotation == 90 || m.rotation == 270) m.srcW else m.srcH
                for (y in 0 until f.h) for (x in 0 until f.w) {
                    val (ux, uy) = ImageUtil.sourceToUpright((x + 0.5f) * m.srcW / f.w, (y + 0.5f) * m.srcH / f.h, m.rotation, m.srcW, m.srcH)
                    val gx = (ux / uw * n - 0.5f).coerceIn(0f, n - 1.001f); val gy = (uy / uh * n - 0.5f).coerceIn(0f, n - 1.001f)
                    val x0 = gx.toInt(); val y0 = gy.toInt(); val ax = gx - x0; val ay = gy - y0
                    rel[y * f.w + x] = (relNet[y0 * n + x0] * (1 - ax) + relNet[y0 * n + x0 + 1] * ax) * (1 - ay) + (relNet[(y0 + 1) * n + x0] * (1 - ax) + relNet[(y0 + 1) * n + x0 + 1] * ax) * ay
                }
                val res = DepthCompletion.complete(f.depth, f.rowStride, f.conf, f.confStride, rel, f.w, f.h)
                if (res == null) { _state.update { it.copy(monoState = if (net.usesGpu) "gpu:rejected" else "cpu:rejected") }; return@execute }
                DepthFusion.integrateMetres(submaps.accumulatorFor(f.anchorId, f.anchorPose), res.depth, res.filled, f.w, f.h, f.fx, f.fy, f.cx, f.cy, f.localPose, 0.6f)
                val pct = res.filled.count { it } * 100 / (f.w * f.h)
                _state.update { it.copy(monoState = if (net.usesGpu) "gpu" else "cpu", monoFill = pct) }
            } finally { busyMono.set(false) }
        }
    }

    // keyframes for the post-scan AI pass: every ~0.3 m of motion or ~25 degrees of turn
    override fun wantsKeyframe(pose: FloatArray, nowMs: Long): Boolean {
        if (busyKf.get() || nowMs - lastKfMs < 600 || synchronized(frames) { frames.size } >= profile.keyframeMax) return false
        val p = lastKfPose ?: return true
        val dist = Math.sqrt(((pose[12] - p[12]) * (pose[12] - p[12]) + (pose[13] - p[13]) * (pose[13] - p[13]) + (pose[14] - p[14]) * (pose[14] - p[14])).toDouble())
        val dot = (pose[8] * p[8] + pose[9] * p[9] + pose[10] * p[10]).coerceIn(-1f, 1f)
        return dist > 0.3 || Math.toDegrees(Math.acos(dot.toDouble())) > 25.0
    }

    private fun kfSub(d: DetectionInput) = if (maxOf(d.srcW, d.srcH) > 1700) 2 else 1

    override fun onKeyframe(d: DetectionInput) {
        if (!busyKf.compareAndSet(false, true)) return
        lastKfMs = System.currentTimeMillis(); lastKfPose = d.depth.pose
        val roomIdx = _state.value.completedRooms.size
        worker.execute {
            try {
                val out = java.io.ByteArrayOutputStream()
                ImageUtil.yuvToBitmap(d.yuv, d.rotation, kfSub(d)).compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, out)
                val f = d.depth
                synchronized(frames) {
                    frames.add(Keyframe(roomIdx, out.toByteArray(), d.rotation, d.srcW, d.srcH, f.depth, f.w, f.h, f.rowStride, f.fx, f.fy, f.cx, f.cy, f.pose, f.anchorId, f.localPose, kfSub(d)))
                }
            } finally { busyKf.set(false) }
        }
    }

    // ---------------------------------------------------------------- actions
    private fun finalRoom(): CapturedRoom? =
        analyzer.analyze(submaps.merged(2f), semantics.confirmed(2), UUID.randomUUID().toString(), "Room ${_state.value.completedRooms.size + 1}", System.currentTimeMillis())

    /** Finish the current room but keep the AR session so the next room shares the same world frame. */
    fun nextRoom() {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val room = withContext(Dispatchers.Default) { finalRoom() }
            if (room == null) { _state.update { it.copy(busy = false, error = "Not enough data for this room yet") }; return@launch }
            submaps.clear(); semantics.clear()
            _state.update { it.copy(busy = false, completedRooms = it.completedRooms + room, room = null, points = 0) }
        }
    }

    fun finish(name: String? = null) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val room = withContext(Dispatchers.Default) { if (submaps.count >= 300) finalRoom() else null }
            val rooms = _state.value.completedRooms + listOfNotNull(room)
            if (rooms.isEmpty()) { _state.update { it.copy(busy = false, error = "No room could be reconstructed. Scan more of the walls and floor.") }; return@launch }
            val id = UUID.randomUUID().toString()
            val s = CapturedStructure(id, name ?: "Scan ${java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.getDefault()).format(java.util.Date())}", rooms)
            withContext(Dispatchers.IO) { store.save(s); kfStore.save(id, synchronized(frames) { frames.map { k -> val ap = allAnchorPoses[k.anchorId]; if (ap != null && k.localPose != null) k.withWorldPose(Mat4.mul(ap, k.localPose)) else k } }) }
            _state.update { it.copy(busy = false, savedId = id) }
        }
    }

    fun reset() {
        submaps.clear(); semantics.clear(); overlay.data = OverlayData.EMPTY
        synchronized(frames) { frames.clear() }; lastKfPose = null; allAnchorPoses.clear()
        _state.update { ScanUiState(arStatus = it.arStatus, depthSupported = it.depthSupported, detectorReady = it.detectorReady) }
    }

    fun clearError() = _state.update { it.copy(error = null) }
    fun consumeSaved() = _state.update { it.copy(savedId = null) }

    override fun onCleared() { worker.shutdown(); monoExec.execute { mono?.close() }; monoExec.shutdown(); detector?.close() }
}
