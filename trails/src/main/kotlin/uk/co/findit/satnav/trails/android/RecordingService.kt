package uk.co.findit.satnav.trails.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.trails.TrailRecorder

/**
 * Keeps a recording going with the screen off or another app in front. It only feeds positions to the
 * [TrailRecorder] that the app has put in [recorder]; the recorder keeps the file. One position a
 * second, from GPS only, and nothing at all unless a recording is running: that is all the battery it
 * uses.
 */
class RecordingService : Service(), LocationListener {
    private var listening = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val note = notification()
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(NOTE_ID, note)
        } catch (e: RuntimeException) {
            // Newer Androids refuse this from the background. The recording is safe in its file, and goes
            // on when the app is next opened.
            stopSelf()
            return START_NOT_STICKY
        }
        if (recorder?.state != TrailRecorder.State.RECORDING) { stopSelf(); return START_NOT_STICKY }
        listen()
        return START_STICKY
    }

    @SuppressLint("MissingPermission") // the app starts this only once it may use GPS; refusals are caught
    private fun listen() {
        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (listening || LocationManager.GPS_PROVIDER !in manager.allProviders) return
        try {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, this, Looper.getMainLooper())
            listening = true
        } catch (e: SecurityException) { stopSelf() }
    }

    override fun onLocationChanged(l: Location) {
        val r = recorder
        if (r == null || r.state != TrailRecorder.State.RECORDING) { stopSelf(); return }
        val fix = Fix(
            LatLon(l.latitude, l.longitude), l.time, l.elapsedRealtimeNanos / 1_000_000, if (l.hasSpeed()) l.speed.toDouble() else null,
            if (l.hasBearing()) l.bearing.toDouble() else null, if (l.hasAccuracy()) l.accuracy.toDouble() else null,
        )
        deliver { r.add(fix, if (l.hasAltitude()) l.altitude else null) }
    }

    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    override fun onDestroy() {
        if (listening) (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        listening = false
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Recording a trail", NotificationManager.IMPORTANCE_LOW))
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.presence_video_online).setContentTitle("Recording a trail").setOngoing(true).setContentIntent(open).build()
    }

    companion object {
        private const val CHANNEL = "recording"
        private const val NOTE_ID = 41

        /** Set by the app as soon as it has made its [TrailRecorder], and before [start]. */
        @Volatile var recorder: TrailRecorder? = null

        /** Runs work on the thread that owns the recorder. The app sets this to its background thread. */
        @Volatile var deliver: (() -> Unit) -> Unit = { it() }

        /** After Record, Resume, or finding an unfinished recording. Call it while the app is on screen. */
        fun start(context: Context) { context.startForegroundService(Intent(context, RecordingService::class.java)) }

        fun stop(context: Context) { context.stopService(Intent(context, RecordingService::class.java)) }
    }
}
