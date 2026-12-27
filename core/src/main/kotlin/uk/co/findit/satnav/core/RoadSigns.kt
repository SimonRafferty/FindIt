package uk.co.findit.satnav.core

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.TreeMap
import kotlin.math.floor

/** A limit to draw on the map, at the middle of the road it is on. */
class RoadSign(
    val dimension: Dimension,
    /** Null: nobody knows the figure. */
    val value: Double?,
    val at: LatLon,
    /** The figure may be wrong, or is for something the app doesn't know of the vehicle, such as its axles. */
    val unsure: Boolean = value == null,
    val cars: Boolean = true, val trucks: Boolean = true,
) {
    /** Is this vehicle over it, or can't that be ruled out? An unknown height is of no interest to a low one. */
    fun matters(v: VehicleFigures): Boolean = when {
        value != null -> (if (v.type == BaseType.HGV) trucks else cars) && v.over(dimension, value)
        dimension == Dimension.HEIGHT -> v[dimension] > LOW_M
        else -> true
    }

    companion object {
        private const val LOW_M = 2.0
        /** One limit is often on many pieces of road next to each other; a weight limit goes for a whole area. */
        private fun apartM(d: Dimension) = if (d == Dimension.WEIGHT) 300.0 else 80.0

        /** Of signs that say the same, one where they are close together. */
        fun thinned(all: List<RoadSign>): List<RoadSign> = all.groupBy { listOf(it.dimension, it.value, it.unsure, it.cars, it.trucks) }.values.flatMap { same ->
            val apart = apartM(same[0].dimension)
            val cells = HashMap<Pair<Int, Int>, ArrayList<RoadSign>>()
            same.filter { s ->
                val y = floor(s.at.lat / CELL).toInt()
                val x = floor(s.at.lon / CELL).toInt()
                val close = (-1..1).any { dy -> (-1..1).any { dx -> cells[y + dy to x + dx].orEmpty().any { Flat.metres(it.at, s.at) < apart } } }
                if (!close) cells.getOrPut(y to x) { ArrayList(2) }.add(s)
                !close
            }
        }

        /** In degrees: longer than the greatest distance above, also east to west in the north of Scotland. */
        private const val CELL = 0.006
    }
}

/**
 * Reads the size and weight limits of one map tile with their places, for drawing. A tile unpacked can be 80 MB, so
 * nothing of it is kept: it goes past twice, once for the limits and once for the roads they are on. The layout is that
 * of the engine version in [TileRules.VERSION]; there is nothing to draw from any other.
 */
object TileSigns {
    /** [open] gives the tile, unpacked, from its beginning. */
    fun read(open: () -> InputStream): List<RoadSign> {
        class Limit(val edge: Int, val dimension: Dimension, val value: Double, val cars: Boolean, val trucks: Boolean)
        val limits = ArrayList<Limit>()
        DataInputStream(open().buffered(1 shl 16)).use { input ->
            val h = TileRules.Header.read(input)
            TileRules.skip(input, h.beforeEdges + h.edges * h.edgeBytes)
            val record = ByteArray(16)
            for (i in 0 until h.limits) {
                input.readFully(record)
                val l = TileRules.limit(record) ?: continue
                limits.add(Limit((TileRules.word(record, 0) and 0x3fffff).toInt(), l.dimension, l.value, l.cars, l.trucks))
            }
        }
        if (limits.isEmpty()) return emptyList()
        val found = ArrayList<RoadSign>()
        DataInputStream(open().buffered(1 shl 16)).use { input ->
            val h = TileRules.Header.read(input)
            TileRules.skip(input, h.beforeEdges)
            // Both directions of a road have the same shape.
            val shapes = TreeMap<Int, ArrayList<Limit>>()
            val edge = ByteArray(TileRules.EDGE)
            var at = 0
            for ((number, there) in limits.groupBy { it.edge }.toSortedMap()) {
                TileRules.skip(input, (number - at).toLong() * TileRules.EDGE)
                input.readFully(edge)
                at = number + 1
                shapes.getOrPut((TileRules.word(edge, 8) and 0x1ffffff).toInt()) { ArrayList(2) }.addAll(there)
            }
            TileRules.skip(input, h.roads - (TileRules.HEADER + h.beforeEdges + at.toLong() * TileRules.EDGE))
            var read = 0L
            val head = ByteArray(16)
            for ((offset, there) in shapes) {
                if (offset < read) throw IOException("roads overlap")
                TileRules.skip(input, offset - read)
                input.readFully(head, 0, 12)
                val counts = TileRules.word(head, 8).toInt()
                val names = counts and 15
                val shape = ByteArray(counts shr 4 and 0xffff)
                TileRules.skip(input, names * 4L)
                input.readFully(shape)
                read = offset + 12L + names * 4 + shape.size
                val middle = Flat.middle(points(shape))
                for (l in there.distinctBy { listOf(it.dimension, it.value, it.cars, it.trucks) }) found.add(RoadSign(l.dimension, l.value, middle, cars = l.cars, trucks = l.trucks))
            }
        }
        return RoadSign.thinned(found)
    }

    /** The engine's shapes: differences in millionths of a degree, seven bits to a byte. */
    private fun points(shape: ByteArray): List<LatLon> {
        var i = 0
        fun next(): Int {
            var v = 0
            var shift = 0
            while (true) {
                val b = shape[i++].toInt()
                v = v or (b and 0x7f shl shift)
                shift += 7
                if (b >= 0) return v ushr 1 xor -(v and 1)
            }
        }
        val out = ArrayList<LatLon>()
        var lat = 0
        var lon = 0
        while (i < shape.size) {
            lat += next()
            lon += next()
            out.add(LatLon(lat / 1e6, lon / 1e6))
        }
        return out
    }

    /** Every tile that a box touches, as level and number. */
    fun tiles(box: BoundingBox): List<Pair<Int, Int>> = listOf(0 to 4.0, 1 to 1.0, 2 to 0.25).flatMap { (level, size) ->
        val across = (360 / size).toInt()
        (floor((box.minLat + 90) / size).toInt()..floor((box.maxLat + 90) / size).toInt()).flatMap { row ->
            (floor((box.minLon + 180) / size).toInt()..floor((box.maxLon + 180) / size).toInt()).map { level to row * across + it }
        }
    }
}
