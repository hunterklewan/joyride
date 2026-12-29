package inc.`fun`.joyride.shizuku

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import inc.`fun`.joyride.BuildConfig
import java.io.BufferedOutputStream
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs as the shell user (uid 2000) under Shizuku. No Android permission prompt is needed for
 * screencap or input from this process.
 *
 * Input events are injected directly through InputManager (the same binder call the `input`
 * command eventually makes) so each tap/swipe/key does not pay for a new Java process.
 * Screenshots use the raw `screencap` stream and convert/downsample to I420 inside this
 * process, avoiding PNG encode/decode and Bitmap scaling in the app. Both have CLI fallbacks.
 */
class JoyrideShellUserService : IJoyrideShellService.Stub {
    constructor() : super()
    constructor(context: Context) : super()

    private val pipeExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "JoyrideShizukuPipe").apply { isDaemon = true }
    }
    private val captureBusy = AtomicBoolean(false)
    private var planeWidth = 0
    private var planeHeight = 0
    private var planeY = ByteArray(0)
    private var planeU = ByteArray(0)
    private var planeV = ByteArray(0)
    private var dragDownTime = 0L

    private val inputManager: Any? by lazy {
        runCatching {
            val cls = Class.forName("android.hardware.input.InputManager")
            cls.getDeclaredMethod("getInstance").invoke(null)
        }.getOrNull()
    }
    private val injectInputEvent: java.lang.reflect.Method? by lazy {
        runCatching {
            val cls = Class.forName("android.hardware.input.InputManager")
            cls.getDeclaredMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
        }.getOrNull()
    }
    private val injectMode: Int by lazy {
        runCatching {
            val cls = Class.forName("android.hardware.input.InputManager")
            cls.getDeclaredField("INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH").getInt(null)
        }.getOrDefault(1)
    }

    override fun destroy() {
        pipeExecutor.shutdownNow()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun ping(): String = execArgs(arrayOf("id"), 1500) ?: "uid=2000(shell)"

    override fun captureScreenPngPipe(): ParcelFileDescriptor? {
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        pipeExecutor.execute {
            var process: Process? = null
            try {
                process = ProcessBuilder("screencap", "-p").redirectErrorStream(false).start()
                ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { out ->
                    process.inputStream.use { input ->
                        val buffer = ByteArray(65_536)
                        while (true) {
                            val count = input.read(buffer)
                            if (count <= 0) break
                            out.write(buffer, 0, count)
                        }
                        out.flush()
                    }
                }
                process.waitFor(2500, TimeUnit.MILLISECONDS)
                if (process.isAlive) process.destroy()
            } catch (_: Throwable) {
                runCatching { writeFd.close() }
                runCatching { process?.destroy() }
            }
        }
        return readFd
    }

    /**
     * Executes raw `screencap` (RGBA_8888, no PNG compression), downsamples to the requested
     * even dimensions, and writes tightly packed I420 (Y, U, V) to the returned pipe.
     */
    override fun captureScreenI420Pipe(width: Int, height: Int): ParcelFileDescriptor? {
        val w = width - (width and 1)
        val h = height - (height and 1)
        if (w < 2 || h < 2 || w > 4096 || h > 4096) return null
        // The app has just finished reading the previous pipe; its helper thread may need a
        // moment to leave the finally block. Wait briefly instead of falsely failing raw mode.
        var waited = 0
        while (!captureBusy.compareAndSet(false, true)) {
            if (waited >= 150) return null
            runCatching { Thread.sleep(2L) }
            waited += 2
        }
        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (_: Throwable) {
            captureBusy.set(false)
            return null
        }
        val readFd = pipe[0]
        val writeFd = pipe[1]
        pipeExecutor.execute {
            var process: Process? = null
            try {
                if (planeWidth != w || planeHeight != h || planeY.size != w * h) {
                    planeWidth = w
                    planeHeight = h
                    planeY = ByteArray(w * h)
                    planeU = ByteArray((w / 2) * (h / 2))
                    planeV = ByteArray((w / 2) * (h / 2))
                }
                val yPlane = planeY
                val uPlane = planeU
                val vPlane = planeV
                val proc = ProcessBuilder("screencap")
                    .redirectErrorStream(false)
                    .start()
                process = proc
                val input = java.io.BufferedInputStream(proc.inputStream, 1 shl 16)
                val header = ByteArray(16)
                if (!readFully(input, header, 16)) throw IllegalStateException("short header")
                val sw = le32(header, 0)
                val sh = le32(header, 4)
                val sf = le32(header, 8)
                if (sw <= 0 || sh <= 0 || sw > 16384 || sh > 16384) {
                    throw IllegalStateException("bad screen size ${sw}x$sh")
                }
                // 1 = RGBA_8888, 2 = RGBX_8888. Other formats fall back to the PNG path.
                if (sf != 1 && sf != 2) throw IllegalStateException("unsupported pixel format $sf")
                val colMap = IntArray(w) { tx ->
                    ((tx.toLong() * sw) / w).toInt().coerceIn(0, sw - 1)
                }
                val srcRow = ByteArray(sw * 4)
                var loadedRow = -1
                val halfW = w / 2
                for (ty in 0 until h) {
                    val sy = ((ty.toLong() * sh) / h).toInt().coerceIn(0, sh - 1)
                    while (loadedRow < sy) {
                        if (!readFully(input, srcRow, srcRow.size)) {
                            throw IllegalStateException("short frame")
                        }
                        loadedRow++
                    }
                    val yRow = ty * w
                    val chroma = (ty and 1) == 0
                    val uvRow = (ty ushr 1) * halfW
                    var tx = 0
                    while (tx < w) {
                        val p = colMap[tx] * 4
                        val r = srcRow[p].toInt() and 0xff
                        val g = srcRow[p + 1].toInt() and 0xff
                        val b = srcRow[p + 2].toInt() and 0xff
                        val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                        yPlane[yRow + tx] = y.coerceIn(0, 255).toByte()
                        if (chroma && (tx and 1) == 0) {
                            val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                            val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                            val uvIndex = uvRow + (tx ushr 1)
                            uPlane[uvIndex] = u.coerceIn(0, 255).toByte()
                            vPlane[uvIndex] = v.coerceIn(0, 255).toByte()
                        }
                        tx++
                    }
                }
                runCatching { input.close() }
                runCatching { proc.waitFor(120, TimeUnit.MILLISECONDS) }
                if (proc.isAlive) runCatching { proc.destroy() }
                ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { rawOut ->
                    val out = BufferedOutputStream(rawOut, 65_536)
                    out.write(yPlane)
                    out.write(uPlane)
                    out.write(vPlane)
                    out.flush()
                }
            } catch (_: Throwable) {
                runCatching { writeFd.close() }
                runCatching { process?.destroy() }
            } finally {
                captureBusy.set(false)
            }
        }
        return readFd
    }

    @Synchronized
    override fun injectTap(x: Int, y: Int): Boolean {
        val px = x.coerceIn(0, 10_000).coerceAtLeast(0)
        val py = y.coerceIn(0, 10_000).coerceAtLeast(0)
        if (injectTapDirect(px, py)) return true
        return execExitZero(arrayOf("input", "tap", px.toString(), py.toString()), 1800)
    }

    @Synchronized
    override fun injectSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val duration = durationMs.coerceIn(80, 3000)
        if (injectSwipeDirect(x1, y1, x2, y2, duration)) return true
        val timeout = (duration + 1500).coerceIn(1800, 5000)
        return execExitZero(
            arrayOf(
                "input", "swipe",
                x1.coerceIn(0, 10_000).toString(),
                y1.coerceIn(0, 10_000).toString(),
                x2.coerceIn(0, 10_000).toString(),
                y2.coerceIn(0, 10_000).toString(),
                duration.toString(),
            ),
            timeout,
        )
    }

    @Synchronized
    override fun injectMotionEvent(action: String?, x: Int, y: Int): Boolean {
        val a = action?.uppercase() ?: return false
        if (a !in setOf("DOWN", "MOVE", "UP")) return false
        if (injectMotionDirect(a, x.toFloat(), y.toFloat())) return true
        val sx = x.coerceIn(0, 10_000).toString()
        val sy = y.coerceIn(0, 10_000).toString()
        return execExitZero(arrayOf("input", "motionevent", a, sx, sy), 1800)
    }

    @Synchronized
    override fun injectKeyEvent(keyCode: Int): Boolean {
        if (keyCode <= 0 || keyCode > 512) return false
        if (injectKeyDirect(keyCode)) return true
        return execExitZero(arrayOf("input", "keyevent", keyCode.toString()), 1500)
    }

    @Synchronized
    override fun injectKeyCombination(metaKeyCode: Int, keyCode: Int): Boolean {
        if (metaKeyCode <= 0 || metaKeyCode > 0x100000 || keyCode <= 0 || keyCode > 512) return false
        if (injectCombinationDirect(metaKeyCode, keyCode)) return true
        val metas = buildList {
            if (metaKeyCode and 4096 != 0) add("META_CTRL_ON")
            if (metaKeyCode and 1 != 0) add("META_SHIFT_ON")
            if (metaKeyCode and 2 != 0) add("META_ALT_ON")
            if (metaKeyCode and 65536 != 0) add("META_META_ON")
        }
        if (metas.isEmpty()) return false
        val keyName = "KEYCODE_" + KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        val args = buildList {
            add("input")
            add("keycombination")
            add(metas.joinToString("+"))
            add(keyName)
        }.toTypedArray()
        return execExitZero(args, 1800)
    }

    @Synchronized
    override fun injectAsciiText(text: String): Boolean {
        val direct = buildString {
            for (ch in text) if (ch.code in 32..126) append(ch)
        }
        if (direct.isEmpty()) return false
        if (injectTextDirect(direct)) return true
        return execExitZero(arrayOf("input", "text", direct.replace(" ", "%s")), 2000)
    }

    private fun injectEvent(event: InputEvent): Boolean {
        val manager = inputManager ?: return false
        val method = injectInputEvent ?: return false
        return try {
            method.invoke(manager, event, injectMode) as? Boolean ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun injectTouch(action: Int, x: Float, y: Float, downTime: Long): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(downTime, now, action, x, y, 0)
        return try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            injectEvent(event)
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { event.recycle() }
        }
    }

    private fun injectTapDirect(x: Int, y: Int): Boolean {
        val down = SystemClock.uptimeMillis()
        if (!injectTouch(MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), down)) return false
        runCatching { Thread.sleep(35L) }
        return injectTouch(MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), down)
    }

    private fun injectSwipeDirect(x1: Int, y1: Int, x2: Int, y2: Int, duration: Int): Boolean {
        val down = SystemClock.uptimeMillis()
        if (!injectTouch(MotionEvent.ACTION_DOWN, x1.toFloat(), y1.toFloat(), down)) return false
        val steps = (duration / 10).coerceIn(1, 300)
        var ok = true
        try {
            for (i in 1..steps) {
                runCatching { Thread.sleep(10L) }
                val t = if (i == steps) 1f else i.toFloat() / steps
                val x = x1 + (x2 - x1) * t
                val y = y1 + (y2 - y1) * t
                if (!injectTouch(MotionEvent.ACTION_MOVE, x, y, down)) {
                    ok = false
                    break
                }
            }
        } finally {
            val up = injectTouch(MotionEvent.ACTION_UP, x2.toFloat(), y2.toFloat(), down)
            if (!up) ok = false
        }
        return ok
    }

    private fun injectMotionDirect(action: String, x: Float, y: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        return when (action) {
            "DOWN" -> {
                dragDownTime = now
                val ok = injectTouch(MotionEvent.ACTION_DOWN, x, y, now)
                if (!ok) dragDownTime = 0L
                ok
            }
            "MOVE" -> {
                val down = if (dragDownTime == 0L) now else dragDownTime
                injectTouch(MotionEvent.ACTION_MOVE, x, y, down)
            }
            "UP" -> {
                val down = if (dragDownTime == 0L) now else dragDownTime
                dragDownTime = 0L
                injectTouch(MotionEvent.ACTION_UP, x, y, down)
            }
            else -> false
        }
    }

    private fun injectKeyDirect(keyCode: Int): Boolean {
        val downEvent = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val upEvent = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        return try {
            downEvent.source = InputDevice.SOURCE_KEYBOARD
            upEvent.source = InputDevice.SOURCE_KEYBOARD
            if (!injectEvent(downEvent)) return false
            runCatching { Thread.sleep(8L) }
            injectEvent(upEvent)
        } catch (_: Throwable) {
            false
        }
    }

    private fun injectCombinationDirect(metaKeyCode: Int, keyCode: Int): Boolean {
        val modifiers = buildList {
            if (metaKeyCode and 4096 != 0) add(KeyEvent.KEYCODE_CTRL_LEFT)
            if (metaKeyCode and 1 != 0) add(KeyEvent.KEYCODE_SHIFT_LEFT)
            if (metaKeyCode and 2 != 0) add(KeyEvent.KEYCODE_ALT_LEFT)
            if (metaKeyCode and 65536 != 0) add(KeyEvent.KEYCODE_META_LEFT)
        }
        if (modifiers.isEmpty()) return false
        val pressed = ArrayList<Int>(modifiers.size)
        var ok = true
        try {
            for (modifier in modifiers) {
                val event = KeyEvent(KeyEvent.ACTION_DOWN, modifier)
                runCatching { event.source = InputDevice.SOURCE_KEYBOARD }
                if (!injectEvent(event)) {
                    ok = false
                    break
                }
                pressed.add(modifier)
            }
            if (ok) {
                if (!injectKeyDirect(keyCode)) ok = false
            }
        } finally {
            for (modifier in pressed.asReversed()) {
                val event = KeyEvent(KeyEvent.ACTION_UP, modifier)
                runCatching { event.source = InputDevice.SOURCE_KEYBOARD }
                if (!injectEvent(event)) ok = false
            }
        }
        return ok
    }

    private fun injectTextDirect(text: String): Boolean {
        if (text.isEmpty()) return false
        val events = try {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
        } catch (_: Throwable) {
            null
        }
        if (events.isNullOrEmpty()) return false
        var ok = true
        for (event in events) {
            runCatching { event.source = InputDevice.SOURCE_KEYBOARD }
            if (!injectEvent(event)) {
                ok = false
                break
            }
        }
        return ok
    }

    override fun runAllowedCommand(args: Array<String>?, timeoutMs: Int): String {
        if (args.isNullOrEmpty()) return "ERR:empty"
        if (args[0] !in ALLOWED_BINARIES) return "ERR:blocked"
        return execArgs(args, timeoutMs.coerceIn(500, 6000)) ?: "ERR:failed"
    }

    override fun grantAllOwnPermissions(): String {
        val pkg = BuildConfig.APPLICATION_ID
        val commands = buildList {
            add(arrayOf("pm", "grant", pkg, "android.permission.RECORD_AUDIO"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(arrayOf("pm", "grant", pkg, "android.permission.POST_NOTIFICATIONS"))
            }
            add(arrayOf("appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "allow"))
            add(arrayOf("appops", "set", pkg, "RUN_IN_BACKGROUND", "allow"))
            add(arrayOf("dumpsys", "deviceidle", "whitelist", "+$pkg"))
        }
        var ok = 0
        val failed = mutableListOf<String>()
        for (cmd in commands) {
            if (execExitZero(cmd, 2500)) ok++ else failed.add(cmd.take(4).joinToString(" "))
        }
        return if (failed.isEmpty()) "OK:$ok" else "PARTIAL:$ok:${failed.joinToString(";")}"
    }

    private fun execExitZero(args: Array<String>, timeoutMs: Int): Boolean {
        var process: Process? = null
        return try {
            process = ProcessBuilder(*args).redirectErrorStream(true).start()
            val finished = process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { process.destroyForcibly() }
                false
            } else {
                process.exitValue() == 0
            }
        } catch (_: Throwable) {
            runCatching { process?.destroy() }
            false
        }
    }

    private fun execArgs(args: Array<String>, timeoutMs: Int): String? {
        var process: Process? = null
        return try {
            process = ProcessBuilder(*args).redirectErrorStream(true).start()
            val output = StringBuilder()
            process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(2048)
                while (output.length < 8192) {
                    val count = reader.read(buffer)
                    if (count <= 0) break
                    output.append(buffer, 0, count)
                }
            }
            val finished = process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { process.destroyForcibly() }
                "ERR:TIMEOUT"
            } else {
                val text = output.toString().trim()
                if (process.exitValue() == 0) text else "ERR:exit:${process.exitValue()}:$text"
            }
        } catch (e: Throwable) {
            runCatching { process?.destroy() }
            "ERR:${e.message ?: "failed"}"
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, length: Int): Boolean {
        var offset = 0
        while (offset < length) {
            val count = try {
                input.read(buffer, offset, length - offset)
            } catch (_: Throwable) {
                return false
            }
            if (count <= 0) return false
            offset += count
        }
        return true
    }

    private fun le32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or
            ((data[offset + 1].toInt() and 0xff) shl 8) or
            ((data[offset + 2].toInt() and 0xff) shl 16) or
            ((data[offset + 3].toInt() and 0xff) shl 24)

    companion object {
        private val ALLOWED_BINARIES = setOf("settings", "cmd", "svc", "am", "input", "id")
    }
}
