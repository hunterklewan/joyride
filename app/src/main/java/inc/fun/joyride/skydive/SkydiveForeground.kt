package inc.`fun`.joyride.skydive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import inc.`fun`.joyride.GeminiAgent
import inc.`fun`.joyride.GeminiSettings
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import inc.`fun`.joyride.shizuku.ShizukuBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class SkydiveForeground : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pendingUtterances = AtomicInteger(0)

    private lateinit var settings: GeminiSettings
    private lateinit var bridge: ShizukuBridge
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private var listening = false
    private var processing = false
    private var alive = false
    private var cleaned = false
    private var awake = false
    private var agentJob: Job? = null

    var muted: Boolean = false
        private set

    private val isActive: Boolean
        get() = alive && _current.value === this

    private val restartListeningTask = Runnable {
        if (isActive && !muted && !processing && pendingUtterances.get() == 0) {
            startListeningInternal()
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (isActive) {
                updateStatus(getString(if (awake) R.string.joyride_listening else R.string.joyride_standby))
            }
        }

        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit

        override fun onError(error: Int) {
            listening = false
            if (!isActive || muted || processing) return
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                serviceScope.launch {
                    if (bridge.ensureOwnPermissions()) {
                        scheduleListeningRestart(400)
                    } else {
                        updateStatus(getString(R.string.joyride_mic_permission))
                    }
                }
                return
            }
            val delay = when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 900L
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER,
                -> 1200L
                else -> 350L
            }
            scheduleListeningRestart(delay)
        }

        override fun onResults(results: Bundle?) {
            listening = false
            if (!isActive || muted) return
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isEmpty()) {
                scheduleListeningRestart(300)
            } else {
                handleRecognized(text)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        settings = GeminiSettings(this)
        bridge = ShizukuBridge.get(this)
        bridge.init()
        createNotificationChannel()
        initializeTts()
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).also {
                it.setRecognitionListener(recognitionListener)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            end()
            return START_NOT_STICKY
        }
        if (isActive) return START_NOT_STICKY

        alive = true
        _current.value = this
        enterForeground(getString(R.string.shizuku_status_connecting))
        StartWidget.refresh(this)

        if (!settings.isConfigured) {
            updateStatus(getString(R.string.joyride_key_required))
            end()
            return START_NOT_STICKY
        }
        if (recognizer == null) {
            updateStatus("SpeechRecognizer ไม่พร้อมใช้งานบนเครื่องนี้")
            end()
            return START_NOT_STICKY
        }
        serviceScope.launch {
            if (!isActive) return@launch
            updateStatus(getString(R.string.shizuku_status_connecting))
            if (!bridge.isReady) {
                val ready = bridge.awaitReady(8000L)
                if (!isActive) return@launch
                if (!ready) {
                    val message = when (bridge.status.value) {
                        ShizukuBridge.Status.PERMISSION_REQUIRED ->
                            getString(R.string.shizuku_status_permission)
                        ShizukuBridge.Status.NOT_INSTALLED,
                        ShizukuBridge.Status.STOPPED,
                        -> getString(R.string.joyride_shizuku_required)
                        else -> getString(R.string.joyride_shizuku_connect_failed)
                    }
                    updateStatus(message)
                    end(message)
                    return@launch
                }
            }
            if (!isActive) return@launch
            awake = false
            updateStatus(getString(R.string.joyride_standby))
            scheduleListeningRestart(350)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        alive = false
        if (_current.value === this) _current.value = null
        cleanupResources()
        super.onDestroy()
    }

    internal fun setMicrophoneMuted(value: Boolean) {
        if (muted == value) return
        muted = value
        if (value) {
            stopListeningInternal()
            mainHandler.removeCallbacks(restartListeningTask)
            updateStatus(getString(R.string.microphone_muted))
        } else {
            if (isActive && !processing && pendingUtterances.get() == 0) {
                scheduleListeningRestart(150)
            }
            val message = when {
                processing -> R.string.working
                awake -> R.string.joyride_listening
                else -> R.string.joyride_standby
            }
            updateStatus(getString(message))
        }
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false) {
        if (!alive && _current.value !== this) {
            stopSelf()
            return
        }
        alive = false
        stopListeningInternal()
        mainHandler.removeCallbacksAndMessages(null)
        agentJob?.cancel()
        agentJob = null
        processing = false
        pendingSpeech = null
        pendingUtterances.set(0)
        runCatching { tts?.stop() }
        if (_current.value === this) _current.value = null
        val message = when {
            accessDenied -> "Shizuku ถูกปฏิเสธ"
            timedOut -> getString(R.string.pill_timeout)
            !reason.isNullOrBlank() -> reason
            else -> null
        }
        MainActivity.update(message)
        StartWidget.refresh(this)
        StartWidget.sessionCompleted(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupResources() {
        if (cleaned) return
        cleaned = true
        mainHandler.removeCallbacksAndMessages(null)
        stopListeningInternal()
        runCatching {
            recognizer?.destroy()
        }
        recognizer = null
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        ttsReady = false
        serviceScope.cancel()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.session_active),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.session_active)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun enterForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SkydiveForeground::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.stop_session), stopIntent)
            .build()
    }

    private fun updateStatus(text: String) {
        MainActivity.update(text)
        if (!alive) return
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun initializeTts() {
        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            val engine = tts
            if (ttsReady && engine != null) {
                val thai = Locale("th", "TH")
                val result = engine.setLanguage(thai)
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.language = Locale.US
                }
                engine.setSpeechRate(1.02f)
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (isActive) updateStatus(getString(R.string.joyride_speaking))
                    }

                    override fun onDone(utteranceId: String?) {
                        finishUtterance()
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        finishUtterance()
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        finishUtterance()
                    }
                })
                val queued = pendingSpeech
                pendingSpeech = null
                if (!queued.isNullOrBlank()) {
                    speakNow(queued, counted = true)
                }
            } else {
                pendingSpeech = null
                pendingUtterances.set(0)
                maybeResumeListening()
            }
        }
    }

    private fun speak(text: String) {
        if (!isActive || text.isBlank()) return
        mainHandler.post {
            if (!isActive) return@post
            if (ttsReady) {
                speakNow(text, counted = false)
            } else {
                pendingSpeech = text
                if (pendingUtterances.getAndIncrement() == 0 && listening) {
                    stopListeningInternal()
                }
            }
        }
    }

    private fun speakNow(text: String, counted: Boolean) {
        val engine = tts
        if (engine == null) {
            if (counted) finishUtterance()
            return
        }
        if (!counted) pendingUtterances.incrementAndGet()
        stopListeningInternal()
        val utteranceId = "joyride-${UUID.randomUUID()}"
        val result = engine.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId)
        if (result != TextToSpeech.SUCCESS) {
            finishUtterance()
        }
    }

    private fun finishUtterance() {
        val remaining = pendingUtterances.decrementAndGet()
        if (remaining <= 0) {
            pendingUtterances.set(0)
            maybeResumeListening()
        }
    }

    private fun maybeResumeListening() {
        if (isActive && !muted && !processing && pendingUtterances.get() == 0) {
            scheduleListeningRestart(180)
        }
    }

    private fun startListeningInternal() {
        if (!isActive || muted || processing || listening || pendingUtterances.get() > 0) return
        val engine = recognizer
        if (engine == null) {
            updateStatus("SpeechRecognizer ไม่พร้อมใช้งานบนเครื่องนี้")
            return
        }
        val language = if (awake) "th-TH" else "en-US"
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        listening = true
        try {
            engine.startListening(intent)
            updateStatus(getString(if (awake) R.string.joyride_listening else R.string.joyride_standby))
        } catch (_: Exception) {
            listening = false
            scheduleListeningRestart(900)
        }
    }

    private fun stopListeningInternal() {
        listening = false
        runCatching { recognizer?.cancel() }
    }

    private fun scheduleListeningRestart(delayMs: Long) {
        if (!isActive) return
        mainHandler.removeCallbacks(restartListeningTask)
        mainHandler.postDelayed(restartListeningTask, delayMs)
    }

    private fun handleRecognized(text: String) {
        if (!awake) {
            if (WakePhrases.isWake(text)) {
                awake = true
                stopListeningInternal()
                updateStatus(getString(R.string.joyride_listening))
                speak(getString(R.string.joyride_wake_ack))
            } else {
                scheduleListeningRestart(250)
            }
            return
        }
        if (WakePhrases.isClose(text)) {
            sleepFromVoice()
            return
        }
        if (WakePhrases.isWake(text)) {
            scheduleListeningRestart(250)
            return
        }
        handleCommand(text)
    }

    private fun sleepFromVoice() {
        awake = false
        stopListeningInternal()
        updateStatus(getString(R.string.joyride_standby))
        speak(getString(R.string.joyride_sleep_ack))
    }

    private fun handleCommand(command: String) {
        if (processing) return
        processing = true
        stopListeningInternal()
        updateStatus(getString(R.string.joyride_thinking))
        agentJob = serviceScope.launch {
            try {
                val apiKey = settings.apiKey
                val model = settings.model
                if (apiKey.isBlank()) {
                    updateStatus(getString(R.string.joyride_key_required))
                    speak("ยังไม่ได้ตั้งค่า Gemini API Key กรุณาเปิดแอป Joyride เพื่อใส่คีย์ก่อนนะ")
                    return@launch
                }
                val agent = GeminiAgent(
                    context = this@SkydiveForeground,
                    bridge = bridge,
                    apiKey = apiKey,
                    model = model,
                    speak = { line -> speak(line) },
                    onStatus = { status -> updateStatus(status) },
                )
                agent.runCommand(command)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updateStatus(getString(R.string.joyride_error_prefix, e.message ?: "error"))
                speak("เกิดข้อผิดพลาด: ${e.message ?: "ไม่ทราบสาเหตุ"}")
            } finally {
                processing = false
                maybeResumeListening()
            }
        }
    }

    companion object {
        const val ACTION_START = "inc.fun.joyride.action.START"
        const val ACTION_STOP = "inc.fun.joyride.action.STOP"

        private const val CHANNEL_ID = "session"
        private const val NOTIFICATION_ID = 1

        private val _current = MutableStateFlow<SkydiveForeground?>(null)
        val session: StateFlow<SkydiveForeground?> = _current.asStateFlow()
        val active: SkydiveForeground?
            get() = _current.value
    }
}
