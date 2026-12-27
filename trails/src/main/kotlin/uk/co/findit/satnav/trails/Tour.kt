package uk.co.findit.satnav.trails

import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Units

/** Which trail: one of the user's own, or a Found lane by its lasting id. */
sealed class TrailRef {
    abstract val id: String
    data class Mine(override val id: String) : TrailRef()
    data class Found(val laneId: String) : TrailRef() { override val id get() = laneId }
}

/**
 * A Found lane as it was on the sender's device. It keeps its grade and warnings, so that a lane never
 * becomes "the user's own" (and so assumed fine to drive) just by being shared.
 */
data class LaneSnapshot(val name: String, val line: List<LatLon>, val grade: Int, val gradeReason: String, val warnings: List<String>, val checked: String)

sealed class TourItem {
    abstract val name: String

    /** [reverse]: against the trail's own direction (a Found lane's own direction is end 1 to end 2). */
    data class Lane(val ref: TrailRef, val reverse: Boolean = false, override val name: String = "", val snapshot: LaneSnapshot? = null) : TourItem()

    /** Fuel, food, a postcode, or the finish. */
    data class Stop(override val name: String, val at: LatLon, val detail: String? = null) : TourItem()
}

data class Tour(val id: String, val name: String, val items: List<TourItem>, val createdMillis: Long)

enum class ItemState { TO_DO, DRIVEN, SKIPPED, LEFT, BLOCKED }

/** How far a tour has got. Saved after every change, so it lasts through restarts and overnight. */
data class TourProgress(
    val tourId: String,
    val states: List<ItemState>,
    /** The item being driven to or along; null when the tour is finished or stopped. */
    val current: Int? = null,
    val onLane: Boolean = false,
    /** An item left partway, waiting for "Skip the rest, or come back to it?" once stationary. */
    val ask: Int? = null,
)

/** A lane of a tour with its line in the direction it is to be driven. */
class LaneLine(val item: Int, val name: String, val parts: List<LinePart>) {
    val start: LatLon get() = parts.first().points.first()
    val end: LatLon get() = parts.last().points.last()
    val lengthM: Double get() = parts.sumOf { Flat.length(it.points) }
}

/** The times shown on the planning screen. Lanes start at 8 mph and follow the user's own recordings. */
class LanePace(var mps: Double = START_MPS) {
    /** [movingSeconds] without the time standing still. Short or odd recordings teach nothing. */
    fun learn(metres: Double, movingSeconds: Double) {
        if (metres < 500 || movingSeconds < 60) return
        val seen = metres / movingSeconds
        if (seen in 1.0..14.0) mps = 0.7 * mps + 0.3 * seen
    }

    fun seconds(metres: Double) = metres / mps

    companion object {
        const val START_MPS = 8 * Units.METRES_PER_MILE / 3600

        /** Seconds on the move in a recording: gaps and stops left out. */
        fun movingSeconds(trail: MyTrail): Double = trail.segments.sumOf { s ->
            s.zipWithNext().sumOf { (a, b) ->
                val t = if (a.utcMillis != null && b.utcMillis != null) (b.utcMillis - a.utcMillis) / 1000.0 else 0.0
                if (t in 0.0..60.0 && t > 0 && Flat.metres(a.at, b.at) / t > 0.5) t else 0.0
            }
        }
    }
}

/** "Suggest order": least time on the road between lanes. Only ever used when asked for. */
object TourOrder {
    /** [oneWay]: it may only be driven as it is now. */
    class Item(val start: LatLon, val end: LatLon, val oneWay: Boolean)
    /** The order, and which lanes to turn round. [unreachable]: some pair had no road between them. */
    class Suggestion(val order: List<Int>, val turned: Set<Int>, val roadSeconds: Double, val unreachable: Boolean)

    private const val NO_ROAD = 1e7 // finite, so that a tour with one bad gap still gets an order

    /**
     * [times]: driving seconds from every place in the first list to every one in the second; null
     * where there is no way (the matrix call).
     */
    fun suggest(from: LatLon, items: List<Item>, finish: LatLon?, times: (List<LatLon>, List<LatLon>) -> List<List<Double?>>): Suggestion {
        if (items.isEmpty()) return Suggestion(emptyList(), emptySet(), 0.0, false)
        val n = items.size
        // Way 2i drives item i as it is, 2i+1 turned round.
        val starts = items.flatMap { listOf(it.start, it.end) }
        val ends = items.flatMap { listOf(it.end, it.start) }
        val table = times(listOf(from) + ends, starts + listOfNotNull(finish))
        fun cost(a: Int, b: Int) = table[a + 1][b] ?: NO_ROAD
        fun last(a: Int) = if (finish == null) 0.0 else cost(a, 2 * n)
        fun allowed(way: Int) = way % 2 == 0 || !items[way / 2].oneWay
        fun total(ways: List<Int>): Double {
            var at = -1
            var sum = 0.0
            for (w in ways) { sum += cost(at, w); at = w }
            return sum + last(at)
        }
        val best = if (n <= 10) exact(n, ::cost, ::last, ::allowed) else improved(n, ::allowed, ::total)
        val sum = total(best)
        return Suggestion(best.map { it / 2 }, best.filter { it % 2 == 1 }.map { it / 2 }.toSet(), sum % NO_ROAD, sum >= NO_ROAD)
    }

    /** Every order, by the usual table of "these done, ending here". */
    private fun exact(n: Int, cost: (Int, Int) -> Double, last: (Int) -> Double, allowed: (Int) -> Boolean): List<Int> {
        val sets = 1 shl n
        val best = Array(sets) { DoubleArray(2 * n) { Double.MAX_VALUE } }
        val before = Array(sets) { IntArray(2 * n) { -1 } }
        for (w in 0 until 2 * n) if (allowed(w)) best[1 shl w / 2][w] = cost(-1, w)
        for (done in 1 until sets) for (a in 0 until 2 * n) {
            val so = best[done][a]
            if (so == Double.MAX_VALUE) continue
            for (b in 0 until 2 * n) {
                if (done and (1 shl b / 2) != 0 || !allowed(b)) continue
                val all = done or (1 shl b / 2)
                val c = so + cost(a, b)
                if (c < best[all][b]) { best[all][b] = c; before[all][b] = a }
            }
        }
        var set = sets - 1
        var at = (0 until 2 * n).filter { best[set][it] < Double.MAX_VALUE }.minByOrNull { best[set][it] + last(it) }!!
        val out = ArrayList<Int>()
        while (at >= 0) { out.add(at); val p = before[set][at]; set = set xor (1 shl at / 2); at = p }
        return out.asReversed()
    }

    /** For long tours: nearest first, then moving and turning single lanes while that helps. */
    private fun improved(n: Int, allowed: (Int) -> Boolean, total: (List<Int>) -> Double): List<Int> {
        val left = (0 until n).toMutableSet()
        var ways = listOf<Int>()
        while (left.isNotEmpty()) {
            val w = left.flatMap { listOf(2 * it, 2 * it + 1) }.filter(allowed).minByOrNull { total(ways + it) }!!
            ways = ways + w
            left.remove(w / 2)
        }
        var least = total(ways)
        repeat(20) {
            var better = false
            for (i in 0 until n) for (turn in 0..1) for (to in 0 until n) {
                val w = 2 * i + turn
                if (!allowed(w)) continue
                val tried = ways.filter { it / 2 != i }.toMutableList().apply { add(to, w) }
                val c = total(tried)
                if (c < least - 1) { ways = tried; least = c; better = true }
            }
            if (!better) return ways
        }
        return ways
    }
}
