package uk.co.findit.satnav

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/** Keeps the app, the processor and the Wi-Fi awake while something goes to or comes from a nearby device. It does nothing itself. */
class NearbyService : Service() {
    private var awake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(NOTE_ID, notification())
        } catch (e: RuntimeException) {
            Log.w("FindIt", "Sharing can't run in the background", e)
            stopSelf()
            return START_NOT_STICKY
        }
        up = true
        // It was over before this had begun. Android ends the app if it is stopped any earlier.
        if (!wanted) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (awake == null) awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FindIt:nearby").apply { acquire(LONGEST_MS) }
        @Suppress("DEPRECATION") // the newer kind only works with the screen on
        if (wifi == null) wifi = runCatching {
            applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FindIt:nearby").apply { acquire() }
        }.getOrNull()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        up = false
        awake?.takeIf { it.isHeld }?.release()
        runCatching { wifi?.takeIf { it.isHeld }?.release() }
        awake = null
        wifi = null
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Sharing with a nearby device", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_note).setContentTitle("FindIt is sharing with a nearby device")
            .setOngoing(true).setShowWhen(false).setContentIntent(open).build()
    }

    companion object {
        private const val CHANNEL = "nearby"
        private const val NOTE_ID = 41
        private const val LONGEST_MS = 4 * 3_600_000L

        // Both only on the main thread.
        private var wanted = false
        private var up = false

        /** False if Android doesn't let it: not on the screen. */
        fun start(context: Context): Boolean {
            wanted = true
            return try {
                context.startForegroundService(Intent(context, NearbyService::class.java))
                true
            } catch (e: RuntimeException) {
                Log.w("FindIt", "Sharing can't run in the background", e)
                false
            }
        }

        fun stop(context: Context) {
            wanted = false
            if (up) context.stopService(Intent(context, NearbyService::class.java))
        }
    }
}
