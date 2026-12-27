package uk.co.findit.satnav.trails

import kotlin.math.abs
import uk.co.findit.satnav.core.DistanceUnit
import uk.co.findit.satnav.core.Fixed
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Units

/** A lane as one line to follow, measured from its start. */
internal class Track(val points: List<LatLon>, private val approximate: BooleanArray, val meetings: List<RoadMeeting>) {
    val along = DoubleArray(points.size)
    init { for (i in 1 until points.size) along[i] = along[i - 1] + Flat.metres(points[i - 1], points[i]) }
    val total: Double get() = along.last()

    fun at(m: Double): LatLon = Flat.at(points, m.coerceIn(0.0, total))
    fun heading(m: Double): Double = Flat.heading(at(m - 5), at(m + 5)).toDouble()
    fun isApproximate(m: Double): Boolean = approximate[(1 until points.size).firstOrNull { along[it] >= m }?.minus(1) ?: (points.size - 2)]

    /** The nearest place between two distances along: how far along, how far off. */
    fun nearest(p: LatLon, from: Double, to: Double, accept: (Double) -> Boolean = { true }): Pair<Double, Double>? {
        var best: Pair<Double, Double>? = null
        for (i in 1 until points.size) {
            if (along[i] < from || along[i - 1] > to) continue
            val (t, off) = Flat.nearestOn(p, points[i - 1], points[i])
            val m = (along[i - 1] + t * (along[i] - along[i - 1])).coerceIn(maxOf(0.0, from), minOf(total, to).coerceAtLeast(maxOf(0.0, from)))
            if (off < (best?.second ?: Double.MAX_VALUE) && accept(m)) best = m to off
        }
        return best
    }

    fun reversed() = Track(
        points.asReversed().toList(), approximate.reversedArray(),
        meetings.asReversed().map {
            when (it) {
                is RoadMeeting.Crossing -> it.copy(fromM = total - it.fromM)
                is RoadMeeting.Along -> it.copy(fromM = total - it.toM, toM = total - it.fromM, line = it.line.asReversed())
            }
        },
    )

    companion object {
        /** Gaps between parts are joined as approximate: a direction to go, not a line to follow. */
        fun of(parts: List<LinePart>, meetings: List<RoadMeeting>): Track {
            val points = ArrayList<LatLon>()
            val rough = ArrayList<Boolean>()
            for (p in parts) for ((i, q) in p.points.withIndex()) {
                if (points.isNotEmpty()) { if (points.last() == q) continue; rough.add(i == 0 || p.approximate) }
                points.add(q)
            }
            require(points.size > 1) { "a lane needs a line" }
            return Track(points, rough.toBooleanArray(), meetings)
        }
    }
}

/** Everything the off-road screen shows, for one position. */
class OffRoadView(
    /** Which way to steer: 0 straight on, positive right. Null until a direction is known. */
    val steerDeg: Double?,
    /** The direction isn't certain: draw the arrow a little dimmer. */
    val dim: Boolean,
    /** Only a general direction is known here ("Approximate line"). */
    val approximate: Boolean,
    val alongM: Double, val leftM: Double, val secondsLeft: Double,
    /** Metres off the line, once that is more than GPS error. Null: on the line. Never a sound. */
    val offLineM: Double?,
    /** Set while on a proper road: ordinary guidance drives along its line until [RoadMeeting.Along.toM]. */
    val road: RoadMeeting.Along?,
    /** To be spoken now, once: only the lane's end and proper roads. */
    val say: List<String>,
    /** Heading back to the start, after turning round. */
    val turnedBack: Boolean,
    /** The end (or the start, after turning back) is reached: turn-by-turn takes over. */
    val ended: Boolean,
)

/**
 * Guides along one lane (plan 6f): an arrow and the distance left, silent
 * except for proper roads and "Lane ends in 200 yards". Leaving the line is never announced.
 */
class OffRoadGuide(parts: List<LinePart>, meetings: List<RoadMeeting> = emptyList(), private val pace: LanePace = LanePace(), private val unit: DistanceUnit = DistanceUnit.MILES) {
    private var track = Track.of(parts, meetings)
    private var along: Double? = null
    private var furthest = 0.0
    private var turnedBack = false
    private var last: Fix? = null
    private var heading: Double? = null
    private var steer: Double? = null
    private var rejoin = 0
    private var ended = false
    private val said = HashSet<Any>()

