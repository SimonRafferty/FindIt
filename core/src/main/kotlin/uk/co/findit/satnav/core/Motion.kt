package uk.co.findit.satnav.core

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * One position report.
 *
 * @param utcMillis GPS time of the fix (never the device clock).
 * @param elapsedMillis monotonic time of the fix, used for durations.
 * @param speedMps ground speed, or null if the receiver didn't say.
 * @param bearingDeg course over ground, or null if the receiver didn't say.
 */
data class Fix(
    val position: LatLon,
    val utcMillis: Long,
    val elapsedMillis: Long,
    val speedMps: Double? = null,
    val bearingDeg: Double? = null,
    val accuracyM: Double? = null,
)

/** UNKNOWN is not the same as stopped: with no usable GPS we simply don't know. */
enum class MotionState { MOVING, STOPPED, UNKNOWN }

/**
 * Stationary/moving decision with hysteresis (plan §6b), so GPS jitter doesn't flip it.
 * Stopped: under 3 km/h for 3 s. Moving: over 8 km/h for 2 s, or more than 30 m (and more than the
 * fixes' accuracy) from where it stopped. Starts out unknown.
 */
class StationaryDetector {
    var state: MotionState = MotionState.UNKNOWN
        private set

    private var anchor: Fix? = null
    private var slowSince: Long? = null
    private var fastSince: Long? = null

    /** [speedMps] is null when nothing is known about the speed yet. */
    fun update(fix: Fix, speedMps: Double? = fix.speedMps): MotionState {
        val speedKmh = speedMps?.let { it * 3.6 }
        // A poor fix can jump tens of metres while parked, so it can't prove movement by distance.
        val goodPosition = (fix.accuracyM ?: 0.0) <= MAX_ACCURACY_M
        if (state != MotionState.MOVING) {
            if (anchor == null && goodPosition) anchor = fix
            if (speedKmh != null) fastSince = if (speedKmh > MOVING_KMH) fastSince ?: fix.elapsedMillis else null
            val movedAway = goodPosition && anchor?.let {
                val needed = maxOf(MOVING_DISTANCE_M, it.accuracyM ?: 0.0, fix.accuracyM ?: 0.0)
                Geo.distanceMetres(it.position, fix.position) > needed
            } == true
            val fastLongEnough = fastSince?.let { fix.elapsedMillis - it >= MOVING_AFTER_MS } == true
            if (movedAway || fastLongEnough) {
                state = MotionState.MOVING
                anchor = null
                fastSince = null
                slowSince = null
                return state
            }
        }
        if (state != MotionState.STOPPED && speedKmh != null) {
            slowSince = if (speedKmh < STOPPED_KMH) slowSince ?: fix.elapsedMillis else null
            if (slowSince?.let { fix.elapsedMillis - it >= STOPPED_AFTER_MS } == true) {
                state = MotionState.STOPPED
                anchor = fix
                slowSince = null
            }
        }
        return state
    }

    companion object {
        const val STOPPED_KMH = 3.0
        const val STOPPED_AFTER_MS = 3000L
        const val MOVING_KMH = 8.0
        const val MOVING_AFTER_MS = 2000L
        const val MOVING_DISTANCE_M = 30.0
        const val MAX_ACCURACY_M = 25.0
    }
}

/**
 * The receiver's speed, or for receivers that don't report one, a speed worked out from positions.
 * The older and newer halves of the last few seconds are averaged, so that jitter while parked
 * cancels out instead of looking like movement.
 */
class SpeedEstimator {
    private val window = ArrayDeque<Fix>()

    fun update(fix: Fix): Double? {
        window.addLast(fix)
        while (fix.elapsedMillis - window.first().elapsedMillis > WINDOW_MS) window.removeFirst()
        fix.speedMps?.let { return it }
        val middle = (window.first().elapsedMillis + fix.elapsedMillis) / 2
        val older = window.filter { it.elapsedMillis <= middle }
        val newer = window.filter { it.elapsedMillis > middle }
        if (fix.elapsedMillis - window.first().elapsedMillis < MIN_SPAN_MS || newer.isEmpty()) return null
        fun centre(fixes: List<Fix>) =
            LatLon(fixes.sumOf { it.position.lat } / fixes.size, fixes.sumOf { it.position.lon } / fixes.size)
        val metres = Geo.distanceMetres(centre(older), centre(newer))
        val seconds = (newer.sumOf { it.elapsedMillis } / newer.size - older.sumOf { it.elapsedMillis } / older.size) / 1000.0
        if (metres <= max(NOISE_M, (fix.accuracyM ?: 0.0) / 2) || seconds <= 0) return 0.0
        return metres / seconds
    }

    private companion object {
        const val WINDOW_MS = 8000L
        const val MIN_SPAN_MS = 4000L
        const val NOISE_M = 10.0
    }
}

/**
 * Smoothed GPS course. Only updated while moving; when stopped the last good value is held, because
 * GPS course is noise at walking pace and below. A receiver that reports no course gets one from
 * points far enough apart.
 */
class HeadingTracker {
    var headingDeg: Double? = null
        private set
    private var from: LatLon? = null
    /** Bearing of the previous leg between positions, waiting to be confirmed by the next one. */
    private var lastLeg: Double? = null

