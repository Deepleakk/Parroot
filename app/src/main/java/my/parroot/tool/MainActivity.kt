package my.parroot.tool

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import my.parroot.tool.abi.AbiCatalog
import my.parroot.tool.proot.PreinstallManager
import my.parroot.tool.proot.ProotRunner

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
            appendLog("[IZIN] Parroot butuh akses penyimpanan (sdcard).")
            appendLog("[IZIN] Rootfs dan proot disimpan di penyimpanan aplikasi,")
            appendLog("[IZIN] dan /sdcard di-mount ke dalam sistem Linux-nya.")
            appendLog("[IZIN] Kalau izin ditolak, aplikasi akan keluar.")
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
        if (requestCode != REQUEST_STORAGE) return
        if (hasStorageAccess()) {
            enterApp()
        } else {
            exitApp("Izin penyimpanan ditolak.")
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
                exitApp("Izin 'All files access' tidak diberikan.")
            }
        }
    }

    private fun enterApp() {
        if (appReady) return
        appReady = true

        btnPreinstall.isEnabled = true
        btnRunProot.isEnabled = true

        val abi = AbiCatalog.detected()
        tvAbi.text = "ABI: $abi\nDidukung: ${AbiCatalog.supportedListText()}"

        appendLog("[OK] Izin penyimpanan diberikan.")
        appendLog("ABI perangkat: $abi")
        appendLog("APK mendukung: ${AbiCatalog.supportedListText()} (universal termasuk)")
        appendLog("Rootfs terpasang: ${preinstallManager.isInstalled()}")

        btnPreinstall.setOnClickListener { startPreinstall() }
        btnRunProot.setOnClickListener { startProotTest() }
    }

    private fun exitApp(reason: String) {
        appendLog("[ERR] $reason")
        appendLog("[EXIT] Aplikasi keluar.")
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        tvAbi.text = getString(R.string.perm_denied)
        finish()
    }

    // ----------------------------------------------------------------- main

    private fun startPreinstall() {
        if (guardBusy()) return

        val abi = AbiCatalog.detected()
        if (abi == AbiCatalog.UNKNOWN) {
            appendLog(
                "[ERR] Arsitektur perangkat tidak didukung: " +
                    android.os.Build.SUPPORTED_ABIS.joinToString(", ")
            )
            return
        }

        val source = AbiCatalog.rootfs(abi)
        if (source == null) {
            appendLog("[ERR] Tidak ada URL rootfs untuk ABI $abi.")
            return
        }

        activeJob = lifecycleScope.launch {
            setButtonsEnabled(false)
            appendLog("Mulai preinstall untuk ABI: $abi (${source.label})")
            appendLog("URL: ${source.url}")

            val result = preinstallManager.installRootfs(abi) { progress ->
                val pctText = progress.percent?.let { " ($it%)" } ?: ""
                runOnUiThread { appendLog("${progress.stage}$pctText") }
            }

            when (result) {
                is PreinstallManager.StepResult.Success -> {
                    appendLog("[OK] Rootfs siap di: ${result.rootfsDir.absolutePath}")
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
            appendLog("[ERR] Rootfs belum terpasang. Tekan 'Preinstall Rootfs' dulu.")
            return
        }

        activeJob = lifecycleScope.launch {
            setButtonsEnabled(false)
            appendLog("Menjalankan proot...")

            prootRunner.runCommand(
                preinstallManager.rootfsDir,
                "uname -a && cat /etc/os-release 2>/dev/null || true"
            ).collect { line -> appendLog(line) }

            setButtonsEnabled(true)
        }
    }

    private fun guardBusy(): Boolean {
        if (activeJob?.isActive == true) {
            appendLog("Masih ada proses yang berjalan...")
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
    }
}
