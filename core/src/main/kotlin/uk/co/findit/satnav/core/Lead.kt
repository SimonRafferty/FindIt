package uk.co.findit.satnav.core

/**
 * The road a moving vehicle will have driven by the time a new route has been worked out: [line], in [seconds]. The
 * route is planned from its end, and then put together with it, so that it fits wherever on it the vehicle is.
 */
class Lead(private val line: List<LatLon>, private val seconds: Double) {
    private val metres = Flat.length(line)

    /** The trip from there. The direction matters only where the trip has one: without, it may turn round. */
    fun before(trip: Trip): Trip = trip.copy(
        start = line.last(), came = if (trip.came.isEmpty()) trip.came else trip.came + line.dropLast(1), heading = trip.heading?.let { Geo.bearingDegrees(Flat.at(line, maxOf(0.0, metres - 15)), line.last()) },
    )

    fun joined(p: PlanResult.Planned): PlanResult.Planned = p.after(line, seconds).withZones(p.zones.shifted(metres))

    companion object {
        /** On the [road] ahead at [mps], when the answer will take [waitS]. Null: too short to matter. [mostM]: no farther than this. */
        fun of(road: List<LatLon>, mps: Double, waitS: Double, mostM: Double = LONGEST_M): Lead? {
            val m = minOf(mps * waitS, mostM, LONGEST_M)
            if (mps < 1 || m < LEAST_M || road.size < 2) return null
            val line = RoadAhead.cut(road, m)
            return if (line.size < 2) null else Lead(line, Flat.length(line) / mps)
        }

        private const val LEAST_M = 20.0
        private const val LONGEST_M = 1_000.0
    }
}
