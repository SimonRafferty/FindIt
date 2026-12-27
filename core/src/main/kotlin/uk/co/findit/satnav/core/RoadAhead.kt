package uk.co.findit.satnav.core

import java.time.LocalDateTime

/** What has to be known to look along the road being driven. [trail]: the last positions, [at] at the end. [metres]: how far. */
class Look(val at: LatLon, val headingDeg: Double, val trail: List<LatLon>, val metres: Double, val figures: VehicleFigures, val depart: LocalDateTime)

/** Something ahead that this vehicle may not pass: a limit it is over, or a closure or ban in force. */
class ProblemAhead(
    val kind: RecordKind, val dimension: Dimension?, val limit: Double?, val road: String?,
    /** Metres from the vehicle; 0 when it is on that piece of road already. */
    val metres: Double,
    /** Where it begins. */
    val at: LatLon, val key: String,
    /** Metres from the vehicle to where it ends, as far as that was seen. */
    val untilM: Double = metres,
)

/** The road being driven, from the vehicle on, as far as it is certain. [problems]: nearest first. */
class RoadView(val line: List<LatLon>, val problems: List<ProblemAhead>) {
    /** The same from where the vehicle is by now: the look took a while. Null: it has left that road. */
    fun from(position: LatLon): RoadView? {
        val on = Flat.project(position, line)
        if (on.offM > OFF_M) return null
        val m = on.alongM
        // One that the vehicle has driven onto meanwhile is still in its way; one that it has left behind isn't.
        return RoadView(line, problems.filter { maxOf(it.metres, it.untilM) >= m }.map { ProblemAhead(it.kind, it.dimension, it.limit, it.road, maxOf(0.0, it.metres - m), it.at, it.key, maxOf(0.0, it.untilM - m)) })
    }

    private companion object {
        const val OFF_M = 40.0
    }
}

/**
 * Looks along the road being driven. The rules are those of the speed limit gauge's plan F2, with one difference. The
 * road must be certain, a limit counts only when the vehicle is over it, an order only while it is in force, and what
 * nobody can read is never said. The gauge stops at every fork, because it has only 300 m; here the look goes on past
 * a fork as long as the same road does, so that there is still a junction left at which to turn off. Side roads,
 * bridges overhead and roads beneath don't come into it: only roads that join the one being driven, end to end.
 */
