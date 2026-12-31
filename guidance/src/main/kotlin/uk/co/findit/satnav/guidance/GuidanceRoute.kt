package uk.co.findit.satnav.guidance

import kotlin.math.abs
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Manoeuvre
import uk.co.findit.satnav.core.Route
import uk.co.findit.satnav.core.Span

enum class TurnKind {
    LEFT, RIGHT, SLIGHT_LEFT, SLIGHT_RIGHT, SHARP_LEFT, SHARP_RIGHT, U_TURN,
    KEEP_LEFT, KEEP_RIGHT, KEEP_AHEAD, EXIT_LEFT, EXIT_RIGHT, ROUNDABOUT, FERRY, CROSS_ROAD, WAYPOINT, DESTINATION,
}

enum class Side { LEFT, RIGHT }

/** For drawing a roundabout. */
data class Roundabout(
    /** Null when the engine didn't count. */
    val exit: Int?,
    /** Direction of the exit seen from the way in: 0 straight over, -90 left, 90 right, near 180 back again. */
    val exitAngleDeg: Double,
    /** Across the part driven round, roughly. Null when too little of it is driven to tell. */
    val diameterM: Double?,
)

/** A road as the sign has it: number, name, or both. */
data class RoadName(val number: String?, val name: String?) {
    /** For the screen. */
    val text: String get() = number ?: name.orEmpty()
}

/** One thing to do, for the next-turn box and the voice. */
class Step(
    val kind: TurnKind,
    /** Metres from the start of the route to where it is, and to where it is over (the way out of a roundabout). */
    val atM: Double, val doneM: Double,
    /** Seen from the way in: 0 straight on, negative to the left. */
    val angleDeg: Double = 0.0,
    val road: RoadName? = null,
    /** Motorway junction, "J25". */
    val junction: String? = null,
    /** Places on the sign. */
    val towards: List<String> = emptyList(),
    val roundabout: Roundabout? = null,
    val lanes: List<Lane> = emptyList(),
    /** For the destination and waypoints. */
    val side: Side? = null,
    /** For a waypoint or the destination: its place in the trip's stops. */
    val stop: Int? = null,
    val ontoLane: Boolean = false,
    /** Turns from a green lane onto a road. */
    val offLane: Boolean = false,
    /** The end of a route that stops short of the destination. */
    val short: Boolean = false,
) {
    /** What to do, without the names. */
    fun unnamed() = Step(kind, atM, doneM, angleDeg, roundabout = roundabout, lanes = lanes, side = side, stop = stop, ontoLane = ontoLane, offLane = offLane, short = short)
}

/**
 * A planned route made ready for guidance.
 *
 * @param details for each leg, from [ManoeuvreDetail.parse]; may be empty.
 * @param roads the whole route, in order; may be empty.
 * @param laneLegs which legs are green lanes.
 * @param firstStop which of the trip's stops the first leg leads to (more than 0 after re-planning).
 * @param cruiseMph the vehicle's cruising speed, a ceiling for the typical speeds.
 * @param endText said at the end instead of "You have arrived.", for a route that stops short.
 */
