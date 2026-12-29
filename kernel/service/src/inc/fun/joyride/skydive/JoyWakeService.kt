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
import android.os.SystemClock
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
 * Lightweight always-ready wake controller with just two states:
 *
 * 1. Active: an OpenAI Skydive + Gemini Live session is running.
 * 2. Paused/standby: that session is fully closed (no OpenAI/Gemini quota), while the
 *    lightweight local command listener stays active for "เปิดจอย"/"ปิดจอย".
 *
 * "พักจอย"/"pause joy" closes the active session and returns to paused/standby listening.
 * "ปิดจอย"/"close joy" also shuts down the standby listener and removes the notification.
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
        private const val PREFS = "joywake"
        private const val KEY_ARMED = "armed"

        fun start(context: Context) {
            val intent = Intent(context, JoyWakeService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun isArmed(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ARMED, false)

        private fun setArmed(context: Context, armed: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ARMED, armed).apply()
        }

        /**
         * Called when the app comes to the foreground. Re-arms a live standby listener so a
         * stalled recognizer never leaves the user pressing Start again, and restores the
         * standby service if the system killed it while it was armed.
         */
        fun resumeIfArmed(context: Context): Boolean {
            val service = current.value
            if (service != null) {
                service.rearmFromForeground()
                return true
            }
            if (!isArmed(context)) return false
            return runCatching { start(context); true }.getOrDefault(false)
        }

        /** Fully closes the standby listener and any active OpenAI session. */
        fun stop(context: Context) {
            setArmed(context, false)
            current.value?.let { service ->
                service.closing = true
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
    private var closing = false
    private var status: String = ""

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
                setArmed(this, false)
                closing = true
                pauseListener()
                SkydiveForeground.active?.end()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE, ACTION_RESUME, ACTION_TOGGLE -> {
                if (current.value === this) {
                    when (action) {
                        ACTION_PAUSE -> pauseMic()
                        ACTION_RESUME -> resumeMic()
                        ACTION_TOGGLE -> if (SkydiveForeground.active != null) pauseMic() else resumeMic()
                    }
                }
                return START_NOT_STICKY
            }
        }
        if (current.value === this) {
            closing = false
            ensureStandby()
            return START_STICKY
        }
        if (current.value != null) {
            stopSelf()
            return START_NOT_STICKY
        }
        // A null intent means Android restarted the sticky service. Only resume it if the
        // user had it armed; explicit close/pause always clears the flag.
        if (action == null && !isArmed(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, notification(getString(R.string.joyride_standby)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            Log.w(TAG, "Could not enter wake foreground", e)
            setArmed(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        closing = false
        current.value = this
        setArmed(this, true)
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
                    } else {
                        // Pausing only closes the paid OpenAI/Gemini session; the local
                        // listener immediately returns so voice commands keep working.
                        ensureStandby()
                        updateStatus(getString(R.string.joyride_standby))
                    }
                }
            }
        }
        ensureStandby()
        return START_STICKY
    }

    /** Restarts standby recognition quickly when the app returns to the foreground. */
    fun rearmFromForeground() {
        if (current.value !== this || closing || starting) return
        if (SkydiveForeground.active != null) return
        pauseListener()
        ensureStandby()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (current.value === this && !closing &&
            SkydiveForeground.active == null && !starting) {
            pauseListener()
            ensureStandby()
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun ensureStandby() {
        if (current.value !== this || closing) return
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

    /** Pausing closes only the OpenAI/Gemini session; local voice standby keeps listening. */
    private fun pauseMic() {
        if (current.value !== this || closing) return
        setArmed(this, true)
        SkydiveForeground.active?.end()
        ensureStandby()
        updateStatus(getString(R.string.joyride_standby))
        MainActivity.update(getString(R.string.joyride_pause_ack))
    }

    /** Notification tap in paused/standby starts a fresh OpenAI session. */
    private fun resumeMic() {
        if (current.value !== this || closing) return
        if (SkydiveForeground.active != null || starting) return
        setArmed(this, true)
        onWake("notification")
    }

    /** Called on the main thread by VoiceCloseDetector when the user says "พักจอย". */
    fun pauseFromVoice() {
        if (current.value !== this || closing) return
        setArmed(this, true)
        updateStatus(getString(R.string.joyride_standby))
        MainActivity.update(getString(R.string.joyride_pause_ack))
    }

    /** Called on the main thread by VoiceCloseDetector when the user says "ปิดจอย". */
    fun closeFromVoice() {
        closing = true
        setArmed(this, false)
        pauseListener()
        stopSelf()
    }

    private fun pauseFromStandby(phrase: String) {
        if (current.value !== this || closing) return
        Log.i(TAG, "Pause phrase: ${phrase.take(60)}")
        // The listener stopped itself before reporting the command; restart it so the
        // user remains in paused/standby voice control with no quota in use.
        setArmed(this, true)
        ensureStandby()
        updateStatus(getString(R.string.joyride_standby))
        MainActivity.update(getString(R.string.joyride_pause_ack))
    }

    private fun closeFromStandby(phrase: String) {
        if (current.value !== this) return
        Log.i(TAG, "Close phrase: ${phrase.take(60)}")
        closing = true
        setArmed(this, false)
        pauseListener()
        MainActivity.update(getString(R.string.joyride_sleep_ack))
        stopSelf()
    }

    private fun pauseListener() {
        listener?.stop()
        listener = null
    }

    private fun onWake(phrase: String) {
        if (current.value !== this || closing || starting || SkydiveForeground.active != null) return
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
        if (status == text) return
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
        val toggleLabel = getString(
            if (SkydiveForeground.active != null) R.string.joyride_mic_pause else R.string.joyride_mic_resume)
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

    /** Standby microphone listener: local speech commands only, no OpenAI/Gemini quota. */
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
        private var watchdog: Runnable? = null
        private var endGuard: Runnable? = null
        private var generation = 0
        private var useEnglish = false
        private var thaiFailed = false
        private var englishFailed = false
        private var lastStart = 0L
        private var failures = 0
        private var gotResult = false

        val isRunning get() = running

        fun start() {
            main.post {
                if (running) return@post
                running = true
                failures = 0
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
                schedule(15_000)
                return
            }
            val engine = try {
                // The system recognizer has much broader Thai support than forcing offline.
                if (SpeechRecognizer.isRecognitionAvailable(context)) {
                    SpeechRecognizer.createSpeechRecognizer(context)
                } else if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else null
            } catch (_: Exception) { null }
            if (engine == null) {
                Log.w(TAG, "No speech recognizer available")
                schedule(failureDelay(1500))
                return
            }
            val gen = generation
            recognizer = engine
            engine.setRecognitionListener(listenerFor(gen))
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            }
            try {
                lastStart = SystemClock.uptimeMillis()
                gotResult = false
                Log.d(TAG, "Standby listen lang=$language")
                armWatchdog(gen)
                engine.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Wake recognizer start failed", e)
                schedule(failureDelay(500))
            }
        }

        /** Increments the generation so late callbacks from a destroyed engine are ignored. */
        private fun teardown() {
            generation++
            restart?.let { main.removeCallbacks(it) }
            restart = null
            watchdog?.let { main.removeCallbacks(it) }
            watchdog = null
            endGuard?.let { main.removeCallbacks(it) }
            endGuard = null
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

        /**
         * Short silence errors used to restart the cloud recognizer every 50 ms, which burned
         * CPU/battery and made the whole device sluggish. Retries now back off exponentially
         * only when the recognizer fails quickly over and over.
         */
        private fun failureDelay(baseMs: Long): Long {
            val now = SystemClock.uptimeMillis()
            // Normal silence timeouts take longer than this and must never build up a
            // backoff; only rapid failure loops (e.g. blocked microphone) should slow down.
            val quick = lastStart > 0L && now - lastStart < 700L
            if (quick) failures = (failures + 1).coerceAtMost(5) else failures = 0
            val factor = if (failures <= 1) 1L else 1L shl (failures - 1).coerceAtMost(4)
            return (baseMs * factor).coerceAtMost(12_000L)
        }

        private fun armWatchdog(gen: Int) {
            watchdog?.let { main.removeCallbacks(it) }
            val task = Runnable {
                watchdog = null
                if (running && gen == generation) {
                    Log.w(TAG, "Wake recognizer stalled; restarting")
                    failures = 0
                    schedule(120)
                }
            }
            watchdog = task
            main.postDelayed(task, 12_000L)
        }

        private fun armEndGuard(gen: Int) {
            endGuard?.let { main.removeCallbacks(it) }
            val task = Runnable {
                endGuard = null
                if (running && gen == generation && !gotResult) {
                    Log.d(TAG, "Wake recognizer produced no result after speech; restarting")
                    failures = 0
                    schedule(120)
                }
            }
            endGuard = task
            main.postDelayed(task, 5000L)
        }

        private fun clearEndGuard() {
            endGuard?.let { main.removeCallbacks(it) }
            endGuard = null
        }

        private fun textsOf(bundle: Bundle?): List<String> =
            bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()

        private fun listenerFor(gen: Int) = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onEndOfSpeech() {
                if (!running || gen != generation) return
                armEndGuard(gen)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                // Standard recognizer partials can be one leading syllable such as "พัก";
                // only complete results are used to avoid false pause/wake triggers.
            }

            override fun onResults(results: Bundle?) {
                if (!running || gen != generation) return
                gotResult = true
                clearEndGuard()
                val texts = textsOf(results)
                val command = WakePhrases.matchStandby(texts)
                if (command != null) {
                    running = false
                    teardown()
                    Log.i(TAG, "Standby ${command.action}: ${command.phrase.take(60)}")
                    main.post {
                        when (command.action) {
                            WakePhrases.Action.WAKE -> onWake(command.phrase)
                            WakePhrases.Action.PAUSE -> onPause(command.phrase)
                            WakePhrases.Action.CLOSE -> onClose(command.phrase)
                        }
                    }
                    return
                }
                if (texts.isNotEmpty()) Log.d(TAG, "Heard: ${texts.first().take(80)}")
                failures = 0
                schedule(250)
            }

            override fun onError(error: Int) {
                if (!running || gen != generation) return
                gotResult = true
                clearEndGuard()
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
                        failures = 0
                        schedule(150)
                    }
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        val delay = failureDelay(300)
                        Log.d(TAG, "Wake no-match error=$error retry=${delay}ms")
                        schedule(delay)
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> schedule(failureDelay(700))
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        Log.w(TAG, "Wake microphone permission missing")
                        schedule(failureDelay(3000))
                    }
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                    SpeechRecognizer.ERROR_SERVER -> schedule(failureDelay(900))
                    else -> {
                        val delay = failureDelay(500)
                        Log.d(TAG, "Wake error=$error retry=${delay}ms")
                        schedule(delay)
                    }
                }
            }
        }
    }
}
