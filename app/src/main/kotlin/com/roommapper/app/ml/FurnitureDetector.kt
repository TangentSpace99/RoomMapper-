package com.roommapper.app.ml

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.roommapper.core.Category
import com.roommapper.core.SemanticMap

/** 2D detection result in the coordinates of the (rotated, upright) bitmap that was analysed. */
data class Det2D(val category: Category, val score: Float, val cx: Float, val cy: Float)

/** On-device EfficientDet-Lite0 (COCO) via MediaPipe; maps COCO labels to RoomPlan-style categories. */
class FurnitureDetector(context: Context) : AutoCloseable {
    private val detector: ObjectDetector? = try {
        val opts = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("efficientdet_lite0.tflite").build())
            .setScoreThreshold(0.45f).setMaxResults(12).setRunningMode(RunningMode.IMAGE).build()
        ObjectDetector.createFromOptions(context, opts)
    } catch (t: Throwable) { null }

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
