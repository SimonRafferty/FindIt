package uk.co.findit.satnav

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.Surface
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt
import uk.co.findit.satnav.core.LatLon

/**
 * Gyroscope and compass, for the heading between GPS positions and at a crawl. Whatever the device hasn't got is simply never reported. Works however the device is mounted.
 */
class Sensors(
    private val context: Context,
    /** Elapsed milliseconds, and degrees a second about the vertical, positive to the right. */
    private val onGyro: (Long, Double) -> Unit,
    /** Degrees from true north. */
    private val onCompass: (Double) -> Unit,
    private val here: () -> LatLon?,
) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val gyroscope: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelerometer: Sensor? = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val magnetometer: Sensor? = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    private var listening = false
    /** Which way is up, in the device's own axes: the accelerometer, smoothed over about a second. */
    private var up: FloatArray? = null
    private var field: FloatArray? = null
    private var compassMs = 0L

    val hasGyroscope: Boolean get() = gyroscope != null && accelerometer != null
    val hasCompass: Boolean get() = magnetometer != null && accelerometer != null

    fun start() {
        if (listening || accelerometer == null) return
        listening = true
        for (s in listOfNotNull(accelerometer, gyroscope, magnetometer)) {
            manager.registerListener(this, s, if (s === gyroscope) SensorManager.SENSOR_DELAY_GAME else SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() {
        if (listening) manager.unregisterListener(this)
        listening = false
        up = null
        field = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        when (e.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> up = smoothed(up, v, 0.07f)
            Sensor.TYPE_GYROSCOPE -> {
                val u = up ?: return
                val g = sqrt(u[0] * u[0] + u[1] * u[1] + u[2] * u[2])
                if (g < 5) return
                // Positive about "up" is a turn to the left.
                val rate = -Math.toDegrees(((v[0] * u[0] + v[1] * u[1] + v[2] * u[2]) / g).toDouble())
                val now = SystemClock.elapsedRealtime()
                // The sensor's own time is steadier, but a few devices count it from somewhere else.
                val own = e.timestamp / 1_000_000
                onGyro(if (abs(now - own) < 1000) own else now, rate)
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                field = smoothed(field, v, 0.2f)
                val now = SystemClock.elapsedRealtime()
                if (now - compassMs > 500) {
                    compassMs = now
                    compass()?.let(onCompass)
                }
            }
        }
    }

    private fun smoothed(old: FloatArray?, new: FloatArray, part: Float) =
        old?.also { for (i in 0..2) it[i] += (new[i] - it[i]) * part } ?: new.copyOf(3)

    /** Not from Android's fused rotation vector, which was some 57 degrees out on a phone it was tried on. */
    private fun compass(): Double? {
        val u = up ?: return null
        val r = FloatArray(9)
        if (!SensorManager.getRotationMatrix(r, null, u, field ?: return null)) return null
        // Mounted upright, forwards is out of its back; lying flat, it is towards the top of the picture.
        val upright = abs(r[8]) < 0.7f
        @Suppress("DEPRECATION") val turned = context.getSystemService(WindowManager::class.java).defaultDisplay.rotation
        val (axis, sign) = when {
            upright -> 2 to -1
            turned == Surface.ROTATION_90 -> 0 to -1
            turned == Surface.ROTATION_180 -> 1 to -1
            turned == Surface.ROTATION_270 -> 0 to 1
            else -> 1 to 1
        }
        val magnetic = Math.toDegrees(atan2((sign * r[axis]).toDouble(), (sign * r[3 + axis]).toDouble()))
        val at = here() ?: return null
        val declination = GeomagneticField(at.lat.toFloat(), at.lon.toFloat(), 0f, System.currentTimeMillis()).declination
        return (magnetic + declination + 360) % 360
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