    /** [headingDeg]: the direction of travel from the app's motion tracker or gyroscope; null when it isn't known now. [away]: well off the line, where nothing about the lane is said. */
    fun update(f: Fix, headingDeg: Double?, away: Boolean = false): OffRoadView {
        headingDeg?.let { heading = it }
        val moved = last?.let { Flat.metres(it.position, f.position) } ?: 0.0
        last = f
        val here = follow(f.position, moved, headingDeg)
        val off = Flat.metres(f.position, track.at(here))
        if (turnedRound(here, off, headingDeg)) return update(f, headingDeg, away)

        val left = track.total - here
        if (left <= END_M && off <= 40) ended = true
        val road = track.meetings.filterIsInstance<RoadMeeting.Along>().firstOrNull { here >= it.fromM && here < it.toM }
        return OffRoadView(
            arrow(f, here, off), headingDeg == null, track.isApproximate(here), here, left, pace.seconds(left), off.takeIf { it > maxOf(15.0, f.accuracyM ?: 0.0) },
            road, if (away) emptyList() else speech(here, left), turnedBack, ended,
        )
    }

    /** Moves along the lane only as fast as the vehicle does, so that loops, hairpins and crossings don't jump it to another part. */
    private fun follow(p: LatLon, moved: Double, headingDeg: Double?): Double {
        val before = along
        if (before == null) {
            val fitting = headingDeg?.let { h -> track.nearest(p, 0.0, track.total) { m -> Flat.angle(h, track.heading(m)) < 60 } }
            val any = track.nearest(p, 0.0, track.total)!!
            return (if (fitting != null && fitting.second < any.second + 15) fitting else any).first.also { along = it; furthest = it }
        }
        val near = track.nearest(p, before - 40 - 1.5 * moved, before + 40 + 1.5 * moved)
        if (near != null && near.second <= LOST_M) { rejoin = 0; return near.first.also { along = it } }
        // Well off the line: back on it somewhere else? Believed after three positions in a row.
        val other = track.nearest(p, 0.0, track.total) { m -> headingDeg != null && Flat.angle(headingDeg, track.heading(m)) < 60 }
        rejoin = if (other != null && other.second < 25) rejoin + 1 else 0
        if (rejoin >= 3) { rejoin = 0; along = other!!.first; furthest = other.first; return other.first }
        return (near?.first ?: before).also { along = it }
    }

    /** Going back for about 100 m is deliberate, and so is coming out again at the start, however far in the vehicle was: guide to the start instead. */
    private fun turnedRound(here: Double, off: Double, headingDeg: Double?): Boolean {
        if (here > furthest) furthest = here
        val out = here < START_M && furthest - here > 10
        if (furthest - here < 100 && !out || off > 40 || headingDeg == null || Flat.angle(headingDeg, track.heading(here)) < 120) return false
        track = track.reversed()
        along = track.total - here
        furthest = track.total - here
        turnedBack = !turnedBack
        steer = null
        ended = false
        said.clear()
        return true
    }

    private fun arrow(f: Fix, here: Double, off: Double): Double? {
        val h = heading ?: return null
        var ahead = ((f.speedMps ?: 3.0) * 4).coerceIn(10.0, 40.0)
        if (Flat.angle(track.heading(here), track.heading(here + ahead)) > 60) ahead = maxOf(10.0, ahead / 2)
        if (track.isApproximate(here)) ahead = 100.0
        // Off the line, aim further on: people go round puddles and fallen trees, not back to where they left it.
        ahead += minOf(off, 100.0) / 2
        val aim = track.at(here + ahead)
        if (Flat.metres(f.position, aim) < 2) return steer
        val now = Geo.relativeDegrees(Geo.bearingDegrees(f.position, aim), h)
        val old = steer
        steer = if (old == null) now else Geo.relativeDegrees(old + 0.6 * Geo.relativeDegrees(now, old), 0.0)
        return steer
    }

