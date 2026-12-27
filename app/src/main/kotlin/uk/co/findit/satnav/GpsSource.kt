package uk.co.findit.satnav

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.LatLon

/** Plain LocationManager GPS: no Google Play services. */
class GpsSource(context: Context, private val onFix: (Fix) -> Unit) : LocationListener {
    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var listening = false

    /** The caller must already hold the fine-location permission. */
    @SuppressLint("MissingPermission")
    fun start() {
        if (listening || LocationManager.GPS_PROVIDER !in manager.allProviders) return
        // Nothing between positions: every one the receiver makes, as fast as it makes them.
        manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, this, Looper.getMainLooper())
        listening = true
    }

    fun stop() {
        if (listening) manager.removeUpdates(this)
        listening = false
    }

    /** True if the device has GPS but location is turned off. */
    fun switchedOff(): Boolean = LocationManager.GPS_PROVIDER in manager.allProviders &&
        !manager.isProviderEnabled(LocationManager.GPS_PROVIDER)

    override fun onLocationChanged(location: Location) {
        onFix(
            Fix(
                position = LatLon(location.latitude, location.longitude),
                utcMillis = location.time,
                elapsedMillis = location.elapsedRealtimeNanos / 1_000_000,
                speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
                bearingDeg = if (location.hasBearing()) location.bearing.toDouble() else null,
                accuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
            ),
        )
    }

    // These have no default implementation before Android 11: leaving them out crashes there.
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
}
