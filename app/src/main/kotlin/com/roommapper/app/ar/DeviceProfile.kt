package com.roommapper.app.ar

import android.app.ActivityManager
import android.content.Context

/** Processing budget chosen from the device class (Pixel 8 Pro: Tensor G3, 8+ cores, 12 GB -> HIGH). */
data class DeviceProfile(
    val processIntervalMs: Long, val detectIntervalMs: Long, val analysisIntervalMs: Long,
    val keyframeMax: Int, val monoIntervalMs: Long, val maxCpuImagePixels: Int, val gpuDetector: Boolean, val name: String,
) {
    companion object {
        fun detect(ctx: Context): DeviceProfile {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val gb = mi.totalMem / (1024.0 * 1024 * 1024)
            val cores = Runtime.getRuntime().availableProcessors()
            return if (gb >= 7.0 && cores >= 8)
                DeviceProfile(50, 500, 600, 300, 200, 1920 * 1080, true, "high")
            else if (gb >= 4.0)
                DeviceProfile(100, 1000, 900, 150, 400, 1280 * 720, true, "mid")
            else DeviceProfile(150, 1500, 1500, 80, Long.MAX_VALUE, 640 * 480, false, "low")
        }
    }
}
