package uk.co.findit.satnav.guidance

import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Geo

/**
 * How far the vehicle has moved sideways, against where it was driving a little earlier. A slip road
 * can run 10 m beside the main road for hundreds of metres: too near to tell by distance alone, as GPS
 * is often that far out. But GPS error changes slowly, so it is the same before and after a fork and
 * drops out here. How much it does wander is measured on the drive itself.
 */
internal class SideShift {
    /** [sideM]: metres from the route, positive to the right. */
    private class Seen(val ms: Long, val alongM: Double, val sideM: Double, val roadDeg: Double, val shiftM: Double?)

    private val seen = ArrayDeque<Seen>()

    fun clear() = seen.clear()

    fun add(ms: Long, alongM: Double, sideM: Double, roadDeg: Double) {
        if (seen.lastOrNull()?.let { ms - it.ms > GAP_MS } == true) seen.clear()
        // The same measure at every moment shows how large it gets with nothing going on.
        val now = mean(ms, sideM)
        val before = seen.filter { ms - it.ms in WINDOW_MS + 1..WINDOW_MS + BEFORE_MS }
        seen.addLast(Seen(ms, alongM, sideM, roadDeg, if (before.size >= FEWEST) now - before.map { it.sideM }.average() else null))
        while (ms - seen.first().ms > MEMORY_MS) seen.removeFirst()
    }

    private fun mean(ms: Long, latest: Double) = (seen.filter { ms - it.ms < WINDOW_MS }.map { it.sideM } + latest).average()

    /** Usual distance from the route line: GPS error and lane. */
    fun usualOffM(): Double = seen.map { abs(it.sideM) }.sorted().let { if (it.size < 8) 0.0 else it[it.size / 2] }

    /**
     * Sideways shift over the last seconds since the fork at [forkM], and what it must exceed to mean another
     * road; null until there is enough to go by.
     */
    fun since(forkM: Double, accuracyM: Double): Pair<Double, Double>? {
        val last = seen.lastOrNull() ?: return null
        val now = seen.filter { last.ms - it.ms < WINDOW_MS && it.alongM > forkM }
        val passed = seen.lastOrNull { it.alongM <= forkM } ?: return null
        val before = seen.filter { it.alongM <= forkM && passed.ms - it.ms < BEFORE_MS }
        if (now.size < FEWEST || last.ms - now.first().ms < WINDOW_MS - 1500 || before.size < FEWEST) return null
        val calm = seen.filter { it.alongM <= forkM }.mapNotNull { it.shiftM }
        val wander = if (calm.size < 10) UNKNOWN_M else WANDERS * sqrt(calm.sumOf { it * it } / calm.size)
        // Where the road bends, an error that lay along it now lies across it.
        fun direction(part: List<Seen>) = part[0].roadDeg.let { a -> a + part.map { Geo.relativeDegrees(it.roadDeg, a) }.average() }
        val bend = Flat.angle(direction(now), direction(before)).coerceAtMost(90.0)
        val turnedIn = 2.5 * maxOf(usualOffM(), accuracyM / 2) * sin(Math.toRadians(bend))
        val side = now.map { it.sideM }.average()
        val moved = side - before.map { it.sideM }.average()
        // Back on the line after having been beside it is no sign of another road: it must be off the line now, on that side.
        val real = if (moved * side <= 0) 0.0 else if (abs(side) < OFF_LINE_M) moved * abs(side) / (2 * OFF_LINE_M) else moved
        return real to maxOf(LEAST_M, wander, accuracyM) + turnedIn
    }

    private companion object {
        const val WINDOW_MS = 4000L
        const val BEFORE_MS = 10_000L
        const val MEMORY_MS = 150_000L
        const val GAP_MS = 3000L
        const val FEWEST = 3
        /** More than two lanes' width. */
        const val LEAST_M = 9.0
        /** With too little of the drive to measure by. */
        const val UNKNOWN_M = 18.0
        const val OFF_LINE_M = 8.0
        const val WANDERS = 3.0
    }
}
