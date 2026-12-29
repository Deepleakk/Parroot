package my.parroot.tool

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import my.parroot.tool.abi.AbiCatalog
import my.parroot.tool.proot.PreinstallManager
import my.parroot.tool.proot.ProotRunner
import my.parroot.tool.proot.TerminalSession
import my.parroot.tool.service.ParrootService
import my.parroot.tool.ui.AppPrefs
import kotlin.math.abs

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
 *     inside the guest (TerminalSession), app bar with status dot, dock bar
 *     and extra-keys row.
 *
 * Long-pressing the terminal (or the overflow button) opens a bottom sheet
 * with keep-screen-on, layout toggles, font size, clear/restart, diagnostics,
 * reinstall and about.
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
    private lateinit var tvStatus: TextView
    private lateinit var terminalView: WebView
    private lateinit var extraKeysTopScroll: HorizontalScrollView
    private lateinit var extraKeysTopRow: LinearLayout
    private lateinit var extraKeysScroll: HorizontalScrollView
    private lateinit var extraKeysRow: LinearLayout
    private lateinit var btnMenu: ImageButton
    private lateinit var btnDockKeyboard: ImageButton
    private lateinit var btnDockRestart: ImageButton

    // ----------------------------------------------------------- managers
    private lateinit var prefs: AppPrefs
    private lateinit var preinstallManager: PreinstallManager
    private lateinit var prootRunner: ProotRunner
    private lateinit var terminalSession: TerminalSession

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
    private var ctrlKeyView: TextView? = null
    private var altKeyView: TextView? = null

    private val logBuffer = StringBuilder()

    private val sessionListener = object : TerminalSession.Listener {
        override fun onOutput(base64: String) {
            if (webReady) {
                terminalView.evaluateJavascript("Parroot.write('$base64')", null)
            }
        }

        override fun onExit(exitCode: Int) {
            // The shell exited: close the app right away instead of showing
            // a dead terminal. The service is stopped in onDestroy.
            appendLog("[OK] Session ended (exit code $exitCode); closing app.")
            finish()
        }

        override fun onError(message: String) {
            appendLog("[ERR] $message")
            setStatus("failed to start", DANGER)
            jsWrite("\r\n\u001b[38;5;203m[ERR] $message\u001b[0m\r\n")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = AppPrefs(this)
        preinstallManager = PreinstallManager(this)
        prootRunner = ProotRunner(this)
        terminalSession = TerminalSession(this)

        // The notification's Stop action goes through TerminalSession.stopActive().
        TerminalSession.externalStopHandler = { session ->
            runOnUiThread {
                if (!isDestroyed && session === terminalSession) {
                    terminalSession.stop()
                    clearLatches()
                    setStatus("stopped", DANGER)
                    jsWrite("\r\n\u001b[38;5;244m[session stopped]\u001b[0m\r\n")
                }
            }
        }

        bindViews()
        setupTerminalWebView()
        setupTerminalTouch()
        setupExtraKeys()

        btnMenu.setOnClickListener { showMenu() }
        btnDockKeyboard.setOnClickListener { showKeyboard() }
        btnDockRestart.setOnClickListener { restartSession() }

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

        tvStatus = findViewById(R.id.tvStatus)
        terminalView = findViewById(R.id.terminalView)
        extraKeysTopScroll = findViewById(R.id.extraKeysTopScroll)
        extraKeysTopRow = findViewById(R.id.extraKeysTopRow)
        extraKeysScroll = findViewById(R.id.extraKeysScroll)
        extraKeysRow = findViewById(R.id.extraKeysRow)
        btnMenu = findViewById(R.id.btnMenu)
        btnDockKeyboard = findViewById(R.id.btnDockKeyboard)
        btnDockRestart = findViewById(R.id.btnDockRestart)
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

    /** Starts the foreground service that holds the wakelock. Idempotent. */
    private fun startSessionService() {
        if (sessionServiceStarted) return
        sessionServiceStarted = true
        ParrootService.start(this)
        appendLog("[OK] Foreground service running (wakelock held).")
    }

    // ------------------------------------------------------------- install

    private fun showInstallScreen() {
        terminalSession.stop()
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
        setStatus("starting…", AMBER)
        applyPrefsToUi()
        applyWindowFlags()

        if (!webLoaded) {
            webLoaded = true
            terminalView.loadUrl("file:///android_asset/terminal/index.html")
        } else if (webReady && !terminalSession.isRunning) {
            startSession(lastCols, lastRows)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupTerminalWebView() {
        terminalView.setBackgroundColor(Color.parseColor("#0B0F14"))
        terminalView.settings.javaScriptEnabled = true
        terminalView.settings.allowFileAccess = true
        terminalView.settings.domStorageEnabled = false
        terminalView.settings.textZoom = 100
        terminalView.settings.builtInZoomControls = false
        terminalView.settings.displayZoomControls = false
        terminalView.isFocusable = true
        terminalView.isFocusableInTouchMode = true
        terminalView.addJavascriptInterface(TerminalBridge(), "AndroidBridge")
        terminalView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!webInited) {
                    webInited = true
                    view?.evaluateJavascript("Parroot.init({fontSize:${prefs.fontSize}})", null)
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTerminalTouch() {
        // Only a short tap is handled here (show the keyboard). Long-press is
        // left to the WebView so xterm.js can select text and copy it.
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var moved = false

        terminalView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) {
                        moved = true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && System.currentTimeMillis() - downTime < 350) {
                        showKeyboard()
                    }
                }
            }
            // Let the WebView process scroll, selection and keyboard input.
            false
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
        fun copy(text: String) {
            runOnUiThread { onTermCopy(text) }
        }

        @JavascriptInterface
        fun haptic() {
            runOnUiThread {
                terminalView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }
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
        appendLog("[TERM] xterm ready (${cols}x${rows})")
        if (preinstallManager.isInstalled() &&
            screenTerminal.visibility == View.VISIBLE &&
            !terminalSession.isRunning
        ) {
            startSession(cols, rows)
        }
    }

    private fun onTermResize(cols: Int, rows: Int) {
        lastCols = cols
        lastRows = rows
        if (terminalSession.isRunning) {
            terminalSession.resize(preinstallManager.rootfsDir, cols, rows)
        }
    }

    private fun startSession(cols: Int, rows: Int) {
        if (!preinstallManager.isInstalled()) return
        lastCols = cols
        lastRows = rows
        setStatus("starting…", AMBER)
        val started = terminalSession.start(preinstallManager.rootfsDir, cols, rows, sessionListener)
        if (started) {
            setStatus("running", ACCENT)
            appendLog("[OK] Terminal session started (${cols}x${rows})")
        }
    }

    private fun restartSession() {
        if (!preinstallManager.isInstalled()) {
            showInstallScreen()
            return
        }
        terminalSession.stop()
        clearLatches()
        if (webReady) {
            terminalView.evaluateJavascript("Parroot.reset()", null)
            startSession(lastCols, lastRows)
        } else {
            showTerminalScreen()
        }
    }

    private fun onTermInput(data: String) {
        if (data.isEmpty()) return
        if (!ctrlLatch && !altLatch) {
            terminalSession.writeString(data)
            return
        }
        val sb = StringBuilder()
        if (altLatch) sb.append('\u001b')
        if (ctrlLatch && data.length == 1) {
            val ch = data[0].lowercaseChar()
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
                    else -> data[0]
                }
            )
        } else {
            sb.append(data)
        }
        clearLatches()
        terminalSession.writeString(sb.toString())
    }

    private fun showKeyboard() {
        terminalView.requestFocus()
        terminalView.evaluateJavascript("Parroot.focus()", null)
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun jsWrite(text: String) {
        if (!webReady) return
        val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        terminalView.evaluateJavascript("Parroot.write('$b64')", null)
    }

    private fun setStatus(state: String, color: Int) {
        tvStatus.text = "${AbiCatalog.detected()} · $state"
        tvStatus.setTextColor(color)
    }

    // ---------------------------------------------------------- extra keys

    private fun setupExtraKeys() {
        // Two stacked rows at the bottom, right above the soft keyboard.
        val topSpecs = listOf(
            ExtraKey("ESC", data = "\u001b"),
            ExtraKey("CTRL", toggle = TOGGLE_CTRL),
            ExtraKey("ALT", toggle = TOGGLE_ALT),
            ExtraKey("TAB", data = "\t"),
            ExtraKey("~", data = "~"),
            ExtraKey("|", data = "|")
        )
        val bottomSpecs = listOf(
            ExtraKey("←", data = "\u001b[D"),
            ExtraKey("↑", data = "\u001b[A"),
            ExtraKey("↓", data = "\u001b[B"),
            ExtraKey("→", data = "\u001b[C"),
            ExtraKey("-", data = "-"),
            ExtraKey("/", data = "/")
        )
        extraKeysTopRow.removeAllViews()
        extraKeysRow.removeAllViews()
        for (spec in topSpecs) extraKeysTopRow.addView(makeKeyView(spec))
        for (spec in bottomSpecs) extraKeysRow.addView(makeKeyView(spec))
    }

    private fun makeKeyView(spec: ExtraKey): Button {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        val btn = Button(this).apply {
            text = spec.label
            textSize = 13f
            setAllCaps(false)
            setTextColor(Color.parseColor("#D7E3EE"))
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_key)
            setPadding(dp(10), 0, dp(10), 0)
            minWidth = dp(44)
            minHeight = dp(44)
            includeFontPadding = false
            stateListAnimator = null
            isClickable = true
            isFocusable = true
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.marginEnd = dp(6)
            layoutParams = lp
            setOnClickListener { view ->
                when (spec.toggle) {
                    TOGGLE_CTRL -> {
                        ctrlLatch = !ctrlLatch
                        view.isSelected = ctrlLatch
                    }
                    TOGGLE_ALT -> {
                        altLatch = !altLatch
                        view.isSelected = altLatch
                    }
                    else -> {
                        clearLatches()
                        terminalSession.writeString(spec.data ?: "")
                    }
                }
            }
        }
        when (spec.toggle) {
            TOGGLE_CTRL -> ctrlKeyView = btn
            TOGGLE_ALT -> altKeyView = btn
        }
        return btn
    }

    private fun clearLatches() {
        ctrlLatch = false
        altLatch = false
        ctrlKeyView?.isSelected = false
        altKeyView?.isSelected = false
    }

    private class ExtraKey(
        val label: String,
        val data: String? = null,
        val toggle: String? = null
    )

    // ----------------------------------------------------------- prefs / UI

    private fun applyPrefsToUi() {
        val keysVisibility = if (prefs.showExtraKeys) View.VISIBLE else View.GONE
        extraKeysTopScroll.visibility = keysVisibility
        extraKeysScroll.visibility = keysVisibility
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

    // --------------------------------------------------------------- menu

    private fun showMenu() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.view_sheet_menu, null)
        dialog.setContentView(view)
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

        val swKeep = view.findViewById<SwitchCompat>(R.id.swKeepScreenOn)
        val swExtra = view.findViewById<SwitchCompat>(R.id.swExtraKeys)
        val tvFont = view.findViewById<TextView>(R.id.tvFontSize)

        swKeep.isChecked = prefs.keepScreenOn
        swExtra.isChecked = prefs.showExtraKeys
        tvFont.text = prefs.fontSize.toString()

        swKeep.setOnCheckedChangeListener { _, checked ->
            prefs.keepScreenOn = checked
            applyWindowFlags()
        }
        swExtra.setOnCheckedChangeListener { _, checked ->
            prefs.showExtraKeys = checked
            applyPrefsToUi()
        }
        view.findViewById<View>(R.id.btnFontDown).setOnClickListener {
            changeFontSize(-1, tvFont)
        }
        view.findViewById<View>(R.id.btnFontUp).setOnClickListener {
            changeFontSize(1, tvFont)
        }
        view.findViewById<View>(R.id.rowPaste).setOnClickListener {
            dialog.dismiss()
            pasteFromClipboard()
        }
        view.findViewById<View>(R.id.rowClear).setOnClickListener {
            terminalView.evaluateJavascript("Parroot.clear()", null)
            dialog.dismiss()
        }
        view.findViewById<View>(R.id.rowRestart).setOnClickListener {
            dialog.dismiss()
            restartSession()
        }
        view.findViewById<View>(R.id.rowDiagnostics).setOnClickListener {
            dialog.dismiss()
            showDiagnostics()
        }
        view.findViewById<View>(R.id.rowReinstall).setOnClickListener {
            dialog.dismiss()
            confirmReinstall()
        }
        view.findViewById<View>(R.id.rowAbout).setOnClickListener {
            dialog.dismiss()
            showAbout()
        }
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
        terminalSession.writeString(text)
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
    }

    private fun showDiagnostics() {
        val view = layoutInflater.inflate(R.layout.dialog_diagnostics, null)
        val tv = view.findViewById<TextView>(R.id.tvDiagnostics)
        val scroll = view.findViewById<ScrollView>(R.id.diagScroll)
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
    }

    // ------------------------------------------------------------- plumbing

    private fun appendLog(message: String) {
        logBuffer.append(message).append('\n')
        if (logBuffer.length > MAX_LOG_CHARS) {
            logBuffer.delete(0, logBuffer.length - MAX_LOG_CHARS)
        }
    }

    override fun onBackPressed() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val hidden = imm.hideSoftInputFromWindow(terminalView.windowToken, 0)
        if (hidden) return
        if (screenTerminal.visibility == View.VISIBLE) {
            moveTaskToBack(true)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        activeJob?.cancel()
        TerminalSession.externalStopHandler = null
        terminalSession.stop()
        if (sessionServiceStarted) ParrootService.stop(this)
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_STORAGE = 41
        private const val REQUEST_ALL_FILES = 42
        private const val REQUEST_NOTIFICATIONS = 43
        private const val REQUEST_BATTERY = 44

        private const val TOGGLE_CTRL = "ctrl"
        private const val TOGGLE_ALT = "alt"

        private val ACCENT = Color.parseColor("#00E676")
        private val AMBER = Color.parseColor("#FFD166")
        private val DANGER = Color.parseColor("#FF5F6D")

        private const val MAX_LOG_CHARS = 64 * 1024
    }
}
