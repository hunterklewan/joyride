package inc.`fun`.joyride.skydive

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
import android.widget.FrameLayout
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Cursor, ink and narration banner drawn over all apps without an AccessibilityService.
 * The window uses TYPE_APPLICATION_OVERLAY and the SYSTEM_ALERT_WINDOW app-op granted by
 * Shizuku, so it never needs MediaProjection or an Accessibility binding.
 */
internal class ScreenOverlay private constructor(
    private val wm: WindowManager,
    private val layer: FrameLayout,
    private val banner: SkydiveAnnouncement,
    private val ink: SkydiveInk,
    private val pointer: SkydivePointer,
) : AutoCloseable {
    companion object {
        private const val TAG = "JoyrideOverlay"

        fun create(context: Context, announcementMs: Long): ScreenOverlay? {
            return try {
                val wm = context.getSystemService(WindowManager::class.java) ?: return null
                val density = context.resources.displayMetrics.density
                fun dp(v: Int) = (v * density).roundToInt()
                val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
                val banner = SkydiveAnnouncement(context, announcementMs)
                val ink = SkydiveInk(context)
                val pointer = SkydivePointer(context)
                val layer = FrameLayout(context).apply {
                    clipChildren = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    addView(ink, MATCH_PARENT, MATCH_PARENT)
                    addView(pointer, MATCH_PARENT, MATCH_PARENT)
                    addView(banner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
                        Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                        setMargins(dp(16), topInset + dp(8), dp(16), dp(48))
                    })
                }
                val overlay = ScreenOverlay(wm, layer, banner, ink, pointer)
                pointer.connecting()
                val params = overlay.layout(MATCH_PARENT, MATCH_PARENT,
                    FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON)
                wm.addView(layer, params)
                overlay
            } catch (t: Throwable) {
                Log.w(TAG, "Could not add overlay window", t)
                null
            }
        }
    }

    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(w, h,
        TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String): Boolean = banner.show(value).also {
        if (it) pointer.dismissGreeting()
    }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            banner.dismiss()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
        banner.dismiss()
    }

    override fun close() {
        runCatching { targetChanged(false) }
        runCatching { if (layer.parent != null) wm.removeViewImmediate(layer) }
    }
}
