package my.parroot.tool.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import my.parroot.tool.MainActivity
import my.parroot.tool.R
import my.parroot.tool.proot.TerminalSession

/**
 * Foreground service that keeps a proot session from being killed.
 *
 * Two separate things are being fought here:
 *
 *  1. **Process priority.** Android reclaims background processes freely; a
 *     foreground service with a visible notification puts us in the
 *     "foreground" oomadj bucket, so the kernel leaves us alone.
 *  2. **Doze.** Even an unsuspended process stops getting CPU once the device
 *     is idle, unless the battery-optimisation exemption is granted. The
 *     PARTIAL_WAKE_LOCK is opt-in: it starts released so the notification can
 *     report "wakelock released" until the user asks to hold it.
 *
 * Starting the service is idempotent: calling [start] while it already runs
 * just bumps the notification.
 */
class ParrootService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        wakelockHeld = false
        // Default is released: foreground priority alone is enough for most
        // sessions, and holding a wakelock burns battery until asked.
        startAsForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                TerminalSession.stopActive()
                stopSelf()
                return START_NOT_STICKY
            }
            // Independent of Stop: the session keeps running at foreground
            // priority, only the wakelock is dropped (screen off, device
            // idle -> the kernel may suspend us). Pressing it again re-takes it.
            ACTION_WAKELOCK -> toggleWakeLock()
            ACTION_SET_WAKELOCK -> {
                if (intent.getBooleanExtra(EXTRA_HOLD, false)) acquireWakeLock() else releaseWakeLock()
            }
            ACTION_REFRESH -> Unit
        }
        // Re-shown on every start so the notification reflects the newest state.
        startAsForeground()
        return START_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
        wakelockHeld = false
        running = false
        super.onDestroy()
    }

    // ------------------------------------------------------------- internals

    private fun startAsForeground() {
        val notification = buildNotification()
        // The typed overload is only valid from API 34, where declaring a
        // foregroundServiceType became mandatory; below that the plain call
        // is what the platform expects.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val held = wakeLock?.isHeld == true
        val count = TerminalSession.runningCount()
        val textRes = if (held) R.plurals.notif_text_held else R.plurals.notif_text_released

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_parroot)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(resources.getQuantityString(textRes, count, count))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openApp)

        // Toggle the wakelock without touching the session itself. Placed
        // next to Stop so both session controls sit in the same row.
        val wakelockIntent = Intent(this, ParrootService::class.java).apply {
            action = ACTION_WAKELOCK
        }
        val wakelockPending = PendingIntent.getService(
            this,
            2,
            wakelockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(
            if (held) R.drawable.ic_wakelock_release else R.drawable.ic_wakelock_hold,
            getString(if (held) R.string.notif_wakelock_release else R.string.notif_wakelock_hold),
            wakelockPending
        )

        // The stop action stops the session; the service stops with it.
        val stopIntent = Intent(this, ParrootService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(
            R.drawable.ic_stop,
            getString(R.string.notif_stop),
            stopPending
        )

        return builder.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    /** Drops the wakelock if it is held, takes it back if it is not. */
    private fun toggleWakeLock() {
        val current = wakeLock
        if (current != null && current.isHeld) {
            releaseWakeLock()
        } else {
            acquireWakeLock()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakelockHeld = true
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Parroot:session").apply {
            setReferenceCounted(false)
            // No timeout on purpose: the lock lives exactly as long as the
            // user leaves it held, and onDestroy releases it.
            acquire()
        }
        wakelockHeld = true
    }

    private fun releaseWakeLock() {
        val current = wakeLock
        if (current != null && current.isHeld) current.release()
        wakelockHeld = false
    }

    companion object {
        const val CHANNEL_ID = "parroot_session"
        const val NOTIFICATION_ID = 7
        const val ACTION_STOP = "my.parroot.tool.action.STOP"
        const val ACTION_WAKELOCK = "my.parroot.tool.action.WAKELOCK"
        const val ACTION_SET_WAKELOCK = "my.parroot.tool.action.SET_WAKELOCK"
        const val ACTION_REFRESH = "my.parroot.tool.action.REFRESH"
        const val EXTRA_HOLD = "hold"

        /** True while the service is the foreground service of this process. */
        @Volatile
        var running: Boolean = false

        /** Mirrors the current wakelock state for the More panel checkmark. */
        @Volatile
        var wakelockHeld: Boolean = false

        fun setWakelock(context: Context, hold: Boolean): Boolean {
            if (!running) {
                wakelockHeld = false
                return false
            }
            val app = context.applicationContext
            val intent = Intent(app, ParrootService::class.java).apply {
                action = ACTION_SET_WAKELOCK
                putExtra(EXTRA_HOLD, hold)
            }
            return try {
                app.startService(intent)
                true
            } catch (e: Exception) {
                // Service torn down between the flag check and the call.
                false
            }
        }

        fun start(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, ParrootService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(intent)
            } else {
                app.startService(intent)
            }
            running = true
        }

        /** Rebuilds the notification when the running-session count changes. */
        fun refresh(context: Context) {
            if (!running) return
            val app = context.applicationContext
            val intent = Intent(app, ParrootService::class.java).apply {
                action = ACTION_REFRESH
            }
            try {
                app.startService(intent)
            } catch (e: Exception) {
                // Service was torn down between the flag check and the call.
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            app.stopService(Intent(app, ParrootService::class.java))
            running = false
        }
    }
}
