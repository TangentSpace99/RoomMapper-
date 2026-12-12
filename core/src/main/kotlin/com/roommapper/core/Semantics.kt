package com.roommapper.core

import kotlin.math.max

/** A semantic 3D detection (e.g. from an on-device 2D detector unprojected through depth). */
data class Detection3D(val category: Category, val position: Vec3, val score: Float)

/** Fuses repeated detections of the same thing (same category, nearby) by running average. */
class SemanticMap(private val mergeRadius: Double = 0.6) {
    class Track(var category: Category, var pos: Vec3, var score: Double, var hits: Int)
    private val tracks = ArrayList<Track>()

    @Synchronized
    fun add(d: Detection3D) {
        val t = tracks.filter { it.category == d.category }.minByOrNull { (it.pos - d.position).len() }
        if (t != null && (t.pos - d.position).len() < mergeRadius) {
            val a = 1.0 / (t.hits + 1)
            t.pos = t.pos * (1 - a) + d.position * a
            t.score += d.score; t.hits++
        } else tracks.add(Track(d.category, d.position, d.score.toDouble(), 1))
    }

    /** Tracks seen at least [minHits] times. */
    @Synchronized
    fun confirmed(minHits: Int = 3): List<Track> = tracks.filter { it.hits >= minHits }.map { Track(it.category, it.pos, it.score, it.hits) }

    @Synchronized fun clear() = tracks.clear()

    companion object {
        /** COCO label -> category (EfficientDet / MediaPipe object detector labels). */
        fun fromCoco(label: String): Category? = when (label.lowercase()) {
            "chair" -> Category.CHAIR
            "couch", "sofa", "bench" -> Category.SOFA
            "bed" -> Category.BED
            "dining table" -> Category.TABLE
            "toilet" -> Category.TOILET
            "tv" -> Category.TELEVISION
            "refrigerator" -> Category.REFRIGERATOR
            "oven" -> Category.OVEN
            "microwave" -> Category.OVEN
            "sink" -> Category.SINK
            else -> null
        }

        /** Labels used by the post-scan AI vision model (see [AiVision]). */
        fun fromAiLabel(label: String): Category? = when (label.lowercase()) {
            "washer_dryer", "washer", "dryer", "washing machine" -> Category.WASHER_DRYER
            "bathtub" -> Category.BATHTUB
            "stairs" -> Category.STAIRS
            "fireplace" -> Category.FIREPLACE
            "stove", "cooktop" -> Category.STOVE
            "dishwasher" -> Category.DISHWASHER
            "refrigerator", "fridge" -> Category.REFRIGERATOR
            "oven" -> Category.OVEN
            "sink" -> Category.SINK
            "toilet" -> Category.TOILET
            "television", "tv" -> Category.TELEVISION
            "sofa", "couch" -> Category.SOFA
            "bed" -> Category.BED
            "table" -> Category.TABLE
            "chair" -> Category.CHAIR
            "storage", "cabinet", "shelf", "wardrobe", "dresser" -> Category.STORAGE
            else -> null
        }

        /** Default box (w,h,d) used when only a detection exists without matching geometry. */
        fun defaultSize(c: Category): Triple<Double, Double, Double> = when (c) {
            Category.TELEVISION -> Triple(1.0, 0.6, 0.08)
            Category.REFRIGERATOR -> Triple(0.75, 1.75, 0.7)
            Category.TOILET -> Triple(0.4, 0.75, 0.7)
            Category.SINK -> Triple(0.6, 0.85, 0.5)
            Category.OVEN, Category.STOVE -> Triple(0.6, 0.9, 0.6)
            Category.CHAIR -> Triple(0.5, 0.9, 0.5)
            Category.SOFA -> Triple(2.0, 0.85, 0.9)
            Category.BED -> Triple(2.0, 0.5, 1.6)
            Category.TABLE -> Triple(1.4, 0.75, 0.8)
            Category.WASHER_DRYER, Category.DISHWASHER -> Triple(0.6, 0.85, 0.6)
            Category.BATHTUB -> Triple(1.7, 0.55, 0.75)
            Category.FIREPLACE -> Triple(1.2, 1.1, 0.4)
            Category.STAIRS -> Triple(1.0, 2.6, 3.0)
            Category.STORAGE -> Triple(0.9, 1.8, 0.5)
            else -> Triple(0.6, max(0.6, 0.6), 0.6)
        }
    }
}
