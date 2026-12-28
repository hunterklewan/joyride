package inc.`fun`.joyride.skydive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import inc.`fun`.joyride.ChatLogin
import inc.`fun`.joyride.GeminiSettings
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import inc.`fun`.joyride.shizuku.ShizukuBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Lightweight always-ready wake controller. While waiting for "open joy"/"เปิดจอย" it
 * runs only local speech recognition; no OpenAI or Gemini network session exists, so
 * no Skydive/Gemini quota is consumed.
 *
 * "พักจอย"/"pause joy" pauses listening and releases the microphone while keeping the
 * notification so the user can tap "ฟังต่อ" to resume. "ปิดจอย"/"close joy" shuts down
 * the active session and this service completely, removing the notification.
 */
class JoyWakeService : Service() {
    companion object {
        private val current = MutableStateFlow<JoyWakeService?>(null)
        val armedFlow = current.asStateFlow()
        val active get() = current.value
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_PAUSE = "pause"
        const val ACTION_RESUME = "resume"
        const val ACTION_TOGGLE = "toggle"
        private const val TAG = "JoyWake"
        private const val CHANNEL = "wake"
        private const val NOTIFICATION_ID = 2

        fun start(context: Context) {
            val intent = Intent(context, JoyWakeService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        /** Fully closes the standby listener and any active OpenAI session. */
        fun stop(context: Context) {
            current.value?.let { service ->
                service.closing = true
                service.pausedByUser = false
                service.pauseListener()
                service.stopSelf()
            }
            SkydiveForeground.active?.end()
            runCatching { context.stopService(Intent(context, JoyWakeService::class.java).setAction(ACTION_STOP)) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listener: StandbyListener? = null
    private var starting = false
    private var collecting = false
    private var pausedByUser = false
    private var closing = false
    private var status: String = ""

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                closing = true
                pausedByUser = false
                pauseListener()
                SkydiveForeground.active?.end()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE, ACTION_RESUME, ACTION_TOGGLE -> {
                if (current.value === this) {
                    when (intent.action) {
                        ACTION_PAUSE -> pauseMic()
                        ACTION_RESUME -> resumeMic()
                        ACTION_TOGGLE -> if (pausedByUser) resumeMic() else pauseMic()
                    }
                    return START_NOT_STICKY
                }
            }
        }
        if (current.value === this) {
            ensureStandby()
            return START_NOT_STICKY
        }
        if (current.value != null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, notification(getString(R.string.joyride_standby)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            Log.w(TAG, "Could not enter wake foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        current.value = this
        updateStatus(getString(R.string.joyride_standby))
        MainActivity.update(getString(R.string.joyride_standby))
        StartWidget.refresh(this)
        if (!collecting) {
            collecting = true
            scope.launch {
                SkydiveForeground.session.collect { session ->
                    if (session != null) {
                        starting = false
                        pauseListener()
                        updateStatus("OpenAI Skydive กำลังทำงาน")
                    } else if (closing) {
                        Log.i(TAG, "Session ended while closing wake service")
                    } else if (pausedByUser) {
                        pauseListener()
                        updateStatus(getString(R.string.joyride_mic_paused))
                    } else {
                        ensureStandby()
                        updateStatus(getString(R.string.joyride_standby))
                    }
                }
            }
        }
        ensureStandby()
        return START_NOT_STICKY
    }

    private fun ensureStandby() {
        if (current.value !== this || closing || pausedByUser) return
        if (starting || SkydiveForeground.active != null) return
        if (listener?.isRunning == true) return
        listener?.stop()
        listener = StandbyListener(
            context = this,
            onWake = { phrase -> onWake(phrase) },
            onPause = { phrase -> pauseFromStandby(phrase) },
            onClose = { phrase -> closeFromStandby(phrase) },
        ).also { it.start() }
    }

    private fun pauseMic() {
        pausedByUser = true
        pauseListener()
        SkydiveForeground.active?.end()
        updateStatus(getString(R.string.joyride_mic_paused))
        MainActivity.update(getString(R.string.joyride_mic_paused))
    }

    private fun resumeMic() {
        if (current.value !== this || closing) return
        pausedByUser = false
        ensureStandby()
        updateStatus(getString(R.string.joyride_standby))
        MainActivity.update(getString(R.string.joyride_standby))
    }

    /** Called on the main thread by VoiceCloseDetector when the user says "พักจอย". */
    fun pauseFromVoice() {
        if (current.value !== this || closing) return
        pausedByUser = true
        pauseListener()
        updateStatus(getString(R.string.joyride_mic_paused))
        MainActivity.update(getString(R.string.joyride_pause_ack))
    }

    /** Called on the main thread by VoiceCloseDetector when the user says "ปิดจอย". */
    fun closeFromVoice() {
        closing = true
        pausedByUser = false
        pauseListener()
        stopSelf()
    }

    private fun pauseFromStandby(phrase: String) {
        if (current.value !== this || closing) return
        Log.i(TAG, "Pause phrase: ${phrase.take(60)}")
        pauseMic()
    }

    private fun closeFromStandby(phrase: String) {
        if (current.value !== this) return
        Log.i(TAG, "Close phrase: ${phrase.take(60)}")
        closing = true
        pausedByUser = false
        pauseListener()
        MainActivity.update(getString(R.string.joyride_sleep_ack))
        stopSelf()
    }

    private fun pauseListener() {
        listener?.stop()
        listener = null
    }

    private fun onWake(phrase: String) {
        if (current.value !== this || closing || pausedByUser || starting || SkydiveForeground.active != null) return
        starting = true
        Log.i(TAG, "Wake phrase: ${phrase.take(60)}")
        pauseListener()
        updateStatus(getString(R.string.joyride_wake_ack))
        MainActivity.update(getString(R.string.joyride_wake_ack))
        val login = ChatLogin(this)
        val settings = GeminiSettings(this)
        val bridge = ShizukuBridge.get(this)
        scope.launch {
            val failure = prepareSession(login, settings, bridge)
            if (failure != null) {
                starting = false
                MainActivity.update(failure)
                updateStatus(failure)
                ensureStandby()
                return@launch
            }
            var error: String? = null
            try {
                startForegroundService(Intent(this@JoyWakeService, SkydiveForeground::class.java)
                    .putExtra("task", ""))
            } catch (e: Exception) {
                error = e.message ?: "Could not start session"
            }
            starting = false
            if (error != null) {
                MainActivity.update(error)
                updateStatus(error)
                ensureStandby()
            } else {
                updateStatus("OpenAI Skydive กำลังเชื่อมต่อ…")
            }
        }
    }

    private suspend fun prepareSession(
        login: ChatLogin,
        settings: GeminiSettings,
        bridge: ShizukuBridge,
    ): String? {
        if (!login.signedIn) return getString(R.string.joyride_login_required)
        if (!settings.isConfigured) return getString(R.string.joyride_key_required)
        bridge.refreshAndAutoBind()
        if (!bridge.isInstalled()) {
            return getString(R.string.joyride_shizuku_required)
        }
        if (!bridge.isReady && !bridge.awaitReady(8000L)) {
            return when (bridge.status.value) {
                ShizukuBridge.Status.PERMISSION_REQUIRED -> getString(R.string.shizuku_status_permission)
                ShizukuBridge.Status.NOT_INSTALLED, ShizukuBridge.Status.STOPPED ->
                    getString(R.string.joyride_shizuku_required)
                else -> getString(R.string.joyride_shizuku_connect_failed)
            }
        }
        if (!bridge.ensureOwnPermissions()) return getString(R.string.joyride_mic_permission)
        return null
    }

    private fun updateStatus(text: String) {
        status = text
        if (current.value !== this) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, notification(text)) }
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val toggle = PendingIntent.getService(this, 3,
            Intent(this, JoyWakeService::class.java).setAction(ACTION_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 2,
            Intent(this, JoyWakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val toggleLabel = getString(if (pausedByUser) R.string.joyride_mic_resume else R.string.joyride_mic_pause)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .addAction(R.drawable.notification_cursor, toggleLabel, toggle)
            .addAction(R.drawable.notification_cursor, "Stop", stop)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        closing = true
        pauseListener()
        starting = false
        if (current.value === this) current.value = null
        scope.cancel()
        StartWidget.refresh(this)
        super.onDestroy()
    }

    /** Local microphone listener used only while standby; runs no cloud queries. */
    private class StandbyListener(
        private val context: Context,
        private val onWake: (String) -> Unit,
        private val onPause: (String) -> Unit,
        private val onClose: (String) -> Unit,
    ) {
        private val main = Handler(Looper.getMainLooper())
        private var recognizer: SpeechRecognizer? = null
        private var running = false
        private var restart: Runnable? = null
        private var useEnglish = false
        private var thaiFailed = false
        private var englishFailed = false
        private var lastStart = 0L

        val isRunning get() = running

        fun start() {
            main.post {
                if (running) return@post
                running = true
                startRecognizer()
            }
        }

        fun stop() {
            main.post {
                running = false
                teardown()
            }
        }

        private fun currentLanguage(): String? {
            if (!useEnglish && !thaiFailed) return "th-TH"
            if (!englishFailed) return "en-US"
            if (!thaiFailed) return "th-TH"
            return null
        }

        private fun startRecognizer() {
            if (!running) return
            teardown()
            val language = currentLanguage()
            if (language == null) {
                schedule(2500)
                return
            }
            val engine = try {
                // Use the system recognizer (the same approach as the original wake mode).
                // It has much broader Thai language support than forcing the offline/on-device model.
                if (SpeechRecognizer.isRecognitionAvailable(context)) {
                    SpeechRecognizer.createSpeechRecognizer(context)
                } else if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else null
            } catch (_: Exception) { null }
            if (engine == null) {
                Log.w(TAG, "No speech recognizer available")
                schedule(1500)
                return
            }
            recognizer = engine
            engine.setRecognitionListener(listener)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            }
            try {
                lastStart = System.currentTimeMillis()
                Log.d(TAG, "Standby listen lang=$language")
                engine.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Wake recognizer start failed", e)
                schedule(500)
            }
        }

        private fun teardown() {
            restart?.let { main.removeCallbacks(it) }
            restart = null
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
        }

        private fun schedule(delayMs: Long) {
            if (!running) return
            teardown()
            val task = Runnable {
                restart = null
                if (running) startRecognizer()
            }
            restart = task
            main.postDelayed(task, delayMs)
        }

        private fun textsOf(bundle: Bundle?): List<String> =
            bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()

        private fun handleTexts(texts: List<String>): Boolean {
            val pause = texts.firstOrNull { WakePhrases.isPause(it) }
            if (pause != null) {
                running = false
                teardown()
                main.post { onPause(pause) }
                return true
            }
            val close = texts.firstOrNull { WakePhrases.isClose(it) }
            if (close != null) {
                running = false
                teardown()
                main.post { onClose(close) }
                return true
            }
            val match = texts.firstOrNull { WakePhrases.isWake(it) }
            if (match != null) {
                running = false
                teardown()
                main.post { onWake(match) }
                return true
            }
            return false
        }

        private val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (!running) return
                // Standard recognizer partials can be a single leading syllable such as "พัก";
                // only use complete results to avoid pausing on an unfinished word.
            }

            override fun onResults(results: Bundle?) {
                if (!running) return
                val texts = textsOf(results)
                if (handleTexts(texts)) return
                schedule(80)
            }

            override fun onError(error: Int) {
                if (!running) return
                when (error) {
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                        if (!useEnglish) {
                            thaiFailed = true
                            useEnglish = true
                        } else {
                            englishFailed = true
                            useEnglish = false
                        }
                        Log.w(TAG, "Wake language error=$error lang=$useEnglish")
                        schedule(120)
                    }
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> schedule(50)
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> schedule(300)
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> schedule(1500)
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                    SpeechRecognizer.ERROR_SERVER -> schedule(800)
                    else -> {
                        if (System.currentTimeMillis() - lastStart < 500) Log.d(TAG, "Wake error=$error")
                        schedule(240)
                    }
                }
            }
        }
    }
}
