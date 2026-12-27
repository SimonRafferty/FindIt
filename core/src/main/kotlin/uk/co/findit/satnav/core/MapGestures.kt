package uk.co.findit.satnav.core

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln

/**
 * Tells a pinch from a two-finger swipe (plan §6b): whichever movement dominates first wins, and
 * stays until the fingers lift. Distances are in pixels; [slop] is how far counts as a movement.
 */
class TwoFingerGesture(private val slop: Float, x1: Float, y1: Float, x2: Float, y2: Float) {
    enum class Kind { UNDECIDED, PINCH, SWIPE }

    var kind = Kind.UNDECIDED
        private set
    private val startSpan = hypot(x2 - x1, y2 - y1).coerceAtLeast(1f)
    private val startY = (y1 + y2) / 2
    private var lastSpan = startSpan
    private var drop = 0f

    /** Returns how much the fingers have spread since the last call (1 = not at all). */
    fun move(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val span = hypot(x2 - x1, y2 - y1).coerceAtLeast(1f)
        drop = (y1 + y2) / 2 - startY
        if (kind == Kind.UNDECIDED) {
            val spread = abs(span - startSpan)
            if (maxOf(spread, abs(drop)) < slop) return 1f
            kind = if (spread > abs(drop)) Kind.PINCH else Kind.SWIPE
            lastSpan = span
            return 1f
        }
        val change = span / lastSpan
        lastSpan = span
        return if (kind == Kind.PINCH) change else 1f
    }

    /** At the end: true for a swipe down (3D), false for up (2D), null for neither. */
    fun swipedDown(): Boolean? = if (kind == Kind.SWIPE && abs(drop) > 2 * slop) drop > 0 else null
}

/** Zoom that suits the speed: further out the faster, so there is time to see what is coming. */
object AutoZoom {
    private val STEPS = listOf(0.0 to 16.6, 9.0 to 16.2, 14.0 to 15.5, 22.0 to 14.6, 31.0 to 13.7)

    fun forSpeed(mps: Double): Double {
        val above = STEPS.indexOfFirst { it.first >= mps }
        if (above == 0) return STEPS[0].second
        if (above < 0) return STEPS.last().second
        val (s0, z0) = STEPS[above - 1]
        val (s1, z1) = STEPS[above]
        return z0 + (z1 - z0) * (mps - s0) / (s1 - s0)
    }

    /** Closer in as a junction comes near, so that it and the way to it just fill the map ahead of the vehicle. */
    fun approaching(mps: Double, junctionM: Double?): Double {
        val usual = forSpeed(mps)
        if (junctionM == null) return usual
        // At zoom z a map pixel (of 160 to the inch) is about 48,000 m / 2^z here; about 330 of them lie ahead of the vehicle.
        return maxOf(usual, minOf(CLOSEST, ln(48_000.0 * AHEAD / (junctionM + 40)) / ln(2.0)))
    }

    /** At the junction itself, seen from above: all of it, [acrossM] wide, fills the map. */
    fun junction(junctionM: Double, acrossM: Double): Double = minOf(NEAREST, ln(48_000.0 * AHEAD / (junctionM + acrossM.coerceIn(50.0, 160.0))) / ln(2.0))

    private const val AHEAD = 330
    private const val NEAREST = 17.9

    private const val CLOSEST = 17.2
}