internal class RoadAhead(
    private val roads: RoadLookup,
    /** The way from one place to another a few hundred metres on, setting off in a direction. */
    private val way: (LatLon, Double, LatLon) -> LegPlanner.Onward?,
) {
    fun view(look: Look): RoadView? {
        if (look.trail.size < 2 || Flat.length(look.trail) < TRAIL_M) return null
        // The road the last positions were on, not just the one nearest to the last of them.
        val on = roads.walk(look.trail)?.takeLast(2) ?: return null
        val line = ArrayList<LatLon>()
        val problems = ArrayList<ProblemAhead>()
        var at = look.at
        var heading = look.headingDeg
        var walked = 0.0
        for (hop in 0 until MOST_HOPS) {
            val left = look.metres - walked
            if (left < 1) break
            val found = way(at, heading, Flat.offset(at, heading, minOf(HOP_M, left + 30))) ?: break
            val first = found.edges.firstOrNull() ?: break
            if (hop == 0 && (Flat.metres(found.points.first(), look.at) > OFF_M || on.none { it.way == first.way || sharesName(it, first) })) return null
            // Nothing is said on a lane or track.
            if (lane(first)) break
            val end = follow(found.edges)
            val stop = minOf(end.metres, left)
            for (u in found.uses) if (u.fromM < stop) problems.addAll(problems(u, walked, found.points))
            line.addAll(cut(found.points, stop))
            walked += stop
            val on2 = end.next ?: break
            at = on2.first
            heading = on2.second
        }
        return if (line.size < 2) null else RoadView(line, joined(problems))
    }

    /** Each rule once, from its first piece of road to the end of the last that follows without a gap. */
    private fun joined(all: List<ProblemAhead>): List<ProblemAhead> = all.groupBy { it.key }.values.map { pieces ->
        val sorted = pieces.sortedBy { it.metres }
        val first = sorted[0]
        val until = sorted.fold(first.untilM) { end, p -> if (p.metres <= end + JOINED_M) maxOf(end, p.untilM) else end }
        ProblemAhead(first.kind, first.dimension, first.limit, first.road, first.metres, first.at, first.key, until)
    }.sortedBy { it.metres }

    /** [next]: where the road goes on from there, and in which direction; null when that isn't certain. */
    private class End(val metres: Double, val next: Pair<LatLon, Double>?)

    /** How far these roads are the one being driven. */
    private fun follow(edges: List<Edge>): End {
        var circle: Edge? = null // the road that led into the roundabout being driven round
        for ((a, b) in edges.zipWithNext()) {
            if (lane(b) || b.use == "ferry") return End(a.toM, null)
            if (b.roundabout) {
                if (circle == null) circle = a
                continue
            }
            val into = circle
            if (into != null) {
                // Out again on the same road, and not back the way it came.
                if (sharesName(into, b) && Flat.angle(begins(b), ends(into)) < 100) {
                    circle = null
                    continue
                }
                return End(into.toM, null)
            }
            val turn = Flat.angle(ends(a), begins(b))
            val same = sharesName(a, b) || a.names.isEmpty() && b.names.isEmpty() && a.way == b.way
            val others = a.forks.filter { !it.minor || a.minor }
            val goesOn = if (same) turn < 60 || turn < 120 && others.none { it.sameName } else turn < 120 && others.isEmpty()
            if (!goesOn) {
                // The way to the place asked for turned off; the road itself may go on.
                val on = a.forks.filter { it.sameName && Flat.angle(it.headingDeg, ends(a)) < 60 }.singleOrNull()
                val node = a.line.last()
                return End(a.toM, on?.let { Flat.offset(node, it.headingDeg, 8.0) to it.headingDeg })
            }
        }
        val last = edges.last()
        circle?.let { return End(it.toM, null) }
        return End(last.toM, last.line.last() to ends(last))
    }

    private fun problems(u: Use, before: Double, points: List<LatLon>): List<ProblemAhead> {
        val at = Flat.at(points, u.fromM)
        val metres = if (u.fromM < 1 && before == 0.0) 0.0 else before + u.fromM
        val until = before + u.toM
        if (!u.size) return if (u.kind.bars) listOf(ProblemAhead(u.kind, null, null, u.road, metres, at, u.key, until)) else emptyList()
        return u.limits.map { ProblemAhead(RecordKind.LIMIT, it.dimension, it.limit, it.road, metres, at, it.key, until) }
    }

    private fun begins(e: Edge) = Geo.bearingDegrees(e.line.first(), Flat.at(e.line, minOf(12.0, Flat.length(e.line))))
    private fun ends(e: Edge) = Geo.bearingDegrees(Flat.at(e.line, maxOf(0.0, Flat.length(e.line) - 12)), e.line.last())

    companion object {
        /** So much of a trail is needed to be certain of the road, and so far from it is another road. */
        private const val TRAIL_M = 25.0
        private const val OFF_M = 20.0
        private const val HOP_M = 400.0
        private const val JOINED_M = 50.0
        private const val MOST_HOPS = 6

        private fun lane(e: Edge) = e.use == "track" || e.surface != null && e.surface !in Detour.HARD
        private fun sharesName(a: Edge, b: Edge) = a.names.any { it in b.names }

        /** The first so many metres of a line. */
        fun cut(line: List<LatLon>, metres: Double): List<LatLon> {
            val out = ArrayList<LatLon>()
            var left = metres
            for ((i, p) in line.withIndex()) {
                val step = if (i == 0) 0.0 else Flat.metres(line[i - 1], p)
                if (step > left) {
                    out.add(Flat.along(line[i - 1], p, left / step))
                    break
                }
                left -= step
                out.add(p)
            }
            return out
        }
    }
}
