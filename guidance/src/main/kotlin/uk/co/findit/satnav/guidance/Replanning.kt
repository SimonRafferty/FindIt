package uk.co.findit.satnav.guidance

import java.time.LocalDateTime
import uk.co.findit.satnav.core.Dimension
import uk.co.findit.satnav.core.Fixed
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.ProblemAhead
import uk.co.findit.satnav.core.RecordKind
import uk.co.findit.satnav.core.Requests
import uk.co.findit.satnav.core.Route
import uk.co.findit.satnav.core.Stretch
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.core.VehicleFigures

enum class Reason { LEFT_ROUTE, PROBLEM, SKIPPED }

/** One way to ask for the new route. */
data class Attempt(
    /** Null: any direction, so also turning round. */
    val headingDeg: Double?,
    val exclusions: List<Requests.Exclusion>,
    val mayTurnRound: Boolean,
    /** A longer journey than this isn't taken before the next attempt has been looked at. */
    val mostS: Double? = null,
)

/** A plan the app must ask the planner for, from [from] to the trip's stops from [firstStop] on. Answer with [Guidance.planned]. */
class ReplanRequest(
    val id: Int, val reason: Reason, val from: LatLon, val firstStop: Int, val attempts: List<Attempt>,
    /** What made it necessary, for [Reason.PROBLEM]. */
    val problem: RoadProblem? = null,
    /** The way the vehicle faces, also at a standstill. */
    private val facingDeg: Double? = null,
    /** On a bicycle or on foot: see [GuidanceRoute.goOnS]. Then the first attempts lead on, and the last one may turn round. */
    private val goOnS: Double? = null,
) {
    class Choice(val route: Route, val turnsRound: Boolean)

    /**
     * Tries the [attempts] in order and gives the first good answer: forwards if there is any way
     * forwards, turning round only when there is none. [plan] asks the planner, and gives null for "no
     * route"; it may be slow, so call this on the routing thread.
     */
    fun choose(plan: (Attempt) -> Route?): Choice? {
        if (goOnS != null) {
            // Turning round is only for when there is no way on at all, however long it is (the owner's wish) ...
            val on = attempts.asSequence().filter { !it.mayTurnRound }.firstNotNullOfOrNull { a -> plan(a)?.takeUnless { turnsRound(it, attempts.first().headingDeg) } }
            // ... or when the stop itself is just behind.
            if (on != null && Flat.metres(from, on.legs.first().points.last()) > JUST_BEHIND_M) return Choice(on, false)
            val any = attempts.firstOrNull { it.mayTurnRound }?.let(plan)
            return if (on != null && (any == null || on.seconds <= any.seconds + goOnS)) Choice(on, false) else any?.let { Choice(it, turnsRound(it, facingDeg)) }
        }
        var long: Choice? = null
        for (a in attempts) {
            val route = plan(a) ?: continue
            val turns = turnsRound(route, attempts.first().headingDeg ?: facingDeg)
            if (turns && !a.mayTurnRound) continue
            val choice = Choice(route, turns)
            if (long != null) return if (!turns && route.seconds < long.route.seconds - FAR_ROUND_S) choice else long
            if (a.mostS == null || route.seconds <= a.mostS) return choice
            long = choice
        }
        return long
    }

    companion object {
        /** The way round what the driver has left may cost so much more than going back to it. */
        const val FAR_ROUND_S = 900.0
        const val JUST_BEHIND_M = 100.0

        /** For a bicycle or a walker: on ahead; on, with the road just behind shut; any way at all. */
        fun leadingOn(at: LatLon, headingDeg: Double?, shut: List<Requests.Exclusion>): List<Attempt> = listOfNotNull(
            headingDeg?.let { Attempt(it, shut, false) },
            headingDeg?.let { Attempt(it, shut + Requests.Exclusion(at, ((it + 180) % 360).toInt()), false) },
            Attempt(null, shut, true),
        )

        /** Does it begin backwards, or double back on itself before the first stop? */
        fun turnsRound(route: Route, headingDeg: Double?): Boolean {
            val leg = route.legs.first()
            val pts = leg.points
            val length = Flat.length(pts)
            if (headingDeg != null && length > 5) {
                val begins = Geo.bearingDegrees(pts.first(), Flat.at(pts, minOf(15.0, length)))
                if (Flat.angle(begins, headingDeg) > 120) return true
            }
            if (leg.manoeuvres.any { it.type == 12 || it.type == 13 }) return true
            var last: Double? = null
            for (k in 1 until pts.size) {
                if (Flat.metres(pts[k - 1], pts[k]) < 0.5) continue
                val b = Geo.bearingDegrees(pts[k - 1], pts[k])
                if (last?.let { Flat.angle(it, b) > 170 } == true) return true
                last = b
            }
            return false
        }
    }
}

