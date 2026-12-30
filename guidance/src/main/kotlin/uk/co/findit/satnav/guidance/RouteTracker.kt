package uk.co.findit.satnav.guidance

import kotlin.math.abs
import uk.co.findit.satnav.core.Fix
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon

/** Where on the route the vehicle is, and whether it has left it. */
internal class RouteTracker(private val route: GuidanceRoute, private val startedAt: LatLon?) {
    enum class Left { OFF, TURNED_BACK }

    var alongM = 0.0
        private set
    var offM = 0.0
        private set
    /** On the route, going its way, at least once: until then nothing counts as leaving it. */
    var joined = false
        private set
    /** Clearly on the route's road at the last fix. */
    var sure = false
        private set
    /** As [sure], but driving along it, not on the other road of a fork, and for a while: one position can be on a road beside it. After leaving the route, it is back. */
    var back = false
        private set
    private var alongSince: Long? = null
    /** Last place where it was clearly on the route, and where it has been since. */
    var lastSureM = 0.0
        private set
    val trail = ArrayList<LatLon>()

    private var lastMs: Long? = null
    private var gapped = false
    /** Seconds between the last two fixes. */
    private var usualS = 1.0
    private var offSince: Long? = null
    private var turnedSince: Long? = null
    private var passedSince: Long? = null
    private var backSince: Long? = null
    private var backFromM = 0.0
    private val shift = SideShift()
    /** The fork where it took the other road. */
    private var missedFork: Step? = null
    /** The same, once that was certain: beside each other the two roads look like one. Until it is seen back on the line. */
    private var forkLeft: Step? = null
    private var offFixes = 0
    /** After a gap in the fixes one jump proves nothing: wait longer. */
    private var doubtUntil = 0L

    /** The vehicle has stopped at a waypoint, perhaps off the road: it may join the next leg where it likes. */
    fun rejoin() {
        joined = false
        reset()
    }

    /** Leaves out what has built up so far, for instance while a new route is on its way. */
    fun reset() {
        offSince = null
        turnedSince = null
        passedSince = null
        backSince = null
        missedFork = null
        offFixes = 0
    }

    /**
     * [legEndM]: the next stop. The vehicle can't rejoin the route beyond it: a stop is only passed by driving to it, or with Skip.
     * [strayed]: it has left the route, and may come back to it anywhere from where it left.
     * [onLane]: on a green lane nothing counts as leaving it.
     */
    fun update(fix: Fix, speedMps: Double, courseDeg: Double?, legEndM: Double = Double.MAX_VALUE, onLane: Boolean = false, strayed: Boolean = false): Left? {
        val left = check(fix, speedMps, courseDeg, legEndM, onLane, strayed)
        val along = sure && speedMps > route.surelyMps && courseDeg != null && missedFork == null && forkLeft == null
        if (!along || gapped) alongSince = null
        if (along && alongSince == null) alongSince = fix.elapsedMillis
        // Three positions of a usual receiver.
        back = along && fix.elapsedMillis - alongSince!! >= BACK_MS
        return left
    }

