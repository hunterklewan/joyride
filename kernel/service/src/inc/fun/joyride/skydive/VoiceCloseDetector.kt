package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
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
    private var thaiUnavailable = false
    private var englishUnavailable = false

    fun start() {
        main.post {
            if (running) return@post
            running = true
            triggered = false
            writer = Thread({ writeLoop() }, "JoyCloseAudioPipe").apply {
                isDaemon = true
                start()
            }
            if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                Log.w(TAG, "On-device speech recognition unavailable; active voice pause disabled")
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
                // The recognizer closed/restarted its pipe. The next pipe will pick up fresh audio.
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
        val language = currentLanguage()
        if (language == null) {
            Log.w(TAG, "No supported on-device recognition language")
            scheduleRestart(3000)
            return
        }
        val engine = createRecognizer()
        if (engine == null) {
            Log.w(TAG, "On-device speech recognizer unavailable")
            scheduleRestart(1500)
            return
        }
        recognizer = engine
        engine.setRecognitionListener(listener)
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
            engine.startListening(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start pipe recognizer", e)
            teardownRecognizer()
            scheduleRestart(700)
        }
    }

    private fun createRecognizer(): SpeechRecognizer? {
        return try {
            if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else null
        } catch (_: Exception) { null }
    }

    private fun teardownRecognizer() {
        restart?.let { main.removeCallbacks(it) }
        restart = null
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

    private fun handleTexts(texts: List<String>): Boolean {
        val pause = texts.firstOrNull { WakePhrases.isPause(it) }
        if (pause != null) {
            triggered = true
            running = false
            Log.i(TAG, "Pause phrase detected: ${pause.take(60)}")
            teardownRecognizer()
            queue.clear()
            onPause(pause)
            return true
        }
        val match = texts.firstOrNull { WakePhrases.isClose(it) }
        if (match != null) {
            triggered = true
            running = false
            Log.i(TAG, "Close phrase detected: ${match.take(60)}")
            teardownRecognizer()
            queue.clear()
            onClose(match)
            return true
        }
        return false
    }

    private fun textsOf(bundle: Bundle?): List<String> =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!running || triggered) return
            if (handleTexts(textsOf(partialResults))) return
        }

        override fun onResults(results: Bundle?) {
            if (!running || triggered) return
            val texts = textsOf(results)
            if (handleTexts(texts)) return
            if (texts.isNotEmpty()) Log.d(TAG, "Heard (pipe): ${texts.first().take(80)}")
            scheduleRestart(60)
        }

        override fun onError(error: Int) {
            if (!running || triggered) return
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
                    scheduleRestart(120)
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRestart(50)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> scheduleRestart(350)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> scheduleRestart(1500)
                else -> {
                    Log.d(TAG, "Pipe recognizer error=$error")
                    scheduleRestart(250)
                }
            }
        }
    }

    fun stop() {
        main.post {
            if (!running && recognizer == null) return@post
            running = false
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
