package uk.co.findit.satnav.core

import java.time.LocalDateTime

/** A piece of road with lanes shut: open, but slower. [dirs]: 1 along [headingDeg], 3 both ways. */
class SlowStretch(
    val at: LatLon, val headingDeg: Int, val dirs: Int, val line: List<LatLon>,
    /** How many times longer it takes. */
    val factor: Double, val activeAt: (LocalDateTime) -> Boolean,
)

/** Closures and slow roads from the internet, near the roads looked at. They only ever add to the rules of the data package. */
class LiveRules(val closures: OrderFile?, val slow: List<SlowStretch>)

/** What the device has of them near some routes; null when there is none. Never waits for the internet. */
fun interface LiveSource {
    fun near(routes: List<List<LatLon>>): LiveRules?
}

/** Time lost on slow stretches. */
internal object Slowdowns {
    /** Seconds lost by each point of a leg that starts at [depart], or null when none. */
    fun lost(leg: Leg, slow: List<SlowStretch>, depart: LocalDateTime): DoubleArray? {
        if (slow.isEmpty()) return null
        val pts = leg.points
        val along = LegPlanner.lengths(pts)
        val times = leg.unslowedTimes()
        class Part(val from: Double, val to: Double, val factor: Double)
        val parts = slow.mapNotNull { s ->
            val k = (1 until pts.size).firstOrNull { k ->
                if (LegPlanner.farFrom(s.at, pts[k - 1], pts[k])) return@firstOrNull false
                val turn = LegPlanner.turn(Flat.heading(pts[k - 1], pts[k]), s.headingDeg)
                Flat.nearestOn(s.at, pts[k - 1], pts[k]).second <= LegPlanner.PASS_M && (turn < 50 || s.dirs == 3 && turn > 130)
            } ?: return@mapNotNull null
            if (!s.activeAt(localAfter(depart, times[k]))) return@mapNotNull null
            val middle = along[k - 1] + Flat.nearestOn(s.at, pts[k - 1], pts[k]).first * (along[k] - along[k - 1])
            val half = Flat.length(s.line) / 2
            Part(maxOf(0.0, middle - half), minOf(along.last(), middle + half), s.factor)
        }
        if (parts.isEmpty()) return null
        fun timeAt(m: Double): Double {
            val k = along.binarySearch(m).let { if (it >= 0) it else -it - 1 }.coerceIn(1, along.lastIndex)
            val d = along[k] - along[k - 1]
            return times[k - 1] + (times[k] - times[k - 1]) * if (d > 0) (m - along[k - 1]) / d else 1.0
        }
        // Where two sources report the same road, only the slower of them counts.
        val cuts = parts.flatMap { listOf(it.from, it.to) }.distinct().sorted()
        val out = DoubleArray(pts.size)
        for ((a, b) in cuts.zipWithNext()) {
            val factor = parts.filter { it.from <= a && it.to >= b }.maxOfOrNull { it.factor } ?: continue
            val extra = (factor - 1) * (timeAt(b) - timeAt(a))
            for (i in out.indices) if (along[i] > a) out[i] += extra * minOf(1.0, (along[i] - a) / (b - a))
        }
        return out
    }
}

/**
 * Would another way that saves time be a good one? Traffic may only choose between roads that are fine for
 * the vehicle: never onto tracks or narrow lanes to save minutes (plan §6c).
 */
internal object Detour {
    /** Metres more of small roads that are still all right: a short link. */
    private const val MORE_MINOR_M = 1000.0
    private val MAIN = setOf("motorway", "trunk", "primary", "secondary")
    internal val HARD = setOf("paved_smooth", "paved", "paved_rough")

    /** Is it good enough by itself, with nothing to compare it with? Unpaved or small roads may be the only way, but that isn't known here. */
    fun plain(p: PlanResult.Planned): Boolean {
        val edges = p.route.legs.flatMap { it.edges }
        fun metres(which: (Edge) -> Boolean) = edges.filter(which).sumOf { it.toM - it.fromM }
        return p.notes.isEmpty() && p.access.isEmpty() && p.passes.isEmpty() && metres { it.roadClass !in MAIN } <= MORE_MINOR_M && metres { it.surface !in HARD || it.use !in ORDINARY } <= 1
    }

    /** [old]: the route it would replace, from [fromM] metres along it on. */
    fun fits(new: PlanResult.Planned, old: PlanResult.Planned, fromM: Double = 0.0): Boolean {
        fun metres(p: PlanResult.Planned, from: Double, which: (Edge) -> Boolean): Double {
            var sum = 0.0
            var before = 0.0
            for (leg in p.route.legs) {
                var reached = maxOf(0.0, from - before)
                for (e in leg.edges) { // where two pieces of the check overlap a road comes twice
                    val a = maxOf(e.fromM, reached)
                    if (e.toM <= a) continue
                    if (which(e)) sum += e.toM - a
                    reached = e.toM
                }
                before += Flat.length(leg.points)
            }
            return sum
        }
        fun more(which: (Edge) -> Boolean) = metres(new, 0.0, which) - metres(old, fromM, which)
        fun toll(p: PlanResult.Planned) = p.route.legs.any { "\"has_toll\":true" in it.answer.orEmpty().replace(" ", "") }
        // Whatever the old route didn't have to be told about: turning round, a limit without a figure, an access-only road.
        val told = old.notes.map { it.text }.toSet()
        return new.notes.none { it.text !in told } && old.access.containsAll(new.access) &&
            new.passes.all { p -> old.passes.any { it.key == p.key } } && new.narrow.all { p -> old.narrow.any { it.key == p.key } } && !(toll(new) && !toll(old)) &&
            more { it.roadClass !in MAIN } <= MORE_MINOR_M &&
            // Not known counts as unpaved.
            more { it.surface !in HARD || it.use !in ORDINARY } <= 1
    }