class GuidanceRoute(
    val route: Route,
    details: List<List<ManoeuvreDetail>> = emptyList(),
    val roads: List<RoadPiece> = emptyList(),
    laneLegs: Set<Int> = emptySet(),
    val firstStop: Int = 0,
    val cruiseMph: Double = 55.9,
    val endText: String? = null,
    /** See BaseType.nearness: below 1 on a bicycle or on foot. */
    val nearness: Double = 1.0,
) {
    /** Nobody has to be told where to turn round, or led on forwards: a bicycle or a walker just turns. */
    val turnsAnywhere: Boolean get() = nearness < 1
    /** So far from the line it is somewhere else. Streets are closer together for someone on foot, and they are slow to get away from one. */
    val leaveM: Double get() = if (nearness < 0.5) 22.0 else if (nearness < 1) 28.0 else 35.0
    /** From the start it may leave a car park any way it likes for this far. */
    val freeStartM: Double get() = if (nearness < 0.5) 30.0 else if (nearness < 1) 50.0 else 150.0
    /** How near a stop it must be to count as reached, against a motor vehicle, which often can't get closer. */
    val closeness: Double get() = if (nearness < 0.5) 0.4 else if (nearness < 1) 0.6 else 1.0
    /** Looking for a place to park so near a stop isn't leaving the route. */
    val parkingM: Double get() = if (nearness < 0.5) 25.0 else if (nearness < 1) 40.0 else 100.0
    /** Near a stop, going on may take so many seconds more than turning back. Farther off it is always led on, see [ReplanRequest.choose]. */
    val goOnS: Double? get() = if (nearness < 0.5) 240.0 else if (nearness < 1) 150.0 else null
    /** From this speed on, m/s, the direction of travel can be believed. */
    val surelyMps: Double get() = if (nearness < 0.5) 0.8 else 2.0

    val points: List<LatLon> = route.points
    /** Metres and predicted seconds from the start at each point. */
    val metres = DoubleArray(points.size)
    val seconds = DoubleArray(points.size)
    /** Metres along at which each leg ends. */
    val legEnds = DoubleArray(route.legs.size)
    val lengthM: Double get() = metres.last()
    val lanes: List<LaneStretch>
    val steps: List<Step>

    init {
        for (k in 1 until points.size) metres[k] = metres[k - 1] + Flat.metres(points[k - 1], points[k])
        var last = -1
        route.legs.forEachIndexed { n, leg ->
            last += leg.points.size
            legEnds[n] = metres[last]
        }
        lanes = laneLegs.filter { it in legEnds.indices }.sorted().map { LaneStretch(if (it == 0) 0.0 else legEnds[it - 1], legEnds[it], it) }
        var i = 0
        var before = 0.0
        val found = ArrayList<Step>()
        route.legs.forEachIndexed { n, leg ->
            val first = i
            leg.times().forEach { seconds[i++] = before + it }
            before += leg.seconds
            leg.manoeuvres.forEachIndexed { k, m ->
                val detail = details.getOrNull(n)?.takeIf { it.size == leg.manoeuvres.size }?.get(k) ?: ManoeuvreDetail.NONE
                val next = leg.manoeuvres.getOrNull(k + 1)
                val nextDetail = details.getOrNull(n)?.takeIf { it.size == leg.manoeuvres.size }?.getOrNull(k + 1) ?: ManoeuvreDetail.NONE
                step(m, detail, next, nextDetail, first, n)?.let { found.add(it) }
            }
        }
        // The road after a lane begins with a leg of its own, so nothing else says which way to turn onto it.
        for (lane in lanes) if (lane.leg + 1 < legEnds.size && lane.leg + 1 !in laneLegs) offLane(lane)?.let { found.add(it) }
        steps = found.filter { !silent(it) }.sortedBy { it.atM }
    }

    /** Where the speed was measured just now, in metres from the start. */
    private val measured: List<Span> = route.legs.flatMapIndexed { n, leg ->
        val from = if (n == 0) 0.0 else legEnds[n - 1]
        leg.measured.map { Span(from + it.fromM, from + it.toM, it.queue) }
    }

    /** The queues worth showing: not the few metres before every traffic light. */
    fun queues(): List<Span> = measured.filter { it.queue && it.toM - it.fromM >= 200 }

    fun measuredPart(fromM: Double, toM: Double): Double =
        if (toM <= fromM) 0.0 else (measured.sumOf { maxOf(0.0, minOf(toM, it.toM) - maxOf(fromM, it.fromM)) } / (toM - fromM)).coerceIn(0.0, 1.0)

    fun laneAt(m: Double): LaneStretch? = lanes.firstOrNull { m >= it.fromM && m < it.toM }

    /** What to call the road there; null: it has no name. */
    fun nameAt(m: Double): RoadName? {
        val names = roadAt(m)?.names ?: return null
        val number = names.firstOrNull { NUMBER.matches(it) }
        val name = names.firstOrNull { !NUMBER.matches(it) && !EUROPEAN.matches(it) }
        return if (number == null && name == null) null else called(number, name)
    }

    /** On foot and by bicycle a street goes by its name, as on its own sign: numbers are on the signs for drivers. */
    private fun called(number: String?, name: String?) = RoadName(number.takeIf { nearness == 1.0 || name == null }, name)

    fun roadAt(m: Double): RoadPiece? {
        if (roads.isEmpty()) return null
        var lo = 0
        var hi = roads.lastIndex
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (roads[mid].fromM <= m) lo = mid else hi = mid - 1
        }
        return roads[lo]
    }

    /** On the unsurfaced part of a green lane: no turns are spoken or chimed, and leaving the line is ignored. */
    fun quietAt(m: Double): Boolean = laneAt(m) != null && roadAt(m)?.properRoad != true

    /** The line from one distance along it to another. */
    fun between(fromM: Double, toM: Double): List<LatLon> =
        listOf(pointAt(fromM)) + points.indices.filter { metres[it] > fromM && metres[it] < toM }.map { points[it] } + pointAt(toM)

    /** Index of the point at or before so many metres. */
    fun indexAt(m: Double): Int {
        val k = metres.binarySearch(m)
        return (if (k >= 0) k else -k - 2).coerceIn(0, maxOf(0, points.size - 2))
    }

    fun pointAt(m: Double): LatLon {
        val k = indexAt(m)
        val d = metres[k + 1] - metres[k]
        return Flat.along(points[k], points[k + 1], if (d > 0) ((m - metres[k]) / d).coerceIn(0.0, 1.0) else 0.0)
    }

    fun secondsAt(m: Double): Double {
        val k = indexAt(m)
        val d = metres[k + 1] - metres[k]
        return seconds[k] + (if (d > 0) ((m - metres[k]) / d).coerceIn(0.0, 1.0) else 1.0) * (seconds[k + 1] - seconds[k])
    }

    /** Direction of the route, measured over [reachM] either side so that one odd point doesn't matter. */
    fun headingAt(m: Double, reachM: Double = 5.0): Double {
        val a = (m - reachM).coerceIn(0.0, maxOf(0.0, lengthM - 1))
        return Geo.bearingDegrees(pointAt(a), pointAt((m + reachM).coerceIn(minOf(a + 1, lengthM), lengthM)))
    }

    /** How far the route turns at a place, however ragged the lines are that meet there. */
    private fun bend(at: Double) = Geo.relativeDegrees(headingAt(at + 20, 10.0), headingAt((at - 20).coerceAtLeast(0.0), 10.0))

    private fun turn(angle: Double): TurnKind? = when {
        abs(angle) < 35 -> null
        abs(angle) > 135 -> if (angle < 0) TurnKind.SHARP_LEFT else TurnKind.SHARP_RIGHT
        else -> if (angle < 0) TurnKind.LEFT else TurnKind.RIGHT
    }

    private fun offLane(lane: LaneStretch): Step? {
        val angle = bend(lane.toM)
        val kind = turn(angle) ?: return null
        val first = route.legs[lane.leg + 1].manoeuvres.firstOrNull()
        return Step(kind, lane.toM, lane.toM + 8, angle, first?.let { road(it, ManoeuvreDetail.NONE) }, offLane = true)
    }

    fun laneOn(leg: Int): LaneStretch? = lanes.firstOrNull { it.leg == leg }

    /** Is this stop where a lane begins? */
    fun laneStartsAt(stop: Int): Boolean = laneOn(stop - firstStop + 1) != null

    /** Inside a lane, only turns at a proper road count. */
    private fun silent(s: Step): Boolean {
        if (s.kind == TurnKind.CROSS_ROAD || s.stop != null || lanes.isEmpty()) return false
        val lane = lanes.any { s.atM > it.fromM + NEAR_M && s.atM < it.toM - NEAR_M }
        return lane && roads.none { it.properRoad && it.fromM < s.doneM + NEAR_M && it.toM > s.atM - NEAR_M }
    }

    private fun step(m: Manoeuvre, d: ManoeuvreDetail, next: Manoeuvre?, nextDetail: ManoeuvreDetail, first: Int, leg: Int): Step? {
        val at = metres[first + m.begin]
        val road = road(m, d)
        val angle = Geo.relativeDegrees(headingAt(at + 12, 6.0), headingAt((at - 12).coerceAtLeast(0.0), 6.0))
        val junction = d.exitNumber?.let { "J$it" }
        val kind = when (m.type) {
            9 -> TurnKind.SLIGHT_RIGHT
            10 -> TurnKind.RIGHT
            11 -> TurnKind.SHARP_RIGHT
            12, 13 -> TurnKind.U_TURN
            14 -> TurnKind.SHARP_LEFT
            15 -> TurnKind.LEFT
            16 -> TurnKind.SLIGHT_LEFT
            18, 20 -> TurnKind.EXIT_RIGHT
            19, 21 -> TurnKind.EXIT_LEFT
            22 -> TurnKind.KEEP_AHEAD
            23 -> TurnKind.KEEP_RIGHT
            24 -> TurnKind.KEEP_LEFT
            28 -> TurnKind.FERRY
            26 -> {
                val out = if (next != null) metres[first + next.begin] else at
                val exitRoad = if (next?.type == 27) road(next, nextDetail) else road
                return Step(
                    TurnKind.ROUNDABOUT, at, maxOf(out, at + 5), 0.0, exitRoad,
                    towards = nextDetail.towards, lanes = d.lanes,
                    roundabout = roundabout(m.roundaboutExit, at, out),
                )
            }
            4, 5, 6 -> {
                val last = leg == route.legs.lastIndex
                if (laneOn(leg + 1) != null) {
                    // Turning in where a lane starts is a turn like any other; straight on, it just starts.
                    val bend = bend(at)
                    return Step(turn(bend) ?: TurnKind.WAYPOINT, at, at, bend, stop = firstStop + leg, ontoLane = true)
                }
                val side = if (m.type == 5) Side.RIGHT else if (m.type == 6) Side.LEFT else null
                return Step(if (last) TurnKind.DESTINATION else TurnKind.WAYPOINT, at, at, side = side, stop = firstStop + leg, short = last && endText != null)
            }
            else -> return null // starts, merges, "continue" and roundabout exits need no instruction of their own
        }
        return Step(
            kind, at, at + 8, angle, road, junction, d.towards, null, d.lanes,
            ontoLane = laneAt(at + 2 * NEAR_M) != null && quietAt(at + 2 * NEAR_M) && !quietAt((at - 2 * NEAR_M).coerceAtLeast(0.0)),
            offLane = at > 2 * NEAR_M && quietAt(at - 2 * NEAR_M) && !quietAt(at + 2 * NEAR_M),
        )
    }

    private fun roundabout(exit: Int?, inM: Double, outM: Double): Roundabout {
        val angle = Geo.relativeDegrees(headingAt((outM + 15).coerceAtMost(lengthM), 6.0), headingAt((inM - 15).coerceAtLeast(0.0), 6.0))
        // Arc length over the angle turned on the way round.
        var turned = 0.0
        val a = indexAt(inM + 1)
        val b = indexAt(outM - 1)
        for (k in a until b) turned += Geo.relativeDegrees(Geo.bearingDegrees(points[k + 1], points[k + 2]), Geo.bearingDegrees(points[k], points[k + 1]))
        val diameter = if (abs(turned) > 40) 2 * (outM - inM) / Math.toRadians(abs(turned)) else null
        return Roundabout(exit, angle, diameter?.takeIf { it < 500 })
    }

    private fun road(m: Manoeuvre, d: ManoeuvreDetail): RoadName? {
        // On a slip road the engine may still name the road being left: the sign says where it leads.
        val slip = m.type in 17..21
        val names = if (slip && d.branches.isNotEmpty()) d.branches else if (slip && d.exitNumber != null) emptyList() else d.beginNames.ifEmpty { m.streets } + d.branches
        val number = names.firstOrNull { NUMBER.matches(it) }
        // European numbers aren't on British signs.
        val name = names.firstOrNull { !NUMBER.matches(it) && !EUROPEAN.matches(it) && it !in d.branches }
        return if (number == null && name == null) d.branches.firstOrNull()?.let { RoadName(null, it) } else called(number, name)
    }

    internal companion object {
        val NUMBER = Regex("[ABM]\\d+(\\(M\\))?")
        private val EUROPEAN = Regex("E ?\\d+")
        /** How near a lane's end a turn counts as being at the road. */
        const val NEAR_M = 15.0
    }
}
