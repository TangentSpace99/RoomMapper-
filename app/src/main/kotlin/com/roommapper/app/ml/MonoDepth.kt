package com.roommapper.app.ml

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest

/** Downloads and verifies the MiDaS v2.1 small TFLite model (MIT licence) on first use. */
object MonoDepthModel {
    const val URL_STR = "https://github.com/isl-org/MiDaS/releases/download/v2_1/model_opt.tflite"
    const val SHA256 = "93d871071edff1218973ce25ee27ce95ccd20450c70a55e1b89efa3f5a772cdd"
    const val SIZE_MB = 66

    fun file(ctx: Context) = File(File(ctx.filesDir, "models").apply { mkdirs() }, "midas_v21_small.tflite")
    fun isReady(ctx: Context) = file(ctx).let { it.exists() && it.length() > 1_000_000 }

    /** Blocking; [onProgress] receives 0..1. Verifies the SHA-256 before the file becomes visible. */
    fun download(ctx: Context, onProgress: (Float) -> Unit) {
        val dest = file(ctx); val tmp = File(dest.parentFile, dest.name + ".part")
        var conn = URL(URL_STR).openConnection() as HttpURLConnection
        var hops = 0
        while (conn.responseCode in 301..308 && hops++ < 5) {
            val loc = conn.getHeaderField("Location"); conn.disconnect()
            conn = URL(loc).openConnection() as HttpURLConnection
        }
        if (conn.responseCode != 200) { conn.disconnect(); throw java.io.IOException("Download failed: HTTP ${conn.responseCode}") }
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: (SIZE_MB * 1_000_000L)
        val md = MessageDigest.getInstance("SHA-256")
        conn.inputStream.use { input -> tmp.outputStream().use { out ->
            val buf = ByteArray(1 shl 16); var done = 0L
            while (true) { val n = input.read(buf); if (n < 0) break; out.write(buf, 0, n); md.update(buf, 0, n); done += n; onProgress((done.toFloat() / total).coerceAtMost(1f)) }
        } }
        conn.disconnect()
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        if (hex != SHA256) { tmp.delete(); throw java.io.IOException("Model checksum mismatch") }
        if (!tmp.renameTo(dest)) throw java.io.IOException("Could not store model")
    }
}

/**
 * MiDaS small inference. Output = relative inverse depth (larger = closer), 256x256.
 * Must be created and used on ONE thread (GPU delegate requirement).
 */
class MonoDepth(ctx: Context) : AutoCloseable {
    val size = 256
    private var gpu: GpuDelegate? = null
    private val interp: Interpreter
    val usesGpu: Boolean
    private val input = ByteBuffer.allocateDirect(size * size * 3 * 4).order(ByteOrder.nativeOrder())
    private val output = ByteBuffer.allocateDirect(size * size * 4).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(size * size)

    init {
        val map = FileInputStream(MonoDepthModel.file(ctx)).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
        var it: Interpreter? = null; var g = false
        try {
            val d = GpuDelegate(); gpu = d
            it = Interpreter(map, Interpreter.Options().addDelegate(d)); g = true
        } catch (t: Throwable) {
            gpu?.close(); gpu = null
            it = Interpreter(map, Interpreter.Options().setNumThreads(4))
        }
        interp = it!!; usesGpu = g
    }

    /** [bmp] must be upright and [size]x[size]. Returns [size]*[size] floats (row-major). */
    fun infer(bmp: Bitmap): FloatArray {
        bmp.getPixels(pixels, 0, size, 0, 0, size, size)
        input.rewind()
        for (p in pixels) {
            input.putFloat((((p shr 16) and 0xFF) / 255f - 0.485f) / 0.229f)
            input.putFloat((((p shr 8) and 0xFF) / 255f - 0.456f) / 0.224f)
            input.putFloat(((p and 0xFF) / 255f - 0.406f) / 0.225f)
        }
        output.rewind(); input.rewind()
        interp.run(input, output)
        output.rewind()
        val out = FloatArray(size * size); output.asFloatBuffer().get(out)
        return out
    }

    override fun close() { interp.close(); gpu?.close() }
}