/** A closure or limit that this vehicle may not pass. Only certain ones, with a known road, belong here. */
class RoadProblem(
    /** The same problem must keep its id. */
    val id: String,
    val kind: Kind,
    /** "A38" or "Mill Lane"; null if it has no name. */
    val road: String?,
    val line: List<LatLon>,
    /** Compass directions in which it is barred, at any point of [line] as drawn; null = both ways. */
    val barredHeadingDeg: Double? = null,
    /** The limit in words, "ten feet six". */
    val limit: String? = null,
    /** UK time: does it apply then? */
    val inForce: (LocalDateTime) -> Boolean = { true },
) {
    enum class Kind { CLOSURE, INCIDENT, HEIGHT, WIDTH, LENGTH, WEIGHT }

    /** "Road closed ahead on the A thirty-eight." */
    val sentence: String
        get() {
            val where = road?.let { " on ${Phrases.roadText(it)}" }.orEmpty()
            return when (kind) {
                Kind.CLOSURE -> "Road closed ahead$where."
                Kind.INCIDENT -> "Road blocked ahead$where."
                else -> "${kind.name.lowercase().replaceFirstChar { it.uppercase() }} limit ahead$where${limit?.let { ", $it" }.orEmpty()}."
            }
        }

    internal val middle: LatLon get() = Flat.middle(line)

    companion object {
        /** From one stretch of core's closures and orders, or null when it doesn't stop this vehicle. */
        fun of(s: Stretch, v: VehicleFigures): RoadProblem? {
            val r = s.record
            if (!r.kind.bars || r.accessOnly || !r.binds(v)) return null
            val over = r.limits.entries.firstOrNull { (d, limit) -> v.over(d, limit) }
            val kind = when (over?.key) {
                Dimension.HEIGHT -> Kind.HEIGHT
                Dimension.WIDTH -> Kind.WIDTH
                Dimension.LENGTH -> Kind.LENGTH
                Dimension.WEIGHT -> Kind.WEIGHT
                null -> if (r.kind == RecordKind.LIMIT) return null else Kind.CLOSURE
            }
            val heading = when (s.dirs) {
                1 -> s.headingDeg.toDouble()
                2 -> (s.headingDeg + 180) % 360.0
                else -> null
            }
            return RoadProblem(r.id, kind, r.road, s.line(), heading, over?.let { words(it.key, it.value) }) { r.activeAt(it) }
        }

        /** For a road that the vehicle has just driven onto: "Width limit six feet six on this road, too narrow for you." */
        fun here(p: ProblemAhead): String {
            val r = of(p)
            val why = when (r.kind) {
                Kind.CLOSURE, Kind.INCIDENT -> return Fixed.CLOSED_HERE
                Kind.HEIGHT -> "too low for you"
                Kind.WIDTH -> "too narrow for you"
                Kind.LENGTH -> "you are too long for it"
                Kind.WEIGHT -> "you are too heavy for it"
            }
            return "${r.kind.name.lowercase().replaceFirstChar { it.uppercase() }} limit${r.limit?.let { " $it" }.orEmpty()} on this road, $why."
        }

        /** [here] for all the limits of that road that stop this vehicle. */
        fun here(all: List<ProblemAhead>): String {
            val one = worst(all)
            if (one.size == 1) return here(one[0])
            val why = if (one.any { it.dimension == Dimension.WEIGHT || it.dimension == null }) "too much for you" else "too small for you"
            return "${limits(one)} on this road, $why."
        }

        /** "Height limit seven feet and width limit six feet six ahead on Mill Lane." */
        fun ahead(all: List<ProblemAhead>): String {
            val one = worst(all)
            if (one.size == 1) return of(one[0]).sentence
            return "${limits(one)} ahead${all.firstNotNullOfOrNull { it.road }?.let { " on ${Phrases.roadText(it)}" }.orEmpty()}."
        }

        /** "Height limit seven feet", for one that has been said before. */
        fun reminder(all: List<ProblemAhead>): String = worst(all).let { one ->
            if (one.size == 1) of(one[0]).let { r -> if (r.kind == Kind.CLOSURE) "Road closed ahead" else limits(one) } else limits(one)
        }

        /** The lowest limit of each kind. */
        private fun worst(all: List<ProblemAhead>) = all.groupBy { of(it).kind }.values.map { same -> same.minBy { it.limit ?: Double.MAX_VALUE } }

        internal fun limits(all: List<ProblemAhead>): String {
            val each = all.map { p -> of(p).let { r -> "${r.kind.name.lowercase()} limit${r.limit?.let { " $it" }.orEmpty()}" } }
            val said = if (each.size == 1) each[0] else each.dropLast(1).joinToString() + " and " + each.last()
            return said.replaceFirstChar { it.uppercase() }
        }

        /** Something found on the road ahead, off the route or without one: see core's RoadAhead. */
        fun of(p: ProblemAhead): RoadProblem {
            val kind = when (p.dimension) {
                Dimension.HEIGHT -> Kind.HEIGHT
                Dimension.WIDTH -> Kind.WIDTH
                Dimension.LENGTH -> Kind.LENGTH
                Dimension.WEIGHT -> Kind.WEIGHT
                null -> if (p.kind == RecordKind.LIMIT) Kind.WEIGHT else Kind.CLOSURE
            }
            return RoadProblem(p.key, kind, p.road, listOf(p.at), limit = p.limit?.let { v -> p.dimension?.let { words(it, v) } })
        }

        internal fun words(d: Dimension, value: Double): String {
            if (d == Dimension.WEIGHT) return Units.tonnesText(value * 1000).let { if (it == "1") "1 tonne" else "$it tonnes" }
            // As signed: to the nearest inch, not rounded up like a vehicle.
            val inches = Math.round(value / Units.METRES_PER_INCH).toInt()
            return "${Phrases.words(inches / 12)} feet" + if (inches % 12 > 0) " ${Phrases.words(inches % 12)}" else ""
        }
    }
}