    private fun speech(here: Double, left: Double): List<String> {
        val out = ArrayList<String>()
        for (m in track.meetings) {
            val to = m.fromM - here
            when (m) {
                is RoadMeeting.Crossing -> if (to in 0.0..WARN_M && said.add(m)) out.add("Crossing ${m.road ?: "a road"} ahead")
                is RoadMeeting.Along -> {
                    val short = m.toM - m.fromM <= 400
                    // At the very start, ordinary guidance has just brought the vehicle here.
                    if (m.fromM > END_M && to in 0.0..WARN_M && said.add(m)) {
                        val back = if (!short || m.toM > track.total - END_M) "" else ", then ${turn(m.toM) ?: "straight on"} in ${distance(m.toM - m.fromM)}, back onto the lane"
                        out.add((turn(m.fromM)?.let { "Turn $it onto ${m.road ?: "the road"}" } ?: "Straight on, along ${m.road ?: "the road"}") + back)
                    }
                    if (!short && m.toM < track.total - END_M && m.toM - here in 0.0..WARN_M && said.add(m to "end")) {
                        out.add((turn(m.toM)?.let { "Turn $it" } ?: "Straight on") + ", back onto the lane")
                    }
                }
            }
        }
        // Only when passing the mark, not when joining the lane nearer to its end than that.
        val near = if (unit == DistanceUnit.MILES) 200 * Units.METRES_PER_YARD else 200.0
        if (left > near) said.add("end is coming")
        else if (!ended && "end is coming" in said && left > near / 2 && said.add("end")) out.add(Fixed.ends(unit == DistanceUnit.MILES))
        return out
    }

    /** "left", "right" or null for straight on. */
    private fun turn(m: Double): String? {
        val change = Geo.relativeDegrees(track.heading(m + 20), track.heading(m - 20))
        return if (abs(change) < 35) null else if (change < 0) "left" else "right"
    }

    private fun distance(m: Double): String =
        if (unit == DistanceUnit.MILES) "${(m / Units.METRES_PER_YARD / 50).toInt().coerceAtLeast(1) * 50} yards" else "${(m / 50).toInt().coerceAtLeast(1) * 50} metres"

    private companion object {
        const val LOST_M = 60.0
        const val START_M = 25.0
        const val END_M = 20.0
        const val WARN_M = 150.0
    }
}

/**
 * Notices that the vehicle may have left a lane for good. Wandering about on the lane never counts: it takes a way well off the line for some time, and then a proper road under the
 * wheels, which only the map can tell ([RoadMatch.onRoad]). A lane beside a road stays the lane.
 */
class LaneExit(parts: List<LinePart>) {
    private val track = Track.of(parts, emptyList())
    private val fixes = ArrayList<Fix>()
    private var asked = 0L
    /** Well off the line now, for whatever reason. */
    var away = false
        private set
    /** Far off it for some time, and going at road speed. */
    var surely = false
        private set

    /** The way it has come lately, when that must be compared with the roads. Not more than once in five seconds. */
    fun update(f: Fix): List<LatLon>? {
        val off = track.nearest(f.position, 0.0, track.total)!!.second
        if (off < BACK_M) fixes.clear()
        else if (off > maxOf(AWAY_M, 2 * (f.accuracyM ?: 0.0)) || fixes.isNotEmpty()) fixes.add(f)
        if (fixes.size > MOST) fixes.removeAt(0)
        away = fixes.isNotEmpty() && off > AWAY_M
        surely = away && off > 2 * AWAY_M && f.elapsedMillis - fixes[0].elapsedMillis > SURE_MS && fixes.takeLast(10).all { (it.speedMps ?: 0.0) > SURE_MPS }
        if (fixes.size < 3 || !away || f.elapsedMillis - fixes[0].elapsedMillis < AWAY_MS || f.elapsedMillis - asked < AGAIN_MS) return null
        val way = fixes.map { it.position }.asReversed().let { p ->
            var m = 0.0
            p.take(1) + p.zipWithNext().takeWhile { (a, b) -> m += Flat.metres(a, b); m < WAY_M }.map { it.second }
        }.asReversed()
        if (Flat.length(way) < LEAST_M) return null
        asked = f.elapsedMillis
        return way
    }

    private companion object {
        const val AWAY_M = 50.0
        const val BACK_M = 30.0
        const val AWAY_MS = 8_000L
        const val AGAIN_MS = 5_000L
        /** What is compared: long enough to tell a road from a crossing. */
        const val WAY_M = 200.0
        const val LEAST_M = 80.0
        const val MOST = 120
        const val SURE_MS = 20_000L
        const val SURE_MPS = 9.0
    }
}
