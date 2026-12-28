package inc.`fun`.joyride

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal Gemini 4 Live voice client. It receives short narration labels produced by
 * OpenAI Skydive and speaks them in Thai with raw 24 kHz PCM from BidiGenerateContent.
 */
internal class GeminiLiveVoice(private val context: Context) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GeminiLiveAudio").apply { isDaemon = true }
    }
    private val reconnectExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GeminiLiveReconnect").apply { isDaemon = true }
    }

    @Volatile private var socket: WebSocket? = null
    @Volatile private var open = false
    @Volatile private var setupDone = false
    @Volatile private var shutdown = false
    @Volatile private var pendingText: String? = null
    @Volatile private var lastSpoken: String = ""
    @Volatile private var apiKey: String = ""
    @Volatile private var model: String = GeminiSettings.DEFAULT_MODEL
    private var audioTrack: AudioTrack? = null
    private val connecting = AtomicBoolean(false)

    fun start(apiKey: String, model: String) {
        this.apiKey = apiKey.trim()
        this.model = model.trim().ifEmpty { GeminiSettings.DEFAULT_MODEL }
        shutdown = false
        if (this.apiKey.isEmpty()) return
        connect()
    }

    fun speakLabel(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || shutdown) return
        pendingText = clean
        lastSpoken = clean
        if (setupDone && open) flushPending()
        else connect()
    }

    private fun connect() {
        if (shutdown || apiKey.isEmpty() || !connecting.compareAndSet(false, true)) return
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$encodedKey"
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                open = true
                val setup = buildSetup()
                if (!webSocket.send(setup.toString())) reconnectLater()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                handleMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(1000, null) }
                open = false
                setupDone = false
                connecting.set(false)
                if (!shutdown) reconnectLater()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                open = false
                setupDone = false
                connecting.set(false)
                if (!shutdown) reconnectLater()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Gemini Live socket failed: ${t.message}")
                open = false
                setupDone = false
                connecting.set(false)
                if (!shutdown) reconnectLater()
            }
        })
    }

    private fun buildSetup(): JSONObject {
        val setup = JSONObject()
        val normalized = if (model.startsWith("models/")) model else "models/$model"
        setup.put("model", normalized)
        val generation = JSONObject()
        generation.put("responseModalities", JSONArray().put("AUDIO"))
        val speech = JSONObject()
        speech.put("languageCode", "th-TH")
        speech.put("voiceConfig", JSONObject().put("prebuiltVoiceConfig",
            JSONObject().put("voiceName", "Zephyr")))
        generation.put("speechConfig", speech)
        setup.put("generationConfig", generation)
        val prompt = "คุณคือเสียงพูดภาษาไทยของ Joyride ผู้ช่วยควบคุมมือถือ " +
            "ข้อความที่ได้รับเป็นสถานะหรือคำอธิบายสั้น ๆ จาก OpenAI Skydive " +
            "ให้พูดเป็นประโยคสั้น เป็นธรรมชาติ และเป็นมิตร คล้ายผู้ช่วยที่กำลังช่วยผู้ใช้อยู่ " +
            "ห้ามอธิบายว่าตนเป็นโมเดลภาษา และไม่ต้องขอโทษเกินจำเป็น " +
            "ถ้าข้อความสั้นมากให้พูดขยายพอเข้าใจ เช่น แอปเปิดแล้ว กำลังแตะปุ่ม หรือพิมพ์ข้อความแล้ว " +
            "ตอบเป็นเสียงเท่านั้น"
        setup.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))))
        return JSONObject().put("setup", setup)
    }

    private fun handleMessage(raw: String) {
        try {
            val json = JSONObject(raw)
            if (json.has("setupComplete")) {
                setupDone = true
                flushPending()
                return
            }
            val content = json.optJSONObject("serverContent") ?: return
            if (content.optBoolean("interrupted", false)) {
                clearAudio()
            }
            val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val inline = part.optJSONObject("inlineData")
                        ?: part.optJSONObject("inline_data")
                        ?: continue
                    val data = inline.optString("data")
                    if (data.isNotEmpty()) playPcm(Base64.decode(data, Base64.DEFAULT))
                }
            }
            if (content.optBoolean("turnComplete", false)) {
                pendingText = null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gemini Live message parse error", e)
        }
    }

    private fun flushPending() {
        val text = pendingText ?: return
        val ws = socket ?: return
        if (!setupDone || !open) return
        pendingText = null
        val turn = JSONObject().put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text",
                "สถานะล่าสุดจาก OpenAI Skydive: $text\nพูดเป็นภาษาไทยสั้น ๆ ให้ผู้ใช้ฟัง")))
        val payload = JSONObject().put("clientContent", JSONObject()
            .put("turns", JSONArray().put(turn)).put("turnComplete", true))
        if (!ws.send(payload.toString())) {
            pendingText = text
            reconnectLater()
        }
    }

    private fun playPcm(pcm: ByteArray) {
        if (shutdown) return
        try {
            audioExecutor.execute {
                if (shutdown) return@execute
                val track = ensureTrack() ?: return@execute
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                var offset = 0
                while (offset < pcm.size && !shutdown) {
                    val written = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    offset += written
                }
            }
        } catch (_: Exception) { }
    }

    private fun ensureTrack(): AudioTrack? {
        var track = audioTrack
        if (track != null) return track
        val min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val buffer = maxOf(min, 9600)
        track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setBufferSizeInBytes(buffer)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()
        audioTrack = track
        return track
    }

    private fun clearAudio() {
        try {
            audioExecutor.execute {
                runCatching {
                    audioTrack?.pause()
                    audioTrack?.flush()
                }
            }
        } catch (_: Exception) { }
    }

    private fun reconnectLater() {
        if (shutdown || apiKey.isEmpty()) return
        runCatching {
            reconnectExecutor.execute {
                if (shutdown) return@execute
                Thread.sleep(1500L)
                if (!shutdown) connect()
            }
        }
    }

    fun shutdown() {
        shutdown = true
        open = false
        setupDone = false
        connecting.set(false)
        pendingText = null
        runCatching { socket?.close(1000, "bye") }
        socket = null
        try {
            audioExecutor.execute {
                runCatching {
                    audioTrack?.pause()
                    audioTrack?.flush()
                    audioTrack?.release()
                }
                audioTrack = null
            }
        } catch (_: Exception) { }
        audioExecutor.shutdown()
        reconnectExecutor.shutdownNow()
        runCatching { client.dispatcher.executorService.shutdown() }
    }

    companion object {
        private const val TAG = "GeminiLiveVoice"
        private const val SAMPLE_RATE = 24000
    }
}
