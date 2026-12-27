package uk.co.findit.satnav.guidance

import kotlin.math.abs
import kotlin.math.exp
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon

enum class HeadingSource { NONE, COMPASS, GPS, GYRO, ROAD }

/**
 * Which way the vehicle points, from walking pace up. The gyroscope follows
 * every turn at once; the road (where the match is sure) and the GPS course keep it from drifting. The
 * compass is only a first hint while parked: steel and loudspeakers disturb it.
 */
class HeadingFusion {
    var headingDeg: Double? = null
        private set
    var source = HeadingSource.NONE
        private set

    private var gyroMs: Long? = null
    /** Degrees a second the gyroscope shows when nothing turns. */
    private var bias = 0.0
    private var stopped = true
    /** Turned since the last fix that agreed with the road, by gyroscope. */
    private var turnedOffRoad = 0.0
    private var fixMs: Long? = null
    /** Where the slow-speed course is measured from. */
    private var from: LatLon? = null

    private fun hasGyro(ms: Long) = gyroMs?.let { ms - it < 500 } == true

    /** [rightDegPerS]: rate of turn about the vertical, positive to the right. */
    fun gyro(ms: Long, rightDegPerS: Double) {
        val last = gyroMs
        gyroMs = ms
        val dt = ((ms - (last ?: ms)) / 1000.0)
        if (dt <= 0 || dt > 0.5) return
        if (stopped && abs(rightDegPerS) < 3) {
            bias += (rightDegPerS - bias) * (1 - exp(-dt / 5))
            return // a parked vehicle doesn't turn
        }
        val turn = (rightDegPerS - bias) * dt
        turnedOffRoad += turn
        headingDeg = headingDeg?.let { Geo.normalise(it + turn) }
    }

    fun compass(deg: Double) {
        if (headingDeg == null || source == HeadingSource.COMPASS) take(deg, 1.0, HeadingSource.COMPASS)
    }

    /**
     * @param roadDeg direction of the road where the vehicle is, or null whenever the match isn't
     * sure: off the route, in a car park, on a green lane.
     */
    fun fix(ms: Long, at: LatLon, speedMps: Double, courseDeg: Double?, accuracyM: Double?, isStopped: Boolean, roadDeg: Double?) {
        val dt = ((ms - (fixMs ?: (ms - 1000))) / 1000.0).coerceIn(0.05, 2.0)
        fixMs = ms
        stopped = isStopped
        if (isStopped) {
            from = at
            return
        }
        val gyro = hasGyro(ms)
        // A course over a few metres: steadier at a crawl than the one the receiver gives.
        var crawl: Double? = null
        val start = from ?: at.also { from = it }
        val leg = Flat.metres(start, at)
        if (leg >= maxOf(4.0, (accuracyM ?: 5.0) * 0.8)) {
            crawl = Geo.bearingDegrees(start, at)
            from = at
        }
        val known = headingDeg.takeIf { source != HeadingSource.COMPASS }
        val course = if (speedMps >= SURE_MPS) courseDeg ?: crawl else crawl

        if (roadDeg != null && speedMps > 0.2) {
            val fits = when {
                known == null -> course != null && Flat.angle(course, roadDeg) < 60
                // With a gyroscope a turn off the road shows at once, long before the position does.
                gyro -> Flat.angle(known, roadDeg) < 30 || (abs(turnedOffRoad) < 20 && Flat.angle(known, roadDeg) < 60)
                else -> Flat.angle(known, roadDeg) < 120 && (course == null || Flat.angle(course, roadDeg) < 45)
            }
            if (fits) {
                take(roadDeg, 1 - exp(-dt / if (gyro) 1.0 else 0.4), HeadingSource.ROAD)
                turnedOffRoad = 0.0
                return
            }
        }
        if (course == null) {
            if (gyro && known != null) source = HeadingSource.GYRO
            return
        }
        val kmh = speedMps * 3.6
        val weight = when {
            known == null -> 1.0
            // The gyroscope has the turn already: GPS only takes out the drift.
            gyro -> (0.1 + kmh / 60).coerceAtMost(0.6)
            else -> (0.6 + 0.35 * (kmh - 5) / 25).coerceIn(0.5, 0.95)
        }
        // A course and a gyroscope that disagree wildly at a crawl: more likely a bad position than a wrong heading.
        val doubt = gyro && known != null && speedMps < SURE_MPS && Flat.angle(known, course) > 90
        take(course, if (doubt) weight / 3 else weight, if (gyro) HeadingSource.GYRO else HeadingSource.GPS)
    }

    private fun take(deg: Double, weight: Double, by: HeadingSource) {
        val old = headingDeg
        headingDeg = if (old == null) Geo.normalise(deg) else Geo.normalise(old + weight * Geo.relativeDegrees(deg, old))
        source = by
    }

    private companion object {
        /** 5 km/h: below this the receiver's own course is noise. */
        const val SURE_MPS = 5 / 3.6
    }
}
