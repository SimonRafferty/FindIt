package uk.co.findit.satnav.trails

import uk.co.findit.satnav.core.BoundingBox
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon
import kotlin.math.cos
import kotlin.math.floor

/** Comparing lines with each other. */
object Shapes {
    fun box(lines: List<List<LatLon>>, marginM: Double = 0.0): BoundingBox? {
        val all = lines.flatten()
        if (all.isEmpty()) return null
        val dLat = marginM / 111_000
        val dLon = dLat / cos(Math.toRadians(all.maxOf { Math.abs(it.lat) })).coerceAtLeast(0.01)
        return BoundingBox(all.minOf { it.lat } - dLat, all.maxOf { it.lat } + dLat, all.minOf { it.lon } - dLon, all.maxOf { it.lon } + dLon)
    }

    fun touch(a: BoundingBox, b: BoundingBox) =
        a.minLat <= b.maxLat && b.minLat <= a.maxLat && a.minLon <= b.maxLon && b.minLon <= a.maxLon

    /** Finds quickly whether a point is within [reachM] of any of [lines]. */
    class Near(lines: List<List<LatLon>>, private val reachM: Double) {
        private class Piece(val a: LatLon, val b: LatLon)
        private val cellLat = maxOf(reachM, 50.0) / 111_195
        private val cellLon = cellLat / cos(Math.toRadians(lines.firstOrNull()?.firstOrNull()?.lat ?: 54.0)).coerceAtLeast(0.01)
        private val grid = HashMap<Long, MutableList<Piece>>()

        init {
            for (line in lines) for ((a, b) in line.zipWithNext()) {
                // Long pieces are cut up, so that one doesn't fill a huge box of squares.
                val n = (Flat.metres(a, b) / 500).toInt() + 1
                for (i in 0 until n) {
                    val p = Piece(Flat.along(a, b, i.toDouble() / n), Flat.along(a, b, (i + 1.0) / n))
                    for (y in row(minOf(p.a.lat, p.b.lat)) - 1..row(maxOf(p.a.lat, p.b.lat)) + 1)
                        for (x in column(minOf(p.a.lon, p.b.lon)) - 1..column(maxOf(p.a.lon, p.b.lon)) + 1)
                            grid.getOrPut(key(y, x)) { ArrayList() }.add(p)
                }
            }
        }

        private fun row(lat: Double) = floor(lat / cellLat).toInt()
        private fun column(lon: Double) = floor(lon / cellLon).toInt()
        private fun key(y: Int, x: Int) = y.toLong() shl 32 or (x.toLong() and 0xffffffffL)

        fun has(p: LatLon): Boolean =
            grid[key(row(p.lat), column(p.lon))]?.any { Flat.nearestOn(p, it.a, it.b).second <= reachM } == true
    }

    /** A stretch of a line, in metres from its start. */
    data class Span(val fromM: Double, val toM: Double) { val metres get() = toM - fromM }

    /** The stretches of [line] that lie within reach of [near]. */
    fun inside(line: List<LatLon>, near: Near, stepM: Double = 5.0): List<Span> {
        if (line.size < 2) return emptyList()
        val out = ArrayList<Span>()
        var from: Double? = null
        var last = 0.0
        for ((p, along) in Flat.dense(line, stepM)) {
            if (near.has(p)) { if (from == null) from = along } else { from?.let { out.add(Span(it, last)) }; from = null }
            last = along
        }
        from?.let { out.add(Span(it, last)) }
        return out.filter { it.metres > 0 }
    }

    /** How much of [lines] lies within [reachM] of [other], 0..1. */
    fun share(lines: List<List<LatLon>>, other: List<List<LatLon>>, reachM: Double): Double {
        val total = lines.sumOf { Flat.length(it) }
        if (total <= 0) return 0.0
        val near = Near(other, reachM)
        return lines.sumOf { l -> inside(l, near, 10.0).sumOf { it.metres } } / total
    }

    /** The same shape within about 25 m, driven either way. */
    fun same(a: List<List<LatLon>>, b: List<List<LatLon>>, reachM: Double = 25.0): Boolean {
        val boxA = box(a, reachM) ?: return false
        val boxB = box(b, reachM) ?: return false
        if (!touch(boxA, boxB)) return false
        val la = a.sumOf { Flat.length(it) }
        val lb = b.sumOf { Flat.length(it) }
        if (la <= 0 || lb <= 0 || maxOf(la, lb) > 1.2 * minOf(la, lb) + 50) return false
        return share(a, b, reachM) > 0.98 && share(b, a, reachM) > 0.98
    }
}
