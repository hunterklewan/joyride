package inc.`fun`.joyride.shizuku

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import inc.`fun`.joyride.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single point of contact with Shizuku. Screen capture and input are executed in a UserService
 * running as the shell user, so the app never asks for MediaProjection or Accessibility.
 */
class ShizukuBridge(private val context: Context) {
    enum class Status(val label: String) {
        NOT_INSTALLED("ยังไม่ได้ติดตั้ง Shizuku"),
        STOPPED("Shizuku ยังไม่ทำงาน"),
        PERMISSION_REQUIRED("ยังไม่ได้อนุญาตให้ Joyride ใช้ Shizuku"),
        CONNECTING("กำลังเชื่อมต่อ Shizuku…"),
        READY("Shizuku พร้อมใช้งาน"),
    }

    private val _status = MutableStateFlow(Status.STOPPED)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _permissionRevision = MutableStateFlow(0L)
    val permissionRevision: StateFlow<Long> = _permissionRevision.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val autoGrantInFlight = AtomicBoolean(false)
    private val lastAutoGrantMs = AtomicLong(0L)
    private val lastOwnGrantOkMs = AtomicLong(0L)

    private var shellService: IJoyrideShellService? = null
    private var isBinding = false
    private var listenersRegistered = false
    private var initialized = false

