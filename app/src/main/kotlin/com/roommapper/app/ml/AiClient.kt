package com.roommapper.app.ml

import android.content.Context
import android.util.Base64
import com.roommapper.core.AiDet
import com.roommapper.core.AiVision
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Settings kept in app-private prefs. (Plain prefs: the key is only as safe as the device's app sandbox.) */
class AiSettings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var apiKey: String
        get() = p.getString("anthropic_key", "") ?: ""
        set(v) { p.edit().putString("anthropic_key", v.trim()).apply() }
    var monoDepth: Boolean
        get() = p.getBoolean("mono_depth", true)
        set(v) { p.edit().putBoolean("mono_depth", v).apply() }
    var model: String
        get() = p.getString("model", "claude-sonnet-5-5") ?: "claude-sonnet-5-5"
        set(v) { p.edit().putString("model", v).apply() }
}

/** Sends one keyframe to the Claude Messages API (vision) and parses the detections. Blocking: call off the main thread. */
class AiClient(private val settings: AiSettings) {
    class AiException(msg: String) : Exception(msg)

    fun detect(jpeg: ByteArray): List<AiDet> {
        val body = JSONObject().apply {
            put("model", settings.model); put("max_tokens", 1500)
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", JSONArray()
                    .put(JSONObject().apply {
                        put("type", "image")
                        put("source", JSONObject().apply { put("type", "base64"); put("media_type", "image/jpeg"); put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)) })
                    })
                    .put(JSONObject().apply { put("type", "text"); put("text", AiVision.prompt()) }))
            }))
        }
        var attempt = 0
        while (true) {
            val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"; c.connectTimeout = 15000; c.readTimeout = 90000; c.doOutput = true
                c.setRequestProperty("content-type", "application/json")
                c.setRequestProperty("x-api-key", settings.apiKey)
                c.setRequestProperty("anthropic-version", "2023-06-01")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                if (code == 429 || code >= 500) { if (++attempt < 4) { Thread.sleep(1500L * attempt); continue } }
                val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
                if (code !in 200..299) throw AiException(if (code == 401) "Invalid API key" else "API error $code: ${text.take(200)}")
                val content = JSONObject(text).getJSONArray("content")
                val sb = StringBuilder()
                for (i in 0 until content.length()) content.getJSONObject(i).optString("text").let { sb.append(it) }
                return AiVision.parse(sb.toString())
            } finally { c.disconnect() }
        }
    }
}
