package com.roommapper.core

/** Per-frame signals used to derive the on-screen coaching hint (RoomCaptureSession.Instruction equivalent). */
data class FrameSignals(
    val tracking: Boolean = true,
    /** Device rotation speed in rad/s. */
    val angularSpeed: Double = 0.0,
    /** Median valid depth in the centre of the view (m); NaN if unknown. */
    val centerDepth: Double = Double.NaN,
    /** ARCore pixelIntensity (0..1); NaN if unknown. */
    val light: Double = Double.NaN,
    val insufficientFeatures: Boolean = false,
    val insufficientLight: Boolean = false,
    val excessiveMotion: Boolean = false,
    /** Camera barely translated recently: depth-from-motion (no ToF/LiDAR) degrades when only rotating. */
    val lowParallax: Boolean = false,
)

object ScanGuidance {
    const val MAX_ANGULAR_SPEED = 1.4 // rad/s (~80 deg/s)
    const val MIN_DEPTH = 0.45
    const val MAX_DEPTH = 4.8

    fun instruction(s: FrameSignals): Instruction = when {
        s.insufficientLight || (!s.light.isNaN() && s.light < 0.08) -> Instruction.TURN_ON_LIGHT
        s.excessiveMotion || s.angularSpeed > MAX_ANGULAR_SPEED -> Instruction.SLOW_DOWN
        s.insufficientFeatures -> Instruction.LOW_TEXTURE
        !s.centerDepth.isNaN() && s.centerDepth < MIN_DEPTH -> Instruction.MOVE_AWAY
        !s.centerDepth.isNaN() && s.centerDepth > MAX_DEPTH -> Instruction.MOVE_CLOSER
        s.lowParallax -> Instruction.MOVE_SIDEWAYS
        else -> Instruction.NORMAL
    }

    /** Human readable completeness hints for the current model. */
    fun completeness(room: CapturedRoom?): List<String> {
        if (room == null) return listOf("Walk slowly and point the camera at walls")
        val out = ArrayList<String>()
        if (!room.closed) out.add("Room outline not closed yet — keep scanning the walls")
        room.walls.forEachIndexed { i, w -> if (w.coverage < 0.5) out.add("Wall ${i + 1} (${Units.format(w.length, false)}) only ${(w.coverage * 100).toInt()}% scanned") }
        return out
    }
}
