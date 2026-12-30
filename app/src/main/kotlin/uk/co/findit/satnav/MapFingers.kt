package uk.co.findit.satnav

import android.view.MotionEvent
import uk.co.findit.satnav.core.TwoFingerGesture

/**
 * Two fingers on the map: a pinch zooms, a swipe up or down changes between 2D and 3D. Read straight
 * from Android, before the screen's own layers: through those it worked on a phone, but not on a
 * head unit. It doesn't matter here how late the second finger arrives, or whether
 * one of them is on something drawn over the map.
 */
class MapFingers {
    /** The visible part of the map, in pixels of the window, and what to do there. */
    class Target(
        val left: Float, val top: Float, val right: Float, val bottom: Float,
        /** How far counts as a movement. */
        val slop: Float,
        val pinch: (Float) -> Unit, val tilt: (Boolean) -> Unit,
    ) {
        fun holds(x: Float, y: Float) = x in left..right && y in top..bottom
    }

    /** Null while there is no map to touch. */
    var target: Target? = null
    private var gesture: TwoFingerGesture? = null
    private var taken = false

    /** True once these touches belong to the map alone: nothing else may act on them, until all fingers are up. */
    fun take(event: MotionEvent, active: Boolean): Boolean {
        val map = target.takeIf { active }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            gesture = null
            taken = false
        }
        if (map != null && event.pointerCount >= 2) {
            val ax = event.getX(0)
            val ay = event.getY(0)
            val bx = event.getX(1)
            val by = event.getY(1)
            if (gesture == null && map.holds((ax + bx) / 2, (ay + by) / 2)) {
                gesture = TwoFingerGesture(map.slop, ax, ay, bx, by)
            }
            gesture?.let {
                val spread = it.move(ax, ay, bx, by)
                if (it.kind != TwoFingerGesture.Kind.UNDECIDED) taken = true
                if (spread != 1f) map.pinch(spread)
            }
        }
        val end = event.actionMasked
        if (end == MotionEvent.ACTION_UP || end == MotionEvent.ACTION_CANCEL) {
            if (map != null && end == MotionEvent.ACTION_UP) gesture?.swipedDown()?.let(map.tilt)
            gesture = null
        }
        return taken
    }
}
