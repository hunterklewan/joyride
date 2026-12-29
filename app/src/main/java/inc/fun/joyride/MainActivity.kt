package inc.`fun`.joyride

import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import inc.`fun`.joyride.art.HomeView
import inc.`fun`.joyride.art.SetupView
import inc.`fun`.joyride.art.WelcomeView
import inc.`fun`.joyride.shizuku.ShizukuBridge
import inc.`fun`.joyride.skydive.JoyWakeService
import inc.`fun`.joyride.skydive.SkydiveForeground
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.UnknownHostException

class MainActivity : ComponentActivity() {
    private val authTab = AuthTabIntent.registerActivityResultLauncher(this) { result ->
        if (result.resultCode == AuthTabIntent.RESULT_CANCELED) cancelCallback?.invoke()
    }
    private enum class Page { WELCOME, SIGN_IN, SETUP, HOME }
    private val login by lazy { ChatLogin(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val gemini by lazy { GeminiSettings(applicationContext) }
    private val bridge by lazy { ShizukuBridge.get(applicationContext) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val live get() = SkydiveForeground.active != null || JoyWakeService.active != null
    private val main = Handler(Looper.getMainLooper())
    private val back = OnBackInvokedCallback { goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private var awaitingLogin = false
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null
    private var setupView: GeminiSetupView? = null
    private var setupMessage: String? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        bridge.init()
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2).coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        awaitingLogin = state?.getBoolean("awaitingLogin") ?: signing
        pendingStart = state?.getBoolean("pendingStart") == true
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(when {
            live -> Page.HOME
            saved != null -> saved
            !setup.getBoolean("welcomed", false) -> Page.WELCOME
            !login.signedIn -> Page.SIGN_IN
            !gemini.isConfigured -> Page.SETUP
            else -> Page.HOME
        })
        scope.launch {
            bridge.status.collect { status ->
                if (page == Page.SETUP) {
                    setupView?.render(gemini.apiKey, gemini.model, status, false, setupMessage)
                }
            }
        }
        scope.launch { SkydiveForeground.session.collect { refresh() } }
        scope.launch { JoyWakeService.armedFlow.collect { refresh() } }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putBoolean("awaitingLogin", awaitingLogin)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
    }

    private fun nextAfterSignIn(): Page = if (!gemini.isConfigured) Page.SETUP else Page.HOME

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        setupView = null
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.SIGN_IN && it.width > 0 && android.animation.ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen: View = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, ::signIn) {}
            Page.SETUP -> GeminiSetupView(
                context = this,
                onSave = { key, model -> saveKey(key, model) },
                onShizuku = { handleShizukuAction() },
                onSkip = { if (gemini.isConfigured) { setupMessage = null; show(Page.HOME) } else setupView?.showMessage(getString(R.string.joyride_key_required)) },
            ).also {
                setupView = it
                it.render(gemini.apiKey, gemini.model, bridge.status.value, false, setupMessage)
            }
            Page.HOME -> HomeView(this, {
                if (live) {
                    SkydiveForeground.active?.end()
                    if (JoyWakeService.active != null) JoyWakeService.stop(this)
                } else startVoice()
            }, ::options) { browse(Uri.parse("https://discord.gg/qYBbGmwBhr")) }
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.SIGN_IN) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        }
        refresh()
    }

    private fun goBack() {
        if (page == Page.SIGN_IN) {
            unwrapped = true
            show(Page.WELCOME)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun refresh() {
        if (page == Page.SIGN_IN && awaitingLogin && login.signedIn) {
            awaitingLogin = false
            pendingStart = false
            return show(nextAfterSignIn())
        }
        if (page == Page.HOME && awaitingLogin && login.signedIn && !finishingLogin) {
            awaitingLogin = false
            signInError = null
            signing = false
        }
        if (page == Page.HOME && !login.signedIn && !live) {
            pendingStart = false
            return show(Page.SIGN_IN)
        }
        when (val view = current) {
            is SetupView -> if (page == Page.SIGN_IN) {
                val title = "I'm powered by ChatGPT"
                if (finishingLogin) {
                    view.show(title, getString(R.string.sharing_notice), "Finishing sign-in…", busy = true)
                } else if (signing) {
                    view.show(title, "Finish sign-in in your browser, then return here.",
                        if (browserUrl == null) "Opening sign-in…" else "Continue sign-in", busy = browserUrl == null)
                } else {
                    view.show(title, signInError ?: getString(R.string.sharing_notice),
                        if (login.signedIn) "Continue" else "Sign in with ChatGPT")
                }
            }
            is GeminiSetupView -> view.render(gemini.apiKey, gemini.model, bridge.status.value, false, setupMessage)
            is HomeView -> {
                if ((pendingStart || signing || awaitingLogin) && !live) {
                    val status = when {
                        signing || awaitingLogin -> signInError ?: "Finish sign-in in your browser, then return here."
                        message.isNotEmpty() -> message
                        else -> getString(R.string.connecting)
                    }
                    view.show(false, true, status)
                    return
                }
                if (live && SkydiveForeground.active == null && message.isEmpty()) {
                    message = getString(R.string.joyride_standby)
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                view.show(live, pendingStart, message, if (offerWidget) ::addWidget else null)
            }
        }
    }

    private fun browse(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openSignIn(uri: Uri): Boolean {
        val browser = CustomTabsClient.getPackageName(this, null)
        if (browser != null && CustomTabsClient.isAuthTabSupported(this, browser)) {
            val tab = AuthTabIntent.Builder().build()
            tab.intent.setPackage(browser)
            try {
                tab.launch(authTab, uri, ChatLogin.RETURN_SCHEME)
                return true
            } catch (_: ActivityNotFoundException) { }
        }
        startActivity(Intent(Intent.ACTION_VIEW, uri))
        return false
    }

    private fun signIn() {
        val switching = page == Page.HOME
        if (!switching && login.signedIn) return show(nextAfterSignIn())
        awaitingLogin = true
        if (signing) {
            try {
                browserUrl?.let { openSignIn(it) }
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
            }
            refresh()
            return
        }
        signing = true
        signInError = null
        refresh()
        val auth = login
        val app = applicationContext
        val service = Intent(app, SignInService::class.java)
        fun finishCallback() {
            if (cancelCallback == null) return
            cancelCallback = null
            browserUrl = null
            app.stopService(service)
        }
        loginScope.launch {
            val failure = runCatching {
                auth.login(switching = switching, openBrowser = { uri, cancel ->
                    withContext(Dispatchers.Main) {
                        val activity = awaitActivity()
                        activity.startForegroundService(service)
                        cancelCallback = cancel
                        browserUrl = uri
                        activity.openSignIn(uri)
                    }
                }, awaitReturn = {
                    withContext(Dispatchers.Main) {
                        finishCallback()
                        finishingLogin = true
                        visible.value?.refresh()
                        awaitActivity()
                        Unit
                    }
                })
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                finishCallback()
                signing = false
                finishingLogin = false
                signInError = when (failure) {
                    null -> null
                    is ActivityNotFoundException -> "A web browser is required."
                    is ChatLogin.Denied -> "Sign-in didn’t complete. Try again."
                    is UnknownHostException -> "Couldn’t reach OpenAI. Check your connection and try again."
                    is TimeoutCancellationException, is java.net.SocketTimeoutException -> "Sign-in timed out. Try again."
                    is ChatLogin.ExchangeFailed -> "OpenAI couldn’t complete sign-in (HTTP ${failure.status}). Try again."
                    else -> "Sign-in didn’t finish. Check your browser and try again."
                }
                if (failure != null) {
                    awaitingLogin = false
                    Log.w("Joyride", "Sign-in failed: " + failure.javaClass.simpleName)
                }
                visible.value?.refresh()
            }
        }
    }

    private fun saveKey(rawKey: String, rawModel: String) {
        val key = rawKey.trim()
        if (key.isEmpty()) {
            setupMessage = getString(R.string.gemini_key_missing)
            setupView?.showMessage(setupMessage)
            return
        }
        val model = rawModel.trim().ifEmpty { GeminiSettings.DEFAULT_MODEL }
        gemini.apiKey = key
        gemini.model = model
        setupMessage = getString(R.string.gemini_key_saved)
        message = setupMessage.orEmpty()
        setupView?.showMessage(setupMessage)
        show(Page.HOME)
    }

    private fun handleShizukuAction() {
        bridge.refreshAndAutoBind()
        if (!bridge.isInstalled()) {
            bridge.openShizukuApp()
            return
        }
        if (!bridge.isReady) {
            if (!bridge.requestPermission()) bridge.openShizukuApp()
        }
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun options(anchor: View) {
        if (pendingStart || signing || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        val session = SkydiveForeground.active
        if (session != null) {
            val currentMuted = session.muted ?: return
            options.menu.add(if (currentMuted) R.string.unmute_microphone else R.string.mute_microphone)
                .setOnMenuItemClickListener {
                    session.setMicrophoneMuted(!currentMuted)
                    true
                }
            options.setOnDismissListener { popup = null }
            popup = options
            return options.show()
        }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        options.menu.add(R.string.gemini_setup_title).setOnMenuItemClickListener {
            setupMessage = null
            show(Page.SETUP)
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.menu.add(R.string.switch_account).setOnMenuItemClickListener {
            signIn()
            true
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            awaitingLogin = false
            signInError = null
            login.signOut()
            message = ""
            show(Page.SIGN_IN)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice() {
        if (page != Page.HOME || signing || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!login.signedIn) return show(Page.SIGN_IN)
        if (!gemini.isConfigured) {
            setupMessage = getString(R.string.joyride_key_required)
            return show(Page.SETUP)
        }
        bridge.refreshAndAutoBind()
        if (!bridge.isInstalled()) {
            message = getString(R.string.joyride_shizuku_required)
            bridge.openShizukuApp()
            refresh()
            return
        }
        val status = bridge.status.value
        if (status == ShizukuBridge.Status.PERMISSION_REQUIRED || status == ShizukuBridge.Status.STOPPED) {
            if (status == ShizukuBridge.Status.PERMISSION_REQUIRED) {
                bridge.requestPermission()
                message = getString(R.string.shizuku_status_permission)
            } else {
                if (!bridge.requestPermission()) bridge.openShizukuApp()
                message = getString(R.string.joyride_shizuku_required)
            }
            refresh()
            return
        }
        pendingStart = true
        message = if (bridge.isReady) getString(R.string.connecting) else getString(R.string.shizuku_status_connecting)
        refresh()
        scope.launch {
            val ready = bridge.awaitReady(8000L)
            if (!ready) {
                pendingStart = false
                message = when (bridge.status.value) {
                    ShizukuBridge.Status.PERMISSION_REQUIRED -> getString(R.string.shizuku_status_permission)
                    ShizukuBridge.Status.NOT_INSTALLED, ShizukuBridge.Status.STOPPED ->
                        getString(R.string.joyride_shizuku_required)
                    else -> getString(R.string.joyride_shizuku_connect_failed)
                }
                refresh()
                return@launch
            }
            val granted = bridge.ensureOwnPermissions()
            if (!granted) {
                pendingStart = false
                message = getString(R.string.joyride_mic_permission)
                refresh()
                return@launch
            }
            if (live || page != Page.HOME) {
                pendingStart = false
                refresh()
                return@launch
            }
            pendingStart = false
            message = ""
            try {
                JoyWakeService.start(this@MainActivity)
                message = getString(R.string.joyride_standby)
            } catch (e: Exception) {
                message = e.message ?: "Could not start wake service"
            }
            refresh()
        }
    }

    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
        if (widgetStart && visible.value === this) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) startVoice() else refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        bridge.refreshAndAutoBind()
        refresh()
        if (page == Page.HOME && !pendingStart && login.signedIn && gemini.isConfigured) {
            // Entering the app should never require pressing Start again, and it gives a
            // stalled standby recognizer a fresh session while the app is in the foreground.
            JoyWakeService.resumeIfArmed(this)
        }
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice()
            }
        }
    }

    override fun onPause() {
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val loginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ChatGPT sign-in"))
        private const val RETURN_TIMEOUT_MS = 180_000L
        private suspend fun awaitActivity() = withTimeout(RETURN_TIMEOUT_MS) { visible.filterNotNull().first() }

        private var finishingLogin = false
        private var signing = false
        private var browserUrl: Uri? = null
        private var cancelCallback: (() -> Unit)? = null
        private var signInError: String? = null
        private var message = ""
        private var denialPending = false

        internal fun skydiveDenied() {
            denialPending = true
            update("")
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
