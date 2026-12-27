package uk.co.findit.satnav.trails

import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon

/**
 * What the map says about a driven line: the proper roads it meets, the stretches that couldn't be compared with
 * it, and the [gaps], where the points are kilometres apart and nobody knows how to get from one to the next.
 */
class RoadLook(val meetings: List<RoadMeeting>, val unchecked: List<Shapes.Span> = emptyList(), val gaps: List<Shapes.Span> = emptyList()) {
    val roadM: Double get() = meetings.sumOf { if (it is RoadMeeting.Along) it.toM - it.fromM else 0.0 }
    val uncheckedM: Double get() = unchecked.sumOf { it.metres }

    /** What may be said of it on a listed lane. One that is all road is one the map knows too little about: unclear, so quiet. */
    fun toSay(lengthM: Double): List<RoadMeeting> = if (uncheckedM > 0 || gaps.isNotEmpty() || roadM >= lengthM - 1) emptyList() else meetings
}

/** A stretch of a lane to follow, in metres along the driven line. [shut]: closed places on the road that leads to it. */
class LanePiece(val fromM: Double, val toM: Double, val shut: List<LatLon> = emptyList()) {
    val metres: Double get() = toM - fromM
}

/**
 * Cuts one of the user's own trails into what may be followed as a lane. Its public roads are left to the
 * route planner, with all its rules for the vehicle, and so are its gaps; a lane closed by an order is left out as far as the
 * nearest proper roads on either side, since only there can the vehicle leave it and come back.
 */
object LanePieces {
    fun open(line: List<LatLon>, look: RoadLook?, closed: List<Shapes.Span>): List<LanePiece> {
        val length = Flat.length(line)
        val alongs = look?.meetings.orEmpty().filterIsInstance<RoadMeeting.Along>()
        val gaps = look?.gaps.orEmpty()
        val nodes = (listOf(0.0, length) + gaps.flatMap { listOf(it.fromM, it.toM) } + look?.meetings.orEmpty().flatMap { if (it is RoadMeeting.Along) listOf(it.fromM, it.toM) else listOf(it.fromM) })
            .map { it.coerceIn(0.0, length) }.distinct().sorted()
        val out = ArrayList<LanePiece>()
        var shut = ArrayList<LatLon>()
        var goesOn = false
        for ((a, b) in nodes.zipWithNext()) {
            if (b - a < 1) continue
            val middle = (a + b) / 2
            val road = alongs.firstOrNull { middle > it.fromM && middle < it.toM }
            val overlaps = closed.map { Shapes.Span(maxOf(a, it.fromM), minOf(b, it.toM)) }.filter { it.metres > 0 }
            if (road != null) {
                // The planner knows the closures of its own data; this order may be in the lanes' file only.
                for (o in overlaps) shut.addAll(shutAt(road, o))
                goesOn = false
            } else if (gaps.any { middle > it.fromM && middle < it.toM } || overlaps.sumOf { it.metres } > minOf(REACH_M, (b - a) / 2)) goesOn = false
            else if (goesOn) out[out.lastIndex] = out.last().let { LanePiece(it.fromM, b, it.shut) }
            else {
                out.add(LanePiece(a, b, shut))
                shut = ArrayList()
                goesOn = true
            }
        }
        // A scrap between two roads isn't worth a visit; the whole of a short lane is.
        return out.filter { it.metres >= SCRAP_M || it.metres >= length - 1 }
    }

    /** Points on the map's own line of a road, clear of the junctions at its ends. */
    private fun shutAt(road: RoadMeeting.Along, o: Shapes.Span): List<LatLon> {
        val length = Flat.length(road.line)
        if (length < 1) return emptyList()
        val scale = length / (road.toM - road.fromM)
        val from = ((o.fromM - road.fromM) * scale).coerceIn(0.0, length)
        val to = ((o.toM - road.fromM) * scale).coerceIn(0.0, length)
        if (to - from < REACH_M) return emptyList()
        return generateSequence(from + REACH_M / 2) { it + 50 }.takeWhile { it < to }.map { Flat.at(road.line, it) }.toList()
    }

    /** The stretch of [parts] from [fromM] to [toM], measured along all of it, gaps included. */
    fun cut(parts: List<LinePart>, fromM: Double, toM: Double): List<LinePart> {
        val out = ArrayList<LinePart>()
        var points = ArrayList<LatLon>()
        var rough = false
        fun end() { if (points.size > 1) out.add(LinePart(points, rough)); points = ArrayList() }
        var at = 0.0
        var before: LatLon? = null
        for (p in parts) for ((i, q) in p.points.withIndex()) {
            val a = before
            before = q
            if (a == null || a == q) continue
            val step = Flat.metres(a, q)
            val s = maxOf(fromM - at, 0.0)
            val e = minOf(toM - at, step)
            if (e > s) {
                val approximate = i == 0 || p.approximate
                if (points.isNotEmpty() && approximate != rough) end()
                rough = approximate
                if (points.isEmpty()) points.add(if (s <= 0) a else Flat.along(a, q, s / step))
                points.add(if (e >= step) q else Flat.along(a, q, e / step))
            }
            at += step
        }
        end()
        return out
    }

    /** One line through all parts, also across the gaps between them. */
    fun line(parts: List<LinePart>): List<LatLon> {
        val out = ArrayList<LatLon>()
        for (p in parts) for (q in p.points) if (out.lastOrNull() != q) out.add(q)
        return out
    }

    /** Orders are matched within 20 m, so one on the next stretch reaches this far into this one. */
    private const val REACH_M = 30.0
    private const val SCRAP_M = 60.0
}
