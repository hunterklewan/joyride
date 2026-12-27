package inc.`fun`.joyride

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import inc.`fun`.joyride.art.HomeView
import inc.`fun`.joyride.art.WelcomeView
import inc.`fun`.joyride.shizuku.ShizukuBridge
import inc.`fun`.joyride.skydive.SkydiveForeground
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private enum class Page { WELCOME, SETUP, HOME }

    private lateinit var settings: GeminiSettings
    private lateinit var bridge: ShizukuBridge
    private lateinit var pages: FrameLayout
    private lateinit var setupPrefs: SharedPreferences
    private var page = Page.WELCOME
    private var welcomeView: WelcomeView? = null
    private var setupView: GeminiSetupView? = null
    private var homeView: HomeView? = null
    private var busy = false
    private var setupMessage: String? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = GeminiSettings(this)
        bridge = ShizukuBridge.get(this)
        bridge.init()
        setupPrefs = getSharedPreferences("setup", MODE_PRIVATE)
        pages = FrameLayout(this)
        setContentView(pages)

        val startPage = when {
            !setupPrefs.getBoolean("welcomed", false) -> Page.WELCOME
            !settings.isConfigured -> Page.SETUP
            else -> Page.HOME
        }
        show(startPage)

        scope.launch {
            bridge.status.collect { status ->
                setupView?.render(
                    settings.apiKey,
                    settings.model,
                    status,
                    busy,
                    setupMessage,
                )
            }
        }
        scope.launch { SkydiveForeground.session.collect { renderHome() } }
        scope.launch { status.collect { renderHome() } }

        if (isWidgetStart(intent)) {
            pages.post {
                if (settings.isConfigured) {
                    show(Page.HOME)
                    startVoice()
                } else {
                    show(Page.SETUP)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isWidgetStart(intent)) {
            pages.post {
                if (settings.isConfigured) startVoice() else show(Page.SETUP)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        bridge.refreshAndAutoBind()
        renderHome()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun isWidgetStart(intent: Intent?): Boolean {
        val component = intent?.component ?: return false
        return component.className == "$packageName.WidgetStart" &&
            (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
    }

    private fun show(next: Page) {
        page = next
        welcomeView = null
        setupView = null
        homeView = null
        val view: View = when (next) {
            Page.WELCOME -> WelcomeView(this, opened = false) {
                setupPrefs.edit().putBoolean("welcomed", true).apply()
                show(if (settings.isConfigured) Page.SETUP else Page.SETUP)
            }.also { welcomeView = it }

            Page.SETUP -> GeminiSetupView(
                context = this,
                onSave = { key, model -> saveKey(key, model) },
                onShizuku = { handleShizukuAction() },
                onSkip = { if (settings.isConfigured) show(Page.HOME) },
            ).also {
                setupView = it
                it.render(
                    settings.apiKey,
                    settings.model,
                    bridge.status.value,
                    busy,
                    setupMessage,
                )
            }

            Page.HOME -> HomeView(
                context = this,
                start = { onMainButton() },
                options = { anchor -> showOptions(anchor) },
                discord = { openUri(Uri.parse("https://discord.gg/qYBbGmwBhr")) },
            ).also {
                homeView = it
                renderHome()
            }
        }
        pages.removeAllViews()
        pages.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun renderHome() {
        val home = homeView ?: return
        val live = SkydiveForeground.active != null
        home.show(
            live = live,
            pending = busy,
            message = status.value.orEmpty(),
            addWidget = { StartWidget.requestPin(this, setupPrefs) },
        )
    }

    private fun saveKey(rawKey: String, rawModel: String) {
        if (busy) return
        val key = rawKey.trim()
        if (key.isEmpty()) {
            setupMessage = getString(R.string.gemini_key_missing)
            setupView?.showMessage(setupMessage)
            return
        }
        val model = rawModel.trim().ifEmpty { GeminiSettings.DEFAULT_MODEL }
        busy = true
        setupMessage = getString(R.string.gemini_checking)
        setupView?.render(settings.apiKey, model, bridge.status.value, busy, setupMessage)
        scope.launch {
            try {
                val resolved = GeminiClient.resolveModel(key, model)
                settings.apiKey = key
                settings.model = resolved
                busy = false
                setupMessage = getString(R.string.gemini_key_saved)
                status.value = setupMessage
                show(Page.HOME)
            } catch (e: Exception) {
                busy = false
                setupMessage = getString(R.string.gemini_key_invalid, e.message ?: "error")
                setupView?.render(key, model, bridge.status.value, busy, setupMessage)
            }
        }
    }

    private fun handleShizukuAction() {
        if (!bridge.isInstalled()) {
            bridge.openShizukuApp()
            return
        }
        if (bridge.isReady) return
        if (!bridge.requestPermission()) {
            bridge.openShizukuApp()
        }
    }

    private fun onMainButton() {
        if (SkydiveForeground.active != null) {
            SkydiveForeground.active?.end()
            return
        }
        startVoice()
    }

    private fun startVoice() {
        if (!settings.isConfigured) {
            status.value = getString(R.string.joyride_key_required)
            setupMessage = status.value
            if (page == Page.HOME) show(Page.SETUP) else setupView?.showMessage(setupMessage)
            return
        }
        if (busy) return
        bridge.refreshAndAutoBind()
        if (!bridge.isInstalled()) {
            status.value = getString(R.string.joyride_shizuku_required)
            bridge.openShizukuApp()
            if (page == Page.HOME) show(Page.SETUP) else setupView?.showMessage(status.value)
            return
        }
        if (!bridge.isReady) {
            when (bridge.status.value) {
                ShizukuBridge.Status.PERMISSION_REQUIRED -> {
                    bridge.requestPermission()
                    val message = getString(R.string.shizuku_status_permission)
                    status.value = message
                    if (page == Page.HOME) show(Page.SETUP) else setupView?.showMessage(message)
                    return
                }
                ShizukuBridge.Status.STOPPED -> {
                    if (!bridge.requestPermission()) {
                        status.value = getString(R.string.joyride_shizuku_required)
                        bridge.openShizukuApp()
                        if (page == Page.HOME) show(Page.SETUP) else setupView?.showMessage(status.value)
                        return
                    }
                }
                else -> Unit
            }
        }
        busy = true
        val waitingMessage = getString(R.string.shizuku_status_connecting)
        status.value = waitingMessage
        renderHome()
        scope.launch {
            try {
                if (!bridge.isReady) {
                    val ready = bridge.awaitReady(8000L)
                    if (!ready) {
                        val message = when (bridge.status.value) {
                            ShizukuBridge.Status.PERMISSION_REQUIRED ->
                                getString(R.string.shizuku_status_permission)
                            ShizukuBridge.Status.NOT_INSTALLED,
                            ShizukuBridge.Status.STOPPED,
                            -> getString(R.string.joyride_shizuku_required)
                            else -> getString(R.string.joyride_shizuku_connect_failed)
                        }
                        busy = false
                        status.value = message
                        renderHome()
                        if (page == Page.HOME) show(Page.SETUP) else setupView?.showMessage(message)
                        return@launch
                    }
                }
                val granted = bridge.ensureOwnPermissions()
                if (!granted) {
                    busy = false
                    status.value = getString(R.string.joyride_mic_permission)
                    renderHome()
                    return@launch
                }
                busy = false
                status.value = null
                renderHome()
                val intent = Intent(this@MainActivity, SkydiveForeground::class.java)
                    .setAction(SkydiveForeground.ACTION_START)
                startForegroundService(intent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                busy = false
                status.value = getString(R.string.joyride_error_prefix, e.message ?: "error")
                renderHome()
            }
        }
    }

    private fun showOptions(anchor: View) {
        val menu = PopupMenu(this, anchor)
        val live = SkydiveForeground.active != null
        if (live) {
            val muted = SkydiveForeground.active?.muted == true
            menu.menu.add(0, 1, 0, getString(if (muted) R.string.unmute_microphone else R.string.mute_microphone))
        }
        menu.menu.add(0, 2, 0, getString(R.string.add_widget))
        menu.menu.add(0, 3, 0, getString(R.string.add_tile))
        menu.menu.add(0, 4, 0, getString(R.string.joyride_edit_key))
        menu.menu.add(0, 5, 0, getString(R.string.replay_setup))
        menu.menu.add(0, 6, 0, getString(R.string.joyride_clear_key))
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    val service = SkydiveForeground.active
                    service?.setMicrophoneMuted(service.muted != true)
                    true
                }
                2 -> {
                    StartWidget.requestPin(this, setupPrefs)
                    true
                }
                3 -> {
                    addTile()
                    true
                }
                4 -> {
                    status.value = null
                    setupMessage = null
                    show(Page.SETUP)
                    true
                }
                5 -> {
                    setupPrefs.edit().putBoolean("welcomed", false).apply()
                    show(Page.WELCOME)
                    true
                }
                6 -> {
                    settings.apiKey = ""
                    status.value = null
                    setupMessage = null
                    show(Page.SETUP)
                    true
                }
                else -> false
            }
        }
        menu.show()
    }

    private fun addTile() {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_SHORT).show()
            return
        }
        val manager = getSystemService(StatusBarManager::class.java) ?: return
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor,
        ) { result ->
            when (result) {
                // StatusBarManager.TILE_ADDED (0), TILE_NOT_ADDED (1), TILE_ALREADY_ADDED (2)
                0, 1 -> Unit
                2 -> Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openUri(uri: Uri) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        }
    }

    companion object {
        private val _status = MutableStateFlow<String?>(null)
        val status: MutableStateFlow<String?> = _status

        fun update(text: String? = null) {
            _status.value = text
        }

        internal fun skydiveDenied() {
            _status.value = "Shizuku ถูกปฏิเสธ"
        }

        internal fun updateFromService(text: String?) = update(text)
    }
}
