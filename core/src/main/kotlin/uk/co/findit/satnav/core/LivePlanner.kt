package uk.co.findit.satnav.core

import java.time.LocalDateTime

/** A piece of road with lanes shut: open, but slower. [dirs]: 1 along [headingDeg], 3 both ways. */
class SlowStretch(
    val at: LatLon, val headingDeg: Int, val dirs: Int, val line: List<LatLon>,
    /** How many times longer it takes. */
    val factor: Double, val activeAt: (LocalDateTime) -> Boolean,
)

/** Closures and slow roads from the internet, near the roads looked at. They only ever add to the rules of the data package. */
class LiveRules(
    val closures: OrderFile?, val slow: List<SlowStretch>,
    /** Roads with a measured speed, by [Edge.id], in the order they are driven. */
    val measured: Map<Long, MeasuredRoad> = emptyMap(),
    /** Traffic measured now says nothing of a road reached later than this. */
    val measuredUntil: LocalDateTime = LocalDateTime.MIN,
) {
    /**
     * The stretches with a queue, for the engine to weigh other ways against. Neighbouring roads are put together, as
     * the engine can miss very short pieces, and only the worst are given when there are very many: each one costs it time.
     */
    internal fun queues(): List<Pair<List<LatLon>, Double>> {
        class Run(val line: ArrayList<LatLon>, var metres: Double, var usualS: Double, var nowS: Double)
        val runs = ArrayList<Run>()
        for (r in measured.values) {
            if (!r.queue || r.line.size < 2) continue
            val metres = Flat.length(r.line)
            val usual = metres / r.usualKmh
            val last = runs.lastOrNull()
            if (last != null && last.line.last() == r.line.first() && r.factor < 1.5 * last.nowS / last.usualS && last.nowS / last.usualS < 1.5 * r.factor && last.metres < LONGEST_M) {
                last.line.addAll(r.line.drop(1))
                last.metres += metres
                last.usualS += usual
                last.nowS += usual * r.factor
            } else {
                runs.add(Run(ArrayList(r.line), metres, usual, usual * r.factor))
            }
        }
        return runs.sortedByDescending { it.nowS - it.usualS }.take(MOST).map { it.line to it.nowS / it.usualS }
    }

    private companion object {
        const val MOST = 500
        const val LONGEST_M = 2_000.0
    }
}

/** A road whose speed was measured just now, for this vehicle: traffic only ever makes it slower. */
class MeasuredRoad internal constructor(val line: List<LatLon>, val usualKmh: Double, nowKmh: Double) {
    val factor = maxOf(1.0, usualKmh / nowKmh)
    val lostPerM = 3.6 * (factor - 1) / usualKmh
    /** So slow that another way is worth looking for. */
    val queue = factor >= QUEUE
    /** So slow that the driver would call it a queue. Town traffic is always well below the limit, so there it takes more. */
    val jam = factor >= if (usualKmh <= TOWN_KMH) TOWN_JAM else JAM

    private companion object {
        /** Under 70% of what the vehicle would do otherwise, so that an ordinary day changes nothing. */
        const val QUEUE = 1 / 0.7
        const val TOWN_KMH = 50.0
        const val TOWN_JAM = 3.0
        const val JAM = 1.8
    }
}

/** Speeds of traffic measured just now. May wait a few seconds for the internet, never longer. */
interface SpeedSource {
    /** Until when what is measured now is worth using, in UK time. */
    fun until(): LocalDateTime
    /** km/h by [Edge.id], for those of [edges] that have one. Unknown and uncertain ones are left out. */
    fun on(edges: List<Edge>): Map<Long, Double>
}

/** What the device has of them near some routes; null when there is none. Never waits for the internet. */
fun interface LiveSource {
    fun near(routes: List<List<LatLon>>): LiveRules?
}

/** Time lost on slow stretches and in measured traffic. */
internal object Slowdowns {
    class Slowed(val seconds: DoubleArray, val measured: List<Span>)

