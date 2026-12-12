package com.roommapper.app.ar

import android.app.Activity
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Build
import android.view.Surface
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Camera
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.LightEstimate
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.roommapper.core.FrameSignals
import com.roommapper.core.Mat4
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.acos

enum class ArStatus { CHECKING, READY, INSTALL_REQUESTED, UNSUPPORTED, CAMERA_UNAVAILABLE, ERROR }

/** One fused depth observation handed to the controller's worker thread. */
class DepthFrame(
    val depth: ShortArray, val w: Int, val h: Int, val rowStride: Int,
    val conf: ByteArray?, val confStride: Int,
    val fx: Float, val fy: Float, val cx: Float, val cy: Float, val pose: FloatArray,
    /** Submap this frame belongs to (-1 = world frame), the anchor's world pose and the camera pose in the anchor frame. */
    val anchorId: Int = -1, val anchorPose: FloatArray = Mat4.identity(), val localPose: FloatArray = pose,
)

/** Camera image prepared for the 2D detector together with what is needed to lift detections into 3D. */
class MonoInput(val bitmap: android.graphics.Bitmap, val rotation: Int, val srcW: Int, val srcH: Int, val depth: DepthFrame)

class DetectionInput(
    val yuv: YuvFrame, val rotation: Int, val srcW: Int, val srcH: Int,
    val depth: DepthFrame,
)

interface ScanSink {
    fun onArStatus(s: ArStatus, depthSupported: Boolean, message: String? = null)
    fun onSignals(s: FrameSignals)
    fun onDepth(f: DepthFrame)
    fun onAnchorPoses(poses: Map<Int, FloatArray>)
    fun onFeaturePoints(xyzc: FloatArray)
    fun onDetectionInput(d: DetectionInput)
    fun wantsDetection(nowMs: Long): Boolean
    fun wantsMono(nowMs: Long): Boolean
    fun onMono(m: MonoInput)
    fun wantsKeyframe(pose: FloatArray, nowMs: Long): Boolean
    fun onKeyframe(d: DetectionInput)
    val overlay: OverlayRenderer
}

/** Owns the ARCore session + GL renderer for the scan screen. */
class ArScanner(private val sink: ScanSink, private val profile: DeviceProfile) : GLSurfaceView.Renderer {
    private var session: Session? = null
    private val background = BackgroundRenderer()
    private var installRequested = false
    private var viewportChanged = false; private var vw = 0; private var vh = 0
    private var depthSupported = false
    private var displayRotation = Surface.ROTATION_0
    private var sensorOrientation = 90
    private val view = FloatArray(16); private val proj = FloatArray(16); private val vp = FloatArray(16)
    private val poseM = FloatArray(16)
    private var lastProcess = 0L; private var lastFwd: FloatArray? = null; private var lastTs = 0L
    private var lastPcTs = 0L
    private var angSpeed = 0.0
    private val anchors = LinkedHashMap<Int, Anchor>()
    private var curAnchor = -1; private var nextAnchorId = 0; private var anchorFrames = 0
    private val anchorM = FloatArray(16)

    /** Call from Activity/Compose onResume. */
    fun resume(activity: Activity) {
        if (session == null) {
            try {
                when (ArCoreApk.getInstance().requestInstall(activity, !installRequested)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> { installRequested = true; sink.onArStatus(ArStatus.INSTALL_REQUESTED, false); return }
                    ArCoreApk.InstallStatus.INSTALLED -> {}
                }
                val s = Session(activity)
                pickCameraConfig(s)
                val cfg = Config(s)
                cfg.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                cfg.focusMode = Config.FocusMode.AUTO
                cfg.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                cfg.lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
                depthSupported = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                if (depthSupported) cfg.depthMode = Config.DepthMode.AUTOMATIC
                s.configure(cfg)
                session = s
                displayRotation = rotationOf(activity)
                sensorOrientation = try {
                    val cm = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    cm.getCameraCharacteristics(s.cameraConfig.cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                } catch (t: Throwable) { 90 }
            } catch (e: com.google.ar.core.exceptions.UnavailableException) {
                sink.onArStatus(ArStatus.UNSUPPORTED, false, e.message); return
            } catch (e: Exception) {
                sink.onArStatus(ArStatus.ERROR, false, e.message); return
            }
        }
        try {
            session?.resume()
            sink.onArStatus(ArStatus.READY, depthSupported)
        } catch (e: CameraNotAvailableException) {
            sink.onArStatus(ArStatus.CAMERA_UNAVAILABLE, depthSupported); session = null
        }
        viewportChanged = true
    }

    fun pause() { session?.pause() }
    fun close() { anchors.clear(); curAnchor = -1; session?.close(); session = null }

    /** Highest-resolution 30 fps CPU image within the device budget (Pixel 8 Pro: up to 1080p), no hardware depth requirement. */
    private fun pickCameraConfig(s: Session) {
        try {
            val filter = CameraConfigFilter(s).setTargetFps(java.util.EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30))
            val best = s.getSupportedCameraConfigs(filter)
                .filter { it.imageSize.width * it.imageSize.height <= profile.maxCpuImagePixels }
                .maxByOrNull { it.imageSize.width * it.imageSize.height }
            if (best != null) s.cameraConfig = best
        } catch (t: Throwable) { /* keep ARCore's default */ }
    }

