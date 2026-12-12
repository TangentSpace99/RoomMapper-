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
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Camera
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.LightEstimate
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.roommapper.core.FrameSignals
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
)

/** Camera image prepared for the 2D detector together with what is needed to lift detections into 3D. */
class DetectionInput(
    val bitmap: android.graphics.Bitmap, val rotation: Int, val srcW: Int, val srcH: Int,
    val depth: DepthFrame,
)

interface ScanSink {
    fun onArStatus(s: ArStatus, depthSupported: Boolean, message: String? = null)
    fun onSignals(s: FrameSignals)
    fun onDepth(f: DepthFrame)
    fun onFeaturePoints(xyzc: FloatArray)
    fun onDetectionInput(d: DetectionInput)
    fun wantsDetection(nowMs: Long): Boolean
    fun wantsKeyframe(pose: FloatArray, nowMs: Long): Boolean
    fun onKeyframe(d: DetectionInput)
    val overlay: OverlayRenderer
}

/** Owns the ARCore session + GL renderer for the scan screen. */
class ArScanner(private val sink: ScanSink) : GLSurfaceView.Renderer {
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

    /** Call from Activity/Compose onResume. */
    fun resume(activity: Activity) {
        if (session == null) {
            try {
                when (ArCoreApk.getInstance().requestInstall(activity, !installRequested)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> { installRequested = true; sink.onArStatus(ArStatus.INSTALL_REQUESTED, false); return }
                    ArCoreApk.InstallStatus.INSTALLED -> {}
                }
                val s = Session(activity)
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
    fun close() { session?.close(); session = null }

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
        if (now - lastProcess < 100) return
        lastProcess = now

        cam.pose.toMatrix(poseM, 0)
        updateAngularSpeed(frame.timestamp)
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
            val sx = di.width.toFloat() / intr.imageDimensions[0]; val sy = di.height.toFloat() / intr.imageDimensions[1]
            return DepthFrame(depth, di.width, di.height, plane.rowStride / 2, conf, confStride,
                intr.focalLength[0] * sx, intr.focalLength[1] * sy, intr.principalPoint[0] * sx, intr.principalPoint[1] * sy, poseM.copyOf())
        } catch (e: Exception) {
            return null
        } finally { di?.close(); ci?.close() }
    }

    private fun captureForDetection(frame: Frame, depth: DepthFrame) {
        try {
            frame.acquireCameraImage().use { img ->
                val rot = ((sensorOrientation - rotationDegrees(displayRotation)) + 360) % 360
                val bmp = ImageUtil.yuvToBitmap(img, rot)
                sink.onDetectionInput(DetectionInput(bmp, rot, img.width, img.height, depth))
            }
        } catch (e: Exception) { /* image not available yet */ }
    }

    private fun captureKeyframe(frame: Frame, depth: DepthFrame) {
        try {
            frame.acquireCameraImage().use { img ->
                val rot = ((sensorOrientation - rotationDegrees(displayRotation)) + 360) % 360
                sink.onKeyframe(DetectionInput(ImageUtil.yuvToBitmap(img, rot, 1), rot, img.width, img.height, depth))
            }
        } catch (e: Exception) { }
    }

    private fun rotationDegrees(r: Int) = when (r) { Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0 }
}
