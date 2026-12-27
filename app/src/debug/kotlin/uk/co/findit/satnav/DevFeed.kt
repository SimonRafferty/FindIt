package uk.co.findit.satnav

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONArray
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.Gpx
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.online.Feed
import uk.co.findit.satnav.online.FeedNews
import uk.co.findit.satnav.online.Http
import uk.co.findit.satnav.online.KeyName
import uk.co.findit.satnav.online.LiveItem
import uk.co.findit.satnav.online.Secret

/**
 * Debug builds and the PC emulator's only: feed positions from adb (see app/README.md). [Request.positions] is null to
 * go back to the real GPS.
 */
object DevFeed {
    /** How many times longer than usual to wait for the voice: the emulator is very slow. */
    const val PATIENCE = 30

    class Request(val positions: Flow<Fix>?)

    fun read(context: Context, intent: Intent): Request? = try {
        when {
            intent.hasExtra("fix") -> Request(fixed(intent.getStringExtra("fix")!!, intent.getLongExtra("time", 0)))
            intent.hasExtra("gpx") -> Request(
                replay(
                    File(context.getExternalFilesDir(null), intent.getStringExtra("gpx")!!),
                    intent.getFloatExtra("rate", 1f),
                ),
            )
            intent.getBooleanExtra("stopfeed", false) -> Request(null)
            else -> null
        }
    } catch (e: Exception) {
        Log.w("FindIt", "Bad position feed request", e)
        null
    }

    /** Made-up closures from the file dev-live.json in the app's own folder: a list of saved [LiveItem]s. */
    fun feeds(context: Context): List<Feed> = listOf(
        object : Feed {
            override val id = "dev"
            override val title = "Made-up closures (test builds only)"
            override val credit = "None"
            override val key: KeyName? = null

            override fun fetch(http: Http, key: Secret?, now: Instant): FeedNews {
                val file = File(context.getExternalFilesDir(null), "dev-live.json")
                val list = if (file.exists()) JSONArray(file.readText()) else JSONArray()
                return FeedNews(List(list.length()) { LiveItem.fromJson(list.getJSONObject(it)) }, now)
            }
        },
    )

    /** In place of the microphone: ears-0.wav, ears-1.wav, ... (16 kHz mono) from the app's own folder, the next one each time a sentence is wanted, with silence behind it. */
    fun ears(context: Context): Ears.Source? {
        val folder = context.getExternalFilesDir(null)
        if (!File(folder, "ears-0.wav").exists()) return null
        return object : Ears.Source {
            private var number = 0
            private var sound = load()
            private var at = 0

            private fun load() = File(folder, "ears-$number.wav").takeIf { it.exists() }?.readBytes()?.drop(44)?.toByteArray() ?: ByteArray(0)
            override fun start() = Unit
            override fun read(into: ShortArray): Int {
                for (i in into.indices) into[i] = if (at + 1 < sound.size) ((sound[at++].toInt() and 255) or (sound[at++].toInt() shl 8)).toShort() else 0
                Thread.sleep(10)
                return into.size
            }
            override fun skip() {
                number++
                sound = load()
                at = 0
            }
            override fun close() = Unit
        }
    }

    /** "lat,lon,bearing,kmh" repeated once a second, optionally starting at a given UTC time. */
    private fun fixed(spec: String, startUtc: Long): Flow<Fix> {
        val (lat, lon, bearing, kmh) = spec.split(',').map { it.trim().toDouble() }
        val started = SystemClock.elapsedRealtime()
        val base = if (startUtc > 0) startUtc else System.currentTimeMillis()
        return flow {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                emit(Fix(LatLon(lat, lon), base + now - started, now, kmh / 3.6, bearing, 5.0))
                delay(1000)
            }
        }
    }

    /** Plays a GPX track at its recorded pace (1 point a second if it has no times). */
    private fun replay(file: File, rate: Float): Flow<Fix> {
        val points = file.inputStream().use { Gpx.read(it) }
        return flow {
            var previous = points.firstOrNull() ?: return@flow
            var bearing = 0.0
            for (point in points) {
                val step = previous.utcMillis?.let { from -> point.utcMillis?.minus(from) } ?: 1000L
                val metres = Geo.distanceMetres(previous.position, point.position)
                if (metres > 1) bearing = Geo.bearingDegrees(previous.position, point.position)
                delay((step.coerceIn(0, 10_000) / rate.coerceAtLeast(0.1f)).toLong())
                emit(
                    Fix(
                        point.position, point.utcMillis ?: System.currentTimeMillis(), SystemClock.elapsedRealtime(),
                        if (step > 0) metres / (step / 1000.0) else 0.0, bearing, 5.0,
                    ),
                )
                previous = point
            }
        }
    }
}
