package inc.`fun`.joyride.skydive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import org.webrtc.audio.JavaAudioDeviceModule
import inc.`fun`.joyride.GeminiLiveVoice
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
import org.json.JSONObject
import java.util.Locale

class SkydiveForeground : Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val timing by lazy {
        JSONObject(assets.open("skydive/timing.json").bufferedReader().use { it.readText() })
    }
    private val transport get() = timing.getJSONObject("transport")
    val handshake get() = transport.getInt("skydiveHandshakeMs")
    private val deadline = Runnable { end("Connection timed out") }
    private val callTimeout = Runnable { end(getString(R.string.pill_timeout), timedOut = true) }
    private val start = SystemClock.elapsedRealtime()
    private val bridge by lazy { ShizukuBridge.get(this) }
    private val settings by lazy { GeminiSettings(this) }
    private lateinit var screen: Rect
    private var peer: SkydivePeer? = null
    private var controls: ScreenOverlay? = null
    private var narrator: GeminiLiveVoice? = null
    private var closeDetector: VoiceCloseDetector? = null
    private var microphone: SessionMicrophone? = null
    internal val muted get() = microphone?.muted
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var count = 0
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
    private var dragId = -1L
    private var lastDragId = -1L
    private var dragStartX = 0
    private var dragStartY = 0
    private var dragX = 0
    private var dragY = 0
    private var dragMoveFailed = false
    private val dragWatchdog = Runnable { cancelDrag() }
    @Volatile var generation = -1L
        private set

    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            end()
            stopSelf()
            return START_NOT_STICKY
        }
        if (active != null) return START_NOT_STICKY
        val task = intent?.getStringExtra("task") ?: return START_NOT_STICKY
        if (!settings.isConfigured) {
            MainActivity.update(getString(R.string.joyride_key_required))
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)!!
            manager.createNotificationChannel(NotificationChannel("session",
                getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"),
                PendingIntent.FLAG_IMMUTABLE)
            val note = Notification.Builder(this, "session")
                .setSmallIcon(R.drawable.notification_cursor)
                .setContentTitle(getString(R.string.session_active))
                .setContentText("Tap to stop sharing and control")
                .setContentIntent(stop).setOngoing(true).build()
            if (task.isEmpty()) {
                startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(1, note)
            }
            microphone = if (task.isEmpty()) SessionMicrophone(
                record = { enabled, applied -> peer?.setRecording(enabled, applied) },
                status = { if (active === this) MainActivity.update(getString(it)) }
            ) else null
            current.value = this
            registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
            screen = getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            scope.launch {
                if (!bridge.awaitReady(8000L)) {
                    if (active === this@SkydiveForeground) {
                        val status = bridge.status.value
                        val message = when (status) {
                            ShizukuBridge.Status.PERMISSION_REQUIRED -> getString(R.string.shizuku_status_permission)
                            ShizukuBridge.Status.NOT_INSTALLED, ShizukuBridge.Status.STOPPED ->
                                getString(R.string.joyride_shizuku_required)
                            else -> getString(R.string.joyride_shizuku_connect_failed)
                        }
                        end(message)
                    }
                    return@launch
                }
                if (!bridge.ensureOwnPermissions()) {
                    if (active === this@SkydiveForeground) end(getString(R.string.joyride_mic_permission))
                    return@launch
                }
                if (active !== this@SkydiveForeground) return@launch
                controls = try {
                    ScreenOverlay.create(this@SkydiveForeground,
                        timing.getJSONObject("overlay").getLong("announcementMs"))
                } catch (_: Exception) { null }
                val voiceClient = GeminiLiveVoice(this@SkydiveForeground) { notice ->
                    main.post {
                        if (active === this@SkydiveForeground) {
                            MainActivity.update(notice)
                            controls?.announce(notice)
                        }
                    }
                }
                narrator = voiceClient
                voiceClient.start(settings.apiKey, settings.model)
                if (task.isEmpty()) {
                    closeDetector = VoiceCloseDetector(
                        context = this@SkydiveForeground,
                        onPause = { phrase ->
                            if (active === this@SkydiveForeground) {
                                main.post {
                                    if (active === this@SkydiveForeground) {
                                        Log.i("Joyride", "Paused by voice: ${phrase.take(40)}")
                                        JoyWakeService.active?.pauseFromVoice()
                                        end(getString(R.string.joyride_pause_ack))
                                    }
                                }
                            }
                        },
                        onClose = { phrase ->
                            if (active === this@SkydiveForeground) {
                                main.post {
                                    if (active === this@SkydiveForeground) {
                                        Log.i("Joyride", "Closed by voice: ${phrase.take(40)}")
                                        JoyWakeService.active?.closeFromVoice()
                                        end(getString(R.string.joyride_sleep_ack))
                                    }
                                }
                            }
                        },
                    )
                }
                generation = ++serial
                try {
                    bridge.keyEvent(KeyEvent.KEYCODE_HOME)
                    peer = SkydivePeer(this@SkydiveForeground, task, captureSize()).also { it.start() }
                    main.postDelayed(deadline, handshake.toLong())
                    main.postDelayed(callTimeout, transport.getLong("skydiveCallMs"))
                } catch (_: Exception) {
                    end("Could not start screen sharing. Check Shizuku and try again.")
                }
            }
        } catch (_: Exception) {
            end("Could not start screen sharing. Check Shizuku and try again.")
        }
        return START_NOT_STICKY
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        main.removeCallbacks(deadline)
        observe()
        controls?.targetChanged(true)
        controls?.connected(voice)
        if (voice) {
            microphone?.connect()
            // Start local pause/close listening only after the realtime session is up, so it
            // never competes with the handshake or first responses.
            closeDetector?.start()
            narrator?.speakLabel(getString(R.string.voice_session_started))
        } else {
            MainActivity.update(getString(R.string.working))
        }
        Log.i("Joyride", "Connected in ${SystemClock.elapsedRealtime() - start} ms")
    }

    internal fun setMicrophoneMuted(value: Boolean) {
        if (active === this) microphone?.mute(value)
    }

    /** Raw PCM tap from WebRTC's microphone callback; used only for local close-phrase detection. */
    internal fun onMicSamples(samples: JavaAudioDeviceModule.AudioSamples) {
        if (active !== this) return
        closeDetector?.feed(samples.data, samples.sampleRate, samples.channelCount)
    }

    private fun captureSize() = SkydiveVideo.captureSize(screen.width(), screen.height())

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this || !::screen.isInitialized) return
        val bounds = getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        if (bounds == screen) return
        screen = Rect(bounds)
        w = 0
        h = 0
        controls?.targetChanged(true)
        peer?.resize(captureSize())
        interruptInput()
    }

    fun interruptInput() {
        if (active !== this) return
        generation = ++serial
        cancelDrag()
        peer?.interrupt()
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0) return false
        if (::screen.isInitialized && (width > height) != (screen.width() > screen.height())) return false
        if (w != 0 && (w != width || h != height)) {
            w = width
            h = height
        }
        w = width
        h = height
        if (stamp - secondStart >= 1000) {
            secondStart = stamp
            inSecond = 0
        }
        peak = maxOf(peak, ++inSecond)
        if (++count == 1) Log.i("Joyride", "First picture ${w}x$h in ${SystemClock.elapsedRealtime() - start} ms")
        return true
    }

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "skydive_label") {
            val text = p.optString("text").trim()
            if (text.isEmpty()) return done(false)
            val shown = controls?.announce(text) == true
            narrator?.speakLabel(text)
            if (!shown) main.post {
                if (active === this) runCatching {
                    Toast.makeText(this@SkydiveForeground, text, Toast.LENGTH_SHORT).show()
                }
            }
            return done(true)
        }
        main.post {
            if (active !== this) return@post done(false)
            if (method == "drag" && p.optString("phase") == "cancel") {
                cancelDrag(p.optLong("gesture_id", -1))
                return@post done(true)
            }
            observe()
            if (p.has("input_window") && p.optLong("input_window", -1) != generation) {
                return@post done(false)
            }
            if (w == 0 || h == 0) return@post done(false)
            val sx = screen.width().toFloat() / w
            val sy = screen.height().toFloat() / h
            val x = coord(p, "x", "from_x") * sx
            val y = coord(p, "y", "from_y") * sy
            val ix = x.toInt().coerceIn(0, screen.width() - 1)
            val iy = y.toInt().coerceIn(0, screen.height() - 1)
            if (x < 0f || y < 0f || x >= screen.width() || y >= screen.height()) {
                return@post done(false)
            }
            if (method == "press_key" || method == "type_text") controls?.dismissGreeting()
            when (method) {
                "skydive_cursor" -> {
                    controls?.point(ix.toFloat(), iy.toFloat(), false, 100)
                    done(true)
                }
                "skydive_ink" -> {
                    val drawn = controls?.draw(p, w, h)
                    done(drawn ?: true)
                }
                "click" -> {
                    val hold = p.optString("mouse_button") == "right"
                    controls?.point(ix.toFloat(), iy.toFloat(), true)
                    scope.launch {
                        val ok = if (hold) bridge.swipe(ix, iy, ix, iy, 600)
                        else bridge.tap(ix, iy)
                        done(ok)
                    }
                }
                "type_text" -> {
                    val text = p.optString("text")
                    scope.launch { done(text.isNotEmpty() && bridge.pasteText(text)) }
                }
                "press_key" -> {
                    val key = p.optString("key")
                    scope.launch { done(pressKey(key)) }
                }
                "drag" -> handleDrag(p, x, y, sx, sy, done)
                else -> done(false)
            }
        }
    }

    private fun coord(p: JSONObject, key: String, alt: String): Float {
        val value = when {
            p.has(key) && !p.isNull(key) -> p.optDouble(key, Double.NaN)
            p.has(alt) && !p.isNull(alt) -> p.optDouble(alt, Double.NaN)
            else -> Double.NaN
        }
        return if (value.isNaN()) -1f else value.toFloat()
    }

    private fun handleDrag(p: JSONObject, x: Float, y: Float, sx: Float, sy: Float, done: (Boolean) -> Unit) {
        val ix = x.toInt().coerceIn(0, screen.width() - 1)
        val iy = y.toInt().coerceIn(0, screen.height() - 1)
        val phase = p.optString("phase")
        val id = p.optLong("gesture_id", -1)
        if (phase == "down") {
            if (id <= 0 || id <= lastDragId || dragId >= 0) return done(false)
            controls?.point(ix.toFloat(), iy.toFloat(), true)
            lastDragId = id
            dragId = id
            dragStartX = ix
            dragStartY = iy
            dragX = ix
            dragY = iy
            dragMoveFailed = false
            main.removeCallbacks(dragWatchdog)
            main.postDelayed(dragWatchdog, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            scope.launch {
                val ok = bridge.injectMotionEvent("DOWN", ix, iy)
                if (!ok) {
                    dragId = -1
                    main.removeCallbacks(dragWatchdog)
                }
                done(ok)
            }
            return
        }
        if (phase == "move") {
            if (dragId < 0 || dragId != id) return done(false)
            controls?.point(ix.toFloat(), iy.toFloat(), false, 80)
            dragX = ix
            dragY = iy
            main.removeCallbacks(dragWatchdog)
            main.postDelayed(dragWatchdog, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            scope.launch {
                val ok = bridge.injectMotionEvent("MOVE", ix, iy)
                if (!ok) dragMoveFailed = true
                done(ok)
            }
            return
        }
        if (phase == "up") {
            if (dragId < 0 || dragId != id) return done(false)
            controls?.point(ix.toFloat(), iy.toFloat(), false, 80)
            val fallback = dragMoveFailed
            val startX = dragStartX
            val startY = dragStartY
            dragId = -1
            main.removeCallbacks(dragWatchdog)
            scope.launch {
                val ok = if (fallback) {
                    bridge.injectMotionEvent("UP", dragX, dragY)
                    bridge.swipe(startX, startY, ix, iy, 320)
                } else {
                    bridge.injectMotionEvent("UP", ix, iy)
                }
                done(ok)
            }
            return
        }
        if (phase.isEmpty()) {
            val endX = coord(p, "to_x", "toX") * sx
            val endY = coord(p, "to_y", "toY") * sy
            val ex = endX.toInt().coerceIn(0, screen.width() - 1)
            val ey = endY.toInt().coerceIn(0, screen.height() - 1)
            if (endX < 0 || endY < 0 || endX >= screen.width() || endY >= screen.height()) return done(false)
            controls?.point(ex.toFloat(), ey.toFloat(), false, 200)
            scope.launch { done(bridge.swipe(ix, iy, ex, ey, 200)) }
            return
        }
        done(false)
    }

    private fun cancelDrag(id: Long? = null) {
        if (id != null && id >= 0 && lastDragId >= 0 && id < lastDragId) return
        main.removeCallbacks(dragWatchdog)
        if (dragId < 0) return
        val x = dragX
        val y = dragY
        dragId = -1
        CoroutineScope(Dispatchers.IO).launch { bridge.injectMotionEvent("UP", x, y) }
    }

    private suspend fun pressKey(raw: String): Boolean {
        val key = raw.trim()
        if (key.isEmpty()) return false
        val tokens = key.split("+").map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        val mainKey = tokens.last().lowercase(Locale.ROOT)
        val mods = tokens.dropLast(1).map { it.lowercase(Locale.ROOT) }
        if (mainKey in setOf("back", "esc", "escape", "browser_back", "browserback") && mods.isEmpty()) {
            return bridge.keyEvent(KeyEvent.KEYCODE_BACK)
        }
        if (mainKey == "spotlight" || (mods == listOf("ctrl") && mainKey == " ")) {
            val home = packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            val pkg = home?.activityInfo?.packageName ?: return false
            return bridge.launchAllApps(pkg)
        }
        if (mainKey == "left" && mods.any { it == "alt" || it == "option" }) {
            return bridge.keyEvent(KeyEvent.KEYCODE_BACK)
        }
        val keyCode = keyCodeFor(mainKey)
        if (keyCode <= 0) return false
        var meta = 0
        for (mod in mods) {
            meta = meta or when (mod) {
                "ctrl", "control" -> KeyEvent.META_CTRL_ON
                "shift" -> KeyEvent.META_SHIFT_ON
                "alt", "option" -> KeyEvent.META_ALT_ON
                "meta", "cmd", "command", "super" -> KeyEvent.META_META_ON
                else -> 0
            }
        }
        return if (meta != 0) bridge.keyCombination(meta, keyCode) else bridge.keyEvent(keyCode)
    }

    private fun keyCodeFor(name: String): Int {
        if (name.length == 1) {
            val ch = name[0]
            if (ch.isLetter()) return KeyEvent.keyCodeFromString("KEYCODE_${ch.uppercaseChar()}")
            if (ch.isDigit()) return KeyEvent.keyCodeFromString("KEYCODE_$ch")
        }
        val named = when (name) {
            "backspace", "back_space" -> KeyEvent.KEYCODE_DEL
            "delete", "forwarddelete", "forward_delete" -> KeyEvent.KEYCODE_FORWARD_DEL
            "enter", "return" -> KeyEvent.KEYCODE_ENTER
            "tab" -> KeyEvent.KEYCODE_TAB
            "space", "spacebar", " " -> KeyEvent.KEYCODE_SPACE
            "home", "move_home", "movehome" -> KeyEvent.KEYCODE_MOVE_HOME
            "end", "move_end", "moveend" -> KeyEvent.KEYCODE_MOVE_END
            "left", "arrowleft", "arrow_left", "dpad_left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right", "arrowright", "arrow_right", "dpad_right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "up", "arrowup", "arrow_up", "dpad_up" -> KeyEvent.KEYCODE_DPAD_UP
            "down", "arrowdown", "arrow_down", "dpad_down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "pageup", "page_up", "prior" -> KeyEvent.KEYCODE_PAGE_UP
            "pagedown", "page_down", "next" -> KeyEvent.KEYCODE_PAGE_DOWN
            "insert" -> KeyEvent.KEYCODE_INSERT
            "minus", "hyphen", "-" -> KeyEvent.KEYCODE_MINUS
            "equals", "equal", "=" -> KeyEvent.KEYCODE_EQUALS
            "comma", "," -> KeyEvent.KEYCODE_COMMA
            "period", "dot", "." -> KeyEvent.KEYCODE_PERIOD
            "slash", "/" -> KeyEvent.KEYCODE_SLASH
            "backslash", "\\" -> KeyEvent.KEYCODE_BACKSLASH
            "semicolon", ";" -> KeyEvent.KEYCODE_SEMICOLON
            "apostrophe", "quote", "'" -> KeyEvent.KEYCODE_APOSTROPHE
            "grave", "backtick", "`" -> KeyEvent.KEYCODE_GRAVE
            "leftbracket", "left_bracket", "[" -> KeyEvent.KEYCODE_LEFT_BRACKET
            "rightbracket", "right_bracket", "]" -> KeyEvent.KEYCODE_RIGHT_BRACKET
            "escape", "esc" -> KeyEvent.KEYCODE_ESCAPE
            else -> {
                if (name.matches(Regex("f([1-9]|1[0-2])"))) {
                    return KeyEvent.keyCodeFromString("KEYCODE_${name.uppercase(Locale.ROOT)}")
                }
                return 0
            }
        }
        return named
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false) {
        if (active !== this) return
        current.value = null
        generation = -1L
        main.removeCallbacksAndMessages(null)
        cancelDrag()
        runCatching { unregisterReceiver(locked) }
        runCatching { closeDetector?.stop() }
        closeDetector = null
        peer?.close()
        peer = null
        runCatching { controls?.close() }
        controls = null
        runCatching { narrator?.shutdown() }
        narrator = null
        microphone = null
        StartWidget.refresh(this)
        if (reason == null && count > 0) StartWidget.sessionCompleted(this)
        if (accessDenied) {
            MainActivity.skydiveDenied()
        } else {
            MainActivity.update(reason.orEmpty())
        }
        if (reason != null && !accessDenied) {
            runCatching { Toast.makeText(this, reason, Toast.LENGTH_SHORT).show() }
        }
        Log.i("Joyride", "${reason ?: "Session ended"} · $count usable frames · peak $peak in one second")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        runCatching { closeDetector?.stop() }
        closeDetector = null
        runCatching { narrator?.shutdown() }
        runCatching { controls?.close() }
        scope.cancel()
        super.onDestroy()
    }
}