    /** Seconds lost by each point of a leg that starts at [depart], or null when nothing is known. */
    fun lost(leg: Leg, live: LiveRules?, depart: LocalDateTime): Slowed? {
        if (live == null || live.slow.isEmpty() && live.measured.isEmpty()) return null
        val along = LegPlanner.lengths(leg.points)
        val times = leg.unslowedTimes()
        val out = DoubleArray(leg.points.size)
        val spans = measured(leg, live, depart, along, times, out)
        val any = reported(leg, live.slow, depart, along, times, spans, out)
        return if (any || spans.isNotEmpty()) Slowed(out, spans) else null
    }

    /** Adds what is lost in measured traffic to [out], and tells where it was measured. */
    private fun measured(leg: Leg, live: LiveRules, depart: LocalDateTime, along: DoubleArray, times: DoubleArray, out: DoubleArray): List<Span> {
        if (live.measured.isEmpty()) return emptyList()
        val spans = ArrayList<Span>()
        val at = arrayListOf(0.0)
        val lost = arrayListOf(0.0)
        var reached = 0.0
        var k = 0
        for (e in leg.edges) {
            val from = maxOf(e.fromM, reached) // where two pieces of the check overlap a road comes twice
            if (e.toM <= from) continue
            reached = e.toM
            val road = live.measured[e.id] ?: continue
            while (k < along.lastIndex && along[k] < from) k++
            if (!localAfter(depart, times[k] + lost.last()).isBefore(live.measuredUntil)) break
            at.add(from)
            lost.add(lost.last())
            at.add(e.toM)
            lost.add(lost.last() + (e.toM - from) * road.lostPerM)
            val last = spans.lastOrNull()
            if (last != null && last.toM == from && last.queue == road.jam) spans[spans.lastIndex] = Span(last.fromM, e.toM, road.jam)
            else spans.add(Span(from, e.toM, road.jam))
        }
        var i = 0
        for (p in out.indices) {
            while (i < at.lastIndex && at[i + 1] <= along[p]) i++
            val next = minOf(i + 1, at.lastIndex)
            val d = at[next] - at[i]
            out[p] += lost[i] + if (d > 0) (lost[next] - lost[i]) * ((along[p] - at[i]) / d).coerceIn(0.0, 1.0) else 0.0
        }
        out[out.lastIndex] = maxOf(out.last(), lost.last())
        return spans
    }

