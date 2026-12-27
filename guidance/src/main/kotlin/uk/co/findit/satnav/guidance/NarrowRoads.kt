package uk.co.findit.satnav.guidance

import uk.co.findit.satnav.core.Dimension
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.ProblemAhead
import uk.co.findit.satnav.core.SizeLimit

/** A street on the route that is too narrow for the vehicle, but which it may use. Metres along the route. */
class NarrowRoad(val limit: SizeLimit, val fromM: Double, val toM: Double) {
    /** From [beforeM] ahead of it until its end: a route may begin on it, or have been worked out while the vehicle drove on. */
    fun near(alongM: Double, beforeM: Double) = alongM in fromM - beforeM..toM
}

/**
 * A narrow street that leads to a stop, and that the driver has chosen to stay out of: "As close as possible". [line]: the way along it, up to the stop. [key] and [road]: of its limit.
 */
data class StreetToStop(val line: List<LatLon>, val key: String, val road: String?) {
    /** A place on it near its beginning: shut there, no route comes through it. */
    val shutAt: LatLon get() = Flat.at(line, minOf(SHUT_M, Flat.length(line) / 2))

    /**
     * Has the driver gone in all the same? [came]: where the vehicle has just been, oldest first. It must have gone along
     * the street for a bit, in either direction: another road may cross it.
     */
    fun entered(came: List<LatLon>): Boolean {
        val on = came.takeLast(LOOK_BACK).asReversed().map { Flat.project(it, line) }.takeWhile { it.offM <= ON_M }.map { it.alongM }
        return on.isNotEmpty() && on.max() - on.min() >= minOf(ALONG_M, Flat.length(line) / 2)
    }

    /** How many of the last places in [came] belong to going in now, rather than to an earlier time: the last ones, if they are on it. */
    fun now(came: List<LatLon>): Int = came.takeLast(LOOK_BACK).takeLastWhile { Flat.project(it, line).offM <= ON_M }.size

    /**
     * Has it come out again where the street begins? It was in it, and its last places are off the street, near that end.
     * The same is true of another part of the street, beyond its beginning; but whoever is there hasn't been in yet. So
     * [came] is only what belongs to this time (see [now]).
     *
     * It may have been a short look: any place on the street that can't be a poor position at the junction is enough.
     *
     * One poor position on the way out changes nothing. Whoever drives off beside a street that leaves at a sharp angle
     * isn't seen as out: from there they might as well be in it, or in a side road of it.
     */
    fun left(came: List<LatLon>): Boolean {
        val places = came.map { Flat.project(it, line) }
        val near = minOf(SHUT_M, Flat.length(line) / 2)
        val off = places.takeLastWhile { it.offM > ON_M }
        if (off.size < OUT || off.takeLast(OUT).any { it.alongM > near }) return false
        return places.dropLast(off.size).any { it.offM <= ON_M && it.alongM >= minOf(ON_M, Flat.length(line) / 2) }
    }

    /** The same for a vehicle that comes in by another way, from what was seen of its road. */
    fun isOn(seen: List<ProblemAhead>): Boolean =
        seen.any { it.dimension == Dimension.WIDTH && it.metres < BEGINS_M && (it.key == key || road != null && it.road == road) }

    companion object {
        private const val SHUT_M = 20.0
        private const val ON_M = 12.0
        private const val ALONG_M = 25.0
        private const val LOOK_BACK = 6
        private const val OUT = 3
        private const val BEGINS_M = 5.0
        /** Streets that follow each other so closely are one. */
        private const val JOINED_M = 50.0

        /**
         * The narrow street at the end of a leg that runs from [startM] to [endM] of the route, or null. Not when the leg
         * begins on it as well: then there is nothing to stay out of. With it: where it begins.
         */
        fun at(roads: List<NarrowRoad>, startM: Double, endM: Double, between: (Double, Double) -> List<LatLon>): Pair<StreetToStop, Double>? {
            var first: NarrowRoad? = null
            for (r in roads.filter { it.fromM < endM - 1 }.sortedByDescending { it.toM }) {
                if (r.toM >= (first?.fromM ?: endM) - JOINED_M && r.fromM < (first?.fromM ?: endM)) first = r
            }
            val road = first?.takeIf { it.fromM > startM + JOINED_M } ?: return null
            return StreetToStop(between(road.fromM, endM), road.limit.key, road.limit.road) to road.fromM
        }
    }
}

/** When to say so: once on the way there, or on it, and not again within ten minutes, also when another route goes along the same street. */
class NarrowRoads {
    /** By street and figure: when it was last said, or still so. */
    private val said = HashMap<String, Long>()
    private var roads: List<NarrowRoad>? = null
    private var stoodM = 0.0

    /**
     * Those to be said now. [mps]: null when the position carries no speed; then getting along the route shows that the
     * vehicle moves. [told]: said already in another way, while there was no route.
     */
    fun due(on: List<NarrowRoad>, alongM: Double, mps: Double?, elapsedMs: Long, told: (SizeLimit) -> Boolean = { false }): List<NarrowRoad> {
        if (roads !== on || alongM < stoodM) {
            roads = on
            stoodM = alongM
        }
        val moving = if (mps != null) mps >= 1 else alongM - stoodM >= MOVED_M
        return on.filter { road ->
            if (!road.near(alongM, maxOf(BEFORE_M, (mps ?: 0.0) * BEFORE_S))) return@filter false
            val street = "${road.limit.road ?: road.limit.key} ${road.limit.limit}"
            if (told(road.limit)) said[street] = elapsedMs
            val again = said[street].let { it == null || elapsedMs - it >= AGAIN_MS }
            // While it is still near, the ten minutes don't begin to run.
            if (moving || !again) said[street] = elapsedMs
            moving && again
        }
    }

    companion object {
        /** So far before it, or so many seconds. */
        const val BEFORE_M = 200.0
        private const val BEFORE_S = 15.0
        private const val MOVED_M = 10.0
        const val AGAIN_MS = 600_000L
    }
}