/**
 * The places where the driver has left a route on purpose. New routes stay away from them until a
 * new trip is planned or the destination is reached (plan §6a, "Keep the decision").
 */
internal class Decisions {
    /** [near]: about the junction itself. [onward]: the old road from there to its next junction, [line]. */
    private class Left(val near: List<Requests.Exclusion>, val onward: List<Requests.Exclusion>, val line: List<LatLon>, val turnedBack: Boolean)

    private val all = ArrayList<Left>()
    private var onIt = 0

    val everything: List<Requests.Exclusion> get() = all.flatMap { it.near + it.onward }

    fun clear() = all.clear()

    /**
     * @param junctionM where on [route] the vehicle left it
     * @param trail where it has been since, oldest first
     * @param turnedBack it turned round on the road itself: then only the way it was going is shut
     * @param stopM where the next stop is: the road to it stays open
     * @param detour there is probably something in the way that isn't known here: the whole road as far as its next junction is
     * shut, not only its beginning (the owner's wish)
     */
    fun left(route: GuidanceRoute, junctionM: Double, trail: List<LatLon>, turnedBack: Boolean, stopM: Double = route.lengthM, detour: Boolean = true) {
        val out = ArrayList<Requests.Exclusion>()
        for (d in OLD_ROUTE_M) {
            val m = junctionM + d
            if (m < 0 || m > route.lengthM - 50) continue // the destination's own road must stay open
            out.add(Requests.Exclusion(route.pointAt(m), if (turnedBack) route.headingAt(m).toInt() % 360 else null))
        }
        if (!turnedBack) {
            // The way back along the road now taken: halfway to the junction, and just behind the vehicle.
            val junction = route.pointAt(junctionM)
            val away = trail.filter { Flat.metres(it, junction) > 15 }
            for (k in setOf(away.size / 2, away.lastIndex)) {
                val b = away.getOrNull(k) ?: continue
                val a = away.getOrNull(k - 1) ?: junction
                if (Flat.metres(a, b) > 2) out.add(Requests.Exclusion(Flat.along(a, b, 0.5), Geo.bearingDegrees(b, a).toInt() % 360))
            }
        }
        val fromM = junctionM + OLD_ROUTE_M.last()
        val toM = if (detour) minOf(nextJunctionM(route, junctionM), stopM - STOP_OPEN_M) else 0.0
        val line = if (toM > fromM + 20) route.between(fromM, toM) else emptyList()
        // Each piece of road between two side roads, or the way back onto it would be the next one.
        val middles = when {
            line.isEmpty() -> emptyList()
            route.roads.isEmpty() -> generateSequence(fromM + 50) { it + 100 }.takeWhile { it < toM }.toList()
            else -> route.roads.filter { it.toM > fromM && it.fromM < toM - 5 && (it.fromM + it.toM) / 2 > fromM && it.toM - it.fromM > 4 }
                .sortedByDescending { it.toM - it.fromM }.take(MOST_PIECES).map { (it.fromM + it.toM) / 2 }.filter { it < stopM - 50 }
        }
        all.add(Left(out, middles.map { Requests.Exclusion(route.pointAt(it), if (turnedBack) route.headingAt(it).toInt() % 360 else null) }, line, turnedBack))
        if (all.size > MOST) all.removeAt(0)
        onIt = 0
    }

