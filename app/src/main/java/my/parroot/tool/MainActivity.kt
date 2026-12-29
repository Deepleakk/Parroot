package my.parroot.tool

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import my.parroot.tool.abi.AbiCatalog
import my.parroot.tool.proot.PreinstallManager
import my.parroot.tool.proot.ProotRunner
import my.parroot.tool.service.ParrootService

/**
 * Entry point. Nothing in the app is usable until storage access is granted:
 * the rootfs and the proot tree both live in app-private storage, and proot
 * bind-mounts /sdcard, so without the permission the app would only ever
 * fail later. If the user refuses, the app closes itself.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var btnPreinstall: Button
    private lateinit var btnRunProot: Button
    private lateinit var tvAbi: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var tvLog: TextView

    private lateinit var preinstallManager: PreinstallManager
    private lateinit var prootRunner: ProotRunner

    private var activeJob: Job? = null
    private var appReady = false
    private var awaitingSettings = false
    private var awaitingBatterySettings = false
    private var sessionServiceStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        preinstallManager = PreinstallManager(this)
        prootRunner = ProotRunner(this)

        btnPreinstall = findViewById(R.id.btnPreinstall)
        btnRunProot = findViewById(R.id.btnRunProot)
        tvAbi = findViewById(R.id.tvAbi)
        logScrollView = findViewById(R.id.logScrollView)
        tvLog = findViewById(R.id.tvLog)

        btnPreinstall.isEnabled = false
        btnRunProot.isEnabled = false

        if (hasStorageAccess()) {
            enterApp()
        } else {
            tvLog.text = ""
            tvAbi.text = getString(R.string.perm_needed)
            appendLog("[PERM] Parroot needs storage access (sdcard).")
            appendLog("[PERM] The rootfs and proot live in app-private storage,")
            appendLog("[PERM] and /sdcard is bind-mounted into the Linux system.")
            appendLog("[PERM] If the permission is denied the app will exit.")
            requestStorageAccess()
        }
    }

    // ------------------------------------------------------------ permission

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

        btnPreinstall.isEnabled = true
        btnRunProot.isEnabled = true

        val abi = AbiCatalog.detected()
        tvAbi.text = "ABI: $abi\nSupported: ${AbiCatalog.supportedListText()}"

        appendLog("[OK] Storage permission granted.")
        appendLog("Version: ${versionLabel()}")
        appendLog("Device ABI: $abi")
        appendLog("APK covers: ${AbiCatalog.supportedListText()} (universal included)")
        appendLog("Rootfs installed: ${preinstallManager.isInstalled()}")

        btnPreinstall.setOnClickListener { startPreinstall() }
        btnRunProot.setOnClickListener { startProotTest() }

        // Second gate: notification permission (Android 13+) and the
        // battery-optimisation exemption. Both are optional in the sense that
        // refusing either does not close the app - it only weakens background
        // survival, so we log what was lost and carry on.
        requestNotificationPermission()
    }

    private fun exitApp(reason: String) {
        appendLog("[ERR] $reason")
        appendLog("[EXIT] App exiting.")
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        tvAbi.text = getString(R.string.perm_denied)
        finish()
    }

    /** The branded version, e.g. `i-love-parrot-v1.4`. */
    private fun versionLabel(): String {
        val name = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }
        return "i-love-parrot-v$name"
    }

    // ------------------------------------- notification + battery exemption

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            appendLog("[PERM] Parroot needs the notification permission:")
            appendLog("[PERM] that notification is what keeps the Linux session")
            appendLog("[PERM] alive while the screen is off (wakelock + service).")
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
     * The "battery one": Doze and App Standby suspend the process when the
     * screen is off, which kills the session no matter how alive the service
     * claims to be. Without this exemption the app only survives with the
     * screen on.
     */
    private fun requestBatteryExemption() {
        if (isIgnoringBatteryOptimizations()) {
            logBatteryState()
            startSessionService()
            return
        }

        appendLog("[PERM] Android kills apps while the screen is off (Doze).")
        appendLog("[PERM] Without the exemption the Linux session dies with the battery.")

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
        // Doze does not exist before API 23, so there is nothing to be
        // exempt from - calling the method there would be a NoSuchMethodError.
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
            // Some OEMs block the direct prompt; fall back to the list where
            // the user has to find us by hand.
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

    // ----------------------------------------------------------------- main

    private fun startPreinstall() {
        if (guardBusy()) return

        val abi = AbiCatalog.detected()
        if (abi == AbiCatalog.UNKNOWN) {
            appendLog(
                "[ERR] Unsupported device architecture: " +
                    android.os.Build.SUPPORTED_ABIS.joinToString(", ")
            )
            return
        }

        val source = AbiCatalog.rootfs(abi)
        if (source == null) {
            appendLog("[ERR] No rootfs URL for ABI $abi.")
            return
        }

        activeJob = lifecycleScope.launch {
            setButtonsEnabled(false)
            appendLog("Starting preinstall for ABI: $abi (${source.label})")
            appendLog("URL: ${source.url}")

            val result = preinstallManager.installRootfs(abi) { progress ->
                val pctText = progress.percent?.let { " ($it%)" } ?: ""
                runOnUiThread { appendLog("${progress.stage}$pctText") }
            }

            when (result) {
                is PreinstallManager.StepResult.Success -> {
                    appendLog("[OK] Rootfs ready at: ${result.rootfsDir.absolutePath}")
                }
                is PreinstallManager.StepResult.Error -> {
                    appendLog("[ERR] ${result.message}")
                }
                is PreinstallManager.StepResult.Progress -> Unit
            }

            setButtonsEnabled(true)
        }
    }

    private fun startProotTest() {
        if (guardBusy()) return

        if (!preinstallManager.isInstalled()) {
            appendLog("[ERR] Rootfs not installed yet. Press 'Preinstall Rootfs' first.")
            return
        }

        activeJob = lifecycleScope.launch {
            setButtonsEnabled(false)
            appendLog("Running proot...")

            prootRunner.runCommand(
                preinstallManager.rootfsDir,
                "uname -a && cat /etc/os-release 2>/dev/null || true"
            ).collect { line -> appendLog(line) }

            setButtonsEnabled(true)
        }
    }

    private fun guardBusy(): Boolean {
        if (activeJob?.isActive == true) {
            appendLog("Another process is still running...")
            return true
        }
        return false
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        btnPreinstall.isEnabled = enabled
        btnRunProot.isEnabled = enabled
    }

    private fun appendLog(message: String) {
        tvLog.append("$message\n")
        logScrollView.post {
            logScrollView.fullScroll(ScrollView.FOCUS_DOWN)
        }
    }

    override fun onDestroy() {
        activeJob?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_STORAGE = 41
        private const val REQUEST_ALL_FILES = 42
        private const val REQUEST_NOTIFICATIONS = 43
        private const val REQUEST_BATTERY = 44
    }
}
