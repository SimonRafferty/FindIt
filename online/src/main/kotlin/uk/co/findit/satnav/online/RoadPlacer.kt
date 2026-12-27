package uk.co.findit.satnav.online

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.EngineError
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Polyline
import uk.co.findit.satnav.core.RouteEngine

/** A piece of one of our own roads. [dirs]: 1 along [headingDeg], 3 both ways (as in the closure files). */
class PlacedPiece(val way: Long, val at: LatLon, val headingDeg: Int, val dirs: Int, val line: List<LatLon>)

/**
 * Finds the road of our map that a [LiveItem] is about. A road counts only when it has the published
 * name or number (a slip road: is a slip road), lies on the published line and runs the way the closed traffic
 * goes. Anything less sure is left out: it is better to miss a closure than to shut the wrong road.
 */
class RoadPlacer(
    private val engine: RouteEngine,
    /** Pieces the tile build cut ways into (way-splits.json). */
    private val splits: Map<Long, Long>,
) {
    private class Found(
        val way: Long, val names: Set<String>, val ramp: Boolean, val twoWay: Boolean, val line: List<LatLon>,
        /** How much of the road from junction to junction [line] covers, 0 to 1. */
        val share: Double,
    ) {
        val metres = Flat.length(line)
    }

    fun place(item: LiveItem): List<PlacedPiece> {
        val names = item.roads.map { plain(it) }.filter { it.isNotEmpty() }.toSet()
        if (names.isEmpty() && !item.slip) return emptyList()
        val pieces = if (item.lines.isNotEmpty()) item.lines.flatMap { along(item, it, names) } else item.point?.let { beside(item, it, names) }.orEmpty()
        // Tracing a two-way road in both directions finds it twice.
        return pieces.distinctBy { p -> listOf(p.way, p.dirs, if (p.dirs == 3) 0 else (p.headingDeg + 45) / 90 % 4, Math.round(p.at.lat * 1e4), Math.round(p.at.lon * 1e4)) }
    }

    private fun right(f: Found, item: LiveItem, names: Set<String>): Boolean =
        if (item.slip) f.ramp else !f.ramp && f.names.any { it in names }

    private fun along(item: LiveItem, line: List<LatLon>, names: Set<String>): List<PlacedPiece> {
        val ways: List<Pair<List<LatLon>, Boolean>> = if (item.travel.both) listOf(line to false, line.reversed() to false) else {
            val turn = item.travel.bearing?.let { angle(Flat.heading(line.first(), line.last()), it) }
            when {
                turn != null && turn <= 70 -> listOf(line to false)
                turn != null && turn >= 110 -> listOf(line.reversed() to false)
                // The words don't settle it. The order of the points does, but only where the road is one-way.
                item.travel.alongLine -> listOf(line to true)
                else -> return emptyList()
            }
        }
        return ways.flatMap { (way, oneWayOnly) ->
            val found = trace(way)
            // An end that only reaches a little into the next road doesn't close it: published lines are some metres off.
            val inner = found.filterIndexed { i, f -> i in 1 until found.lastIndex || f.metres >= SHORT_M && (f.share >= SHARE || f.metres >= LONG_M) }
                .ifEmpty { listOfNotNull(found.maxByOrNull { it.metres }) }
            inner.filter { f ->
                val m = middle(f.line) ?: return@filter false
                val near = Flat.project(m.first, way)
                right(f, item, names) && near.offM <= OFF_LINE_M && angle(near.headingDeg, m.second) <= 45 && !(oneWayOnly && f.twoWay)
            }.map { piece(it, item) }
        }
    }

    /** Only a point is known: try the roads through it in the directions that fit. */
    private fun beside(item: LiveItem, p: LatLon, names: Set<String>): List<PlacedPiece> {
        val wanted = item.travel.bearing
        if (!item.travel.both && wanted == null) return emptyList()
        val hits = (0 until 360 step 30).filter { item.travel.both || angle(it, wanted!!) <= 75 }.flatMap { h ->
            trace(listOf(p, Flat.offset(p, h.toDouble(), 15.0))).filter { f ->
                val m = middle(f.line)
                m != null && right(f, item, names) && angle(m.second, h) <= 45 && (item.travel.both || angle(m.second, wanted!!) <= 75)
            }
        }.map { it to Flat.project(p, it.line).offM }.filter { it.second <= OFF_POINT_M }.sortedBy { it.second }
        val best = hits.firstOrNull()?.first ?: return emptyList()
        val heading = middle(best.line)!!.second
        // A slip road has no name to go by: two different ones nearby can't be told apart.
        if (item.slip && hits.map { it.first.way }.distinct().size > 1) return emptyList()
        val other = if (item.travel.both && !best.twoWay) hits.map { it.first }.firstOrNull { angle(middle(it.line)!!.second, heading) >= 120 } else null
        return listOfNotNull(best, other).map { piece(it, item) }
    }

    private fun piece(f: Found, item: LiveItem): PlacedPiece {
        val (at, heading) = middle(f.line)!!
        return PlacedPiece(f.way, at, heading, if (item.travel.both && f.twoWay) 3 else 1, f.line)
    }

    /** The roads along a line, in the direction it is given: one-way streets only the right way. */
    private fun trace(line: List<LatLon>): List<Found> {
        val request = JSONObject().put("encoded_polyline", Polyline.encode(line, 1e6)).put("shape_match", "map_snap").put("costing", "auto")
            .put("costing_options", JSONObject().put("auto", JSONObject().put("ignore_restrictions", true)))
            .put("trace_options", JSONObject().put("search_radius", 30).put("gps_accuracy", 10))
            .put("filters", JSONObject().put("action", "include").put("attributes", JSONArray(FIELDS)))
        return try {
            val answer = JSONObject(engine.traceAttributes(request.toString()))
            val shape = Polyline.decode(answer.getString("shape"), 1e6)
            answer.many("edges").mapNotNull { e ->
                val part = shape.subList(e.optInt("begin_shape_index", 0), minOf(e.optInt("end_shape_index", shape.lastIndex), shape.lastIndex) + 1)
                val way = e.getLong("way_id")
                if (Flat.length(part) < 1) null else Found(
                    splits[way] ?: way, e.optJSONArray("names")?.let { n -> (0 until n.length()).map { plain(n.getString(it)) } }.orEmpty().toSet(),
                    e.optString("use") == "ramp", e.optString("traversability") == "both", part.toList(),
                    // Given only for a road that isn't covered whole.
                    e.optDouble("target_percent_along", 1.0) - e.optDouble("source_percent_along", 0.0),
                )
            }
        } catch (e: EngineError) {
            emptyList() // nothing there
        } catch (e: JSONException) {
            emptyList()
        } catch (e: IndexOutOfBoundsException) {
            emptyList()
        } catch (e: IllegalArgumentException) {
            emptyList()
        }
    }

    private fun middle(line: List<LatLon>): Pair<LatLon, Int>? {
        val half = Flat.length(line) / 2
        var run = 0.0
        for ((a, b) in line.zipWithNext()) {
            val d = Flat.metres(a, b)
            if (d > 0 && run + d >= half) {
                val t = (half - run) / d
                return LatLon(a.lat + t * (b.lat - a.lat), a.lon + t * (b.lon - a.lon)) to Flat.heading(a, b)
            }
            run += d
        }
        return null
    }

    companion object {
        private const val OFF_LINE_M = 20.0
        private const val OFF_POINT_M = 25.0
        private const val SHORT_M = 30.0
        private const val SHARE = 0.25
        private const val LONG_M = 200.0
        private val FIELDS = listOf("edge.way_id", "edge.names", "edge.use", "edge.traversability", "edge.begin_shape_index", "edge.end_shape_index", "shape")
        private val SHORT = mapOf("rd" to "road", "ave" to "avenue", "ln" to "lane", "gdns" to "gardens", "sq" to "square", "saint" to "st")

        internal fun angle(a: Int, b: Int): Int = Math.floorMod(a - b, 360).let { minOf(it, 360 - it) }

        /** "St. Ann's Rd" and "ST ANNS ROAD" become the same. */
        internal fun plain(name: String): String = name.lowercase().replace(Regex("['’`]"), "").replace("&", " and ").replace(Regex("[^a-z0-9()]"), " ")
            .split(' ').filter { it.isNotEmpty() }.joinToString(" ") { SHORT[it] ?: it }
    }
}
