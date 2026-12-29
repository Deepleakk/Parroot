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
 *     PARTIAL_WAKE_LOCK held here covers the case where the screen is off but
 *     the device is not yet dozing.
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
        startAsForeground()
        acquireWakeLock()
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

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(
                getString(if (held) R.string.notif_text_held else R.string.notif_text_released)
            )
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
            if (held) android.R.drawable.ic_lock_idle_low_battery
            else android.R.drawable.ic_lock_power_off,
            getString(if (held) R.string.notif_wakelock_release else R.string.notif_wakelock_hold),
            wakelockPending
        )

        // The stop action stops the service without killing the activity.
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
            android.R.drawable.ic_delete,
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
            current.release()
        } else {
            acquireWakeLock()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Parroot:session").apply {
            setReferenceCounted(false)
            // No timeout on purpose: the lock lives exactly as long as the
            // service does, and onDestroy releases it.
            acquire()
        }
    }

    companion object {
        const val CHANNEL_ID = "parroot_session"
        const val NOTIFICATION_ID = 7
        const val ACTION_STOP = "my.parroot.tool.action.STOP"
        const val ACTION_WAKELOCK = "my.parroot.tool.action.WAKELOCK"

        /** True while the service is the foreground service of this process. */
        @Volatile
        var running: Boolean = false

        fun start(context: Context) {
            val intent = Intent(context, ParrootService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            running = true
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ParrootService::class.java))
            running = false
        }
    }
}
