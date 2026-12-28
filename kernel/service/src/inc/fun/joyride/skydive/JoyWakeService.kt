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
 * no Skydive/Gemini quota is consumed. "close joy"/"ปิดจอย" ends the active session.
 */
class JoyWakeService : Service() {
    companion object {
        private val current = MutableStateFlow<JoyWakeService?>(null)
        val armedFlow = current.asStateFlow()
        val active get() = current.value
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        private const val TAG = "JoyWake"
        private const val CHANNEL = "wake"
        private const val NOTIFICATION_ID = 2

        fun start(context: Context) {
            val intent = Intent(context, JoyWakeService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        /** Stops the standby listener and any active OpenAI session. */
        fun stop(context: Context) {
            SkydiveForeground.active?.end()
            runCatching { context.stopService(Intent(context, JoyWakeService::class.java)) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listener: StandbyListener? = null
    private var starting = false
    private var collecting = false
    private var status: String = ""

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            SkydiveForeground.active?.end()
            stopSelf()
            return START_NOT_STICKY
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
        if (current.value !== this) return
        if (starting || SkydiveForeground.active != null) return
        if (listener?.isRunning == true) return
        listener?.stop()
        listener = StandbyListener(
            context = this,
            onWake = { phrase -> onWake(phrase) },
        ).also { it.start() }
    }

    private fun pauseListener() {
        listener?.stop()
        listener = null
    }

    private fun onWake(phrase: String) {
        if (current.value !== this || starting || SkydiveForeground.active != null) return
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
        val stop = PendingIntent.getService(this, 2,
            Intent(this, JoyWakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .addAction(R.drawable.notification_cursor, "Stop", stop)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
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
    ) {
        private val main = Handler(Looper.getMainLooper())
        private var recognizer: SpeechRecognizer? = null
        private var running = false
        private var restart: Runnable? = null
        private var useEnglish = false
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

        private fun startRecognizer() {
            if (!running) return
            teardown()
            val engine = try {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else if (SpeechRecognizer.isRecognitionAvailable(context)) {
                    SpeechRecognizer.createSpeechRecognizer(context)
                } else null
            } catch (_: Exception) { null }
            if (engine == null) {
                schedule(1500)
                return
            }
            recognizer = engine
            engine.setRecognitionListener(listener)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (useEnglish) "en-US" else "th-TH")
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            }
            try {
                lastStart = System.currentTimeMillis()
                engine.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Wake recognizer start failed", e)
                schedule(600)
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

        private val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {}

            override fun onResults(results: Bundle?) {
                if (!running) return
                val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val match = texts.firstOrNull { WakePhrases.isWake(it) }
                if (match != null) {
                    running = false
                    teardown()
                    main.post { onWake(match) }
                    return
                }
                useEnglish = !useEnglish
                schedule(160)
            }

            override fun onError(error: Int) {
                if (!running) return
                when (error) {
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                        useEnglish = !useEnglish
                        schedule(180)
                    }
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        if (System.currentTimeMillis() - lastStart > 3500) useEnglish = !useEnglish
                        schedule(80)
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> schedule(350)
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> schedule(1600)
                    else -> schedule(280)
                }
            }
        }
    }
}
