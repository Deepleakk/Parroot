package my.parroot.tool

import android.Manifest
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import my.parroot.tool.abi.AbiCatalog
import my.parroot.tool.proot.PreinstallManager
import my.parroot.tool.proot.ProotRunner
import my.parroot.tool.proot.TerminalSession
import my.parroot.tool.service.ParrootService
import my.parroot.tool.ui.AppPrefs
import my.parroot.tool.ui.ParrootPalette
import my.parroot.tool.xdis.RfbClient
import my.parroot.tool.xdis.XdisView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Entry point and main UI.
 *
 * Three screens share this activity, each a child of the root FrameLayout:
 *
 *  1. screenPermission - shown until storage access is granted; refusing
 *     closes the app (the rootfs and proot bind-mounts are unusable without).
 *  2. screenInstall    - shown when the Parrot rootfs is not installed yet:
 *     install button, progress, live log.
 *  3. screenTerminal   - the real thing: xterm.js in a WebView wired to a PTY
 *     inside the guest (TerminalSession), filling the screen above two
 *     borderless extra-key rows at the bottom.
 *
 * Long-pressing terminal text opens Android's floating ActionMode (copy,
 * paste, session, more...). Session shows the running sessions panel with a
 * New session row and tap-to-switch; more... opens the options bottom sheet
 * with keep-screen-on, layout toggles, font size, clear/restart,
 * diagnostics, reinstall and about.
 */
class MainActivity : AppCompatActivity() {

    // ------------------------------------------------------------- screens
    private lateinit var screenPermission: View
    private lateinit var screenInstall: View
    private lateinit var screenTerminal: View
    private lateinit var tvPermissionInfo: TextView
    private lateinit var btnGrantAccess: Button

    // ------------------------------------------------------------- install
    private lateinit var tvInstallSubtitle: TextView
    private lateinit var tvInstallInfo: TextView
    private lateinit var btnInstall: Button
    private lateinit var installProgress: ProgressBar
    private lateinit var installLogScroll: ScrollView
    private lateinit var tvInstallLog: TextView

    // ------------------------------------------------------------ terminal
    private lateinit var terminalView: WebView
    private lateinit var extraKeysDivider: View
    private lateinit var extraKeysTopRow: LinearLayout
    private lateinit var extraKeysRow: LinearLayout

    private lateinit var screenSettings: View
    private lateinit var settingsContent: LinearLayout
    private lateinit var settingsScroll: ScrollView

    private lateinit var sessionDrawer: View
    private lateinit var drawerScrim: View
    private lateinit var drawerPanel: LinearLayout
    private lateinit var drawerSessionList: LinearLayout
    private lateinit var btnAddSession: TextView
    private lateinit var btnXdis: TextView

    // ---------------------------------------------------------------- XDis
    private lateinit var xdisScreen: View
    private lateinit var xdisView: XdisView
    private lateinit var xdisStatusPanel: View
    private lateinit var xdisStatusTitle: TextView
    private lateinit var xdisStatusSubtitle: TextView
    private lateinit var xdisStatusLog: TextView
    private lateinit var xdisStatusScroll: ScrollView
    private var xdisJob: Job? = null
    private var xdisClient: RfbClient? = null
    private var xdisConnected = false
    private val xdisLog = StringBuilder()

    // Framework floating ActionMode shown on long-press over the terminal.
    // selectionRect is the selected area in WebView pixels; the floating bar
    // anchors to it instead of the whole WebView so it stays inside the
    // terminal rather than dropping over the extra keys.
    private var selectionActionMode: ActionMode? = null
    private var selectionRect = Rect()

    // ----------------------------------------------------------- managers
    private lateinit var prefs: AppPrefs
    private lateinit var preinstallManager: PreinstallManager
    private lateinit var prootRunner: ProotRunner

    // -------------------------------------------------------------- state
    private var activeJob: Job? = null
    private var appReady = false
    private var installRunning = false
    private var awaitingSettings = false
    private var awaitingBatterySettings = false
    private var sessionServiceStarted = false

    private var webLoaded = false
    private var webInited = false
    private var webReady = false
    private var lastCols = 80
    private var lastRows = 24

    private var ctrlLatch = false
    private var altLatch = false
    private var shiftLatch = false
    private var ctrlKeyView: TextView? = null
    private var altKeyView: TextView? = null
    private var shiftKeyView: TextView? = null

    private var settingsOpen = false
    private var drawerOpen = false
    private var fontJob: Job? = null

    // Long-press selection and pinch-to-zoom state.
    private var selectedText = ""
    private var pinching = false
    private var pinchBaseDistance = 0f
    private var pinchBaseFont = 0f

    private val logBuffer = StringBuilder()

    private val stopHandler: () -> Unit = {
        runOnUiThread {
            if (!isDestroyed) {
                TerminalSession.stopAll()
                leaveXdisView()
                clearLatches()
                finishSelectionActionMode()
                sessionServiceStarted = false
                jsWrite("\r\n\u001b[38;5;244m[session stopped]\u001b[0m\r\n")
            }
        }
    }

