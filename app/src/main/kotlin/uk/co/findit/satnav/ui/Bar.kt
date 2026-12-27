package uk.co.findit.satnav.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import uk.co.findit.satnav.core.ButtonBox
import uk.co.findit.satnav.core.ButtonGrid
import uk.co.findit.satnav.core.UnderClose

class BarButton(
    val description: String,
    val icon: List<Part>? = null,
    val text: String? = null,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val danger: Boolean = false,
    /** The main thing to press: green. */
    val go: Boolean = false,
    /** Closes what is open. It always works, and what comes in its place is held for a moment: see UnderClose. */
    val closes: Boolean = false,
    /** What comes in its place is held as well. */
    val passing: Boolean = closes,
    val onTap: () -> Unit = {},
) {
    /** Pressed by mistake it changes the route: only such a button is held. A list that opens does no harm. */
    val changesRoute: Boolean get() = danger || go || passing && !closes
}

/**
 * The bottom bar. Cells butt against each other (the line is drawn inside them), so there is no
 * dead gap, the whole cell is the touch target and it acts on touch-up.
 */
@Composable
fun ButtonBar(buttons: List<BarButton>, grid: ButtonGrid, widthPx: Float, rowPx: Float) {
    val palette = LocalPalette.current
    val density = LocalDensity.current
    val height = with(density) { (grid.rows * rowPx).toDp() }
    val boxes = grid.cells.map { cell ->
        val cellWidth = widthPx / grid.columns
        ButtonBox(
            (cell.column * cellWidth).roundToInt(), (cell.row * rowPx).roundToInt(),
            ((cell.column + cell.columnSpan) * cellWidth).roundToInt(), ((cell.row + cell.rowSpan) * rowPx).roundToInt(),
        )
    }
    val under = remember(widthPx) { UnderClose() }
    var again by remember { mutableIntStateOf(0) }
    // Read, so that the bar is drawn afresh when the time is up.
    again.let { }
    val held = under.update(buttons.zip(boxes).filter { it.first.passing }.map { (button, box) -> button.description to box }.toSet(), SystemClock.elapsedRealtime())
    // Again after each wait: another button may have gone meanwhile, which makes it longer.
    LaunchedEffect(held > 0, again) {
        if (held > 0) {
            delay(held + 20)
            again++
        }
    }
    Box(Modifier.fillMaxWidth().height(height).background(palette.line)) {
        buttons.zip(boxes).forEach { (button, box) ->
            val (left, top, right, bottom) = box
            val enabled = button.enabled && (!button.changesRoute || !under.holds(box))
            val background = if (button.go && enabled) palette.sign else if (button.selected) palette.on else palette.ui
            val ink = when {
                !enabled -> palette.line
                button.go -> Color.White
                button.selected -> palette.onInk
                button.danger -> palette.danger
                else -> palette.ink
            }
            Box(
                Modifier
                    .offset { IntOffset(left, top) }
                    .size(with(density) { (right - left).toDp() }, with(density) { (bottom - top).toDp() })
                    .press(enabled = enabled, role = Role.Button, onTap = button.onTap)
                    .semantics { contentDescription = button.description }
                    .padding(start = 1.dp, top = 2.dp, end = 1.dp)
                    .background(background),
                contentAlignment = Alignment.Center,
            ) {
                if (button.icon != null) {
                    val iconPx = minOf(rowPx * 0.64f, (right - left) * 0.75f)
                    IconView(
                        if (enabled) button.icon else button.icon.map { it.greyed(palette.line) },
                        Modifier.size(with(density) { iconPx.toDp() }),
                        tint = ink,
                        background = background,
                    )
                } else {
                    val size = with(density) { minOf(rowPx * 0.3f, (right - left) * 0.2f).toSp() }
                    Text(
                        button.text.orEmpty(), color = ink, fontSize = size, lineHeight = size * 1.1f,
                        fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = with(density) { ((right - left) * 0.05f).toDp() }), maxLines = 2,
                    )
                }
            }
        }
    }
}

private fun Part.greyed(grey: Color) =
    Part(d, fill, stroke, if (colour != null && colour != Color.White) grey else colour, knockout)
