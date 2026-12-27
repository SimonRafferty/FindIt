package uk.co.findit.satnav.core

import kotlin.math.ceil
import kotlin.math.floor

/** One button's place in the bar grid. */
data class ButtonCell(val row: Int, val column: Int, val rowSpan: Int = 1, val columnSpan: Int = 1)

data class ButtonGrid(val rows: Int, val columns: Int, val cells: List<ButtonCell>)

/**
 * The button-size rule (plan §6, §6b): one row of equal buttons, or as many rows as needed to keep
 * every button at least [minWidth] wide, but never more than [mostRows]: then they are narrower. No dead gaps.
 */
object ButtonLayout {
    fun grid(width: Double, count: Int, minWidth: Double, mostRows: Int = Int.MAX_VALUE): ButtonGrid {
        require(count > 0)
        val fits = floor(width / minWidth).toInt().coerceAtLeast(1)
        val rows = ceil(count.toDouble() / fits).toInt().coerceAtMost(mostRows)
        val columns = ceil(count.toDouble() / rows).toInt()
        val spare = rows * columns - count
        val cells = when {
            spare == 0 -> List(count) { ButtonCell(it / columns, it % columns) }
            // Exactly fills if the first button (Mute, far left) takes the whole first column.
            spare == rows - 1 -> listOf(ButtonCell(0, 0, rowSpan = rows)) +
                List(count - 1) { ButtonCell(it / (columns - 1), 1 + it % (columns - 1)) }
            // Otherwise the last button (bottom right) widens to fill its row.
            else -> List(count) {
                val span = if (it == count - 1) columns - it % columns else 1
                ButtonCell(it / columns, it % columns, columnSpan = span)
            }
        }
        // The last case can leave whole rows unused (e.g. 7 buttons, 3 rows of 3): count real ones.
        return ButtonGrid(cells.maxOf { it.row + it.rowSpan }, columns, cells)
    }
}

/** Where a button is, in pixels. */
data class ButtonBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun touches(b: ButtonBox) = left < b.right && b.left < right && top < b.bottom && b.top < bottom
}

/** What the last button of the main bar, bottom right, does. */
enum class CornerButton {
    CLOSE, UNDO, CANCEL, RESUME, NONE;

    /** Changes by itself, or under a finger that is still there: what takes its place is held for a moment. */
    val passing: Boolean get() = this == CLOSE || this == UNDO || this == RESUME

    companion object {
        /** As long as anything is [open] it closes that, however long ago it was touched. Only then is it about the route. */
        fun of(open: Boolean, undo: Boolean, active: Boolean, saved: Boolean) = when {
            open -> CLOSE
            undo -> UNDO
            active -> CANCEL
            saved -> RESUME
            else -> NONE
        }
    }
}

/**
 * After a button that is only there for a while has gone (Close above all), pressed or by itself, whatever has come in its
 * place does nothing for two seconds: a tap meant for the old one must not cancel the route.
 */
class UnderClose {
    private var shown: Set<Pair<String, ButtonBox>> = emptySet()
    private var gone: Set<ButtonBox> = emptySet()
    private var until = 0L

    /** The names and places of such buttons now on the bar. Returns how long what replaced others is held yet, in ms. */
    fun update(now: Set<Pair<String, ButtonBox>>, ms: Long): Long {
        if (ms >= until) gone = emptySet()
        val left = shown - now
        if (left.isNotEmpty()) {
            gone = gone + left.map { it.second }
            until = ms + HOLD_MS
        }
        shown = now
        return if (gone.isEmpty()) 0 else until - ms
    }

    /** Close itself is never to be held: it does no harm. */
    fun holds(b: ButtonBox): Boolean = gone.any { it.touches(b) }

    companion object {
        const val HOLD_MS = 2_000L
    }
}