    private val activeReplacedHandler: (TerminalSession) -> Unit = { replacement ->
        val leavingXdis = ::xdisScreen.isInitialized &&
            xdisScreen.visibility == View.VISIBLE
        finishSelectionActionMode()
        clearLatches()
        resetTerminalThen {
            if (!isDestroyed) {
                attachActiveSession()
                appendLog("[OK] Switched to session ${replacement.number}")
                if (leavingXdis && !replacement.isXdis) {
                    Toast.makeText(
                        this@MainActivity,
                        "XDis stopped. Check Diagnostics log.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private val sessionListener = object : TerminalSession.Listener {
        override fun onOutput(base64: String) {
            if (TerminalSession.activeSession()?.isXdis == true) {
                try {
                    val text = String(Base64.decode(base64, Base64.DEFAULT), Charsets.UTF_8)
                    appendXdisLog(text)
                } catch (e: Exception) {
                    // Ignore malformed chunks; the VNC view still reconnects.
                }
            }
            if (webReady && !isDestroyed) {
                terminalView.evaluateJavascript("Parroot.write('$base64')", null)
            }
        }

        override fun onExit(exitCode: Int) {
            if (xdisScreen.visibility == View.VISIBLE) {
                // XDis ended (for example package installation failed). Do not
                // close the app; return to a fresh terminal instead.
                appendLog("[XDis] Process ended (exit code $exitCode); returning to terminal.")
                Toast.makeText(
                    this@MainActivity,
                    "XDis stopped (exit code $exitCode). Check Diagnostics log.",
                    Toast.LENGTH_LONG
                ).show()
                leaveXdisView()
                finishSelectionActionMode()
                clearLatches()
                sessionServiceStarted = false
                resetTerminalThen {
                    if (!isDestroyed) startSession(lastCols, lastRows)
                }
                return
            }
            // The shell exited (typed `exit` or the last session died): close
            // the app right away instead of showing a dead terminal.
            appendLog("[OK] Session ended (exit code $exitCode); closing app.")
            sessionServiceStarted = false
            ParrootService.stop(this@MainActivity)
            finishSelectionActionMode()
            finish()
        }

        override fun onError(message: String) {
            appendLog("[ERR] $message")
            jsWrite("\r\n\u001b[38;5;203m[ERR] $message\u001b[0m\r\n")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = AppPrefs(this)
        preinstallManager = PreinstallManager(this)
        prootRunner = ProotRunner(this)
        TerminalSession.init(this)

        // Notification Stop and active-session replacement come from outside
        // the activity's touch flow; both update the UI through these hooks.
        TerminalSession.externalStopHandler = stopHandler
        TerminalSession.activeReplacedHandler = activeReplacedHandler

        bindViews()
        setupTerminalWebView()
        setupTerminalTouch()
        setupExtraKeys()
        setupSettings()
        setupDrawer()
        setupXdis()
        applyPaletteTheme()

        if (hasStorageAccess()) {
            enterApp()
        } else {
            showPermissionScreen()
        }
    }

    private fun bindViews() {
        screenPermission = findViewById(R.id.screenPermission)
        screenInstall = findViewById(R.id.screenInstall)
        screenTerminal = findViewById(R.id.screenTerminal)
        tvPermissionInfo = findViewById(R.id.tvPermissionInfo)
        btnGrantAccess = findViewById(R.id.btnGrantAccess)

        tvInstallSubtitle = findViewById(R.id.tvInstallSubtitle)
        tvInstallInfo = findViewById(R.id.tvInstallInfo)
        btnInstall = findViewById(R.id.btnInstall)
        installProgress = findViewById(R.id.installProgress)
        installLogScroll = findViewById(R.id.installLogScroll)
        tvInstallLog = findViewById(R.id.tvInstallLog)

        terminalView = findViewById(R.id.terminalView)
        extraKeysDivider = findViewById(R.id.extraKeysDivider)
        extraKeysTopRow = findViewById(R.id.extraKeysTopRow)
        extraKeysRow = findViewById(R.id.extraKeysRow)

        screenSettings = findViewById(R.id.screenSettings)
        settingsContent = findViewById(R.id.settingsContent)
        settingsScroll = findViewById(R.id.settingsScroll)

        sessionDrawer = findViewById(R.id.sessionDrawer)
        drawerScrim = findViewById(R.id.drawerScrim)
        drawerPanel = findViewById(R.id.drawerPanel)
        drawerSessionList = findViewById(R.id.drawerSessionList)
        btnAddSession = findViewById(R.id.btnAddSession)
        btnXdis = findViewById(R.id.btnXdis)

        xdisScreen = findViewById(R.id.xdisScreen)
        xdisView = findViewById(R.id.xdisView)
        xdisStatusPanel = findViewById(R.id.xdisStatusPanel)
        xdisStatusTitle = findViewById(R.id.xdisStatusTitle)
        xdisStatusSubtitle = findViewById(R.id.xdisStatusSubtitle)
        xdisStatusLog = findViewById(R.id.xdisStatusLog)
        xdisStatusScroll = findViewById(R.id.xdisStatusScroll)
    }

    // ------------------------------------------------------------ permissions

    /** True when the app may read/write shared storage and bind /sdcard. */
    private fun hasStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun showPermissionScreen() {
        screenPermission.visibility = View.VISIBLE
        screenInstall.visibility = View.GONE
        screenTerminal.visibility = View.GONE
        btnGrantAccess.setOnClickListener { requestStorageAccess() }
        appendLog("[PERM] Storage access is required.")
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val appUri = Uri.parse("package:$packageName")
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, appUri)
            awaitingSettings = true
            try {
                startActivityForResult(intent, REQUEST_ALL_FILES)
            } catch (e: ActivityNotFoundException) {
                awaitingSettings = true
                startActivityForResult(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                    REQUEST_ALL_FILES
                )
            }
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                ),
                REQUEST_STORAGE
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_STORAGE -> if (hasStorageAccess()) {
                enterApp()
            } else {
                exitApp("Storage permission denied.")
            }
            // Non-fatal: without it the session notification is invisible on
            // Android 13+, but the service still runs and the wakelock works.
            REQUEST_NOTIFICATIONS -> {
                val granted = grantResults.isNotEmpty() &&
                    grantResults[0] == PackageManager.PERMISSION_GRANTED
                appendLog(
                    if (granted) "[OK] Notification permission granted."
                    else "[!] Notification permission denied - the notification will not show."
                )
                requestBatteryExemption()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Returning from the system "All files access" screen.
        if (awaitingSettings) {
            awaitingSettings = false
            if (hasStorageAccess()) {
                enterApp()
            } else {
                exitApp("'All files access' was not granted.")
            }
        }
        // Returning from the battery-optimisation exemption screen.
        if (awaitingBatterySettings) {
            awaitingBatterySettings = false
            logBatteryState()
            startSessionService()
        }
        // The system "Remove animations" toggle can change while we are
        // paused; keep the terminal cursor blink in sync with it.
        if (webReady && isFinishing.not() && !isDestroyed) {
            terminalView.evaluateJavascript(
                "Parroot.setCursorBlink(${if (animationsEnabled()) "true" else "false"})",
                null
            )
        }
    }

    private fun enterApp() {
        if (appReady) return
        appReady = true

        val abi = AbiCatalog.detected()
        appendLog("[OK] Storage permission granted.")
        appendLog("Version: ${versionLabel()}")
        appendLog("Device ABI: $abi")
        appendLog("Rootfs installed: ${preinstallManager.isInstalled()}")

        val installed = preinstallManager.isInstalled()
        if (installed) {
            showTerminalScreen()
        } else {
            showInstallScreen()
        }

        // Second gate: notification permission (Android 13+) and the
        // battery-optimisation exemption. Refusing either does not close the
        // app - it only weakens background survival.
        requestNotificationPermission()
    }

    private fun exitApp(reason: String) {
        appendLog("[ERR] $reason")
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        screenTerminal.visibility = View.GONE
        screenInstall.visibility = View.GONE
        screenPermission.visibility = View.VISIBLE
        tvPermissionInfo.text =
            "Storage access is required to run Parroot.\n\n$reason"
        finish()
    }

    /** The branded version, e.g. `i-love-parrot-v1.4`. */
    private fun versionLabel(): String = "i-love-parrot-v${pkgVersionName()}"

    private fun pkgVersionName(): String {
        return try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }
    }

    // ------------------------------------- notification + battery exemption

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            appendLog("[PERM] Requesting notification permission (keeps the session alive).")
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
        } else {
            appendLog("[OK] Notification permission already granted.")
            requestBatteryExemption()
        }
    }

    /**
     * Doze and App Standby suspend the process when the screen is off, which
     * kills the session no matter how alive the service claims to be.
     */
    private fun requestBatteryExemption() {
        if (isIgnoringBatteryOptimizations()) {
            logBatteryState()
            startSessionService()
            return
        }

        appendLog("[PERM] Doze can suspend the session while the screen is off.")

        AlertDialog.Builder(this)
            .setTitle(R.string.battery_title)
            .setMessage(R.string.battery_message)
            .setPositiveButton(R.string.battery_allow) { _, _ -> openBatterySettings() }
            .setNegativeButton(R.string.battery_skip) { _, _ ->
                appendLog("[!] Battery exemption skipped - the session may die while the screen is off.")
                startSessionService()
            }
            .setCancelable(false)
            .show()
            .also { themeDialog(it) }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun logBatteryState() {
        if (isIgnoringBatteryOptimizations()) {
            appendLog("[OK] Battery exemption active - the session is safe with the screen off.")
        } else {
            appendLog("[!] Battery exemption is NOT active.")
        }
    }

    private fun openBatterySettings() {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        awaitingBatterySettings = true
        try {
            startActivityForResult(direct, REQUEST_BATTERY)
        } catch (e: ActivityNotFoundException) {
            awaitingBatterySettings = true
            try {
                startActivityForResult(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    REQUEST_BATTERY
                )
            } catch (e2: ActivityNotFoundException) {
                awaitingBatterySettings = false
                appendLog("[!] Battery settings screen is not available on this device.")
                startSessionService()
            }
        }
    }

    /** Starts the foreground service that keeps the session alive. Idempotent. */
    private fun startSessionService() {
        if (sessionServiceStarted) return
        sessionServiceStarted = true
        ParrootService.start(this)
        appendLog("[OK] Foreground service running (wakelock released).")
    }

    // ------------------------------------------------------------- install

    private fun showInstallScreen() {
        TerminalSession.stopAll()
        ParrootService.stop(this)
        sessionServiceStarted = false
        finishSelectionActionMode()
        screenPermission.visibility = View.GONE
        screenTerminal.visibility = View.GONE
        screenInstall.visibility = View.VISIBLE

        val abi = AbiCatalog.detected()
        tvInstallSubtitle.text = "Parrot Security 7.3 · $abi"
        if (!installRunning) {
            tvInstallInfo.text =
                "The rootfs is not installed yet.\n" +
                    "Download Parrot Security (~70 MB) and unpack it to app storage (~420 MB free)."
            installProgress.visibility = View.GONE
            installLogScroll.visibility = View.GONE
        }
        btnInstall.isEnabled = !installRunning
        btnInstall.setOnClickListener { startInstall() }
    }

    private fun startInstall() {
        if (installRunning || activeJob?.isActive == true) return

        val abi = AbiCatalog.detected()
        if (abi == AbiCatalog.UNKNOWN) {
            appendLog("[ERR] Unsupported device architecture: " + Build.SUPPORTED_ABIS.joinToString(", "))
            tvInstallInfo.text = "Unsupported device architecture."
            return
        }
        val source = AbiCatalog.rootfs(abi)
        if (source == null) {
            appendLog("[ERR] No rootfs URL for ABI $abi.")
            return
        }

        installRunning = true
        btnInstall.isEnabled = false
        installProgress.visibility = View.VISIBLE
        installProgress.isIndeterminate = true
        installLogScroll.visibility = View.VISIBLE
        tvInstallLog.text = ""

        appendLog("Starting preinstall for ABI: $abi (${source.label})")
        appendLog("URL: ${source.url}")

        activeJob = lifecycleScope.launch {
            val result = preinstallManager.installRootfs(abi) { progress ->
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    val pct = progress.percent?.let { " ($it%)" } ?: ""
                    val line = progress.stage + pct
                    tvInstallLog.append(line + "\n")
                    installLogScroll.post { installLogScroll.fullScroll(View.FOCUS_DOWN) }
                    appendLog(line)
                    val percent = progress.percent
                    if (percent != null) {
                        installProgress.isIndeterminate = false
                        installProgress.progress = percent
                    } else {
                        installProgress.isIndeterminate = true
                    }
                }
            }

            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                installRunning = false
                btnInstall.isEnabled = true
                installProgress.visibility = View.GONE
                when (result) {
                    is PreinstallManager.StepResult.Success -> {
                        appendLog("[OK] Rootfs ready at: ${result.rootfsDir.absolutePath}")
                        startSessionService()
                        showTerminalScreen()
                    }
                    is PreinstallManager.StepResult.Error -> {
                        appendLog("[ERR] ${result.message}")
                        tvInstallLog.append("[ERR] ${result.message}\n")
                        tvInstallInfo.text =
                            "Install failed: ${result.message}\n\nCheck your connection and free storage, then try again."
                    }
                    else -> Unit
                }
            }
        }
    }

    // ------------------------------------------------------------- terminal