    /** The same for lanes reported shut, where nothing was measured: how much time they cost is only a guess. */
    private fun reported(leg: Leg, slow: List<SlowStretch>, depart: LocalDateTime, along: DoubleArray, times: DoubleArray, spans: List<Span>, out: DoubleArray): Boolean {
        val pts = leg.points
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
        if (parts.isEmpty()) return false
        fun timeAt(m: Double): Double {
            val k = along.binarySearch(m).let { if (it >= 0) it else -it - 1 }.coerceIn(1, along.lastIndex)
            val d = along[k] - along[k - 1]
            return times[k - 1] + (times[k] - times[k - 1]) * if (d > 0) (m - along[k - 1]) / d else 1.0
        }
        // Where two sources report the same road, only the slower of them counts.
        val cuts = parts.flatMap { listOf(it.from, it.to) }.distinct().sorted()
        for ((a, b) in cuts.zipWithNext()) {
            val factor = parts.filter { it.from <= a && it.to >= b }.maxOfOrNull { it.factor } ?: continue
            val known = spans.sumOf { maxOf(0.0, minOf(b, it.toM) - maxOf(a, it.fromM)) }
            val extra = (factor - 1) * (timeAt(b) - timeAt(a)) * (1 - known / (b - a)).coerceIn(0.0, 1.0)
            for (i in out.indices) if (along[i] > a) out[i] += extra * minOf(1.0, (along[i] - a) / (b - a))
        }
        return true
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
 * there is a better way that suits the vehicle. Without [source] and [speeds], or with nothing from them, exactly the
 * same as without. One for each request: what [speeds] says is kept no longer than that.
 */
class LivePlanner(
    private val planner: RoutePlanner, private val rules: RoutingRules, private val limit: WorkLimit = WorkLimit(), private val speeds: SpeedSource? = null, private val source: LiveSource?,
) : TripPlanner by planner {

    private val measured = LinkedHashMap<Long, MeasuredRoad>()
    /** Roads asked about already, whatever came of it. */
    private val asked = HashSet<Long>()

    /** What is known near [routes]. With [route]: also the traffic on it, from [alongM] on, for as far as that is worth knowing. */
    private fun news(routes: List<List<LatLon>>, trip: Trip? = null, route: Route? = null, alongM: Double = 0.0): LiveRules? {
        val found = source?.near(routes)
        if (speeds == null) return found
        val until = speeds.until()
        if (trip != null && route != null) {
            val edges = ahead(route, trip.depart, until, alongM).filter { it.id !in asked && it.kmh > 0 }
            val now = if (edges.isEmpty()) emptyMap() else speeds.on(edges)
            for (e in edges) {
                asked.add(e.id)
                val usual = RealTimes.real(e, trip.figures.type == BaseType.HGV, trip.cruiseMph)
                now[e.id]?.takeIf { it > 0 && usual > 0 }?.let { measured[e.id] = MeasuredRoad(e.line, usual, it) }
            }
        }
        return if (measured.isEmpty()) found else LiveRules(found?.closures, found?.slow.orEmpty(), measured, until)
    }

    private fun ahead(route: Route, depart: LocalDateTime, until: LocalDateTime, alongM: Double): List<Edge> {
        val out = ArrayList<Edge>()
        var before = 0.0
        val leftS = route.secondsFrom(alongM)
        var legStartS = leftS - route.seconds // below 0 for what has been driven
        for (leg in route.legs) {
            val along = LegPlanner.lengths(leg.points)
            val times = leg.times()
            var k = 0
            for (e in leg.edges) {
                if (before + e.toM <= alongM) continue
                while (k < along.lastIndex && along[k] < e.fromM) k++
                if (!localAfter(depart, legStartS + times[k]).isBefore(until)) return out
                out.add(e)
            }
            before += along.last()
            legStartS += leg.seconds
        }
        return out
    }

    override fun plan(trip: Trip): PlanResult {
        rules.live = null
        if (source == null && speeds == null) return planner.plan(trip)
        val looked = ArrayList<List<LatLon>>()
        val usual = settled(trip, looked)
        if (usual !is PlanResult.Planned || trip.options.shortest || trip.quick || usual.route.slowedS < WORTH_S) return usual
        if (rules.live?.slow.isNullOrEmpty() && queues() == 0) return usual // slower than usual all along, but no queue to go round
        // Only a wish: when the engine can't do it, the way already found stands.
        var best: PlanResult.Planned = usual
        limit.extra {
            // The other way may have a queue of its own, which isn't known until it has been looked at.
            for (i in 1..MOST_WAYS) {
                val known = queues()
                val other = settled(trip.copy(aroundSlow = true), looked) as? PlanResult.Planned ?: break
                if (other.route.seconds < best.route.seconds && usual.route.seconds - other.route.seconds >= WORTH_S && Detour.fits(other, usual)) best = other
                if (queues() == known) break
            }
        }
        return if (best === usual) usual else best.changedByLive()
    }

    private fun queues() = measured.values.count { it.queue }

    /** Plan, look for what is new near that route, and plan again until nothing on it is closed. */
    private fun settled(trip: Trip, looked: MutableList<List<LatLon>>): PlanResult {
        var changed = false
        repeat(MOST_ROUNDS) {
            val got = planner.plan(trip)
            if (got !is PlanResult.Planned) return got
            looked.add(got.route.points)
            rules.live = news(looked, trip, got.route) ?: return got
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
        rules.live = news(listOf(route.points))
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
        rules.live = news(listOf(current.route.points), trip, current.route, alongM)
        val route = planner.retimed(current.route, trip.depart, alongM, nextStop)
        val leftS = route.secondsFrom(alongM)
        val delay = leftS - planner.retimed(current.route, trip.depart, alongM, nextStop, null).secondsFrom(alongM)
        // Without a delay ahead, and no closure that may have ended, the way is as good as it was. Slower than usual all along is no queue to go round.
        val queue = !rules.live?.slow.isNullOrEmpty() || queues() > 0
        if (trip.heading == null || trip.options.shortest || (delay < SAVES_S || !queue) && !current.live) return Review(route, null, 0.0)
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
        /** Other ways tried round queues. */
        const val MOST_WAYS = 4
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
