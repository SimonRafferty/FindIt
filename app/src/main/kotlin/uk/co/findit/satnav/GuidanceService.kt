package uk.co.findit.satnav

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
import android.util.Log

/**
 * Lets guidance carry on with the screen off or another app in front: Android then keeps the app
 * running and its GPS on. It does nothing itself. Its notification never says where the drive goes.
 */
class GuidanceService : Service() {
    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(NOTE_ID, notification())
        } catch (e: RuntimeException) {
            // Refused from the background, or without the location permission. The route is kept, and goes on when the app is opened.
            Log.w("FindIt", "Guidance can't run in the background", e)
            stopSelf()
            return START_NOT_STICKY
        }
        // With the screen off the processor would doze between two positions, and an instruction would come late.
        if (awake == null) {
            awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FindIt:guidance").apply { acquire(LONGEST_MS) }
        }
        return START_NOT_STICKY
    }

    /** The app has been swiped away: the driver is done with it. The route is there again when it is next opened. */
    override fun onTaskRemoved(rootIntent: Intent?) = (application as FindItApp).model.sweptAway()

    override fun onDestroy() {
        awake?.takeIf { it.isHeld }?.release()
        awake = null
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Guidance is running", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_note).setContentTitle("FindIt is guiding you")
            .setCategory(Notification.CATEGORY_NAVIGATION).setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true).setShowWhen(false).setContentIntent(open).build()
    }

    companion object {
        private const val CHANNEL = "guidance"
        private const val NOTE_ID = 40
        /** Longer than any day's drive. */
        private const val LONGEST_MS = 16 * 3_600_000L

        /** Only while the app is on the screen: Android refuses it otherwise. */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, GuidanceService::class.java))
            } catch (e: RuntimeException) {
                Log.w("FindIt", "Guidance can't run in the background", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GuidanceService::class.java))
        }
    }
}
