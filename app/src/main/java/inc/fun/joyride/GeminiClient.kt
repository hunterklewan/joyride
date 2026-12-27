package inc.`fun`.joyride

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal data class GeminiEndpoint(val model: String, val url: String)

internal object GeminiClient {
    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 60_000

    /** Probe the API key and return a suitable model, preferring the configured one. */
    suspend fun resolveModel(apiKey: String, preferred: String): String = withContext(Dispatchers.IO) {
        val wanted = preferred.trim().ifEmpty { GeminiSettings.DEFAULT_MODEL }
        val candidates = linkedSetOf(
            wanted,
            GeminiSettings.DEFAULT_MODEL,
            "gemini-4-lite",
            "gemini-4-flash-lite",
            "gemini-3.8-flash-lite",
            "gemini-3.5-flash-lite",
        )
        val models = listModels(apiKey).map { it.removePrefix("models/") }
        if (models.isEmpty()) return@withContext wanted
        if (wanted in models) return@withContext wanted
        for (candidate in candidates) {
            if (candidate in models) return@withContext candidate
        }
        models.firstOrNull { it.contains("flash-lite", ignoreCase = true) } ?: models.first()
    }

    private fun listModels(apiKey: String): List<String> {
        val conn = (URL("$BASE_URL?pageSize=1000").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("x-goog-api-key", apiKey)
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = CONNECT_TIMEOUT_MS
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException(readError(body, code))
            val models = JSONObject(body).optJSONArray("models") ?: JSONArray()
            return buildList {
                for (i in 0 until models.length()) {
                    val name = models.optJSONObject(i)?.optString("name").orEmpty()
                    val methods = models.optJSONObject(i)?.optJSONArray("supportedGenerationMethods")
                    val supportsGenerate = methods == null || (0 until methods.length()).any {
                        methods.optString(it) == "generateContent"
                    }
                    if (name.isNotEmpty() && supportsGenerate) add(name.removePrefix("models/"))
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Ask Gemini for the next action(s) given the current screenshot and task. */
    suspend fun nextAction(
        apiKey: String,
        model: String,
        systemPrompt: String,
        conversation: JSONArray,
        screenshot: Bitmap?,
        timeoutMs: Int = 45_000,
    ): JSONObject = withContext(Dispatchers.IO) {
        val imageBase64 = screenshot?.let { encodeJpeg(it) }
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put("contents", conversation)
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.15)
                put("maxOutputTokens", 2048)
                put("responseMimeType", "application/json")
            })
        }
        var lastError: Exception? = null
        for (attempt in 0..1) {
            val modelToUse = if (attempt == 0) model else fallbackModel(model)
            val url = "$BASE_URL/${URLEncoder.encode(modelToUse, Charsets.UTF_8.name()).replace("+", "%20")}:generateContent"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("x-goog-api-key", apiKey)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = timeoutMs
                outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val e = IOException(readError(response, code))
                    lastError = e
                    if (code == 404 && attempt == 0) continue
                    throw e
                }
                val text = extractText(response)
                return@withContext parseAction(text, imageWidth = screenshot?.width, imageHeight = screenshot?.height)
            } catch (e: Exception) {
                lastError = e
                if (attempt == 1) throw e
            } finally {
                conn.disconnect()
            }
        }
        throw lastError ?: IOException("Gemini ไม่ตอบกลับ")
    }

    private fun fallbackModel(current: String): String = when (current) {
        "gemini-4-flash-lite" -> "gemini-4-lite"
        "gemini-4-lite" -> "gemini-3.8-flash-lite"
        "gemini-3.8-flash-lite" -> "gemini-3.5-flash-lite"
        else -> "gemini-4-flash-lite"
    }

    fun userContent(text: String, screenshot: Bitmap?, previousResponse: JSONObject? = null): JSONObject {
        val parts = JSONArray()
        if (text.isNotBlank()) parts.put(JSONObject().put("text", text))
        if (screenshot != null) {
            val jpeg = encodeJpeg(screenshot)
            parts.put(JSONObject().put("inlineData", JSONObject().apply {
                put("mimeType", "image/jpeg")
                put("data", jpeg)
            }))
        }
        if (parts.length() == 0) parts.put(JSONObject().put("text", "(no text)"))
        return JSONObject().put("role", "user").put("parts", parts)
    }

    fun modelContent(action: JSONObject): JSONObject =
        JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", action.toString())))

    private fun encodeJpeg(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 72, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun extractText(response: String): String {
        val root = JSONObject(response)
        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val feedback = root.optJSONObject("promptFeedback")?.optString("blockReason")
            throw IOException("Gemini ไม่ได้ส่งคำตอบ${if (feedback.isNullOrBlank()) "" else " ($feedback)"}")
        }
        val parts = candidates.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val text = buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                append(part.optString("text"))
            }
        }
        return text.trim()
    }

    fun parseAction(raw: String, imageWidth: Int?, imageHeight: Int?): JSONObject {
        var cleaned = raw.trim()
        if (cleaned.startsWith("```")) {
            cleaned = cleaned.removePrefix("```json").removePrefix("```").trim()
            if (cleaned.endsWith("```")) cleaned = cleaned.removeSuffix("```").trim()
        }
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start >= 0 && end > start) cleaned = cleaned.substring(start, end + 1)
        val obj = runCatching { JSONObject(cleaned) }.getOrElse {
            return JSONObject().put("say", raw.take(500)).put("actions", JSONArray())
        }.apply {
            if (imageWidth != null && imageHeight != null) {
                put("imageWidth", imageWidth)
                put("imageHeight", imageHeight)
            }
        }
        return obj
    }

    private fun readError(body: String, code: Int): String {
        val msg = runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull()
        return when (code) {
            400 -> "คำขอไม่ถูกต้อง: ${msg ?: "ตรวจสอบรุ่นโมเดล"}"
            401, 403 -> "Gemini API Key ไม่ถูกต้องหรือไม่มีสิทธิ์"
            404 -> "ไม่พบโมเดล Gemini นี้: ${msg ?: ""}"
            429 -> "Gemini โควตาครบหรือถูกจำกัดชั่วคราว: ${msg ?: ""}"
            503 -> "Gemini ไม่พร้อมใช้งานชั่วคราว: ${msg ?: ""}"
            else -> "Gemini error $code: ${msg ?: body.take(200)}"
        }
    }
}
