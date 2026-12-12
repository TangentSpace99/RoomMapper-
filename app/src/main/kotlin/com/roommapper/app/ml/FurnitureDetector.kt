package com.roommapper.app.ml

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.roommapper.core.Category
import com.roommapper.core.SemanticMap

/** 2D detection result in the coordinates of the (rotated, upright) bitmap that was analysed. */
data class Det2D(val category: Category, val score: Float, val cx: Float, val cy: Float)

/** On-device EfficientDet-Lite2 (COCO) via MediaPipe; maps COCO labels to RoomPlan-style categories. */
class FurnitureDetector(context: Context, useGpu: Boolean = true) : AutoCloseable {
    private fun create(context: Context, model: String, delegate: Delegate): ObjectDetector? = try {
        val opts = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(model).setDelegate(delegate).build())
            .setScoreThreshold(0.4f).setMaxResults(20).setRunningMode(RunningMode.IMAGE).build()
        ObjectDetector.createFromOptions(context, opts)
    } catch (t: Throwable) { null }

    // EfficientDet-Lite2 (more accurate) on the GPU; fall back to CPU, then to the smaller model.
    private val detector: ObjectDetector? =
        (if (useGpu) create(context, "efficientdet_lite2.tflite", Delegate.GPU) else null)
            ?: create(context, "efficientdet_lite2.tflite", Delegate.CPU)

    val ready get() = detector != null

    fun detect(bitmap: Bitmap): List<Det2D> {
        val d = detector ?: return emptyList()
        val res = try { d.detect(BitmapImageBuilder(bitmap).build()) } catch (t: Throwable) { return emptyList() }
        return res.detections().mapNotNull { det ->
            val c = det.categories().firstOrNull() ?: return@mapNotNull null
            val cat = SemanticMap.fromCoco(c.categoryName()) ?: return@mapNotNull null
            val b = det.boundingBox()
            Det2D(cat, c.score(), b.centerX(), b.centerY())
        }
    }

    override fun close() { detector?.close() }
}
