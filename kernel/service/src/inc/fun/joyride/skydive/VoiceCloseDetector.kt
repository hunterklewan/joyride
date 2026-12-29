package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Listens for "pause joy"/"พักจอย" and "close joy"/"ปิดจอย" on the PCM already captured
 * by WebRTC by feeding the local on-device SpeechRecognizer through a pipe. No
 * microphone is opened by the recognizer and no network/API quota is used.
 *
 * The recognizer runs as a single endless segmented session for as long as possible.
 * Restarting it after every NO_MATCH/SPEECH_TIMEOUT previously caused a busy restart
 * loop, heavy CPU/battery use and dropped commands. It now keeps the session and pipe
 * alive during silence, restarts only on real faults/stalls with exponential backoff,
 * and protects against late callbacks from an old recognizer via a generation token.
 *
 * If Thai on-device recognition is not installed it falls back to the English model
 * and relies on the phonetic aliases in WakePhrases ("park joy", "puck joy", ...).
 */
internal class VoiceCloseDetector(
    private val context: Context,
    private val onPause: (String) -> Unit,
    private val onClose: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val queue = LinkedBlockingQueue<ByteArray>(160)
    @Volatile private var running = false
    @Volatile private var triggered = false
    private var recognizer: SpeechRecognizer? = null
    private var readFd: ParcelFileDescriptor? = null
    @Volatile private var output: ParcelFileDescriptor.AutoCloseOutputStream? = null
    private var writer: Thread? = null
    private var restart: Runnable? = null
    private var watchdog: Runnable? = null
    private var resultCheck: Runnable? = null
    private var generation = 0
    private var thaiUnavailable = false
    private var englishUnavailable = false
    private var lastStart = 0L
    private var failures = 0
    private var quickNoMatches = 0
    private var lastNoMatchAt = 0L

    fun start() {
        main.post {
            if (running) return@post
            // Do not start a pipe thread / retry loop when the local model is missing.
            if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                Log.w(TAG, "On-device speech recognition unavailable; active voice pause disabled")
                return@post
            }
            running = true
            triggered = false
            thaiUnavailable = false
            englishUnavailable = false
            failures = 0
            quickNoMatches = 0
            lastNoMatchAt = 0L
            queue.clear()
            writer = Thread({ writeLoop() }, "JoyCloseAudioPipe").apply {
                isDaemon = true
                start()
            }
            startRecognizer()
        }
    }

    /** Called from the WebRTC audio capture thread. Never blocks that thread. */
    fun feed(data: ByteArray?, sampleRate: Int, channels: Int) {
        if (!running || triggered || data == null || data.isEmpty()) return
        val rate = if (sampleRate > 0) sampleRate else 16000
        val ch = if (channels > 0) channels else 1
        val pcm = if (rate == 16000 && ch == 1) data else convert(data, rate, ch)
        if (pcm.isNotEmpty()) queue.offer(pcm)
    }

    private fun convert(data: ByteArray, rate: Int, channels: Int): ByteArray {
        val frameBytes = 2 * channels
        val frames = data.size / frameBytes
        if (frames <= 0) return ByteArray(0)
        // WebRTC normally delivers 48 kHz audio. Averaging three 48 kHz frames gives an
        // anti-aliased 16 kHz stream with integer-only work (no per-sample doubles).
        if (rate == 48000 && (channels == 1 || channels == 2)) {
            val outFrames = frames / 3
            if (outFrames <= 0) return ByteArray(0)
            val out = ByteArray(outFrames * 2)
            var di = 0
            var oi = 0
            for (f in 0 until outFrames) {
                var sum = 0
                var p = di
                for (k in 0 until 3) {
                    if (channels == 1) {
                        sum += ((data[p].toInt() and 0xff) or (data[p + 1].toInt() shl 8)).toShort().toInt()
                        p += 2
                    } else {
                        val left = ((data[p].toInt() and 0xff) or (data[p + 1].toInt() shl 8)).toShort().toInt()
                        val right = ((data[p + 2].toInt() and 0xff) or (data[p + 3].toInt() shl 8)).toShort().toInt()
                        sum += (left + right) / 2
                        p += 4
                    }
                }
                val value = (sum / 3).coerceIn(-32768, 32767)
                out[oi++] = (value and 0xff).toByte()
                out[oi++] = ((value shr 8) and 0xff).toByte()
                di += 3 * frameBytes
            }
            return out
        }
        val outFrames = (frames.toLong() * 16000L / rate.toLong()).toInt().coerceAtLeast(1)
        val out = ByteArray(outFrames * 2)
        var oi = 0
        for (i in 0 until outFrames) {
            val pos = i.toDouble() * rate / 16000.0
            val i0 = pos.toInt().coerceAtMost(frames - 1)
            val i1 = (i0 + 1).coerceAtMost(frames - 1)
            val frac = (pos - i0).toFloat()
            var a = 0
            var b = 0
            for (c in 0 until channels) {
                a += sample(data, i0 * frameBytes + c * 2)
                b += sample(data, i1 * frameBytes + c * 2)
            }
            val avgA = a / channels
            val avgB = b / channels
            val value = (avgA + (avgB - avgA) * frac).toInt().coerceIn(-32768, 32767)
            out[oi++] = (value and 0xff).toByte()
            out[oi++] = ((value shr 8) and 0xff).toByte()
        }
        return out
    }

    private fun sample(data: ByteArray, at: Int): Int {
        if (at + 1 >= data.size) return 0
        return ((data[at].toInt() and 0xff) or (data[at + 1].toInt() shl 8)).toShort().toInt()
    }

    private fun writeLoop() {
        while (running || !queue.isEmpty()) {
            val pcm = try { queue.poll(200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { return }
            if (pcm == null) continue
            val out = output ?: continue
            try {
                out.write(pcm)
            } catch (_: Exception) {
                // The recognizer closed/restarted its pipe. The next pipe picks up fresh audio.
            }
        }
    }

    private fun currentLanguage(): String? {
        if (!thaiUnavailable) return "th-TH"
        if (!englishUnavailable) return "en-US"
        return null
    }

    private fun startRecognizer() {
        if (!running || triggered) return
        teardownRecognizer()
        queue.clear()
        lastStart = SystemClock.uptimeMillis()
        lastNoMatchAt = 0L
        quickNoMatches = 0
        val language = currentLanguage()
        if (language == null) {
            Log.w(TAG, "No supported on-device recognition language; voice pause disabled")
            triggered = true
            running = false
            queue.clear()
            runCatching { writer?.interrupt() }
            writer = null
            return
        }
        val engine = createRecognizer()
        if (engine == null) {
            Log.w(TAG, "On-device speech recognizer unavailable")
            scheduleRestart(failureDelay(1500))
            return
        }
        val gen = generation
        recognizer = engine
        engine.setRecognitionListener(listenerFor(gen))
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            readFd = pipe[0]
            val stream = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            output = stream
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
            Log.d(TAG, "Start pipe recognizer lang=$language")
            armWatchdog(gen)
            engine.startListening(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start pipe recognizer", e)
            scheduleRestart(failureDelay(700))
        }
    }

    private fun createRecognizer(): SpeechRecognizer? {
        return try {
            if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else null
        } catch (_: Exception) { null }
    }

    /** Invalidates late callbacks from the old recognizer and closes its pipe. */
    private fun teardownRecognizer() {
        generation++
        restart?.let { main.removeCallbacks(it) }
        restart = null
        watchdog?.let { main.removeCallbacks(it) }
        watchdog = null
        resultCheck?.let { main.removeCallbacks(it) }
        resultCheck = null
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        runCatching { output?.close() }
        output = null
        runCatching { readFd?.close() }
        readFd = null
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!running || triggered) return
        teardownRecognizer()
        val task = Runnable {
            restart = null
            if (running && !triggered) startRecognizer()
        }
        restart = task
        main.postDelayed(task, delayMs)
    }

    private fun failureDelay(baseMs: Long): Long {
        val now = SystemClock.uptimeMillis()
        val quick = lastStart > 0L && now - lastStart < 700L
        if (quick) failures = (failures + 1).coerceAtMost(5) else failures = 0
        val factor = if (failures <= 1) 1L else 1L shl (failures - 1).coerceAtMost(4)
        return (baseMs * factor).coerceAtMost(12_000L)
    }

    private fun armWatchdog(gen: Int) {
        watchdog?.let { main.removeCallbacks(it) }
        val task = Runnable {
            watchdog = null
            if (running && !triggered && gen == generation) {
                Log.w(TAG, "Pipe recognizer stalled; restarting")
                failures = 0
                scheduleRestart(150)
            }
        }
        watchdog = task
        main.postDelayed(task, 12_000L)
    }

    private fun clearResultCheck() {
        resultCheck?.let { main.removeCallbacks(it) }
        resultCheck = null
    }

    /**
     * Segmented on-device recognition normally stays alive after a result. Some engines
     * still end the session, so if nothing else arrives shortly after a non-command result
     * we recreate the session once; any real speech event cancels this check.
     */
    private fun armResultCheck(gen: Int) {
        clearResultCheck()
        val task = Runnable {
            resultCheck = null
            if (running && !triggered && gen == generation) {
                Log.d(TAG, "Pipe session idle after result; refreshing")
                failures = 0
                scheduleRestart(120)
            }
        }
        resultCheck = task
        main.postDelayed(task, 1500L)
    }

    private fun handleTexts(texts: List<String>): Boolean {
        val command = WakePhrases.matchActive(texts) ?: return false
        triggered = true
        running = false
        when (command.action) {
            WakePhrases.Action.PAUSE -> {
                Log.i(TAG, "Pause phrase detected: ${command.phrase.take(60)}")
                teardownRecognizer()
                queue.clear()
                onPause(command.phrase)
            }
            WakePhrases.Action.CLOSE -> {
                Log.i(TAG, "Close phrase detected: ${command.phrase.take(60)}")
                teardownRecognizer()
                queue.clear()
                onClose(command.phrase)
            }
            WakePhrases.Action.WAKE -> Unit
        }
        return true
    }

    private fun textsOf(bundle: Bundle?): List<String> =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()

    private fun listenerFor(gen: Int) = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (running && gen == generation) armWatchdog(gen)
        }
        override fun onBeginningOfSpeech() {
            if (running && gen == generation) {
                quickNoMatches = 0
                lastNoMatchAt = 0L
                clearResultCheck()
                armWatchdog(gen)
            }
        }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            if (running && gen == generation) armWatchdog(gen)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!running || triggered || gen != generation) return
            quickNoMatches = 0
            lastNoMatchAt = 0L
            clearResultCheck()
            armWatchdog(gen)
            if (handleTexts(textsOf(partialResults))) return
        }

        override fun onResults(results: Bundle?) {
            if (!running || triggered || gen != generation) return
            val texts = textsOf(results)
            if (handleTexts(texts)) return
            if (texts.isNotEmpty()) Log.d(TAG, "Heard (pipe): ${texts.first().take(80)}")
            failures = 0
            quickNoMatches = 0
            lastNoMatchAt = 0L
            armWatchdog(gen)
            armResultCheck(gen)
        }

        override fun onError(error: Int) {
            if (!running || triggered || gen != generation) return
            when (error) {
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                    if (!thaiUnavailable) {
                        thaiUnavailable = true
                        Log.w(TAG, "Thai on-device language unavailable; trying English")
                    } else if (!englishUnavailable) {
                        englishUnavailable = true
                        Log.w(TAG, "English on-device language unavailable too")
                    }
                    scheduleRestart(150)
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // Keep the segmented session alive instead of tearing it down on every
                    // silence. Only back off if an engine returns errors in a tight loop.
                    val now = SystemClock.uptimeMillis()
                    if (lastNoMatchAt > 0L && now - lastNoMatchAt < 700L) {
                        quickNoMatches++
                    } else {
                        quickNoMatches = 1
                    }
                    lastNoMatchAt = now
                    if (quickNoMatches >= 3) {
                        quickNoMatches = 0
                        lastNoMatchAt = 0L
                        scheduleRestart(failureDelay(400))
                    } else {
                        armWatchdog(gen)
                    }
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> scheduleRestart(failureDelay(800))
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> scheduleRestart(failureDelay(3000))
                else -> {
                    Log.d(TAG, "Pipe recognizer error=$error")
                    scheduleRestart(failureDelay(500))
                }
            }
        }
    }

    fun stop() {
        main.post {
            if (!running && recognizer == null) return@post
            running = false
            triggered = true
            teardownRecognizer()
            queue.clear()
            runCatching { writer?.interrupt() }
            writer = null
        }
    }

    companion object {
        private const val TAG = "JoyClose"
    }
}