    @Suppress("DEPRECATION")
    private fun rotationOf(a: Activity): Int =
        if (Build.VERSION.SDK_INT >= 30) (a.display?.rotation ?: Surface.ROTATION_0) else a.windowManager.defaultDisplay.rotation

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        background.init(); sink.overlay.init()
        session?.setCameraTextureName(background.textureId)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height); vw = width; vh = height; viewportChanged = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (background.textureId >= 0) s.setCameraTextureName(background.textureId)
        if (viewportChanged) { s.setDisplayGeometry(displayRotation, vw, vh); viewportChanged = false }
        val frame: Frame = try { s.update() } catch (e: CameraNotAvailableException) { return } catch (e: Exception) { return }
        background.draw(frame)
        val cam = frame.camera
        cam.getProjectionMatrix(proj, 0, 0.05f, 30f); cam.getViewMatrix(view, 0)
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
        sink.overlay.draw(vp)

        val tracking = cam.trackingState == TrackingState.TRACKING
        val now = System.currentTimeMillis()
        if (now - lastProcess < profile.processIntervalMs) return
        lastProcess = now

        cam.pose.toMatrix(poseM, 0)
        updateAngularSpeed(frame.timestamp)
        if (tracking) ensureAnchor(s, cam)
        publishAnchors()
        val le = frame.lightEstimate
        val light = if (le.state == LightEstimate.State.VALID) le.pixelIntensity.toDouble() else Double.NaN
        val reason = cam.trackingFailureReason
        var depthFrame: DepthFrame? = null
        if (tracking) depthFrame = if (depthSupported) acquireDepth(frame, cam) else null
        sink.onSignals(FrameSignals(
            tracking = tracking, angularSpeed = angSpeed,
            centerDepth = depthFrame?.let { com.roommapper.core.DepthFusion.centerDepth(it.depth, it.w, it.h, it.rowStride, it.conf, it.confStride) } ?: Double.NaN,
            light = light,
            insufficientFeatures = reason == TrackingFailureReason.INSUFFICIENT_FEATURES,
            insufficientLight = reason == TrackingFailureReason.INSUFFICIENT_LIGHT,
            excessiveMotion = reason == TrackingFailureReason.EXCESSIVE_MOTION))
        if (!tracking) return
        if (depthFrame != null) {
            sink.onDepth(depthFrame)
            if (sink.wantsDetection(now)) captureForDetection(frame, depthFrame)
            if (sink.wantsKeyframe(poseM, now)) captureKeyframe(frame, depthFrame)
            if (sink.wantsMono(now)) captureMono(frame, depthFrame)
        } else if (!depthSupported) {
            frame.acquirePointCloud().use { pc ->
                if (pc.timestamp != lastPcTs) {
                    lastPcTs = pc.timestamp
                    val b = pc.points; val arr = FloatArray(b.remaining()); b.get(arr)
                    sink.onFeaturePoints(arr)
                }
            }
        }
    }

    /** New submap anchor every ~8 s of scanning or 2 m of travel, so loop-closure corrections can move old geometry. */
    private fun ensureAnchor(s: Session, cam: Camera) {
        val cur = anchors[curAnchor]
        val far = cur != null && run { val a = cur.pose; val p = cam.pose; val dx = a.tx() - p.tx(); val dy = a.ty() - p.ty(); val dz = a.tz() - p.tz(); dx * dx + dy * dy + dz * dz > 4f }
        if ((cur == null || far || ++anchorFrames > 80) && anchors.size < 300) {
            try { val a = s.createAnchor(cam.pose); anchors[++nextAnchorId] = a; curAnchor = nextAnchorId; anchorFrames = 0 } catch (e: Exception) { }
        }
    }

    private fun publishAnchors() {
        if (anchors.isEmpty()) return
        val out = HashMap<Int, FloatArray>()
        for ((id, a) in anchors) if (a.trackingState == TrackingState.TRACKING) { val m = FloatArray(16); a.pose.toMatrix(m, 0); out[id] = m }
        sink.onAnchorPoses(out)
    }

    private fun updateAngularSpeed(ts: Long) {
        val fwd = floatArrayOf(-poseM[8], -poseM[9], -poseM[10])
        val prev = lastFwd
        if (prev != null && lastTs != 0L && ts > lastTs) {
            val dot = (prev[0] * fwd[0] + prev[1] * fwd[1] + prev[2] * fwd[2]).coerceIn(-1f, 1f)
            val dt = (ts - lastTs) * 1e-9
            angSpeed = 0.6 * angSpeed + 0.4 * (acos(dot.toDouble()) / dt)
        }
        lastFwd = fwd; lastTs = ts
    }

    private fun acquireDepth(frame: Frame, cam: Camera): DepthFrame? {
        var di: android.media.Image? = null; var ci: android.media.Image? = null
        try {
            di = try { frame.acquireRawDepthImage16Bits() } catch (e: NotYetAvailableException) {
                try { frame.acquireDepthImage16Bits() } catch (e2: NotYetAvailableException) { return null }
            }
            ci = try { frame.acquireRawDepthConfidenceImage() } catch (e: NotYetAvailableException) { null } catch (e: Exception) { null }
            val plane = di.planes[0]
            val sb = plane.buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
            val depth = ShortArray(sb.remaining()); sb.get(depth)
            var conf: ByteArray? = null; var confStride = 0
            if (ci != null) {
                val cb = ci.planes[0].buffer; conf = ByteArray(cb.remaining()); cb.get(conf); confStride = ci.planes[0].rowStride
            }
            val intr = cam.imageIntrinsics
            val anchor = anchors[curAnchor]
            val anchorId = if (anchor != null && anchor.trackingState == TrackingState.TRACKING) curAnchor else -1
            val anchorWorld = if (anchorId >= 0) { anchor!!.pose.toMatrix(anchorM, 0); anchorM.copyOf() } else Mat4.identity()
            val local = if (anchorId >= 0) Mat4.mul(Mat4.invertRigid(anchorWorld), poseM) else poseM.copyOf()
            val sx = di.width.toFloat() / intr.imageDimensions[0]; val sy = di.height.toFloat() / intr.imageDimensions[1]
            return DepthFrame(depth, di.width, di.height, plane.rowStride / 2, conf, confStride,
                intr.focalLength[0] * sx, intr.focalLength[1] * sy, intr.principalPoint[0] * sx, intr.principalPoint[1] * sy, poseM.copyOf(),
                anchorId, anchorWorld, local)
        } catch (e: Exception) {
            return null
        } finally { di?.close(); ci?.close() }
    }

    private fun captureForDetection(frame: Frame, depth: DepthFrame) {
        try {
            frame.acquireCameraImage().use { img ->
                val rot = ((sensorOrientation - rotationDegrees(displayRotation)) + 360) % 360
                sink.onDetectionInput(DetectionInput(ImageUtil.copy(img), rot, img.width, img.height, depth))
            }
        } catch (e: Exception) { /* image not available yet */ }
    }

    private fun captureMono(frame: Frame, depth: DepthFrame) {
        try {
            frame.acquireCameraImage().use { img ->
                val rot = ((sensorOrientation - rotationDegrees(displayRotation)) + 360) % 360
                sink.onMono(MonoInput(ImageUtil.toBitmapSized(img, rot, 256, 256), rot, img.width, img.height, depth))
            }
        } catch (e: Exception) { }
    }

    private fun captureKeyframe(frame: Frame, depth: DepthFrame) {
        try {
            frame.acquireCameraImage().use { img ->
                val rot = ((sensorOrientation - rotationDegrees(displayRotation)) + 360) % 360
                sink.onKeyframe(DetectionInput(ImageUtil.copy(img), rot, img.width, img.height, depth))
            }
        } catch (e: Exception) { }
    }

    private fun rotationDegrees(r: Int) = when (r) { Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0 }
}
