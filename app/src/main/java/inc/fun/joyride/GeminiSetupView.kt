package inc.`fun`.joyride

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import inc.`fun`.joyride.shizuku.ShizukuBridge

/** Dark, simple setup page for the Gemini API key and Shizuku authorization. */
internal class GeminiSetupView(
    context: Context,
    private val onSave: (key: String, model: String) -> Unit,
    private val onShizuku: () -> Unit,
    private val onSkip: () -> Unit,
) : ScrollView(context) {

    private val keyInput: EditText
    private val modelInput: EditText
    private val keyError: TextView
    private val shizukuText: TextView
    private val shizukuButton: Button
    private val saveButton: Button
    private val laterButton: Button

    init {
        isFillViewport = true
        setBackgroundColor(Color.parseColor("#0b0b0d"))

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(42), dp(28), dp(32))
        }
        addView(column)

        column.addView(label(context.getString(R.string.gemini_setup_title), 28f, Color.WHITE, true))
        column.addView(spacer(14))
        column.addView(label(context.getString(R.string.gemini_setup_body), 15f, Color.parseColor("#b8b8be"), false))

        column.addView(spacer(28))
        column.addView(label(context.getString(R.string.gemini_api_key_hint), 14f, Color.WHITE, true))
        column.addView(spacer(8))
        keyInput = EditText(context).apply {
            hint = context.getString(R.string.gemini_api_key_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#77777f"))
            textSize = 16f
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = rounded(Color.parseColor("#1a1a1e"), 14f)
        }
        column.addView(keyInput)

        column.addView(spacer(18))
        column.addView(label(context.getString(R.string.gemini_model_hint), 14f, Color.WHITE, true))
        column.addView(spacer(8))
        modelInput = EditText(context).apply {
            hint = GeminiSettings.DEFAULT_MODEL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#77777f"))
            textSize = 16f
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = rounded(Color.parseColor("#1a1a1e"), 14f)
        }
        column.addView(modelInput)

        keyError = label("", 14f, Color.parseColor("#ff8a8a"), false).apply {
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        column.addView(keyError)

        column.addView(spacer(28))
        column.addView(label(context.getString(R.string.shizuku_title), 18f, Color.WHITE, true))
        column.addView(spacer(8))
        shizukuText = label("", 14f, Color.parseColor("#b8b8be"), false)
        column.addView(shizukuText)
        column.addView(spacer(12))
        shizukuButton = pill(context.getString(R.string.shizuku_action), primary = false).apply {
            setOnClickListener { onShizuku() }
        }
        column.addView(shizukuButton)

        column.addView(spacer(28))
        saveButton = pill(context.getString(R.string.gemini_save), primary = true).apply {
            setOnClickListener {
                onSave(keyInput.text?.toString()?.trim().orEmpty(), modelInput.text?.toString()?.trim().orEmpty())
            }
        }
        column.addView(saveButton)
        column.addView(spacer(10))
        laterButton = pill(context.getString(R.string.shizuku_skip), primary = false).apply {
            setOnClickListener { onSkip() }
        }
        column.addView(laterButton)
    }

    fun render(
        apiKey: String,
        model: String,
        status: ShizukuBridge.Status,
        busy: Boolean,
        message: String? = null,
    ) {
        if (keyInput.text.isNullOrEmpty() && apiKey.isNotEmpty()) keyInput.setText(apiKey)
        if (modelInput.text.isNullOrEmpty()) modelInput.setText(model.ifBlank { GeminiSettings.DEFAULT_MODEL })
        shizukuText.text = when (status) {
            ShizukuBridge.Status.READY -> context.getString(R.string.shizuku_status_ready)
            ShizukuBridge.Status.PERMISSION_REQUIRED -> context.getString(R.string.shizuku_status_permission)
            ShizukuBridge.Status.CONNECTING -> context.getString(R.string.shizuku_status_connecting)
            ShizukuBridge.Status.STOPPED -> context.getString(R.string.shizuku_status_stopped)
            ShizukuBridge.Status.NOT_INSTALLED -> context.getString(R.string.shizuku_status_not_installed)
        }
        shizukuButton.text = when (status) {
            ShizukuBridge.Status.READY -> context.getString(R.string.shizuku_continue)
            ShizukuBridge.Status.PERMISSION_REQUIRED -> context.getString(R.string.shizuku_action)
            else -> context.getString(R.string.shizuku_action)
        }
        shizukuButton.isEnabled = status != ShizukuBridge.Status.READY
        saveButton.isEnabled = !busy
        saveButton.text = if (busy) context.getString(R.string.gemini_checking) else context.getString(R.string.gemini_save)
        laterButton.isEnabled = !busy && apiKey.isNotEmpty()
        val msg = message?.takeIf { it.isNotBlank() }
        keyError.text = msg.orEmpty()
        keyError.visibility = if (msg == null) View.GONE else View.VISIBLE
    }

    fun setBusy(busy: Boolean) {
        saveButton.isEnabled = !busy
        saveButton.text = if (busy) context.getString(R.string.gemini_checking) else context.getString(R.string.gemini_save)
    }

    fun showMessage(message: String?) {
        keyError.text = message.orEmpty()
        keyError.visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun spacer(height: Int) = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(height))
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean) = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    private fun pill(text: String, primary: Boolean) = Button(context).apply {
        this.text = text
        textSize = 16f
        isAllCaps = false
        setTextColor(if (primary) Color.BLACK else Color.WHITE)
        background = rounded(if (primary) Color.WHITE else Color.parseColor("#25252b"), 28f)
        minHeight = dp(54)
        setPadding(dp(18), dp(12), dp(18), dp(12))
    }

    private fun rounded(color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * resources.displayMetrics.density
    }
}