    fun update(fix: Fix, stopped: Boolean, speedMps: Double? = fix.speedMps): Double? {
        if (stopped) {
            from = fix.position
            lastLeg = null
            return headingDeg
        }
        val fast = (speedMps ?: 0.0) * 3.6 >= MIN_KMH
        var bearing = fix.bearingDeg
        // A reported course is steadier the faster it was measured, so it is followed more closely.
        var weight = weightAt((speedMps ?: 0.0) * 3.6)
        if (bearing == null) {
            val start = from ?: fix.position.also { from = it }
            if (!fast || Geo.distanceMetres(start, fix.position) < max(MIN_LEG_M, fix.accuracyM ?: 0.0)) return headingDeg
            bearing = Geo.bearingDegrees(start, fix.position)
            from = fix.position
            weight = SLOW_WEIGHT
            // One leg can be a glitch: two in a row must agree.
            val previous = lastLeg
            lastLeg = bearing
            if (previous == null || Math.abs(Geo.relativeDegrees(bearing, previous)) > MAX_LEG_TURN) return headingDeg
        }
        if (!fast) return headingDeg
        val old = headingDeg
        headingDeg = if (old == null) {
            Geo.normalise(bearing)
        } else {
            // Average as vectors so that 359 and 1 degrees give 0, not 180.
            val a = Math.toRadians(old)
            val b = Math.toRadians(bearing)
            val y = (1 - weight) * sin(a) + weight * sin(b)
            val x = (1 - weight) * cos(a) + weight * cos(b)
            Geo.normalise(Math.toDegrees(atan2(y, x)))
        }
        return headingDeg
    }

    fun clear() {
        headingDeg = null
        from = null
        lastLeg = null
    }

    private companion object {
        const val MIN_KMH = 5.0
        const val MIN_LEG_M = 20.0
        const val MAX_LEG_TURN = 45.0
        /** How much of a new course is taken at once: at [MIN_KMH], and from [FAST_KMH] up. */
        const val SLOW_WEIGHT = 0.6
        const val FAST_WEIGHT = 0.95
        const val FAST_KMH = 30.0

        fun weightAt(kmh: Double): Double =
            SLOW_WEIGHT + (FAST_WEIGHT - SLOW_WEIGHT) * ((kmh - MIN_KMH) / (FAST_KMH - MIN_KMH)).coerceIn(0.0, 1.0)
    }
}

/**
 * Speed, moving/stopped and heading from the stream of fixes, including what happens when the fixes
 * stop: after more than 10 s the state is unknown and the heading is dropped, unless the vehicle
 * was stopped and reappears in the same place.
 */
class MotionTracker {
    private var detector = StationaryDetector()
    private var speeds = SpeedEstimator()
    private val heading = HeadingTracker()
    private var last: Fix? = null
    private var inGap = false
    /** The last fix at which it was moving, until it has been seen to stop. */
    private var movingAt: Long? = null
    /** A fix that was too far from the last one to believe. */
    private var jumped: Fix? = null

    val state: MotionState get() = if (inGap) MotionState.UNKNOWN else detector.state
    val headingDeg: Double? get() = heading.headingDeg

    /**
     * Must it be taken for moving? No sign of motion means parked, except for a while after the fixes
     * stop on the way: in a tunnel the vehicle drives on. Only for what the driver may do; [state] stays what is known.
     */
    fun mayBeMoving(nowElapsedMillis: Long): Boolean =
        state == MotionState.MOVING || state == MotionState.UNKNOWN && movingAt?.let { nowElapsedMillis - it <= TUNNEL_MS } == true

    var speedMps: Double? = null
        private set

    fun update(fix: Fix) {
        last?.let {
            if (fix.elapsedMillis - it.elapsedMillis > GAP_MS) {
                val near = maxOf(StationaryDetector.MOVING_DISTANCE_M, it.accuracyM ?: 0.0, fix.accuracyM ?: 0.0)
                val stayedPut = detector.state == MotionState.STOPPED &&
                    Geo.distanceMetres(it.position, fix.position) <= near
                if (!stayedPut) {
                    restart()
                    // Nothing to measure a jump from: against a position so old, every new one would count as another.
                    last = null
                }
            }
        }
        inGap = false
        // Without a reported speed, an impossible step is a position glitch, not movement. It is
        // only believed once a second fix agrees with it, and then everything starts afresh.
        val previous = last
        if (fix.speedMps == null && previous != null && isJump(previous, fix)) {
            val suspect = jumped
            if (suspect == null || isJump(suspect, fix)) {
                jumped = fix
                return
            }
            restart()
        }
        jumped = null
        last = fix
        speedMps = speeds.update(fix)
        when (detector.update(fix, speedMps)) {
            MotionState.MOVING -> movingAt = fix.elapsedMillis
            MotionState.STOPPED -> movingAt = null
            MotionState.UNKNOWN -> Unit
        }
        heading.update(fix, detector.state == MotionState.STOPPED, speedMps)
    }

    private fun isJump(from: Fix, to: Fix): Boolean {
        val seconds = max(1000L, to.elapsedMillis - from.elapsedMillis) / 1000.0
        return Geo.distanceMetres(from.position, to.position) / seconds > MAX_BELIEVABLE_MPS
    }

    /** Call regularly: notices that fixes have stopped coming. */
    fun tick(nowElapsedMillis: Long) {
        val previous = last ?: return
        if (nowElapsedMillis - previous.elapsedMillis > GAP_MS) {
            inGap = true
            if (detector.state != MotionState.STOPPED) heading.clear()
        }
    }

    fun reset() {
        restart()
        last = null
        inGap = false
        movingAt = null
    }

    private fun restart() {
        detector = StationaryDetector()
        speeds = SpeedEstimator()
        heading.clear()
        speedMps = null
        jumped = null
    }

    companion object {
        const val GAP_MS = 10_000L
        const val TUNNEL_MS = 2 * 60_000L
        const val MAX_BELIEVABLE_MPS = 200 / 3.6
    }
}