    private val userServiceArgs: Shizuku.UserServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, JoyrideShellUserService::class.java.name),
    )
        .daemon(false)
        .processNameSuffix("shizuku_shell")
        .tag("JoyrideShell")
        .version(BuildConfig.VERSION_CODE)
        .debuggable(BuildConfig.DEBUG)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            isBinding = false
            if (service != null && service.pingBinder()) {
                shellService = IJoyrideShellService.Stub.asInterface(service)
                _status.value = Status.READY
                autoGrantOwnPermissionsAsync()
            } else {
                shellService = null
                refreshAndAutoBind()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            isBinding = false
            refreshAndAutoBind()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshAndAutoBind()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        isBinding = false
        refreshAndAutoBind()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) refreshAndAutoBind()
    }

    fun init() {
        if (initialized) return
        initialized = true
        runCatching {
            if (!listenersRegistered) {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
                listenersRegistered = true
            }
        }.onFailure { Log.w(TAG, "register listeners failed", it) }
        refreshAndAutoBind()
    }

    fun isInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    val isReady: Boolean
        get() = _status.value == Status.READY && shellService?.asBinder()?.isBinderAlive == true

    /** Wait briefly for Shizuku's UserService to connect, retrying binding while it is in progress. */
    suspend fun awaitReady(timeoutMs: Long = 8000L): Boolean {
        if (isReady) return true
        refreshAndAutoBind()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0L)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isReady) return true
            when (_status.value) {
                Status.NOT_INSTALLED, Status.PERMISSION_REQUIRED -> return false
                Status.CONNECTING -> refreshAndAutoBind()
                Status.STOPPED -> refreshAndAutoBind()
                Status.READY -> Unit
            }
            delay(150L)
        }
        return isReady
    }

    fun refreshStatus() {
        if (!isInstalled()) {
            clearService(Status.NOT_INSTALLED)
            return
        }
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            clearService(Status.STOPPED)
            return
        }
        if (shellService?.asBinder()?.isBinderAlive == true) {
            _status.value = Status.READY
            return
        }
        shellService = null
        val granted = runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        _status.value = if (granted) Status.CONNECTING else Status.PERMISSION_REQUIRED
    }

    fun refreshAndAutoBind() {
        refreshStatus()
        if (_status.value == Status.CONNECTING && !isBinding && shellService == null) {
            bindServiceInternal()
        }
    }

    private fun clearService(status: Status) {
        shellService = null
        isBinding = false
        _status.value = status
    }

    private fun bindServiceInternal() {
        if (isBinding || _status.value != Status.CONNECTING) return
        isBinding = true
        mainScope.launch {
            try {
                Shizuku.bindUserService(userServiceArgs, serviceConnection)
            } catch (e: Throwable) {
                Log.w(TAG, "bindUserService failed", e)
                isBinding = false
                refreshStatus()
            }
        }
    }

    /**
     * Call from the UI. Returns false when there is nothing to request (not installed / Shizuku
     * stopped); true when a permission prompt was opened or an existing permission is binding.
     */
    fun requestPermission(): Boolean {
        refreshStatus()
        return when (_status.value) {
            Status.NOT_INSTALLED, Status.STOPPED -> false
            Status.READY -> true
            Status.CONNECTING -> {
                refreshAndAutoBind()
                true
            }
            Status.PERMISSION_REQUIRED -> {
                val granted = runCatching {
                    !Shizuku.isPreV11() &&
                        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                if (granted) {
                    refreshAndAutoBind()
                    true
                } else {
                    mainScope.launch {
                        runCatching { Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE) }
                            .onFailure { Log.w(TAG, "requestPermission failed", it) }
                    }
                    true
                }
            }
        }
    }

    fun openShizukuApp() {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?: Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$SHIZUKU_PACKAGE"),
            )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "open Shizuku failed", it) }
    }

    fun openAppInfo() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    suspend fun ensureOwnPermissions(): Boolean = withContext(Dispatchers.IO) {
        val micGranted = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val overlayGranted = Settings.canDrawOverlays(context)
        // Each grant runs several shell commands. Avoid repeating that on every wake when
        // the important permissions are already in place.
        if (micGranted && overlayGranted &&
            SystemClock.elapsedRealtime() - lastOwnGrantOkMs.get() < 5 * 60_000L) {
            return@withContext true
        }
        val service = activeServiceOrNull() ?: return@withContext false
        val result = runCatching {
            withTimeoutOrNull(3000) { service.grantAllOwnPermissions() }
        }.onFailure { handleRemoteFailure(it) }.getOrNull()
        val granted = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted && (result?.startsWith("OK") == true || Settings.canDrawOverlays(context))) {
            lastOwnGrantOkMs.set(SystemClock.elapsedRealtime())
        }
        granted
    }

    private fun activeServiceOrNull(): IJoyrideShellService? {
        val service = shellService
        if (service != null && service.asBinder().isBinderAlive) return service
        shellService = null
        _status.value = Status.CONNECTING
        mainScope.launch { refreshAndAutoBind() }
        return null
    }

    suspend fun captureScreenBitmap(maxWidth: Int = 0, maxHeight: Int = 0): Bitmap? = withContext(Dispatchers.IO) {
        val service = activeServiceOrNull() ?: return@withContext null
        withTimeoutOrNull(2200) {
            runCatching {
                val readFd = service.captureScreenPngPipe() ?: return@runCatching null
                val bytes = ParcelFileDescriptor.AutoCloseInputStream(readFd).use { input ->
                    val out = ByteArrayOutputStream(256 * 1024)
                    val buffer = ByteArray(65_536)
                    while (true) {
                        val count = input.read(buffer)
                        if (count <= 0) break
                        out.write(buffer, 0, count)
                    }
                    out.toByteArray()
                }
                if (bytes.size < 128) return@runCatching null
                val options = BitmapFactory.Options()
                if (maxWidth > 0 && maxHeight > 0) {
                    options.inJustDecodeBounds = true
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    var sample = 1
                    while (options.outWidth > 0 && options.outHeight > 0 &&
                        options.outWidth / (sample * 2) >= maxWidth &&
                        options.outHeight / (sample * 2) >= maxHeight) {
                        sample *= 2
                    }
                    options.inJustDecodeBounds = false
                    options.inSampleSize = sample
                    options.inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            }.onFailure { handleRemoteFailure(it) }.getOrNull()
        }
    }

    /**
     * Reads raw I420 straight from the shell capture helper into [out]. No PNG encode/decode,
     * Bitmap, or per-frame color conversion in the app process.
     */
    suspend fun captureScreenI420(width: Int, height: Int, out: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            if (width <= 0 || height <= 0 || out.size != width * height * 3 / 2) {
                return@withContext false
            }
            val service = activeServiceOrNull() ?: return@withContext false
            withTimeoutOrNull(2200) {
                runCatching {
                    val readFd = service.captureScreenI420Pipe(width, height)
                        ?: return@runCatching false
                    ParcelFileDescriptor.AutoCloseInputStream(readFd).use { input ->
                        var offset = 0
                        while (offset < out.size) {
                            val count = input.read(out, offset, out.size - offset)
                            if (count <= 0) return@runCatching false
                            offset += count
                        }
                        true
                    }
                }.onFailure { handleRemoteFailure(it) }.getOrDefault(false)
            } ?: false
        }

    suspend fun tap(x: Int, y: Int): Boolean = withContext(Dispatchers.IO) {
        val service = activeServiceOrNull() ?: return@withContext false
        withTimeoutOrNull(1800) {
            runCatching { service.injectTap(x, y) }.onFailure { handleRemoteFailure(it) }.getOrDefault(false)
        } ?: false
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
        withContext(Dispatchers.IO) {
            val service = activeServiceOrNull() ?: return@withContext false
            val timeout = (durationMs.coerceIn(80, 3000) + 1800).toLong()
            withTimeoutOrNull(timeout) {
                runCatching { service.injectSwipe(x1, y1, x2, y2, durationMs) }
                    .onFailure { handleRemoteFailure(it) }.getOrDefault(false)
            } ?: false
        }

    suspend fun injectMotionEvent(action: String, x: Int, y: Int): Boolean = withContext(Dispatchers.IO) {
        val service = activeServiceOrNull() ?: return@withContext false
        withTimeoutOrNull(1900) {
            runCatching { service.injectMotionEvent(action, x, y) }
                .onFailure { handleRemoteFailure(it) }.getOrDefault(false)
        } ?: false
    }

    suspend fun keyCombination(metaKeyCode: Int, keyCode: Int): Boolean = withContext(Dispatchers.IO) {
        val service = activeServiceOrNull() ?: return@withContext false
        withTimeoutOrNull(1800) {
            runCatching { service.injectKeyCombination(metaKeyCode, keyCode) }
                .onFailure { handleRemoteFailure(it) }.getOrDefault(false)
        } ?: false
    }

    suspend fun pasteText(text: String): Boolean {
        val copied = withContext(Dispatchers.Main) {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("joyride", text))
                true
            }.getOrDefault(false)
        }
        if (copied) {
            val pasted = keyEvent(279)
            if (pasted) return true
        }
        return injectAsciiText(text)
    }

    suspend fun keyEvent(keyCode: Int): Boolean = withContext(Dispatchers.IO) {
        val service = activeServiceOrNull() ?: return@withContext false
        withTimeoutOrNull(1700) {
            runCatching { service.injectKeyEvent(keyCode) }.onFailure { handleRemoteFailure(it) }.getOrDefault(false)
        } ?: false
    }

    suspend fun injectAsciiText(text: String): Boolean = withContext(Dispatchers.IO) {
        val service = activeServiceOrNull() ?: return@withContext false
        withTimeoutOrNull(2300) {
            runCatching { service.injectAsciiText(text) }.onFailure { handleRemoteFailure(it) }.getOrDefault(false)
        } ?: false
    }

    suspend fun launchAllApps(packageName: String): Boolean {
        if (!packageName.matches(Regex("[A-Za-z0-9._]+"))) return false
        val result = runAllowed(
            arrayOf(
                "am", "start",
                "-a", "android.intent.action.ALL_APPS",
                "-p", packageName,
            ),
            2600,
        )
        return !result.isNullOrBlank() && !result.startsWith("ERR:")
    }

    suspend fun launchPackageViaAm(packageName: String): Boolean {
        if (!packageName.matches(Regex("[A-Za-z0-9._]+"))) return false
        return !runAllowed(
            arrayOf(
                "am", "start",
                "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER",
                "-p", packageName,
            ),
            2600,
        ).isNullOrBlank()
    }

    private suspend fun runAllowed(args: Array<String>, timeoutMs: Int): String? =
        withContext(Dispatchers.IO) {
            val service = activeServiceOrNull() ?: return@withContext null
            withTimeoutOrNull(timeoutMs + 400L) {
                runCatching { service.runAllowedCommand(args, timeoutMs) }
                    .onFailure { handleRemoteFailure(it) }
                    .getOrNull()
            }
        }

    private fun autoGrantOwnPermissionsAsync() {
        val now = System.currentTimeMillis()
        if (!autoGrantInFlight.compareAndSet(false, true)) return
        if (now - lastAutoGrantMs.get() < 2500) {
            autoGrantInFlight.set(false)
            return
        }
        lastAutoGrantMs.set(now)
        scope.launch {
            try {
                val service = shellService ?: return@launch
                val result = withTimeoutOrNull(12_000) { service.grantAllOwnPermissions() }
                if (result != null && !result.startsWith("NO")) {
                    if (result.startsWith("OK")) lastOwnGrantOkMs.set(SystemClock.elapsedRealtime())
                    _permissionRevision.value = System.currentTimeMillis()
                }
            } catch (e: Throwable) {
                handleRemoteFailure(e)
            } finally {
                autoGrantInFlight.set(false)
            }
        }
    }

    private fun handleRemoteFailure(error: Throwable) {
        Log.w(TAG, "Shizuku call failed", error)
        shellService = null
        _status.value = Status.CONNECTING
        mainScope.launch { refreshAndAutoBind() }
    }

    fun close() {
        runCatching {
            if (isBinding || shellService != null) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        }
        shellService = null
        isBinding = false
        scope.cancel()
        mainScope.cancel()
    }

    companion object {
        private const val TAG = "ShizukuBridge"
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        const val SHIZUKU_PERMISSION_REQUEST_CODE = 3107

        @Volatile
        private var shared: ShizukuBridge? = null

        /** App-wide bridge so the Activity and foreground service share one Shizuku binding. */
        fun get(context: Context): ShizukuBridge {
            val appContext = context.applicationContext
            return shared ?: synchronized(this) {
                shared ?: ShizukuBridge(appContext).also { shared = it }
            }
        }
    }
}