    /** Where the route next turns, or crosses a big road, but not so near that it is no detour, nor so far that it is one too many. */
    private fun nextJunctionM(route: GuidanceRoute, junctionM: Double): Double {
        val here = route.roads.firstOrNull { it.toM > junctionM + 30 }
        val most = when {
            // Its next exit isn't known here: only not straight back on by the next slip road.
            here?.roadClass == "motorway" -> 1500.0
            (here?.density ?: 0) >= TOWN -> 1000.0
            else -> 3000.0
        }
        return route.steps.firstOrNull { it.atM > junctionM + 250 }?.atM?.coerceAtMost(junctionM + most) ?: (junctionM + most)
    }

    /** At each position: whoever drives on the road that was thought to be shut after all has a way through, and shuts it no longer. */
    fun at(p: LatLon, headingDeg: Double?) {
        val on = if (headingDeg == null) null else all.firstOrNull { l ->
            l.line.size > 1 && Flat.project(p, l.line).let { it.offM < 12 && Flat.angle(it.headingDeg.toDouble(), headingDeg).let { a -> a < 30 || (!l.turnedBack && a > 150) } }
        }
        onIt = if (on == null) 0 else onIt + 1
        if (on != null && onIt >= 5) {
            all.remove(on)
            onIt = 0
        }
    }

    /**
     * Forwards with the old road shut to its next junction; if there is no such way, or only one far longer than [mostS], back to it
     * farther on. Then, for a dead end only, turning round, first keeping the earlier decisions.
     */
    fun attempts(headingDeg: Double?, always: List<Requests.Exclusion>, mostS: Double? = null): List<Attempt> = buildList {
        val near = all.map { it.near }
        if (all.any { it.onward.isNotEmpty() }) add(Attempt(headingDeg, everything + always, headingDeg == null, mostS))
        if (headingDeg != null) add(Attempt(headingDeg, near.flatten() + always, false))
        else add(Attempt(null, near.flatten() + always, true))
        if (all.size > 1) add(Attempt(null, near.dropLast(1).flatten() + always, true))
        add(Attempt(null, always, true))
    }

    private companion object {
        /** Metres before and after the junction at which the old route is shut. Rejoining it farther on is fine. */
        val OLD_ROUTE_M = listOf(-1000.0, -700.0, -400.0, -200.0, -80.0, -30.0, 25.0, 60.0)
        const val MOST = 10
        const val MOST_PIECES = 60
        /** The last of the road to a stop is never shut: there may be no other. */
        const val STOP_OPEN_M = 300.0
        const val TOWN = 8
    }
}

/** Taking a better route, found unseen, in place of the one being followed. */
object Swap {
    /** How far along [new] it is still [old]. */
    fun sharedM(new: List<LatLon>, old: List<LatLon>): Double {
        var m = 0.0
        var before = new.first()
        for (q in new) {
            if (old.size < 2 || Flat.project(q, old).offM > 12) return m
            m += Flat.metres(before, q)
            before = q
        }
        return m
    }

    /** Only while the vehicle, [drivenM] on, is on the part that both have. A route that begins backwards has none. */
    fun fits(sharedM: Double, drivenM: Double): Boolean = sharedM >= LEAST_M && drivenM <= sharedM

    /** Do they part before or at the next turn, [turnM] on? [comparedM]: so much of the old route was looked at. */
    fun changesTurn(sharedM: Double, turnM: Double, comparedM: Double): Boolean = sharedM < minOf(turnM + BEHIND_M, comparedM - BEHIND_M)

    private const val LEAST_M = 50.0
    /** Past a turn so far, both have taken it alike. */
    private const val BEHIND_M = 30.0
}