    private fun showTerminalScreen() {
        if (!preinstallManager.isInstalled()) {
            showInstallScreen()
            return
        }
        screenPermission.visibility = View.GONE
        screenInstall.visibility = View.GONE
        screenTerminal.visibility = View.VISIBLE
        applyPrefsToUi()
        applyWindowFlags()

        if (!webLoaded) {
            webLoaded = true
            terminalView.loadUrl("file:///android_asset/terminal/index.html")
        } else if (webReady) {
            if (TerminalSession.activeSession() == null) {
                resetTerminalThen { if (!isDestroyed) startSession(lastCols, lastRows) }
            } else {
                attachActiveSession()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupTerminalWebView() {
        terminalView.setBackgroundColor(prefs.currentPalette().bg)
        terminalView.settings.javaScriptEnabled = true
        terminalView.settings.allowFileAccess = true
        terminalView.settings.domStorageEnabled = false
        terminalView.settings.textZoom = 100
        // Page zoom is replaced by pinch-to-font-size in setupTerminalTouch().
        terminalView.settings.setSupportZoom(false)
        terminalView.settings.builtInZoomControls = false
        terminalView.settings.displayZoomControls = false
        terminalView.settings.useWideViewPort = false
        terminalView.settings.loadWithOverviewMode = false
        terminalView.isFocusable = true
        terminalView.isFocusableInTouchMode = true
        // Text selection is driven by xterm.js; suppress the WebView's own
        // long-press action mode so only the native context bar appears.
        terminalView.isLongClickable = false
        terminalView.setOnLongClickListener { true }
        terminalView.addJavascriptInterface(TerminalBridge(), "AndroidBridge")
        terminalView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!webInited && !isDestroyed) {
                    webInited = true
                    val paletteJson = prefs.currentPalette().toJson().toString()
                    view?.evaluateJavascript(
                        "Parroot.init({fontSize:${prefs.fontSize}, palette:$paletteJson})",
                        null
                    )
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTerminalTouch() {
        // Single short tap: hide the context bar and show the keyboard.
        // Long-press: handled by xterm.js, which selects the word and calls
        //   AndroidBridge.onLongPress() to open the native context bar.
        // Two-finger pinch: changes the terminal font size (not page zoom).
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var moved = false

        fun pointerDistance(ev: MotionEvent): Float {
            if (ev.pointerCount < 2) return 0f
            val dx = (ev.getX(0) - ev.getX(1)).toDouble()
            val dy = (ev.getY(0) - ev.getY(1)).toDouble()
            return Math.hypot(dx, dy).toFloat()
        }

        terminalView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()
                    moved = false
                    pinching = false
                    false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount >= 2) {
                        pinching = true
                        moved = true
                        pinchBaseDistance = pointerDistance(event).coerceAtLeast(1f)
                        pinchBaseFont = prefs.fontSize.toFloat()
                        if (webReady) {
                            terminalView.evaluateJavascript("Parroot.cancelLongPress()", null)
                        }
                        finishSelectionActionMode()
                    }
                    pinching
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pinching) {
                        val dist = pointerDistance(event)
                        if (dist > 0f && pinchBaseDistance > 0f) {
                            val target = (pinchBaseFont * (dist / pinchBaseDistance))
                                .roundToInt()
                                .coerceIn(AppPrefs.MIN_FONT_SIZE, AppPrefs.MAX_FONT_SIZE)
                            if (target != prefs.fontSize) {
                                prefs.fontSize = target
                                if (webReady) {
                                    terminalView.evaluateJavascript("Parroot.setFontSize($target)", null)
                                }
                            }
                        }
                        true
                    } else {
                        if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) {
                            moved = true
                        }
                        false
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (pinching) {
                        // Keep ignoring the remaining finger until the whole
                        // gesture ends; otherwise releasing it looks like a tap.
                        moved = true
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (pinching) {
                        pinching = false
                        moved = true
                        true
                    } else {
                        if (!moved && System.currentTimeMillis() - downTime < 350) {
                            if (selectionActionMode != null) finishSelectionActionMode()
                            showKeyboard()
                        }
                        false
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    pinching = false
                    moved = true
                    false
                }
                else -> false
            }
        }
    }

    /** Bridge exposed to xterm.js as `AndroidBridge`. */
    inner class TerminalBridge {
        @JavascriptInterface
        fun input(data: String) {
            runOnUiThread { onTermInput(data) }
        }

        @JavascriptInterface
        fun ready(cols: Int, rows: Int) {
            runOnUiThread { onTermReady(cols, rows) }
        }

        @JavascriptInterface
        fun resize(cols: Int, rows: Int) {
            runOnUiThread { onTermResize(cols, rows) }
        }

        @JavascriptInterface
        fun animationsEnabled(): Boolean {
            return this@MainActivity.animationsEnabled()
        }

        @JavascriptInterface
        fun onLongPress(
            x: Int,
            y: Int,
            text: String,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int
        ) {
            runOnUiThread {
                updateSelectionRect(left, top, right, bottom)
                showSelectionActionMode(text)
            }
        }

        @JavascriptInterface
        fun onSelectionChanged(
            text: String,
            active: Boolean,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int
        ) {
            runOnUiThread {
                if (active) {
                    selectedText = text
                    updateSelectionRect(left, top, right, bottom)
                    val mode = selectionActionMode
                    if (mode != null) {
                        mode.invalidate()
                        invalidateSelectionBar(mode)
                    }
                } else {
                    selectedText = ""
                    selectionRect.setEmpty()
                    if (selectionActionMode != null) {
                        finishSelectionActionMode()
                    }
                }
            }
        }

        @JavascriptInterface
        fun haptic() {
            runOnUiThread {
                terminalView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }
    }

    private fun animationsEnabled(): Boolean {
        return Settings.Global.getFloat(
            contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) != 0f
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun updateSelectionRect(left: Int, top: Int, right: Int, bottom: Int) {
        if (right > left && bottom > top) {
            // app.js already expands only the side where the anchor-row handle
            // sits, so convert CSS px to view px without adding more padding.
            val density = resources.displayMetrics.density
            selectionRect.set(
                (left * density).roundToInt(),
                (top * density).roundToInt(),
                (right * density).roundToInt(),
                (bottom * density).roundToInt()
            )
        } else {
            selectionRect.setEmpty()
        }
    }

    private fun populateSelectionMenu(menu: Menu): Boolean {
        val copy = menu.add(Menu.NONE, MENU_COPY, 0, "Copy")
        copy.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        val paste = menu.add(Menu.NONE, MENU_PASTE, 1, "Paste")
        paste.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        val session = menu.add(Menu.NONE, MENU_SESSION, 2, "Session")
        session.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        val more = menu.add(Menu.NONE, MENU_MORE, 3, "More...")
        more.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    private fun handleSelectionAction(item: MenuItem): Boolean {
        return when (item.itemId) {
            MENU_COPY -> {
                copySelection()
                true
            }
            MENU_PASTE -> {
                finishSelectionActionMode()
                pasteFromClipboard()
                true
            }
            MENU_SESSION -> {
                finishSelectionActionMode()
                openDrawer()
                true
            }
            MENU_MORE -> {
                finishSelectionActionMode()
                showMenu()
                true
            }
            else -> false
        }
    }

    private fun onSelectionModeDestroyed(mode: ActionMode) {
        if (selectionActionMode === mode) selectionActionMode = null
        clearTerminalSelection()
    }

    @TargetApi(Build.VERSION_CODES.M)
    private fun createFloatingSelectionCallback(): ActionMode.Callback {
        return object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean =
                populateSelectionMenu(menu)

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean =
                handleSelectionAction(item)

            override fun onDestroyActionMode(mode: ActionMode) =
                onSelectionModeDestroyed(mode)

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                if (selectionRect.isEmpty) {
                    outRect.set(0, 0, view.width, view.height)
                } else {
                    outRect.set(selectionRect)
                    if (!outRect.intersect(0, 0, view.width, view.height)) {
                        outRect.set(0, 0, view.width, view.height)
                    }
                }
            }
        }
    }

    private fun createSelectionCallback(): ActionMode.Callback {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return createFloatingSelectionCallback()
        }
        return object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean =
                populateSelectionMenu(menu)

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean =
                handleSelectionAction(item)

            override fun onDestroyActionMode(mode: ActionMode) =
                onSelectionModeDestroyed(mode)
        }
    }