    private val ORDINARY = setOf("road", "ramp", "turn_channel")
}

/**
 * [RoutePlanner] with what is known from the internet: closures are avoided like any other, slow roads only when
 * there is a better way that suits the vehicle. Without [source], or with nothing from it, exactly the same as without.
 */
class LivePlanner(private val planner: RoutePlanner, private val rules: RoutingRules, private val limit: WorkLimit = WorkLimit(), private val source: LiveSource?,
) : TripPlanner by planner {

    override fun plan(trip: Trip): PlanResult {
        rules.live = null
        val source = source ?: return planner.plan(trip)
        val looked = ArrayList<List<LatLon>>()
        val usual = settled(trip, source, looked)
        if (usual !is PlanResult.Planned || trip.options.shortest || trip.quick || usual.route.slowedS < WORTH_S) return usual
        // Only a wish: when the engine can't do it, the way already found stands.
        val other = limit.extra { settled(trip.copy(aroundSlow = true), source, looked) as? PlanResult.Planned } ?: return usual
        return if (usual.route.seconds - other.route.seconds >= WORTH_S && Detour.fits(other, usual)) other.changedByLive() else usual
    }

    /** Plan, look for what is new near that route, and plan again until nothing on it is closed. */
    private fun settled(trip: Trip, source: LiveSource, looked: MutableList<List<LatLon>>): PlanResult {
        var changed = false
        repeat(MOST_ROUNDS) {
            val got = planner.plan(trip)
            if (got !is PlanResult.Planned) return got
            looked.add(got.route.points)
            rules.live = source.near(looked) ?: return got
            val closed = rules.live!!.closures != null && planner.nowInForce(trip, got.route, 0.0, 0, got.met) != null
            if (!closed) {
                val timed = got.with(planner.retimed(got.route, trip.depart, 0.0, 0))
                return if (changed) timed.changedByLive() else timed
            }
            changed = true
        }
        return PlanResult.Unreachable(
            trip.stops.lastIndex, FailReason.TOO_MANY_TRIES, "", false, emptyList(), false, rules.messages, trip.stops.lastIndex, null, trip,
        )
    }

    /** With the closures near the stop and near the way that failed, whatever was looked at since. */
    override fun closest(trip: Trip, failed: PlanResult.Unreachable, streets: (LatLon, Double) -> List<Place>): ClosestPoint? {
        val stop = trip.stops[maxOf(failed.stop, 0)].at
        val around = (-2..2).map { i -> listOf(LatLon(stop.lat + i * AROUND, stop.lon - 3 * AROUND), LatLon(stop.lat + i * AROUND, stop.lon + 3 * AROUND)) }
        source?.let { rules.live = it.near(around + listOfNotNull(failed.through?.first?.points)) }
        return planner.closest(trip, failed, streets)
    }

    override fun nowInForce(trip: Trip, route: Route, alongM: Double, nextStop: Int, known: Set<String>): InForce? {
        source?.let { rules.live = it.near(listOf(route.points)) }
        return planner.nowInForce(trip, route, alongM, nextStop, known)
    }

    override fun ahead(look: Look): RoadView? {
        // What is known of the roads right ahead; there is no time here for the rest of the country.
        source?.let { rules.live = it.near(listOf(listOf(look.at, Flat.offset(look.at, look.headingDeg, look.metres)))) }
        return planner.ahead(look)
    }

    /**
     * Looks again at a route being driven ([current], [alongM] along, on the way to stop [nextStop]). [trip]: from
     * here, moving, to the stops that are left. For when [nowInForce] has found nothing.
     */
    override fun review(trip: Trip, current: PlanResult.Planned, alongM: Double, nextStop: Int): Review {
        source?.let { rules.live = it.near(listOf(current.route.points)) }
        val route = planner.retimed(current.route, trip.depart, alongM, nextStop)
        val leftS = route.secondsFrom(alongM)
        val delay = leftS - planner.retimed(current.route, trip.depart, alongM, nextStop, emptyList()).secondsFrom(alongM)
        // Without a delay ahead, and no closure that may have ended, the way is as good as it was.
        if (trip.heading == null || trip.options.shortest || delay < SAVES_S && !current.live) return Review(route, null, 0.0)
        val other = plan(trip.copy(mayTurn = false)) as? PlanResult.Planned
        val saves = leftS - (other?.route?.seconds ?: leftS)
        return if (other != null && saves >= SAVES_S && Detour.fits(other, current, alongM)) Review(route, other, saves) else Review(route, null, 0.0)
    }

    private companion object {
        /** Before setting off, another way must save this much to be worth taking. */
        const val WORTH_S = 60.0
        /** On the way it must save five minutes: the route accepted otherwise stays (plan §6c). */
        const val SAVES_S = 300.0
        const val MOST_ROUNDS = 10
        /** Degrees between the lines looked along near a stop. */
        const val AROUND = 0.03
    }
}

/** The outcome of [TripPlanner.review]. */
class Review(
    /** The same route, its times as things are now. */
    val route: Route,
    /** A better one, already checked in every way. */
    val better: PlanResult.Planned?, val savesS: Double,
)
