package uk.co.findit.satnav

import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.core.BoundingBox
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.Dimension
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.LengthUnit
import uk.co.findit.satnav.core.RoadSign
import uk.co.findit.satnav.core.TileRules
import uk.co.findit.satnav.core.TileSigns
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.core.VehicleFigures

/**
 * The size and weight limits of the map tiles, to draw as signs. Getting them out of a tile takes a second or so, once:
 * after that they are in a small file in the cache folder. Nothing here is used for planning.
 */
class LimitSigns(private val data: MapData, private val cache: File) {
    /** [complete]: false when there wasn't time for every tile. Ask again. */
    class Found(val signs: List<RoadSign>, val complete: Boolean)

    // One at a time, and away from the routing thread: a route never waits for a picture.
    private val thread = Dispatchers.IO.limitedParallelism(1)
    private val tiles = object : LinkedHashMap<String, List<RoadSign>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, List<RoadSign>>) = size > MOST
    }

    suspend fun inBox(box: BoundingBox): Found = withContext(thread) {
        val folder = data.folder(DataPart.ROUTING) ?: return@withContext Found(emptyList(), true)
        val began = SystemClock.elapsedRealtime()
        val out = ArrayList<RoadSign>()
        for ((level, tile) in TileSigns.tiles(box)) {
            currentCoroutineContext().ensureActive()
            if (SystemClock.elapsedRealtime() - began > ENOUGH_MS) return@withContext Found(out, false)
            val name = TileRules.path(level, tile)
            val file = File(folder, "tiles/$name")
            if (!file.isFile) continue // the sea
            val stamp = "$FORMAT ${file.length()} ${file.lastModified()}"
            tiles.getOrPut("$stamp $name") { read(file, File(cache, "signs/${name.replace('/', '-')}.txt"), stamp) }.filterTo(out) {
                it.at.lat in box.minLat..box.maxLat && it.at.lon in box.minLon..box.maxLon
            }
        }
        Found(out, true)
    }

    private fun read(tile: File, kept: File, stamp: String): List<RoadSign> {
        try {
            if (kept.isFile) kept.readLines().let { lines -> if (lines.first() == stamp && lines.last() == END) return lines.subList(1, lines.size - 1).map(::parse) }
        } catch (e: Exception) {
            Log.w(TAG, "Signs kept earlier can't be read", e)
        }
        val began = SystemClock.elapsedRealtime()
        val signs = try {
            TileSigns.read { GZIPInputStream(FileInputStream(tile), 1 shl 16) }
        } catch (e: Exception) {
            // Routes have their own check of the tiles, and say so.
            Log.w(TAG, "No signs from ${tile.name}", e)
            return emptyList()
        }
        Log.i(TAG, "Signs: ${signs.size} from ${tile.name} in ${SystemClock.elapsedRealtime() - began} ms")
        try {
            kept.parentFile?.mkdirs()
            kept.writeText((listOf(stamp) + signs.map(::text) + END).joinToString("\n"))
        } catch (e: IOException) {
            // Read again next time.
        }
        return signs
    }

    private fun text(s: RoadSign) = listOf(s.dimension.name, s.value, s.at.lat, s.at.lon, s.cars, s.trucks).joinToString(" ")

    private fun parse(line: String): RoadSign = line.split(' ').let { RoadSign(Dimension.valueOf(it[0]), it[1].toDouble(), LatLon(it[2].toDouble(), it[3].toDouble()), cars = it[4].toBoolean(), trucks = it[5].toBoolean()) }

    /** How a sign looks on the map. [loud]: this vehicle is over it, or it can't be ruled out. */
    data class Face(val dimension: Dimension, val text: String, val loud: Boolean) {
        val name: String get() = "limit ${dimension.name} $text $loud"
    }

    companion object {
        private const val TAG = "FindIt"
        private const val FORMAT = 1
        private const val END = "end"
        private const val MOST = 32
        private const val ENOUGH_MS = 2_000L

        fun face(s: RoadSign, v: VehicleFigures, unit: LengthUnit): Face {
            val value = s.value?.let { if (s.dimension == Dimension.WEIGHT) "${Units.tonnesText(it * 1000)}T" else Units.formatLimit(it, unit).replace(" ", "") }.orEmpty()
            return Face(s.dimension, value + if (s.unsure) "?" else "", s.matters(v))
        }
    }
}