    private fun invalidateSelectionBar(mode: ActionMode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            mode.invalidateContentRect()
        }
    }

    private fun showSelectionActionMode(text: String) {
        selectedText = text
        val existing = selectionActionMode
        if (existing != null) {
            existing.invalidate()
            invalidateSelectionBar(existing)
            return
        }
        val callback = createSelectionCallback()
        selectionActionMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            terminalView.startActionMode(callback, ActionMode.TYPE_FLOATING)
        } else {
            terminalView.startActionMode(callback)
        }
    }

    private fun finishSelectionActionMode() {
        val mode = selectionActionMode
        if (mode != null) {
            mode.finish()
        } else {
            clearTerminalSelection()
        }
    }

    private fun clearTerminalSelection() {
        selectedText = ""
        selectionRect.setEmpty()
        if (webReady && !isDestroyed) {
            terminalView.evaluateJavascript("Parroot.clearSelection()", null)
        }
    }

    private fun copySelection() {
        val text = selectedText
        if (text.isEmpty()) {
            Toast.makeText(this, "Nothing selected", Toast.LENGTH_SHORT).show()
        } else {
            onTermCopy(text)
        }
        finishSelectionActionMode()
    }

    private fun onTermCopy(text: String) {
        if (text.isEmpty()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Parroot terminal", text))
        val preview = text.replace("\n", " ").trim().let {
            if (it.length > 40) it.take(40) + "…" else it
        }
        Toast.makeText(this, "Copied: $preview", Toast.LENGTH_SHORT).show()
        appendLog("[COPY] ${text.take(200)}")
    }

    private fun onTermReady(cols: Int, rows: Int) {
        lastCols = cols
        lastRows = rows
        webReady = true
        applyPaletteToWeb()
        applyTerminalFont()
        appendLog("[TERM] xterm ready (${cols}x${rows})")
        if (!preinstallManager.isInstalled() ||
            screenTerminal.visibility != View.VISIBLE
        ) {
            return
        }
        if (TerminalSession.activeSession() != null) {
            // Activity was recreated while the shell was alive: replay the
            // retained output instead of starting a brand new session.
            attachActiveSession()
        } else {
            startSession(cols, rows)
        }
    }

    private fun attachActiveSession() {
        val session = TerminalSession.activeSession() ?: return
        if (session.isXdis) {
            enterXdisView(session)
            return
        }
        leaveXdisView()
        if (session.attach(sessionListener)) {
            session.resize(preinstallManager.rootfsDir, lastCols, lastRows)
            appendLog("[OK] Reattached to session ${session.number} (${lastCols}x${lastRows})")
        }
    }

    private fun onTermResize(cols: Int, rows: Int) {
        lastCols = cols
        lastRows = rows
        TerminalSession.resizeActive(preinstallManager.rootfsDir, cols, rows)
    }

    private fun startSession(cols: Int, rows: Int) {
        if (!preinstallManager.isInstalled()) return
        leaveXdisView()
        lastCols = cols
        lastRows = rows
        startSessionService()
        val session = TerminalSession.startNew(
            preinstallManager.rootfsDir,
            cols,
            rows,
            sessionListener
        )
        if (session != null) {
            appendLog("[OK] Terminal session ${session.number} started (${cols}x${rows})")
        }
    }

    private fun resetTerminalThen(action: () -> Unit) {
        if (webReady && !isDestroyed) {
            terminalView.evaluateJavascript("Parroot.reset()") { _ ->
                if (!isDestroyed) action()
            }
        } else {
            action()
        }
    }

    private fun newSession() {
        if (!preinstallManager.isInstalled()) {
            showInstallScreen()
            return
        }
        finishSelectionActionMode()
        clearLatches()
        // Stop the old shell's output from landing in the cleared terminal.
        TerminalSession.detach(sessionListener)
        resetTerminalThen {
            if (!isDestroyed) startSession(lastCols, lastRows)
        }
    }

    private fun switchToSession(number: Int) {
        if (!preinstallManager.isInstalled()) return
        val target = TerminalSession.findSession(number) ?: return
        finishSelectionActionMode()
        clearLatches()
        if (target.isXdis) clearXdisLog()
        TerminalSession.detach(sessionListener)
        resetTerminalThen {
            if (isDestroyed) return@resetTerminalThen
            val switched = TerminalSession.switchTo(target, sessionListener)
            if (switched != null) {
                if (switched.isXdis) {
                    enterXdisView(switched)
                } else {
                    leaveXdisView()
                    switched.resize(preinstallManager.rootfsDir, lastCols, lastRows)
                }
                appendLog("[OK] Switched to session ${switched.number} (${lastCols}x${lastRows})")
            } else {
                appendLog("[!] Session $number is no longer running.")
                attachActiveSession()
            }
        }
    }

    private fun restartSession() {
        if (!preinstallManager.isInstalled()) {
            showInstallScreen()
            return
        }
        finishSelectionActionMode()
        clearLatches()
        val wasXdis = TerminalSession.activeSession()?.isXdis == true
        if (wasXdis) leaveXdisView()
        // If the sessions were stopped from the notification, the service is
        // gone too; bring it back with the fresh session.
        startSessionService()
        TerminalSession.detach(sessionListener)
        resetTerminalThen {
            if (isDestroyed) return@resetTerminalThen
            val session = TerminalSession.restartActive(
                preinstallManager.rootfsDir,
                lastCols,
                lastRows,
                sessionListener
            )
            if (session != null) {
                if (session.isXdis) enterXdisView(session) else leaveXdisView()
                appendLog("[OK] ${if (session.isXdis) "XDis" else "Terminal"} session ${session.number} restarted (${lastCols}x${lastRows})")
            } else {
                leaveXdisView()
            }
        }
    }

    // ------------------------------------------------------------------ XDis

    private fun setupXdis() {
        xdisView.onPointer = { mask, x, y -> xdisClient?.sendPointer(mask, x, y) }
        xdisView.onKeySym = { keysym, down -> xdisClient?.sendKey(keysym, down) }
        xdisView.onRequestKeyboard = { requestXdisKeyboard() }
    }

    private fun requestXdisKeyboard() {
        if (prefs.hideSoftKeyboardWithHardware && isHardwareKeyboardConnected()) return
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(xdisView, InputMethodManager.SHOW_IMPLICIT)
    }

    /** XDis button in the drawer: open the X display, creating its session once. */
    private fun openXdis() {
        if (!preinstallManager.isInstalled()) {
            showInstallScreen()
            return
        }
        finishSelectionActionMode()
        clearLatches()
        val existing = TerminalSession.findXdisSession()
        if (existing != null) {
            if (TerminalSession.activeSession() === existing) {
                enterXdisView(existing)
            } else {
                switchToSession(existing.number)
            }
            return
        }
        TerminalSession.detach(sessionListener)
        resetTerminalThen {
            if (!isDestroyed) startXdisSession()
        }
    }

    private fun startXdisSession() {
        if (!preinstallManager.isInstalled()) return
        startSessionService()
        clearXdisLog()
        xdisStatusTitle.text = "Starting XDis"
        xdisStatusSubtitle.text = XDIS_START_SUBTITLE
        xdisStatusPanel.visibility = View.VISIBLE
        val session = TerminalSession.startNew(
            preinstallManager.rootfsDir,
            lastCols,
            lastRows,
            sessionListener,
            xdis = true
        )
        if (session != null) {
            session.rename("Session ${session.number} (XDis)")
            appendLog("[OK] XDis session ${session.number} started")
            enterXdisView(session)
        } else {
            appendLog("[ERR] XDis failed to start")
            leaveXdisView()
        }
    }

    private fun enterXdisView(session: TerminalSession) {
        if (!session.isXdis || !session.isRunning) {
            leaveXdisView()
            return
        }
        finishSelectionActionMode()
        clearLatches()
        if (xdisScreen.visibility != View.VISIBLE) {
            xdisConnected = false
            xdisStatusPanel.visibility = View.VISIBLE
            xdisStatusTitle.text =
                if (xdisLog.isEmpty()) "Starting XDis" else "Waiting for XDis"
            xdisStatusSubtitle.text =
                if (xdisLog.isEmpty()) XDIS_START_SUBTITLE
                else "Waiting for the X server inside Parrot."
            xdisScreen.visibility = View.VISIBLE
        }
        xdisView.scaleMode = prefs.xdisScale
        xdisView.setBackdropColor(prefs.currentPalette().bg)
        if (!session.hasListener(sessionListener)) {
            clearXdisLog()
            session.attach(sessionListener)
        }
        startXdisViewer()
    }

    private fun leaveXdisView() {
        stopXdisViewer()
        if (::xdisView.isInitialized) xdisView.clearFrame()
        if (::xdisScreen.isInitialized && xdisScreen.visibility != View.GONE) {
            xdisScreen.visibility = View.GONE
        }
    }

    private fun startXdisViewer() {
        stopXdisViewer()
        if (xdisScreen.visibility != View.VISIBLE) return
        val listener = object : RfbClient.Listener {
            override fun onConnected(bitmap: Bitmap, width: Int, height: Int) {
                runOnUiThread {
                    if (isDestroyed || xdisScreen.visibility != View.VISIBLE) return@runOnUiThread
                    xdisView.scaleMode = prefs.xdisScale
                    xdisView.setFrameBitmap(bitmap)
                    xdisConnected = true
                    xdisStatusPanel.visibility = View.GONE
                    xdisView.requestFocus()
                }
            }

            override fun onFrame(bitmap: Bitmap) {
                xdisView.notifyFrame()
            }

            override fun onDisconnected(message: String?) {
                runOnUiThread {
                    if (isDestroyed || xdisScreen.visibility != View.VISIBLE) return@runOnUiThread
                    if (!xdisConnected) {
                        if (xdisStatusPanel.visibility != View.VISIBLE) return@runOnUiThread
                        xdisStatusTitle.text = "Waiting for XDis"
                        xdisStatusSubtitle.text = "Waiting for the X server inside Parrot."
                        return@runOnUiThread
                    }
                    xdisConnected = false
                    xdisStatusPanel.visibility = View.VISIBLE
                    xdisStatusTitle.text = "Waiting for XDis"
                    xdisStatusSubtitle.text = "The X display is reconnecting."
                    appendLog("[XDis] Display connection lost" + (message?.let { ": $it" } ?: ""))
                }
            }
        }
        xdisJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                val client = RfbClient(XDIS_HOST, XDIS_VNC_PORT, listener)
                xdisClient = client
                client.run()
                if (xdisClient === client) xdisClient = null
                if (!isActive) break
                delay(XDIS_RECONNECT_MS)
            }
        }
    }

    private fun stopXdisViewer() {
        xdisClient?.stop()
        xdisClient = null
        xdisJob?.cancel()
        xdisJob = null
        xdisConnected = false
    }

    private fun clearXdisLog() {
        xdisLog.setLength(0)
        if (::xdisStatusLog.isInitialized) xdisStatusLog.text = ""
    }

    private fun appendXdisLog(text: String) {
        val clean = text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(ANSI_ESCAPE_REGEX, "")
        if (clean.isEmpty()) return
        xdisLog.append(clean)
        if (xdisLog.length > XDIS_LOG_MAX) {
            xdisLog.delete(0, xdisLog.length - XDIS_LOG_MAX)
        }
        if (!::xdisStatusLog.isInitialized) return
        xdisStatusLog.text = xdisLog.toString()
        xdisStatusScroll.post { xdisStatusScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun onTermInput(data: String) {
        if (data.isEmpty()) return
        if (selectionActionMode != null) finishSelectionActionMode()
        var input = data
        if (shiftLatch) {
            if (input.length == 1 && input[0] in 'a'..'z') {
                input = input[0].uppercaseChar().toString()
            }
        }
        if (!ctrlLatch && !altLatch) {
            if (shiftLatch) clearLatches()
            TerminalSession.writeActiveString(input)
            return
        }
        val sb = StringBuilder()
        if (altLatch) sb.append('\u001b')
        if (ctrlLatch && input.length == 1) {
            val ch = input[0].lowercaseChar()
            sb.append(
                when {
                    ch in 'a'..'z' -> (ch.code - 'a'.code + 1).toChar()
                    ch == ' ' || ch == '@' -> '\u0000'
                    ch == '[' -> '\u001b'
                    ch == ']' -> '\u001d'
                    ch == '\\' -> '\u001c'
                    ch == '^' -> '\u001e'
                    ch == '_' -> '\u001f'
                    ch == '?' -> '\u007f'
                    else -> input[0]
                }
            )
        } else {
            sb.append(input)
        }
        clearLatches()
        TerminalSession.writeActiveString(sb.toString())
    }

    private fun isHardwareKeyboardConnected(): Boolean {
        val config = resources.configuration
        return config.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO &&
            config.keyboard != Configuration.KEYBOARD_NOKEYS
    }

    private fun showKeyboard() {
        terminalView.requestFocus()
        terminalView.evaluateJavascript("Parroot.focus()", null)
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (prefs.hideSoftKeyboardWithHardware && isHardwareKeyboardConnected()) {
            // Focusing the WebView can make Android raise the IME by itself;
            // dismiss it so only the physical keyboard types.
            imm.hideSoftInputFromWindow(terminalView.windowToken, 0)
            return
        }
        imm.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (prefs.hideSoftKeyboardWithHardware && isHardwareKeyboardConnected()) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(terminalView.windowToken, 0)
        }
    }

    private fun jsWrite(text: String) {
        if (!webReady) return
        val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        terminalView.evaluateJavascript("Parroot.write('$b64')", null)
    }

    // ---------------------------------------------------------- extra keys

    private fun extraKeySlots(): List<String> {
        val out = ArrayList<String>(EXTRA_KEY_COUNT)
        val raw = prefs.extraKeysLayout.split(",")
        for (id in raw) {
            if (out.size >= EXTRA_KEY_COUNT) break
            if (extraKey(id.trim()) != null) out.add(id.trim())
        }
        while (out.size < EXTRA_KEY_COUNT) out.add(AppPrefs.EXTRA_KEY_EMPTY)
        return out
    }

    private fun extraKey(id: String): ExtraKey? = when (id) {
        AppPrefs.EXTRA_KEY_ESC -> ExtraKey("ESC", data = "\u001b")
        AppPrefs.EXTRA_KEY_CTRL -> ExtraKey("CTRL", toggle = TOGGLE_CTRL)
        AppPrefs.EXTRA_KEY_ALT -> ExtraKey("ALT", toggle = TOGGLE_ALT)
        AppPrefs.EXTRA_KEY_SHIFT -> ExtraKey("Shift", toggle = TOGGLE_SHIFT)
        AppPrefs.EXTRA_KEY_TAB -> ExtraKey("TAB", data = "\t")
        AppPrefs.EXTRA_KEY_ENTER -> ExtraKey("Enter", data = "\r")
        AppPrefs.EXTRA_KEY_LEFT -> ExtraKey("←", data = "\u001b[D")
        AppPrefs.EXTRA_KEY_UP -> ExtraKey("↑", data = "\u001b[A")
        AppPrefs.EXTRA_KEY_DOWN -> ExtraKey("↓", data = "\u001b[B")
        AppPrefs.EXTRA_KEY_RIGHT -> ExtraKey("→", data = "\u001b[C")
        AppPrefs.EXTRA_KEY_MINUS -> ExtraKey("-", data = "-")
        AppPrefs.EXTRA_KEY_SLASH -> ExtraKey("/", data = "/")
        AppPrefs.EXTRA_KEY_TILDE -> ExtraKey("~", data = "~")
        AppPrefs.EXTRA_KEY_PIPE -> ExtraKey("|", data = "|")
        AppPrefs.EXTRA_KEY_BACKTICK -> ExtraKey("`", data = "`")
        AppPrefs.EXTRA_KEY_BACKSPACE -> ExtraKey("Backspace", data = "\u007f")
        AppPrefs.EXTRA_KEY_DELETE -> ExtraKey("Delete", data = "\u001b[3~")
        AppPrefs.EXTRA_KEY_HOME -> ExtraKey("Home", data = "\u001b[H")
        AppPrefs.EXTRA_KEY_END -> ExtraKey("End", data = "\u001b[F")
        AppPrefs.EXTRA_KEY_PGUP -> ExtraKey("Page Up", data = "\u001b[5~")
        AppPrefs.EXTRA_KEY_PGDN -> ExtraKey("Page Down", data = "\u001b[6~")
        AppPrefs.EXTRA_KEY_CTRL_C -> ExtraKey("Ctrl+C", data = "\u0003")
        AppPrefs.EXTRA_KEY_CTRL_D -> ExtraKey("Ctrl+D", data = "\u0004")
        AppPrefs.EXTRA_KEY_CTRL_L -> ExtraKey("Ctrl+L", data = "\u000c")
        AppPrefs.EXTRA_KEY_CTRL_Z -> ExtraKey("Ctrl+Z", data = "\u001a")
        AppPrefs.EXTRA_KEY_EMPTY -> ExtraKey("", data = null)
        else -> null
    }

    private fun setupExtraKeys() {
        val p = prefs.currentPalette()
        ctrlKeyView = null
        altKeyView = null
        shiftKeyView = null
        extraKeysTopRow.removeAllViews()
        extraKeysRow.removeAllViews()
        val slots = extraKeySlots()
        for (i in 0 until EXTRA_KEY_COUNT) {
            val spec = extraKey(slots[i]) ?: ExtraKey("", data = null)
            val view = makeKeyView(spec, p)
            if (i < 6) extraKeysTopRow.addView(view) else extraKeysRow.addView(view)
        }
    }

    private fun makeKeyView(spec: ExtraKey, p: ParrootPalette): TextView {
        // AppCompatTextView (not a plain Button) carries the pre-Android 8
        // auto-size implementation, so long labels such as "Page Down" shrink
        // to fit a sixth of the row on every supported device.
        val btn = AppCompatTextView(this).apply {
            text = spec.label
            textSize = 13f
            setAllCaps(false)
            // Pressed, selected (latched) and focused keys turn accent instead
            // of drawing a border or a box around the key.
            setTextColor(keyTextColors(p))
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            background = keyBackgroundDrawable(p)
            setPadding(dp(2), 0, dp(2), 0)
            // Equal share of the row: no margins, no separators, no minWidth.
            minWidth = 0
            minHeight = 0
            includeFontPadding = false
            stateListAnimator = null
            isClickable = true
            isFocusable = true
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                0,
                dp(44),
                1f
            )
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 8, 13, 1, TypedValue.COMPLEX_UNIT_SP
            )
            setOnClickListener { view ->
                if (selectionActionMode != null) finishSelectionActionMode()
                when (spec.toggle) {
                    TOGGLE_CTRL -> {
                        ctrlLatch = !ctrlLatch
                        view.isSelected = ctrlLatch
                    }
                    TOGGLE_ALT -> {
                        altLatch = !altLatch
                        view.isSelected = altLatch
                    }
                    TOGGLE_SHIFT -> {
                        shiftLatch = !shiftLatch
                        view.isSelected = shiftLatch
                    }
                    else -> {
                        val data = spec.data ?: return@setOnClickListener
                        clearLatches()
                        TerminalSession.writeActiveString(data)
                    }
                }
            }
        }
        when (spec.toggle) {
            TOGGLE_CTRL -> ctrlKeyView = btn
            TOGGLE_ALT -> altKeyView = btn
            TOGGLE_SHIFT -> shiftKeyView = btn
        }
        return btn
    }

    private fun clearLatches() {
        ctrlLatch = false
        altLatch = false
        shiftLatch = false
        ctrlKeyView?.isSelected = false
        altKeyView?.isSelected = false
        shiftKeyView?.isSelected = false
    }

    private class ExtraKey(
        val label: String,
        val data: String? = null,
        val toggle: String? = null
    )

    private data class FontOption(val id: String, val name: String, val url: String?)

    // ----------------------------------------------------------- prefs / UI

    private fun applyPrefsToUi() {
        val keysVisibility = if (prefs.showExtraKeys) View.VISIBLE else View.GONE
        extraKeysDivider.visibility = keysVisibility
        extraKeysTopRow.visibility = keysVisibility
        extraKeysRow.visibility = keysVisibility
        if (webReady) {
            terminalView.evaluateJavascript("Parroot.setFontSize(${prefs.fontSize})", null)
        }
    }

    private fun applyWindowFlags() {
        if (prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---------------------------------------------------- palette / theming

    private fun df(value: Float): Float = value * resources.displayMetrics.density

    private fun roundedDrawable(
        color: Int,
        radiusDp: Float,
        topOnly: Boolean = false,
        rightOnly: Boolean = false
    ): GradientDrawable {
        val g = GradientDrawable()
        g.shape = GradientDrawable.RECTANGLE
        g.setColor(color)
        val r = df(radiusDp)
        g.cornerRadii = when {
            topOnly -> floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            rightOnly -> floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            else -> floatArrayOf(r, r, r, r, r, r, r, r)
        }
        return g
    }

    private fun circleDrawable(fill: Int, stroke: Int, strokeDp: Int = 2): GradientDrawable {
        val g = GradientDrawable()
        g.shape = GradientDrawable.OVAL
        g.setColor(fill)
        g.setStroke(dp(strokeDp), stroke)
        return g
    }

    private fun keyBackgroundDrawable(p: ParrootPalette): Drawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(p.surfaceAlt)
        }
        val normal = ColorDrawable(Color.TRANSPARENT)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun keyTextColors(p: ParrootPalette): ColorStateList = ColorStateList(
        arrayOf(
            intArrayOf(android.R.attr.state_pressed),
            intArrayOf(android.R.attr.state_selected),
            intArrayOf(android.R.attr.state_focused),
            intArrayOf()
        ),
        intArrayOf(p.accent, p.accent, p.accent, p.textBody)
    )

    private fun accentButtonBackground(p: ParrootPalette): Drawable {
        val shape = roundedDrawable(p.accent, 10f)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            RippleDrawable(ColorStateList.valueOf(Color.argb(51, 255, 255, 255)), shape, null)
        } else {
            shape
        }
    }

    private fun selectableBackground(): Drawable? {
        val attr = TypedValue()
        if (!theme.resolveAttribute(android.R.attr.selectableItemBackground, attr, true)) return null
        if (attr.resourceId == 0) return null
        return ContextCompat.getDrawable(this, attr.resourceId)
            ?.constantState?.newDrawable()?.mutate()
    }

    private fun applyPaletteToView(v: View, p: ParrootPalette) {
        if (v is WebView) return
        when (v.tag as? String) {
            "bg" -> v.setBackgroundColor(p.bg)
            "bg_bar", "surface" -> v.setBackgroundColor(p.surface)
            "surface_alt" -> v.setBackgroundColor(p.surfaceAlt)
            "line" -> v.setBackgroundColor(p.line)
            "sheet" -> v.background = roundedDrawable(p.surface, 22f, topOnly = true)
            "sheet_left" -> v.background = roundedDrawable(p.surface, 18f, rightOnly = true)
            "btn_primary" -> {
                v.background = accentButtonBackground(p)
                (v as? TextView)?.setTextColor(p.bg)
            }
            "key" -> {
                v.background = keyBackgroundDrawable(p)
                (v as? TextView)?.setTextColor(keyTextColors(p))
            }
            "handle" -> v.background = roundedDrawable(p.line, 2f)
            "tint_accent" -> if (v is ProgressBar) {
                v.progressTintList = ColorStateList.valueOf(p.accent)
                v.indeterminateTintList = ColorStateList.valueOf(p.accent)
                v.progressBackgroundTintList = ColorStateList.valueOf(p.surfaceAlt)
            }
            "icon_check" -> if (v is ImageView) v.setColorFilter(p.accent)
            "text_primary" -> (v as? TextView)?.setTextColor(p.textPrimary)
            "text_body" -> (v as? TextView)?.setTextColor(p.textBody)
            "text_secondary" -> (v as? TextView)?.setTextColor(p.textSecondary)
            "accent" -> (v as? TextView)?.setTextColor(p.accent)
            "danger" -> (v as? TextView)?.setTextColor(p.danger)
            "warning" -> (v as? TextView)?.setTextColor(p.warning)
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) applyPaletteToView(v.getChildAt(i), p)
        }
    }

    private fun applyPaletteTheme() {
        val p = prefs.currentPalette()
        applyPaletteToView(window.decorView, p)
        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        terminalView.setBackgroundColor(p.bg)
        xdisView.setBackdropColor(p.bg)
    }

    private fun applyPaletteToWeb() {
        if (!webReady || isDestroyed) return
        val json = prefs.currentPalette().toJson().toString()
        terminalView.evaluateJavascript("Parroot.setPalette($json)", null)
    }

    private fun onPaletteChanged() {
        applyPaletteTheme()
        setupExtraKeys()
        applyPaletteToWeb()
        applyPrefsToUi()
        if (settingsOpen) renderSettings()
    }

    private fun themeDialog(dialog: AlertDialog) {
        val p = prefs.currentPalette()
        val w = dialog.window ?: return
        w.setBackgroundDrawable(roundedDrawable(p.surface, 16f))
        val root = w.decorView ?: return
        fun walk(v: View) {
            when (v) {
                is EditText -> {
                    v.setTextColor(p.textBody)
                    v.setHintTextColor(p.textSecondary)
                    v.backgroundTintList = ColorStateList.valueOf(p.accent)
                }
                is Button -> v.setTextColor(p.accent)
                is TextView -> v.setTextColor(p.textBody)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
    }

    // --------------------------------------------------------------- sheets

    private fun showBottomSheet(layoutRes: Int, setup: (Dialog, View) -> Unit) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(layoutRes, null)
        dialog.setContentView(view)
        applyPaletteToView(view, prefs.currentPalette())
        dialog.show()

        dialog.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
            w.setDimAmount(0.55f)
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }

        // Cap the sheet at 85% of the screen so the ScrollView scrolls on
        // short or landscape displays instead of clipping the last rows.
        val maxSheetHeight = (resources.displayMetrics.heightPixels * 0.85f).toInt()
        view.post {
            if (view.height > maxSheetHeight) {
                val lp = view.layoutParams
                lp.height = maxSheetHeight
                view.layoutParams = lp
            }
        }
        setup(dialog, view)
    }

    private fun showMenu() {
        showBottomSheet(R.layout.view_sheet_menu) { dialog, view ->
            val checkExtra = view.findViewById<ImageView>(R.id.checkExtraKeys)
            val checkWakelock = view.findViewById<ImageView>(R.id.checkWakelock)
            val checkKeep = view.findViewById<ImageView>(R.id.checkKeepScreenOn)

            fun refreshChecks() {
                checkExtra.visibility = if (prefs.showExtraKeys) View.VISIBLE else View.INVISIBLE
                checkWakelock.visibility =
                    if (ParrootService.wakelockHeld) View.VISIBLE else View.INVISIBLE
                checkKeep.visibility = if (prefs.keepScreenOn) View.VISIBLE else View.INVISIBLE
            }
            refreshChecks()

            view.findViewById<View>(R.id.rowExtraKeys).setOnClickListener {
                prefs.showExtraKeys = !prefs.showExtraKeys
                applyPrefsToUi()
                refreshChecks()
            }
            view.findViewById<View>(R.id.rowStyle).setOnClickListener {
                dialog.dismiss()
                openSettings()
            }
            view.findViewById<View>(R.id.rowWakelock).setOnClickListener {
                val next = !ParrootService.wakelockHeld
                if (ParrootService.setWakelock(this@MainActivity, next)) {
                    ParrootService.wakelockHeld = next
                }
                refreshChecks()
            }
            view.findViewById<View>(R.id.rowKeepScreenOn).setOnClickListener {
                prefs.keepScreenOn = !prefs.keepScreenOn
                applyWindowFlags()
                refreshChecks()
            }
        }
    }

    // ------------------------------------------------------- session drawer

    private fun setupDrawer() {
        drawerScrim.setOnClickListener { closeDrawer() }
        btnAddSession.setOnClickListener {
            closeDrawer()
            newSession()
        }
        btnXdis.setOnClickListener {
            closeDrawer()
            openXdis()
        }
        drawerPanel.setOnClickListener { }
    }

    private fun openDrawer() {
        if (drawerOpen) {
            refreshSessionDrawer()
            return
        }
        drawerOpen = true
        refreshSessionDrawer()
        val panelWidth = (resources.displayMetrics.widthPixels * 0.75f).toInt()
        val lp = drawerPanel.layoutParams
        lp.width = panelWidth
        drawerPanel.layoutParams = lp
        drawerPanel.translationX = -panelWidth.toFloat()
        drawerScrim.alpha = 0f
        sessionDrawer.visibility = View.VISIBLE
        drawerPanel.animate()
            .translationX(0f)
            .setDuration(220)
            .setInterpolator(DecelerateInterpolator())
            .start()
        drawerScrim.animate().alpha(1f).setDuration(220).start()
    }

    private fun closeDrawer() {
        if (!drawerOpen) {
            sessionDrawer.visibility = View.GONE
            return
        }
        drawerOpen = false
        val panelWidth = drawerPanel.width.coerceAtLeast(1)
        drawerPanel.animate()
            .translationX(-panelWidth.toFloat())
            .setDuration(190)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                if (!drawerOpen) sessionDrawer.visibility = View.GONE
            }
            .start()
        drawerScrim.animate().alpha(0f).setDuration(190).start()
    }

    private fun refreshSessionDrawer() {
        val p = prefs.currentPalette()
        drawerSessionList.removeAllViews()
        val infos = TerminalSession.listInfos()
        val activeNumber = TerminalSession.activeNumber()
        for (info in infos) {
            val isActive = info.number == activeNumber
            val row = TextView(this).apply {
                text = info.name
                textSize = 15f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(22), dp(15), dp(22), dp(15))
                setTextColor(p.textBody)
                isClickable = true
                isFocusable = true
                background = if (isActive) {
                    GradientDrawable().apply { setColor(p.accentDim) }
                } else {
                    selectableBackground()
                }
                setOnClickListener {
                    closeDrawer()
                    if (!isActive) switchToSession(info.number)
                }
                setOnLongClickListener {
                    showSessionActions(info)
                    true
                }
            }
            drawerSessionList.addView(row)
        }
    }

    private fun showSessionActions(info: TerminalSession.SessionInfo) {
        val session = TerminalSession.findSession(info.number)
        if (session == null) {
            refreshSessionDrawer()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(info.name)
            .setItems(arrayOf("Rename", "Delete")) { _, which ->
                if (which == 0) showRenameSessionDialog(session)
                else confirmDeleteSession(session)
            }
            .show()
            .also { themeDialog(it) }
    }

    private fun showRenameSessionDialog(session: TerminalSession) {
        val p = prefs.currentPalette()
        val input = EditText(this).apply {
            setText(session.name)
            setSelection(text?.length ?: 0)
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            setTextColor(p.textBody)
            setHintTextColor(p.textSecondary)
            backgroundTintList = ColorStateList.valueOf(p.accent)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename session")
            .setView(box)
            .setPositiveButton("Rename") { _, _ ->
                session.rename(input.text?.toString() ?: "")
                refreshSessionDrawer()
            }
            .setNegativeButton("Cancel", null)
            .show()
            .also { themeDialog(it) }
    }

    private fun confirmDeleteSession(session: TerminalSession) {
        AlertDialog.Builder(this)
            .setTitle("Delete session")
            .setMessage("Stop and remove \"${session.name}\"? Its running processes will be closed.")
            .setPositiveButton("Delete") { _, _ -> deleteSession(session) }
            .setNegativeButton("Cancel", null)
            .show()
            .also { themeDialog(it) }
    }

    private fun deleteSession(session: TerminalSession) {
        val wasActive = TerminalSession.deleteSession(session, sessionListener)
        if (TerminalSession.listInfos().isEmpty()) {
            sessionServiceStarted = false
            finishSelectionActionMode()
            clearLatches()
            resetTerminalThen {
                if (!isDestroyed) {
                    startSessionService()
                    startSession(lastCols, lastRows)
                }
            }
        } else if (wasActive) {
            finishSelectionActionMode()
            clearLatches()
            resetTerminalThen {
                if (!isDestroyed) attachActiveSession()
            }
        }
        refreshSessionDrawer()
    }

    // ------------------------------------------------------------- settings

    private fun setupSettings() {
        findViewById<View>(R.id.btnSettingsBack).setOnClickListener { closeSettings() }
    }

    private fun openSettings() {
        closeDrawer()
        finishSelectionActionMode()
        settingsOpen = true
        renderSettings()
        screenSettings.animate().cancel()
        screenSettings.visibility = View.VISIBLE
        screenSettings.alpha = 0f
        screenSettings.translationX = dp(22).toFloat()
        screenSettings.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(180)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun closeSettings() {
        if (!settingsOpen) {
            screenSettings.visibility = View.GONE
            return
        }
        settingsOpen = false
        screenSettings.animate().cancel()
        screenSettings.animate()
            .alpha(0f)
            .translationX(dp(22).toFloat())
            .setDuration(150)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                if (!settingsOpen) {
                    screenSettings.visibility = View.GONE
                    screenSettings.alpha = 1f
                    screenSettings.translationX = 0f
                }
            }
            .start()
    }

    private fun settingsSection(title: String, p: ParrootPalette): TextView =
        TextView(this).apply {
            text = title
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.accent)
            setPadding(0, dp(20), 0, dp(4))
        }

    private fun settingsSubtitle(text: String, p: ParrootPalette): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(p.textSecondary)
            setPadding(0, dp(12), 0, dp(2))
        }

    private fun settingsNote(text: String, p: ParrootPalette): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(p.textSecondary)
            setPadding(0, dp(2), 0, dp(6))
        }

    private fun checkIcon(visible: Boolean, p: ParrootPalette): ImageView =
        ImageView(this).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(p.accent)
            visibility = if (visible) View.VISIBLE else View.INVISIBLE
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        }

    private fun settingsRow(
        label: String,
        p: ParrootPalette,
        checked: Boolean? = null,
        chevron: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(0, dp(4), 0, dp(4))
            background = selectableBackground()
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(p.textBody)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (checked != null) row.addView(checkIcon(checked, p))
        if (chevron) {
            row.addView(TextView(this).apply {
                text = "›"
                textSize = 20f
                setTextColor(p.textSecondary)
            })
        }
        return row
    }

    private fun paletteRow(
        palette: ParrootPalette,
        current: ParrootPalette,
        selected: Boolean,
        title: String,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(0, dp(5), 0, dp(5))
            background = selectableBackground()
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(View(this).apply {
            background = circleDrawable(palette.bg, palette.accent)
        }, LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(14) })
        row.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(if (selected) current.accent else current.textBody)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (selected) row.addView(checkIcon(true, current))
        return row
    }

    private fun makeSmallKeyButton(label: String, p: ParrootPalette, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 15f
            setAllCaps(false)
            setTextColor(keyTextColors(p))
            background = keyBackgroundDrawable(p)
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            minWidth = dp(44)
            minHeight = dp(44)
            setPadding(0, 0, 0, 0)
            includeFontPadding = false
            stateListAnimator = null
            setOnClickListener { onClick() }
        }

    private fun renderSettings() {
        val p = prefs.currentPalette()
        val scrollPos = settingsScroll.scrollY
        settingsContent.removeAllViews()

        settingsContent.addView(settingsSection("Keyboard", p))
        settingsContent.addView(settingsRow(
            "Extra keys", p, checked = prefs.showExtraKeys
        ) {
            prefs.showExtraKeys = !prefs.showExtraKeys
            applyPrefsToUi()
            renderSettings()
        })
        settingsContent.addView(settingsRow(
            "Customize extra keys", p, chevron = true
        ) { showExtraKeysEditor() })
        settingsContent.addView(settingsRow(
            "Hide soft keyboard with hardware keyboard", p,
            checked = prefs.hideSoftKeyboardWithHardware
        ) {
            prefs.hideSoftKeyboardWithHardware = !prefs.hideSoftKeyboardWithHardware
            renderSettings()
            if (prefs.hideSoftKeyboardWithHardware && isHardwareKeyboardConnected()) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(terminalView.windowToken, 0)
            }
        })

        settingsContent.addView(settingsSection("Terminal", p))
        settingsContent.addView(settingsRow("Paste from clipboard", p) {
            closeSettings()
            pasteFromClipboard()
        })
        settingsContent.addView(settingsRow("Clear terminal", p) {
            closeSettings()
            terminalView.evaluateJavascript("Parroot.clear()", null)
        })
        settingsContent.addView(settingsRow("Restart session", p) {
            closeSettings()
            restartSession()
        })
        settingsContent.addView(settingsRow("Diagnostics log", p) {
            closeSettings()
            showDiagnostics()
        })
        settingsContent.addView(settingsRow("Reinstall rootfs", p) {
            closeSettings()
            confirmReinstall()
        })
        settingsContent.addView(settingsRow("About Parroot", p) {
            closeSettings()
            showAbout()
        })

        settingsContent.addView(settingsSection("Display", p))
        settingsContent.addView(settingsNote(
            "XDis scale. The first XDis launch installs Xvfb, x11vnc, xterm and Openbox inside Parrot.",
            p
        ))
        for ((id, label) in DISPLAY_SCALE_OPTIONS) {
            val selected = prefs.xdisScale == id
            settingsContent.addView(settingsRow(label, p, checked = selected) {
                if (!selected) {
                    prefs.xdisScale = id
                    xdisView.scaleMode = id
                    renderSettings()
                }
            })
        }

        // Style-only settings stay separated at the bottom of Settings.
        val styleDivider = View(this).apply {
            setBackgroundColor(p.line)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply { topMargin = dp(24) }
        }
        settingsContent.addView(styleDivider)

        settingsContent.addView(settingsSection("Style", p))

        val fontSizeValue = TextView(this).apply {
            text = prefs.fontSize.toString()
            textSize = 15f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(p.accent)
        }
        val fontSizeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
        }
        fontSizeRow.addView(TextView(this).apply {
            text = "Font size"
            textSize = 15f
            setTextColor(p.textBody)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        fontSizeRow.addView(makeSmallKeyButton("A−", p) { changeFontSize(-1, fontSizeValue) })
        fontSizeRow.addView(fontSizeValue, LinearLayout.LayoutParams(dp(46), LinearLayout.LayoutParams.WRAP_CONTENT))
        fontSizeRow.addView(makeSmallKeyButton("A+", p) { changeFontSize(1, fontSizeValue) })
        settingsContent.addView(fontSizeRow)

        settingsContent.addView(settingsSubtitle("Color theme", p))
        for (preset in ParrootPalette.PRESETS) {
            settingsContent.addView(paletteRow(
                preset, p, selected = prefs.themeId == preset.id, title = preset.name
            ) { selectPalette(preset) })
        }
        val customPreview = customPalettePreview(p)
        settingsContent.addView(paletteRow(
            customPreview, p, selected = prefs.themeId == ParrootPalette.CUSTOM_ID, title = "Custom"
        ) { showCustomColorsDialog() })

        settingsContent.addView(settingsSubtitle("Terminal font", p))
        for (opt in FONT_OPTIONS) {
            val selected = prefs.terminalFont == opt.id
            val title = if (opt.url == null) "${opt.name} (built in)" else opt.name
            settingsContent.addView(settingsRow(title, p, checked = selected) {
                if (!selected) selectFont(opt.id)
            })
        }
        settingsContent.addView(settingsNote(
            "Other fonts download when selected; the previous custom font file is removed.",
            p
        ))

        settingsScroll.post { settingsScroll.scrollTo(0, scrollPos) }
    }

    private fun selectPalette(palette: ParrootPalette) {
        prefs.themeId = palette.id
        onPaletteChanged()
    }

    private fun customPalettePreview(current: ParrootPalette): ParrootPalette {
        val json = prefs.customPaletteJson ?: return current
        return try {
            ParrootPalette.fromJson(org.json.JSONObject(json)) ?: current
        } catch (e: Exception) {
            current
        }
    }

    // --------------------------------------------------------- custom colors

    private fun showCustomColorsDialog() {
        val p = prefs.currentPalette()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            addView(list)
            isFillViewport = false
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        box.addView(settingsNote(
            "Pick a color to adjust it. Saving any change creates the Custom palette.",
            p
        ))
        box.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(360)
        ))

        fun rebuild() {
            val cur = prefs.currentPalette()
            list.removeAllViews()
            for ((key, label) in ParrootPalette.COLOR_TOKENS) {
                val color = cur.colorOf(key)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(48)
                    background = selectableBackground()
                    isClickable = true
                    isFocusable = true
                    setPadding(dp(4), 0, dp(4), 0)
                }
                row.addView(TextView(this).apply {
                    text = label
                    textSize = 14f
                    setTextColor(cur.textBody)
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(TextView(this).apply {
                    text = ParrootPalette.hex(color).uppercase()
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTextColor(cur.textSecondary)
                    setPadding(0, 0, dp(10), 0)
                })
                row.addView(View(this).apply {
                    background = circleDrawable(color, cur.line)
                }, LinearLayout.LayoutParams(dp(22), dp(22)))
                row.setOnClickListener {
                    showRgbPicker(key, label, color) { newColor ->
                        val next = prefs.currentPalette().withColor(key, newColor)
                        prefs.saveCustomPalette(next)
                        onPaletteChanged()
                        rebuild()
                    }
                }
                list.addView(row)
            }
        }
        rebuild()

        val dialog = AlertDialog.Builder(this)
            .setTitle("Custom colors")
            .setView(box)
            .setPositiveButton("Done", null)
            .create()
        dialog.setOnDismissListener {
            if (settingsOpen) renderSettings()
        }
        dialog.show()
        themeDialog(dialog)
    }

    private fun showRgbPicker(
        key: String,
        label: String,
        initial: Int,
        onSave: (Int) -> Unit
    ) {
        val p = prefs.currentPalette()
        var r = Color.red(initial)
        var g = Color.green(initial)
        var b = Color.blue(initial)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), 0)
        }
        val preview = View(this).apply { background = roundedDrawable(initial, 10f) }
        box.addView(preview, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
        ))
        val hex = TextView(this).apply {
            text = ParrootPalette.hex(initial).uppercase()
            textSize = 13f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(p.textSecondary)
            setPadding(0, dp(8), 0, dp(4))
        }
        box.addView(hex, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        fun refresh() {
            val c = Color.rgb(r, g, b)
            preview.background = roundedDrawable(c, 10f)
            hex.text = ParrootPalette.hex(c).uppercase()
        }

        fun addSlider(name: String, value: Int, onChanged: (Int) -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(this).apply {
                text = name
                textSize = 13f
                setTextColor(p.textSecondary)
            }, LinearLayout.LayoutParams(dp(26), LinearLayout.LayoutParams.WRAP_CONTENT))
            val seek = SeekBar(this).apply {
                max = 255
                progress = value
                progressTintList = ColorStateList.valueOf(p.accent)
                thumbTintList = ColorStateList.valueOf(p.accent)
                progressBackgroundTintList = ColorStateList.valueOf(p.line)
            }
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        onChanged(progress)
                        refresh()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            row.addView(seek, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(row)
        }

        addSlider("R", r) { r = it }
        addSlider("G", g) { g = it }
        addSlider("B", b) { b = it }

        AlertDialog.Builder(this)
            .setTitle(label)
            .setView(box)
            .setPositiveButton("Save") { _, _ -> onSave(Color.rgb(r, g, b)) }
            .setNegativeButton("Cancel", null)
            .show()
            .also { themeDialog(it) }
    }

    // ----------------------------------------------------------- extra keys editor

    private fun showExtraKeysEditor() {
        val p = prefs.currentPalette()
        val slots = extraKeySlots().toMutableList()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        box.addView(settingsNote(
            "Tap a slot to change it. Named keys use capitalised labels like Enter and Shift.",
            p
        ))
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(grid)

        fun buildGrid() {
            grid.removeAllViews()
            for (rowIndex in 0 until 2) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (col in 0 until 6) {
                    val index = rowIndex * 6 + col
                    val id = slots[index]
                    val def = extraKey(id) ?: ExtraKey("", data = null)
                    val label = if (def.label.isEmpty()) "Empty" else def.label
                    val btn = AppCompatTextView(this).apply {
                        text = label
                        textSize = 12f
                        setAllCaps(false)
                        setTextColor(keyTextColors(p))
                        background = keyBackgroundDrawable(p)
                        gravity = Gravity.CENTER
                        typeface = Typeface.MONOSPACE
                        minWidth = 0
                        minHeight = 0
                        setPadding(dp(2), 0, dp(2), 0)
                        includeFontPadding = false
                        stateListAnimator = null
                        maxLines = 1
                        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                            this, 7, 12, 1, TypedValue.COMPLEX_UNIT_SP
                        )
                        setOnClickListener {
                            chooseExtraKey(slots, index) { buildGrid() }
                        }
                    }
                    row.addView(btn, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                        setMargins(dp(2), dp(3), dp(2), dp(3))
                    })
                }
                grid.addView(row)
            }
        }
        buildGrid()

        AlertDialog.Builder(this)
            .setTitle("Extra keys")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                prefs.extraKeysLayout = slots.joinToString(",")
                setupExtraKeys()
                if (settingsOpen) renderSettings()
            }
            .setNegativeButton("Cancel", null)
            .show()
            .also { themeDialog(it) }
    }

    private fun chooseExtraKey(
        slots: MutableList<String>,
        index: Int,
        onChanged: () -> Unit
    ) {
        val ids = EXTRA_KEY_ORDER
        val labels = ids.map { id ->
            val def = extraKey(id)
            if (def == null || def.label.isEmpty()) "Empty" else def.label
        }.toTypedArray()
        val current = ids.indexOf(slots[index]).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Slot ${index + 1}")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                slots[index] = ids[which]
                dialog.dismiss()
                onChanged()
            }
            .setNegativeButton("Cancel", null)
            .show()
            .also { themeDialog(it) }
    }

    // ------------------------------------------------------------- fonts

    private fun applyTerminalFont() {
        if (!webReady || isDestroyed) return
        val id = prefs.terminalFont
        if (id == AppPrefs.FONT_JETBRAINS) {
            terminalView.evaluateJavascript("Parroot.setFontFamily('JetBrains Mono')", null)
            return
        }
        val file = File(File(filesDir, "fonts"), "terminal.ttf")
        if (!file.isFile) {
            terminalView.evaluateJavascript("Parroot.setFontFamily('JetBrains Mono')", null)
            return
        }
        try {
            val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
            terminalView.evaluateJavascript("Parroot.setCustomFont('$b64')", null)
        } catch (e: Exception) {
            terminalView.evaluateJavascript("Parroot.setFontFamily('JetBrains Mono')", null)
        }
    }

    private fun selectFont(id: String) {
        if (fontJob?.isActive == true) {
            Toast.makeText(this, "Font change already in progress", Toast.LENGTH_SHORT).show()
            return
        }
        val opt = FONT_OPTIONS.firstOrNull { it.id == id } ?: return
        val url = opt.url
        if (url == null) {
            prefs.terminalFont = id
            val old = File(File(filesDir, "fonts"), "terminal.ttf")
            if (old.exists()) old.delete()
            applyTerminalFont()
            if (settingsOpen) renderSettings()
            return
        }
        fontJob = lifecycleScope.launch {
            Toast.makeText(
                this@MainActivity,
                "Downloading ${opt.name}...",
                Toast.LENGTH_SHORT
            ).show()
            val ok = withContext(Dispatchers.IO) { downloadFont(url) }
            if (isDestroyed) return@launch
            if (ok) {
                prefs.terminalFont = id
                applyTerminalFont()
                if (settingsOpen) renderSettings()
                Toast.makeText(
                    this@MainActivity,
                    "${opt.name} installed",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    this@MainActivity,
                    "Could not download ${opt.name}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun downloadFont(url: String): Boolean {
        val dir = File(filesDir, "fonts")
        if (!dir.exists() && !dir.mkdirs()) return false
        val target = File(dir, "terminal.ttf")
        val temp = File(dir, "terminal.tmp")
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Parroot")
            try {
                if (conn.responseCode !in 200..299) return false
                val data = conn.inputStream.use { it.readBytes() }
                if (data.size < 4096 || !looksLikeFont(data)) return false
                temp.outputStream().use { it.write(data) }
            } finally {
                conn.disconnect()
            }
            // New font is complete on disk before the old one is removed.
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                target.outputStream().use { it.write(temp.readBytes()) }
                temp.delete()
            }
            target.isFile && target.length() > 4096
        } catch (e: Exception) {
            temp.delete()
            false
        }
    }

    private fun looksLikeFont(data: ByteArray): Boolean {
        if (data.size < 4) return false
        val b0 = data[0].toInt() and 0xFF
        val b1 = data[1].toInt() and 0xFF
        val b2 = data[2].toInt() and 0xFF
        val b3 = data[3].toInt() and 0xFF
        if (b0 == 0 && b1 == 1 && b2 == 0 && b3 == 0) return true
        if (b0 == 0x4F && b1 == 0x54 && b2 == 0x54 && b3 == 0x4F) return true
        if (b0 == 0x74 && b1 == 0x72 && b2 == 0x75 && b3 == 0x65) return true
        if (b0 == 0x74 && b1 == 0x74 && b2 == 0x63 && b3 == 0x66) return true
        return false
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip
        if (clip == null || clip.itemCount == 0) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            return
        }
        val text = clip.getItemAt(0).coerceToText(this)?.toString()
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            return
        }
        clearLatches()
        TerminalSession.writeActiveString(text)
    }

    private fun changeFontSize(delta: Int, label: TextView) {
        val next = (prefs.fontSize + delta).coerceIn(AppPrefs.MIN_FONT_SIZE, AppPrefs.MAX_FONT_SIZE)
        prefs.fontSize = next
        label.text = next.toString()
        if (webReady) {
            terminalView.evaluateJavascript("Parroot.setFontSize($next)", null)
        }
    }

    private fun confirmReinstall() {
        AlertDialog.Builder(this)
            .setTitle("Reinstall rootfs")
            .setMessage("The current rootfs and everything inside it will be deleted, then downloaded and extracted again.")
            .setPositiveButton("Reinstall") { _, _ ->
                showInstallScreen()
                startInstall()
            }
            .setNegativeButton("Cancel", null)
            .show()
            .also { themeDialog(it) }
    }

    private fun showAbout() {
        val message = buildString {
            append("Parroot ${versionLabel()}\n")
            append("Device ABI: ${AbiCatalog.detected()}\n")
            append("Supported: ${AbiCatalog.supportedListText()}\n\n")
            append("A Parrot Security Linux rootfs running on Android through PRoot, ")
            append("with a real PTY terminal.\n\n")
            append("Rootfs: ${preinstallManager.rootfsDir.absolutePath}\n")
            append("Themes and terminal powered by xterm.js (MIT) and JetBrains Mono (OFL).")
        }
        AlertDialog.Builder(this)
            .setTitle("About Parroot")
            .setMessage(message)
            .setPositiveButton("Close", null)
            .show()
            .also { themeDialog(it) }
    }

    private fun showDiagnostics() {
        val view = layoutInflater.inflate(R.layout.dialog_diagnostics, null)
        val p = prefs.currentPalette()
        val tv = view.findViewById<TextView>(R.id.tvDiagnostics)
        val scroll = view.findViewById<ScrollView>(R.id.diagScroll)
        view.setBackgroundColor(p.surface)
        scroll.setBackgroundColor(p.surface)
        tv.setTextColor(p.textBody)
        tv.text = logBuffer.toString()

        val dialog = AlertDialog.Builder(this)
            .setTitle("Diagnostics")
            .setView(view)
            .setPositiveButton("Close", null)
            .setNeutralButton("Test proot", null)
            .create()

        dialog.setOnShowListener {
            val btn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            btn.setOnClickListener {
                if (!preinstallManager.isInstalled()) {
                    tv.append("\n[ERR] Rootfs not installed.\n")
                    return@setOnClickListener
                }
                if (activeJob?.isActive == true) {
                    tv.append("\n[!] Another task is running.\n")
                    return@setOnClickListener
                }
                btn.isEnabled = false
                val sb = StringBuilder(tv.text)
                activeJob = lifecycleScope.launch {
                    appendLog("Running proot test...")
                    sb.append("Running proot test...\n")
                    tv.text = sb.toString()
                    prootRunner.runCommand(
                        preinstallManager.rootfsDir,
                        "uname -a && cat /etc/os-release 2>/dev/null || true"
                    ).collect { line ->
                        runOnUiThread {
                            if (isDestroyed) return@runOnUiThread
                            appendLog(line)
                            sb.append(line).append('\n')
                            tv.text = sb.toString()
                            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                        }
                    }
                    runOnUiThread {
                        if (!isDestroyed) {
                            btn.isEnabled = true
                            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                        }
                    }
                }
            }
        }
        dialog.show()
        themeDialog(dialog)
    }

    // ------------------------------------------------------------- plumbing

    private fun appendLog(message: String) {
        logBuffer.append(message).append('\n')
        if (logBuffer.length > MAX_LOG_CHARS) {
            logBuffer.delete(0, logBuffer.length - MAX_LOG_CHARS)
        }
    }

    override fun onBackPressed() {
        if (settingsOpen) {
            closeSettings()
            return
        }
        if (drawerOpen) {
            closeDrawer()
            return
        }
        if (selectionActionMode != null) {
            finishSelectionActionMode()
            return
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val token = if (xdisScreen.visibility == View.VISIBLE) xdisView.windowToken
        else terminalView.windowToken
        val hidden = imm.hideSoftInputFromWindow(token, 0)
        if (hidden) return
        if (xdisScreen.visibility == View.VISIBLE) {
            // Back leaves the X display and returns to the terminal. XDis keeps
            // running in the background so its session can be reopened.
            val normal = TerminalSession.listInfos().lastOrNull { !it.isXdis }
            if (normal != null) switchToSession(normal.number) else newSession()
            return
        }
        if (screenTerminal.visibility == View.VISIBLE) {
            moveTaskToBack(true)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        activeJob?.cancel()
        stopXdisViewer()
        if (TerminalSession.externalStopHandler === stopHandler) {
            TerminalSession.externalStopHandler = null
        }
        if (TerminalSession.activeReplacedHandler === activeReplacedHandler) {
            TerminalSession.activeReplacedHandler = null
        }
        selectionActionMode?.finish()
        selectionActionMode = null
        // Only detach this UI. The sessions (and their foreground service)
        // keep running so returning to the app continues the old shells
        // instead of starting new ones.
        TerminalSession.detach(sessionListener)
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_STORAGE = 41
        private const val REQUEST_ALL_FILES = 42
        private const val REQUEST_NOTIFICATIONS = 43
        private const val REQUEST_BATTERY = 44

        private const val TOGGLE_CTRL = "ctrl"
        private const val TOGGLE_ALT = "alt"
        private const val TOGGLE_SHIFT = "shift"
        private const val EXTRA_KEY_COUNT = 12

        private val EXTRA_KEY_ORDER = listOf(
            AppPrefs.EXTRA_KEY_ESC,
            AppPrefs.EXTRA_KEY_CTRL,
            AppPrefs.EXTRA_KEY_ALT,
            AppPrefs.EXTRA_KEY_SHIFT,
            AppPrefs.EXTRA_KEY_TAB,
            AppPrefs.EXTRA_KEY_ENTER,
            AppPrefs.EXTRA_KEY_LEFT,
            AppPrefs.EXTRA_KEY_UP,
            AppPrefs.EXTRA_KEY_DOWN,
            AppPrefs.EXTRA_KEY_RIGHT,
            AppPrefs.EXTRA_KEY_MINUS,
            AppPrefs.EXTRA_KEY_SLASH,
            AppPrefs.EXTRA_KEY_TILDE,
            AppPrefs.EXTRA_KEY_PIPE,
            AppPrefs.EXTRA_KEY_BACKTICK,
            AppPrefs.EXTRA_KEY_BACKSPACE,
            AppPrefs.EXTRA_KEY_DELETE,
            AppPrefs.EXTRA_KEY_HOME,
            AppPrefs.EXTRA_KEY_END,
            AppPrefs.EXTRA_KEY_PGUP,
            AppPrefs.EXTRA_KEY_PGDN,
            AppPrefs.EXTRA_KEY_CTRL_C,
            AppPrefs.EXTRA_KEY_CTRL_D,
            AppPrefs.EXTRA_KEY_CTRL_L,
            AppPrefs.EXTRA_KEY_CTRL_Z,
            AppPrefs.EXTRA_KEY_EMPTY
        )

        private val FONT_OPTIONS = listOf(
            FontOption(AppPrefs.FONT_JETBRAINS, "JetBrains Mono", null),
            FontOption(
                AppPrefs.FONT_FIRAMONO, "Fira Mono",
                "https://raw.githubusercontent.com/google/fonts/main/ofl/firamono/FiraMono-Regular.ttf"
            ),
            FontOption(
                AppPrefs.FONT_IBMPLEX, "IBM Plex Mono",
                "https://raw.githubusercontent.com/google/fonts/main/ofl/ibmplexmono/IBMPlexMono-Regular.ttf"
            ),
            FontOption(
                AppPrefs.FONT_UBUNTUMONO, "Ubuntu Mono",
                "https://raw.githubusercontent.com/google/fonts/main/ufl/ubuntumono/UbuntuMono-Regular.ttf"
            ),
            FontOption(
                AppPrefs.FONT_COUSINE, "Cousine",
                "https://raw.githubusercontent.com/google/fonts/main/ofl/cousine/Cousine-Regular.ttf"
            ),
            FontOption(
                AppPrefs.FONT_SHARETECH, "Share Tech Mono",
                "https://raw.githubusercontent.com/google/fonts/main/ofl/sharetechmono/ShareTechMono-Regular.ttf"
            )
        )

        private const val MENU_COPY = 1
        private const val MENU_PASTE = 2
        private const val MENU_SESSION = 3
        private const val MENU_MORE = 4

        private const val MAX_LOG_CHARS = 64 * 1024

        private const val XDIS_HOST = "127.0.0.1"
        private const val XDIS_VNC_PORT = 5901
        private const val XDIS_RECONNECT_MS = 700L
        private const val XDIS_LOG_MAX = 6000
        private const val XDIS_START_SUBTITLE =
            "XDis starts an X server inside Parrot. The first launch installs Xvfb, x11vnc, xterm and Openbox."

        private val DISPLAY_SCALE_OPTIONS = listOf(
            AppPrefs.XDIS_SCALE_EXACT to "Exact fit to screen",
            AppPrefs.XDIS_SCALE_FILL to "Fill screen (crop)",
            AppPrefs.XDIS_SCALE_STRETCH to "Stretch to fill",
            AppPrefs.XDIS_SCALE_ACTUAL to "100% (1:1 pixels)"
        )

        private val ANSI_ESCAPE_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    }
}
