package inc.`fun`.joyride

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini 4 Live voice client. OpenAI Skydive remains responsible for all device actions;
 * its short caption/label text is sent as a text turn to Gemini 4 Live, which streams back
 * raw 24 kHz PCM audio that is played locally.
 */
internal class GeminiLiveVoice(
    private val context: Context,
    private val onNotice: (String) -> Unit = {},
) {
    private sealed class AudioEvent {
        class Pcm(val bytes: ByteArray) : AudioEvent()
        object TurnComplete : AudioEvent()
        object Flush : AudioEvent()
        object Shutdown : AudioEvent()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "GeminiLiveScheduler").apply { isDaemon = true }
    }
    private val audioQueue = LinkedBlockingQueue<AudioEvent>()
    private val connecting = AtomicBoolean(false)
    private val reconnectScheduled = AtomicBoolean(false)

    @Volatile private var socket: WebSocket? = null
    @Volatile private var audioThread: Thread? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var open = false
    @Volatile private var setupDone = false
    @Volatile private var shutdown = false
    @Volatile private var pendingText: String? = null
    @Volatile private var apiKey: String = ""
    @Volatile private var model: String = GeminiSettings.DEFAULT_MODEL
    @Volatile private var turnInFlight = false
    @Volatile private var turnHasAudio = false
    @Volatile private var lastSpokenLabel = ""
    @Volatile private var lastSpokenAt = 0L
    private var turnWatchdog: ScheduledFuture<*>? = null
    private val noticeLock = Any()
    private var lastNotice = ""
    private var lastNoticeAt = 0L
    private val stateLock = Any()

    fun start(apiKey: String, model: String) {
        this.apiKey = apiKey.trim()
        this.model = model.trim().ifEmpty { GeminiSettings.DEFAULT_MODEL }
        shutdown = false
        if (this.apiKey.isEmpty()) {
            notice(context.getString(R.string.gemini_voice_error,
                context.getString(R.string.gemini_key_missing)))
            return
        }
        startAudioThread()
        connect()
    }

    fun speakLabel(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || shutdown) return
        val now = SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            if (clean == lastSpokenLabel && now - lastSpokenAt < 4_000L) return
            lastSpokenLabel = clean
            lastSpokenAt = now
            pendingText = clean
        }
        if (setupDone && open) flushPending()
        else if (!shutdown) connect()
    }

    private fun connect() {
        if (shutdown || apiKey.isEmpty() || !connecting.compareAndSet(false, true)) return
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$encodedKey"
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, listener)
        notice(context.getString(R.string.gemini_voice_connecting))
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== socket || shutdown) {
                runCatching { webSocket.close(1000, null) }
                return
            }
            open = true
            try {
                val setup = buildSetup()
                if (!webSocket.send(setup.toString())) {
                    open = false
                    connecting.set(false)
                    notice(context.getString(R.string.gemini_voice_error, "send setup failed"))
                    runCatching { webSocket.close(1011, "setup send failed") }
                    scheduleReconnect()
                }
            } catch (t: Throwable) {
                open = false
                connecting.set(false)
                notice(context.getString(R.string.gemini_voice_error, t.message ?: "setup error"))
                runCatching { webSocket.close(1011, "setup error") }
                scheduleReconnect()
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
            handleMessage(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            if (webSocket !== socket) return
            handleMessage(bytes.utf8())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== socket) return
            val wasSetUp = setupDone
            open = false
            setupDone = false
            turnInFlight = false
            connecting.set(false)
            cancelWatchdog()
            runCatching { webSocket.close(1000, null) }
            if (!shutdown) {
                if (!wasSetUp && code != 1000) {
                    notice(context.getString(R.string.gemini_voice_error,
                        "closed $code ${reason.take(120)}".trim()))
                }
                scheduleReconnect()
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== socket) return
            socket = null
            open = false
            setupDone = false
            turnInFlight = false
            connecting.set(false)
            cancelWatchdog()
            if (!shutdown) scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== socket) return
            socket = null
            open = false
            setupDone = false
            turnInFlight = false
            connecting.set(false)
            cancelWatchdog()
            val detail = failureDetail(t, response)
            Log.w(TAG, "Gemini Live socket failed: $detail")
            if (!shutdown) {
                notice(context.getString(R.string.gemini_voice_error, detail))
                scheduleReconnect()
            }
        }
    }

    private fun failureDetail(t: Throwable, response: Response?): String {
        val body = runCatching { response?.body?.string() }.getOrNull()
        val apiMessage = runCatching {
            JSONObject(body.orEmpty()).optJSONObject("error")?.optString("message")
        }.getOrNull()
        return when {
            !apiMessage.isNullOrBlank() -> apiMessage.take(220)
            !body.isNullOrBlank() -> "HTTP ${response?.code ?: "?"} ${body.take(180)}"
            response != null -> "HTTP ${response.code} ${t.message.orEmpty()}".trim()
            else -> t.message ?: t.javaClass.simpleName
        }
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
            JSONObject().put("voiceName", "Aoede")))
        generation.put("speechConfig", speech)
        setup.put("generationConfig", generation)
        setup.put("outputAudioTranscription", JSONObject())
        val prompt = "คุณคือเสียงพูดภาษาไทยของ Joyride ผู้ช่วยควบคุมมือถือ " +
            "ข้อความที่ได้รับเป็นสถานะหรือคำอธิบายสั้น ๆ จาก OpenAI Skydive " +
            "ให้พูดเป็นประโยคสั้น เป็นธรรมชาติ และเป็นมิตร คล้ายผู้ช่วยที่กำลังช่วยผู้ใช้อยู่ " +
            "ห้ามอธิบายว่าตนเป็นโมเดลภาษา และไม่ต้องขอโทษเกินจำเป็น " +
            "ถ้าข้อความสั้นมากให้พูดขยายพอเข้าใจ เช่น แอปเปิดแล้ว กำลังแตะปุ่ม หรือพิมพ์ข้อความแล้ว " +
            "ตอบเป็นเสียงเท่านั้น"
        setup.put("systemInstruction", JSONObject().put("parts",
            JSONArray().put(JSONObject().put("text", prompt))))
        return JSONObject().put("setup", setup)
    }

    private fun handleMessage(raw: String) {
        try {
            val json = JSONObject(raw)
            val error = json.optJSONObject("error")
            if (error != null) {
                val message = error.optString("message").ifBlank { error.toString() }
                Log.w(TAG, "Gemini Live error: $message")
                notice(context.getString(R.string.gemini_voice_error, message.take(220)))
                return
            }
            if (json.has("setupComplete")) {
                setupDone = true
                open = true
                connecting.set(false)
                reconnectScheduled.set(false)
                notice(context.getString(R.string.gemini_voice_ready))
                flushPending()
                return
            }
            val content = json.optJSONObject("serverContent") ?: return
            if (content.optBoolean("interrupted", false)) {
                audioQueue.offer(AudioEvent.Flush)
                turnInFlight = false
                cancelWatchdog()
                flushPending()
            }
            val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val inline = part.optJSONObject("inlineData")
                        ?: part.optJSONObject("inline_data")
                        ?: continue
                    val mime = inline.optString("mimeType", inline.optString("mime_type"))
                    if (mime.isNotEmpty() && !mime.startsWith("audio/", true)) continue
                    val data = inline.optString("data")
                    if (data.isEmpty()) continue
                    val pcm = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: continue
                    if (pcm.isNotEmpty()) {
                        turnHasAudio = true
                        audioQueue.offer(AudioEvent.Pcm(pcm))
                    }
                }
            }
            if (content.optBoolean("turnComplete", false)) {
                turnInFlight = false
                cancelWatchdog()
                audioQueue.offer(AudioEvent.TurnComplete)
                flushPending()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gemini Live message parse error", e)
        }
    }

    private fun flushPending() {
        var scheduled = false
        synchronized(stateLock) {
            if (shutdown || !setupDone || !open || turnInFlight) return
            val text = pendingText ?: return
            val ws = socket ?: return
            val turn = JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text",
                    "สถานะล่าสุดจาก OpenAI Skydive: $text\nพูดเป็นภาษาไทยสั้น ๆ ให้ผู้ใช้ฟัง")))
            val payload = JSONObject().put("clientContent", JSONObject()
                .put("turns", JSONArray().put(turn)).put("turnComplete", true))
            if (!ws.send(payload.toString())) {
                connecting.set(false)
                scheduleReconnect()
                return
            }
            pendingText = null
            turnInFlight = true
            turnHasAudio = false
            scheduled = true
        }
        if (scheduled) {
            cancelWatchdog()
            turnWatchdog = runCatching {
                scheduler.schedule({
                    if (!turnInFlight || shutdown) return@schedule
                    val hadAudio = turnHasAudio
                    turnInFlight = false
                    if (!hadAudio) {
                        audioQueue.offer(AudioEvent.Flush)
                        notice(context.getString(R.string.gemini_voice_no_audio))
                    }
                    flushPending()
                }, 8_000L, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    private fun cancelWatchdog() {
        runCatching { turnWatchdog?.cancel(false) }
        turnWatchdog = null
    }

    private fun scheduleReconnect() {
        if (shutdown) return
        if (!reconnectScheduled.compareAndSet(false, true)) return
        runCatching {
            scheduler.schedule({
                reconnectScheduled.set(false)
                if (!shutdown) connect()
            }, 1_500L, TimeUnit.MILLISECONDS)
        }.onFailure { reconnectScheduled.set(false) }
    }

    private fun startAudioThread() {
        if (audioThread != null) return
        val thread = Thread({ audioLoop() }, "GeminiLiveAudio").apply {
            isDaemon = true
            start()
        }
        audioThread = thread
    }

    private fun buildTrack(): AudioTrack? {
        val min = AudioTrack.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val buffer = maxOf(min * 4, 48_000)
        fun attempt(usage: Int): AudioTrack? {
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(usage)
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
            }.getOrNull() ?: return null
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { track.release() }
                return null
            }
            return track
        }
        val track = attempt(AudioAttributes.USAGE_ASSISTANT)
            ?: attempt(AudioAttributes.USAGE_MEDIA)
        if (track == null) {
            notice(context.getString(R.string.gemini_voice_error,
                context.getString(R.string.gemini_voice_audio_failed)))
        } else {
            runCatching { track.setVolume(1f) }
        }
        return track
    }

    private fun audioLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var track: AudioTrack? = null
        var playing = false
        val prebuffer = ByteArrayOutputStream(48_000)
        var prebufferStartedAt = 0L
        var turnComplete = false
        var bufferEndAt = 0L

        fun ensureTrack(): AudioTrack? {
            track?.let { return it }
            track = buildTrack()
            audioTrack = track
            return track
        }

        fun pauseAndFlush() {
            if (playing) {
                runCatching { track?.pause() }
                runCatching { track?.flush() }
            }
            playing = false
            prebuffer.reset()
            prebufferStartedAt = 0L
            turnComplete = false
            bufferEndAt = 0L
        }

        fun writePcm(data: ByteArray) {
            if (data.isEmpty()) return
            val t = ensureTrack() ?: return
            var offset = 0
            while (offset < data.size && !shutdown) {
                val written = runCatching {
                    t.write(data, offset, data.size - offset, AudioTrack.WRITE_BLOCKING)
                }.getOrDefault(0)
                if (written <= 0) break
                offset += written
            }
            if (offset > 0) {
                val now = SystemClock.elapsedRealtime()
                bufferEndAt = maxOf(now, bufferEndAt) + (offset.toLong() * 1000L / 48_000L)
            }
        }

        try {
            audioLoop@ while (!shutdown) {
                if (!playing && prebuffer.size() == 0) {
                    when (val ev = audioQueue.take()) {
                        is AudioEvent.Shutdown -> break@audioLoop
                        is AudioEvent.Flush -> pauseAndFlush()
                        is AudioEvent.TurnComplete -> continue@audioLoop
                        is AudioEvent.Pcm -> {
                            val t = ensureTrack()
                            if (t == null) continue@audioLoop
                            prebuffer.reset()
                            prebuffer.write(ev.bytes)
                            prebufferStartedAt = SystemClock.elapsedRealtime()
                            turnComplete = false
                        }
                    }
                } else if (!playing) {
                    val elapsed = SystemClock.elapsedRealtime() - prebufferStartedAt
                    if (prebuffer.size() >= 11_520 || elapsed >= 220L || turnComplete) {
                        var stop = false
                        while (true) {
                            when (val ev = audioQueue.poll() ?: break) {
                                is AudioEvent.Pcm -> prebuffer.write(ev.bytes)
                                is AudioEvent.TurnComplete -> turnComplete = true
                                is AudioEvent.Flush -> {
                                    prebuffer.reset()
                                    prebufferStartedAt = SystemClock.elapsedRealtime()
                                    turnComplete = false
                                }
                                is AudioEvent.Shutdown -> { stop = true; break }
                            }
                        }
                        if (stop) break@audioLoop
                        val t = ensureTrack()
                        if (t != null && prebuffer.size() > 0) {
                            val data = prebuffer.toByteArray()
                            prebuffer.reset()
                            prebufferStartedAt = 0L
                            writePcm(data)
                            if (!shutdown) {
                                val started = runCatching { t.play() }.isSuccess &&
                                    t.playState == AudioTrack.PLAYSTATE_PLAYING
                                playing = started
                            }
                        }
                    } else {
                        when (val ev = audioQueue.poll(25, TimeUnit.MILLISECONDS)) {
                            null -> Unit
                            is AudioEvent.Pcm -> prebuffer.write(ev.bytes)
                            is AudioEvent.TurnComplete -> turnComplete = true
                            is AudioEvent.Flush -> {
                                prebuffer.reset()
                                prebufferStartedAt = SystemClock.elapsedRealtime()
                                turnComplete = false
                            }
                            is AudioEvent.Shutdown -> break@audioLoop
                        }
                    }
                } else {
                    val now = SystemClock.elapsedRealtime()
                    val wait = (bufferEndAt - now).coerceIn(20L, 120L)
                    when (val ev = audioQueue.poll(wait, TimeUnit.MILLISECONDS)) {
                        null -> {
                            if (turnComplete && now >= bufferEndAt + 120L) {
                                pauseAndFlush()
                            } else if (!turnComplete && now >= bufferEndAt + 1_400L) {
                                pauseAndFlush()
                            }
                        }
                        is AudioEvent.Pcm -> {
                            turnComplete = false
                            writePcm(ev.bytes)
                        }
                        is AudioEvent.TurnComplete -> turnComplete = true
                        is AudioEvent.Flush -> pauseAndFlush()
                        is AudioEvent.Shutdown -> break@audioLoop
                    }
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            pauseAndFlush()
            runCatching { track?.release() }
            audioTrack = null
        }
    }

    private fun notice(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        synchronized(noticeLock) {
            if (clean == lastNotice && now - lastNoticeAt < 5_000L) return
            lastNotice = clean
            lastNoticeAt = now
        }
        runCatching { onNotice(clean) }
    }

    fun shutdown() {
        shutdown = true
        open = false
        setupDone = false
        connecting.set(false)
        reconnectScheduled.set(false)
        pendingText = null
        turnInFlight = false
        cancelWatchdog()
        val ws = socket
        socket = null
        runCatching { ws?.close(1000, "bye") }
        audioQueue.offer(AudioEvent.Shutdown)
        val thread = audioThread
        if (thread != null) {
            runCatching { thread.join(800L) }
            if (thread.isAlive) {
                runCatching { thread.interrupt() }
                runCatching { audioTrack?.release() }
            }
        }
        audioThread = null
        scheduler.shutdownNow()
        runCatching { client.dispatcher.executorService.shutdown() }
    }

    companion object {
        private const val TAG = "GeminiLiveVoice"
        private const val SAMPLE_RATE = 24_000
    }
}