    private fun check(fix: Fix, speedMps: Double, courseDeg: Double?, legEndM: Double, onLane: Boolean, strayed: Boolean): Left? {
        val ms = fix.elapsedMillis
        val dt = (ms - (lastMs ?: ms)) / 1000.0
        // A receiver that is always slow has no gaps: only a pause much longer than usual counts.
        val gap = dt > maxOf(GAP_S, usualS * 2)
        gapped = gap
        usualS = dt.coerceAtMost(10.0)
        if (lastMs == null || gap) {
            doubtUntil = ms + 5000
            reset()
            shift.clear()
        }
        lastMs = ms
        val going = courseDeg.takeIf { speedMps > route.surelyMps }
        val travelled = speedMps * dt
        val expected = alongM + travelled
        val slack = if (gap) 500 + travelled else 150.0
        var best = search(fix.position, going, alongM - 60 - (if (gap) travelled / 2 else 0.0), expected + travelled + slack, expected)
        if (best.second > 35) {
            // Perhaps it has rejoined farther on (or the route began behind it).
            val elsewhere = search(fix.position, going, if (joined) minOf(alongM, legEndM, if (strayed) lastSureM else alongM) else 0.0, legEndM, null)
            if (elsewhere.second < 15 && (going == null || Flat.angle(going, route.headingAt(elsewhere.first)) < 40)) best = elsewhere
        }
        alongM = best.first
        offM = best.second
        val angle = going?.let { Flat.angle(it, route.headingAt(alongM)) }
        val accuracy = fix.accuracyM ?: 5.0
        // With GPS that is usually some metres out, being that far off means nothing.
        val usual = minOf(shift.usualOffM(), 15.0)
        sure = offM < 12 + usual && (angle == null || angle < 30)
        if (offM < 35 && angle != null && angle < 30) shift.add(ms, alongM, side(fix.position), route.headingAt(alongM, 25.0))
        if (sure) {
            if (going != null) joined = true
            lastSureM = alongM
            trail.clear()
        }
        trail.add(fix.position)
        if (trail.size > 600) trail.removeAt(1)

        if (speedMps < 0.8 || onLane) return null
        if (!joined && (startedAt == null || Flat.metres(startedAt, fix.position) < NOT_JOINED_M)) return null

        // Too far from the line.
        if (offM > maxOf(35.0, minOf(accuracy * 1.5, 60.0))) {
            offFixes++
            val since = offSince ?: ms.also { offSince = it }
            if (offFixes >= 3 && ms - since >= 2000 && ms >= doubtUntil) return Left.OFF
        } else {
            offSince = null
            offFixes = 0
        }
        if (angle == null || accuracy > 25) return null
        // On another road at a junction: nearer, but going another way.
        if (angle in 35.0..135.0 && offM > 12 + usual) {
            val since = turnedSince ?: ms.also { turnedSince = it }
            if (ms - since >= 1000 && offM > 18 + usual && ms >= doubtUntil) return Left.OFF
        } else turnedSince = null
        // Straight on where the route turns: the nearest point of it is the turn itself, behind the vehicle, and the way there looks right.
        val ahead = (alongM + PAST_TURN_M).coerceAtMost(route.lengthM)
        val passed = offM > 12 + usual && angle < 35 && Flat.angle(going, Geo.bearingDegrees(route.pointAt(alongM), fix.position)) < 40 &&
            ahead - alongM > PAST_TURN_M / 2 && Flat.angle(going, route.headingAt(ahead)) > 40
        if (passed) {
            val since = passedSince ?: ms.also { passedSince = it }
            if (ms - since >= 900 && offM > 20 + usual && ms >= doubtUntil) return Left.OFF
        } else passedSince = null
        // Past a slip road or fork: the roads part slowly, so look for a lasting move to the side of the wrong one.
        val fork = route.steps.lastOrNull { it.kind in FORKS && alongM - it.atM in 0.0..FORK_M }
        missedFork = null
        if (fork !== forkLeft) forkLeft = null
        if (fork != null) shift.since(fork.atM, accuracy)?.let { (moved, needed) ->
            val wrongWay = when (fork.kind) {
                TurnKind.EXIT_LEFT, TurnKind.KEEP_LEFT, TurnKind.SLIGHT_LEFT -> moved
                TurnKind.KEEP_AHEAD -> abs(moved)
                else -> -moved
            }
            // Already half of it: should another rule notice first, this is still where it went wrong.
            if (wrongWay > needed / 2) missedFork = fork else forkLeft = null
            if (wrongWay > needed && ms >= doubtUntil) {
                forkLeft = fork
                return Left.OFF
            }
        }
        // Going back along the route.
        if (angle > 135) {
            val since = backSince ?: ms.also { backSince = it; backFromM = alongM }
            if (ms - since >= 3000 && abs(backFromM - alongM) > 25 && ms >= doubtUntil) return Left.TURNED_BACK
        } else backSince = null
        return null
    }

    /** The junction where it left: a turn or the end of a road close to where it was last clearly on the route. */
    fun junctionM(turnedBack: Boolean): Double {
        if (turnedBack) return maxOf(lastSureM, backFromM)
        missedFork?.let { return it.atM }
        val range = lastSureM - 40..lastSureM + 60
        return route.steps.map { it.atM }.filter { it in range }.minByOrNull { abs(it - lastSureM) }
            ?: route.roads.map { it.toM }.filter { it in range }.minByOrNull { abs(it - lastSureM) }
            ?: lastSureM
    }

    /** Metres to the right of the route's line, negative to the left. */
    private fun side(p: LatLon): Double {
        val turn = Geo.relativeDegrees(Geo.bearingDegrees(route.pointAt(alongM), p), route.headingAt(alongM))
        return offM * Math.sin(Math.toRadians(turn))
    }

    /** Best place between two distances: near the line, going its way, and near where it should be by now. */
    private fun search(p: LatLon, courseDeg: Double?, fromM: Double, toM: Double, expectedM: Double?): Pair<Double, Double> {
        var found = alongM
        var off = Double.MAX_VALUE
        var least = Double.MAX_VALUE
        var k = route.indexAt(maxOf(0.0, fromM))
        while (k < route.points.size - 1 && route.metres[k] <= toM) {
            val length = route.metres[k + 1] - route.metres[k]
            if (length > 0) {
                val (t, d) = Flat.nearestOn(p, route.points[k], route.points[k + 1])
                if (d < least) { // the rest only makes it worse
                    val at = route.metres[k] + t * length
                    var score = d
                    if (courseDeg != null) score += maxOf(0.0, Flat.angle(courseDeg, Geo.bearingDegrees(route.points[k], route.points[k + 1])) - 45) / 4
                    if (expectedM != null) score += abs(at - expectedM) * 0.05
                    if (score < least) {
                        least = score
                        off = d
                        found = at
                    }
                }
            }
            k++
        }
        return found to off
    }

    private companion object {
        const val GAP_S = 3.0
        /** The way the route goes on is taken so far behind a turn. */
        const val PAST_TURN_M = 25.0
        const val BACK_MS = 1900L
        const val FORK_M = 600.0
        val FORKS = setOf(TurnKind.EXIT_LEFT, TurnKind.EXIT_RIGHT, TurnKind.KEEP_LEFT, TurnKind.KEEP_RIGHT, TurnKind.KEEP_AHEAD, TurnKind.SLIGHT_LEFT, TurnKind.SLIGHT_RIGHT)
        /** From the start it may leave a car park any way it likes for this far. */
        const val NOT_JOINED_M = 150.0
    }
}
