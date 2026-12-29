package inc.`fun`.joyride.skydive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import inc.`fun`.joyride.shizuku.ShizukuBridge
import org.webrtc.CapturerObserver
import org.webrtc.JavaI420Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import java.nio.ByteBuffer

/**
 * WebRTC video source backed only by Shizuku `screencap`. The preferred path asks the shell
 * helper for raw I420 frames (no PNG, no Bitmap), keeping capture close to the original
 * MediaProjection frame rate. If raw capture is unavailable it falls back to `screencap -p`.
 */
internal class ShizukuVideoCapturer(
    private val bridge: ShizukuBridge,
    private val canSend: () -> Boolean,
    private val onFailure: (String) -> Unit,
) : VideoCapturer {
    @Volatile private var observer: CapturerObserver? = null
    @Volatile private var running = false
    @Volatile private var width = 540
    @Volatile private var height = 1170
    @Volatile private var failures = 0
    private var thread: Thread? = null
    // Reused on the capture thread to avoid allocating a megabyte buffer every frame.
    private var pixels = IntArray(0)
    private var reusableScaled: Bitmap? = null
    private var rawI420 = ByteArray(0)
    private var rawFailures = 0
    private var useRaw = true
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val scaleRect = Rect()

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper?,
        applicationContext: Context?,
        capturerObserver: CapturerObserver?,
    ) {
        observer = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        if (running) return
        this.width = even(width)
        this.height = even(height)
        running = true
        val obs = observer
        obs?.onCapturerStarted(true)
        thread = Thread({ loop(obs) }, "ShizukuScreenCapturer").apply {
            isDaemon = true
            start()
        }
    }

    private fun loop(obs: CapturerObserver?) {
        while (running) {
            val started = SystemClock.elapsedRealtime()
            val targetW = even(width).coerceAtLeast(2)
            val targetH = even(height).coerceAtLeast(2)
            if (useRaw) {
                val needed = targetW * targetH * 3 / 2
                if (rawI420.size != needed) rawI420 = ByteArray(needed)
                val captured = runCatching {
                    kotlinx.coroutines.runBlocking {
                        bridge.captureScreenI420(targetW, targetH, rawI420)
                    }
                }.getOrDefault(false)
                if (!running) break
                if (captured) {
                    rawFailures = 0
                    failures = 0
                    if (canSend()) {
                        val frame = runCatching { frameFromI420(rawI420, targetW, targetH) }.getOrNull()
                        if (frame != null) runCatching { obs?.onFrameCaptured(frame) }
                    }
                    val spent = SystemClock.elapsedRealtime() - started
                    if (spent < FRAME_MS) sleepQuietly(FRAME_MS - spent)
                    continue
                }
                rawFailures++
                if (rawFailures >= 3) useRaw = false
            }
            val raw = runCatching {
                kotlinx.coroutines.runBlocking { bridge.captureScreenBitmap(targetW, targetH) }
            }.getOrNull()
            if (!running) break
            if (raw == null) {
                failures++
                if (failures >= 15) {
                    running = false
                    obs?.onCapturerStopped()
                    onFailure("Screen capture failed")
                    return
                }
                sleepQuietly(120)
                continue
            }
            failures = 0
            if (canSend()) {
                val frame = runCatching { convert(raw) }.getOrNull()
                if (frame != null) {
                    runCatching { obs?.onFrameCaptured(frame) }
                }
            }
            raw.recycle()
            val spent = SystemClock.elapsedRealtime() - started
            if (spent < FALLBACK_FRAME_MS) sleepQuietly(FALLBACK_FRAME_MS - spent)
        }
        obs?.onCapturerStopped()
    }

    private fun frameFromI420(data: ByteArray, w: Int, h: Int): VideoFrame {
        val buffer = JavaI420Buffer.allocate(w, h)
        val ySize = w * h
        val uvW = w / 2
        val uvH = h / 2
        val uvSize = uvW * uvH
        copyPlane(buffer.dataY, buffer.strideY, data, 0, w, h)
        copyPlane(buffer.dataU, buffer.strideU, data, ySize, uvW, uvH)
        copyPlane(buffer.dataV, buffer.strideV, data, ySize + uvSize, uvW, uvH)
        return VideoFrame(buffer, 0, System.nanoTime())
    }

    private fun copyPlane(dst: ByteBuffer, dstStride: Int, src: ByteArray, offset: Int, w: Int, h: Int) {
        var srcOffset = offset
        for (row in 0 until h) {
            dst.position(row * dstStride)
            dst.put(src, srcOffset, w)
            srcOffset += w
        }
        dst.position(0)
    }

    private fun convert(raw: Bitmap): VideoFrame {
        val w = even(width).coerceAtLeast(2)
        val h = even(height).coerceAtLeast(2)
        val scaled = if (raw.width == w && raw.height == h) raw else {
            val target = reusableScaled?.takeIf { !it.isRecycled && it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { reusableScaled = it }
            scaleRect.set(0, 0, w, h)
            Canvas(target).drawBitmap(raw, null, scaleRect, scalePaint)
            target
        }
        val count = w * h
        if (pixels.size < count) pixels = IntArray(count)
        val px = pixels
        scaled.getPixels(px, 0, w, 0, 0, w, h)
        val buffer = JavaI420Buffer.allocate(w, h)
        val yBuf = buffer.dataY
        val uBuf = buffer.dataU
        val vBuf = buffer.dataV
        val strideY = buffer.strideY
        val strideU = buffer.strideU
        val strideV = buffer.strideV
        for (row in 0 until h) {
            for (col in 0 until w) {
                val c = px[row * w + col]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yBuf.put(row * strideY + col, y.coerceIn(0, 255).toByte())
                if ((row and 1) == 0 && (col and 1) == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val ur = row / 2
                    val uc = col / 2
                    uBuf.put(ur * strideU + uc, u.coerceIn(0, 255).toByte())
                    vBuf.put(ur * strideV + uc, v.coerceIn(0, 255).toByte())
                }
            }
        }
        return VideoFrame(buffer, 0, System.nanoTime())
    }

    override fun stopCapture() {
        running = false
        thread?.interrupt()
        runCatching { thread?.join(600) }
        thread = null
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        this.width = even(width)
        this.height = even(height)
    }

    override fun dispose() {
        stopCapture()
        observer = null
    }

    override fun isScreencast(): Boolean = true

    private fun even(v: Int) = if (v <= 1) 2 else if (v and 1 == 0) v else v - 1

    private fun sleepQuietly(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { }
    }

    companion object {
        private const val FRAME_MS = 33L
        private const val FALLBACK_FRAME_MS = 80L
    }
}
