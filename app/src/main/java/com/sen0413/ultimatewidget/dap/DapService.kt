package com.sen0413.ultimatewidget.dap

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
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import com.sen0413.ultimatewidget.R
import com.sen0413.ultimatewidget.ui.DapActivity

/**
 * Keeps the app alive while songs are downloaded and served to the player, with a notification
 * that shows progress and a Stop button.
 */
class DapService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            DapHub.stop(this)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel(this)
        val notification = build(this, getString(R.string.dap_notification_working))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dap:sync")
                ?.apply { setReferenceCounted(false); acquire(2 * 60 * 60 * 1000L) }
        }
        if (multicast == null) {
            multicast = applicationContext.getSystemService(WifiManager::class.java)
                ?.createMulticastLock("dap:discovery")
                ?.apply { setReferenceCounted(false); acquire() }
        }
        if (wifiLock == null) {
            // Without this Android puts Wi-Fi to sleep when the screen is off: slow transfers and dropped connections.
            @Suppress("DEPRECATION")
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dap:wifi")
                ?.apply { setReferenceCounted(false); acquire() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        runCatching { multicast?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
        wake = null
        multicast = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "dap_sync"
        private const val NOTIFICATION_ID = 4132
        private const val ACTION_STOP = "com.sen0413.ultimatewidget.dap.STOP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, DapService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DapService::class.java))
        }

        fun update(context: Context, text: String) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.notify(NOTIFICATION_ID, build(context, text))
            }
        }

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.dap_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }

        private fun build(context: Context, text: String): Notification {
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, DapActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val stop = PendingIntent.getService(
                context, 1, Intent(context, DapService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_playlist)
                .setContentTitle(context.getString(R.string.dap_notification_title))
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.dap_stop), stop).build())
                .build()
        }
    }
}
