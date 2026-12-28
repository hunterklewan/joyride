package inc.`fun`.joyride.shizuku

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import inc.`fun`.joyride.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs as the shell user (uid 2000) under Shizuku. No Android permission prompt is needed for
 * screencap or `input` from this process.
 */
class JoyrideShellUserService : IJoyrideShellService.Stub {
    constructor() : super()
    constructor(context: Context) : super()

    private val pipeExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "JoyrideShizukuPipe").apply { isDaemon = true }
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

    override fun injectTap(x: Int, y: Int): Boolean {
        val sx = x.coerceIn(0, 10_000).toString()
        val sy = y.coerceIn(0, 10_000).toString()
        return execExitZero(arrayOf("input", "tap", sx, sy), 1800)
    }

    override fun injectSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val duration = durationMs.coerceIn(80, 3000)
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

    override fun injectMotionEvent(action: String?, x: Int, y: Int): Boolean {
        val a = action?.uppercase() ?: return false
        if (a !in setOf("DOWN", "MOVE", "UP")) return false
        val sx = x.coerceIn(0, 10_000).toString()
        val sy = y.coerceIn(0, 10_000).toString()
        return execExitZero(arrayOf("input", "motionevent", a, sx, sy), 1800)
    }

    override fun injectKeyEvent(keyCode: Int): Boolean {
        if (keyCode <= 0 || keyCode > 512) return false
        return execExitZero(arrayOf("input", "keyevent", keyCode.toString()), 1500)
    }

    override fun injectKeyCombination(metaKeyCode: Int, keyCode: Int): Boolean {
        if (metaKeyCode <= 0 || metaKeyCode > 0x100000 || keyCode <= 0 || keyCode > 512) return false
        val metas = buildList {
            if (metaKeyCode and 4096 != 0) add("META_CTRL_ON")
            if (metaKeyCode and 1 != 0) add("META_SHIFT_ON")
            if (metaKeyCode and 2 != 0) add("META_ALT_ON")
            if (metaKeyCode and 65536 != 0) add("META_META_ON")
        }
        if (metas.isEmpty()) return false
        val keyName = "KEYCODE_" + android.view.KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        val args = buildList {
            add("input")
            add("keycombination")
            add(metas.joinToString("+"))
            add(keyName)
        }.toTypedArray()
        return execExitZero(args, 1800)
    }

    override fun injectAsciiText(text: String): Boolean {
        val safe = buildString {
            for (ch in text) {
                val code = ch.code
                if (code in 32..126) append(if (ch == ' ') "%s" else ch)
            }
        }
        if (safe.isEmpty()) return false
        return execExitZero(arrayOf("input", "text", safe), 2000)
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

    companion object {
        private val ALLOWED_BINARIES = setOf("settings", "cmd", "svc", "am", "input", "id")
    }
}
