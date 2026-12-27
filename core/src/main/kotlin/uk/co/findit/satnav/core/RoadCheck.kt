package uk.co.findit.satnav.core

/** The way to a place as the routing engine's table gives it. Closures and orders aren't in it: only a route is checked for those. */
data class RoadWay(val metres: Double, val seconds: Double)

/** What is known about the way to one place. */
sealed class RoadAnswer {
    /** Where the vehicle was when it was worked out. */
    abstract val from: LatLon

    data class Way(override val from: LatLon, val way: RoadWay) : RoadAnswer()
    /** The table has no way there. [sure]: from two places well apart, so it isn't where the vehicle stood. */
    data class None(override val from: LatLon, val atMs: Long, val sure: Boolean = false) : RoadAnswer()
    /** It couldn't be worked out: says nothing about the place. */
    data class Failed(override val from: LatLon, val atMs: Long) : RoadAnswer()
}

/**
 * Road distances for the places in the Nearest-4 list (plan section 6): what is remembered, and what follows from it. Found
 * in the background; the list and its order never wait for it. Changing it gives a new one, so any thread may read it.
 */
class RoadCheck(private val known: Map<LatLon, RoadAnswer> = emptyMap()) {
    fun with(found: Map<LatLon, RoadAnswer>): RoadCheck {
        // What lies far behind is of no more use.
        val here = found.values.firstOrNull()?.from ?: return this
        val sure = found.mapValues { (place, a) ->
            val before = known[place]
            if (a is RoadAnswer.None && before is RoadAnswer.None && (before.sure || moved(before, a.from) >= APART_M)) a.copy(sure = true) else a
        }
        return RoadCheck(known.filterValues { Geo.distanceMetres(it.from, here) < FORGET_M } + sure)
    }

    /** Has it to be asked for (again)? [exact]: its road distance is being shown, not only the marker. */
    fun isDue(place: LatLon, here: LatLon, exact: Boolean, nowMs: Long): Boolean = when (val a = known[place]) {
        null -> true
        is RoadAnswer.Failed -> nowMs - a.atMs > RETRY_MS
        is RoadAnswer.None -> isStale(a, here, nowMs) || !a.sure && moved(a, here) >= APART_M
        is RoadAnswer.Way -> moved(a, here) > if (exact) exactM(a) / 2 else maxOf(500.0, a.way.metres / 4)
    }

    /** The way there, while the vehicle is still about where it was worked out from. */
    fun way(place: LatLon, here: LatLon): RoadWay? = (known[place] as? RoadAnswer.Way)?.takeIf { moved(it, here) <= exactM(it) }?.way

    /** It has been tried, and couldn't be worked out. */
    fun failed(place: LatLon): Boolean = known[place] is RoadAnswer.Failed

    /** No way was found; the place may still be listed. */
    fun noWay(place: LatLon): Boolean = known[place] is RoadAnswer.None

    /** The vehicle can't get there at all: left out of the list. Only for a while, as a place that isn't listed isn't asked for again. */
    fun isOut(place: LatLon, here: LatLon, nowMs: Long): Boolean = (known[place] as? RoadAnswer.None)?.let { it.sure && !isStale(it, here, nowMs) } == true

    private fun isStale(a: RoadAnswer.None, here: LatLon, nowMs: Long) = moved(a, here) > STALE_M || nowMs - a.atMs > STALE_MS

    /** "Long way round": much further by road than it looks, as the vehicle stood when it was worked out. */
    fun isLongWay(place: LatLon): Boolean = (known[place] as? RoadAnswer.Way)?.let { isLong(it.way.metres, Geo.distanceMetres(it.from, place)) } == true

    private fun moved(a: RoadAnswer, here: LatLon) = Geo.distanceMetres(a.from, here)
    private fun exactM(a: RoadAnswer.Way) = maxOf(150.0, a.way.metres * 0.15)

    companion object {
        private const val LONG_TIMES = 2.0
        private const val LONG_MORE_M = 2 * 1609.344
        private const val RETRY_MS = 60_000L
        private const val FORGET_M = 10_000.0
        private const val APART_M = 500.0
        private const val STALE_M = 2_000.0
        private const val STALE_MS = 600_000L

        fun isLong(roadM: Double, straightM: Double) = roadM > LONG_TIMES * straightM && roadM - straightM >= LONG_MORE_M

        /**
         * The answers for [places], from the engine's table ([ask]; null in it: no way, null for all: it failed). A place without
         * a way is asked for again, with any road near it ([wide]). When not one place has a way it is where the vehicle
         * stands that is the trouble, so that says nothing about them.
         */
        fun answers(places: List<LatLon>, from: LatLon, nowMs: Long, anyBefore: Boolean, ask: (List<LatLon>, wide: Boolean) -> List<RoadWay?>?): Map<LatLon, RoadAnswer> {
            val out = HashMap<LatLon, RoadAnswer>()
            val first = ask(places, false)
            places.forEachIndexed { i, p -> first?.getOrNull(i)?.let { out[p] = RoadAnswer.Way(from, it) } }
            val left = places.filter { it !in out }
            if (left.isEmpty()) return out
            val again = if (first == null) null else ask(left, true)
            left.forEachIndexed { i, p -> again?.getOrNull(i)?.let { out[p] = RoadAnswer.Way(from, it) } }
            val sure = again != null && (anyBefore || out.isNotEmpty())
            for (p in left) if (p !in out) out[p] = if (sure) RoadAnswer.None(from, nowMs) else RoadAnswer.Failed(from, nowMs)
            return out
        }
    }
}
