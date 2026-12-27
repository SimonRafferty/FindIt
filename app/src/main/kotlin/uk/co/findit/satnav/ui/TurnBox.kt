package uk.co.findit.satnav.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import uk.co.findit.satnav.ActiveRoute
import uk.co.findit.satnav.core.DistanceUnit
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.guidance.GuidanceState
import uk.co.findit.satnav.guidance.Lane
import uk.co.findit.satnav.guidance.LaneArrow
import uk.co.findit.satnav.guidance.Side
import uk.co.findit.satnav.guidance.Step
import uk.co.findit.satnav.guidance.TurnKind

/** On a British sign, road numbers are yellow. */
private val RoadYellow = Color(0xFFFFD21F)
/** Smaller across than this, a roundabout is drawn as a mini-roundabout. */
private const val MINI_M = 18.0

/**
 * What to do next (mock-up 06): a sign in the top right corner, or on an upright screen a row right
 * across the top. [u] is one mock-up pixel.
 */
@Composable
fun TurnBox(state: GuidanceState, route: ActiveRoute, unit: DistanceUnit, u: Float, upright: Boolean, modifier: Modifier) {
    val step = state.step ?: return
    val density = LocalDensity.current
    fun dp(px: Float) = with(density) { px.toDp() }
    val (road, under) = words(step, route)
    val distance = Units.formatDistance(state.stepM, unit)
    val then = state.then
    val back = LocalPalette.current.sign
    if (upright) {
        Row(
            modifier.fillMaxWidth().background(back).padding(dp(10 * u)),
            horizontalArrangement = Arrangement.spacedBy(dp(14 * u)), verticalAlignment = Alignment.CenterVertically,
        ) {
            StepIcon(step, Modifier.size(dp(84 * u)))
            Column(Modifier.weight(1f)) {
                SizedText(distance, 32 * u, Color.White, FontWeight.Black)
                if (road.isNotEmpty()) SizedText(road, 22 * u, RoadYellow, FontWeight.Black)
                if (under.isNotEmpty()) SizedText(under, 18 * u, Color.White)
            }
            Column(horizontalAlignment = Alignment.End) {
                Lanes(step.lanes, u * 0.9f)
                then?.let { Then(it, u) }
            }
        }
    } else {
        Column(
            modifier.width(dp(176 * u)).clip(RoundedCornerShape(bottomStart = dp(16 * u))).background(back).padding(dp(8 * u)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StepIcon(step, Modifier.size(dp(104 * u)))
            SizedText(distance, 38 * u, Color.White, FontWeight.Black)
            if (road.isNotEmpty()) SizedText(road, 26 * u, RoadYellow, FontWeight.Black, maxLines = 2, align = TextAlign.Center)
            if (under.isNotEmpty()) SizedText(under, 19 * u, Color.White, maxLines = 2, align = TextAlign.Center)
            then?.let { Then(it, u) }
            Lanes(step.lanes, u)
        }
    }
}

/** The road number in yellow, and what the sign says under it. */
private fun words(step: Step, route: ActiveRoute): Pair<String, String> {
    step.stop?.let { stop ->
        val side = when (step.side) {
            Side.LEFT -> "on the left"
            Side.RIGHT -> "on the right"
            null -> ""
        }
        val name = route.stops.getOrNull(stop)?.wanted?.name.orEmpty()
        return name to if (step.short) "as close as you can get" else side
    }
    val road = step.road?.text.orEmpty()
    val towards = step.towards.joinToString(", ")
    step.junction?.let { return it to listOf(road, towards).filter { s -> s.isNotEmpty() }.joinToString(" ") }
    if (step.kind == TurnKind.CROSS_ROAD) return "Cross the road" to ""
    return road to towards.ifEmpty { step.road?.takeIf { it.number != null }?.name.orEmpty() }
}

@Composable
private fun Then(step: Step, u: Float) {
    val size = with(LocalDensity.current) { (44 * u).toDp() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        SizedText("then ", 20 * u, Color.White)
        StepIcon(step, Modifier.size(size))
    }
}

@Composable
private fun Lanes(lanes: List<Lane>, u: Float) {
    if (lanes.isEmpty()) return
    val density = LocalDensity.current
    fun dp(px: Float) = with(density) { px.toDp() }
    // As many as there are must fit the box.
    val wide = minOf(48f, 152f / lanes.size) * u
    Row(Modifier.padding(top = dp(6 * u)).clip(RoundedCornerShape(dp(8 * u))).background(Color(0xFF003D22)).padding(dp(4 * u))) {
        for (lane in lanes) Canvas(Modifier.size(dp(wide), dp(minOf(50 * u, wide * 1.25f))).alpha(if (lane.use) 1f else 0.28f)) { lane(lane) }
    }
}

// ---- the pictures ----

private fun parsed(d: String) = PathParser().parsePathString(d).toPath()

/** Thick line, and where its arrow head goes: x, y, degrees from straight up. */
private class Turn(val line: String, val x: Float, val y: Float, val turn: Float, val other: String? = "M52 58 V8", val otherWidth: Float = 9f)

/** All as seen when turning left; the right-hand ones are their mirror image. In a box of 104 x 104. */
private object Shapes {
    val head = parsed("M-13 6 L0 -12 L13 6 Z")
    val left = Turn("M52 98 V58 H24", 16f, 58f, -90f)
    val slight = Turn("M52 98 V58 L30 30", 25f, 24f, -38f)
    val sharp = Turn("M52 98 V46 L28 72", 23f, 78f, -132f)
    val keep = Turn("M52 98 V62 L30 22", 27f, 17f, -28f, other = "M52 62 L76 14")
    val exit = Turn("M66 98 V72 C64 50 42 46 34 24", 32f, 18f, -20f, other = "M66 98 V6", otherWidth = 13f)
    /** British traffic turns round to the right. */
    val uTurn = Turn("M34 98 V40 C34 8 74 8 74 40 V68", 74f, 80f, 180f, other = null)
    val ahead = Turn("M52 98 V24", 52f, 16f, 0f, other = null)
    val cross = Turn("M52 98 V24", 52f, 16f, 0f, other = "M8 58 H96")

    val laneAhead = parsed("M20 44 V12 M11 21 L20 10 L29 21")
    val laneLeft = parsed("M28 44 V24 Q28 16 20 16 H11 M20 7 L10 16 L20 25")
    val laneSlight = parsed("M24 44 V28 L13 13 M12 25 V11 H26")
    val laneUTurn = parsed("M12 44 V20 Q12 10 20 10 T28 20 V32 M20 25 L28 34 L36 25")
}

private val RIGHT_HAND = setOf(TurnKind.RIGHT, TurnKind.SLIGHT_RIGHT, TurnKind.SHARP_RIGHT, TurnKind.KEEP_RIGHT, TurnKind.EXIT_RIGHT)

@Composable
private fun StepIcon(step: Step, modifier: Modifier) {
    val round = step.roundabout
    val said = modifier.semantics { contentDescription = step.kind.name.lowercase().replace('_', ' ') }
    when {
        round != null -> {
            val mini = (round.diameterM ?: 99.0) < MINI_M
            Picture(said, round.exit?.toString()) {
                if (mini) drawCircle(Color.White, 36f, Offset(52f, 52f), style = Stroke(7f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 9f))))
                else drawCircle(Color.White, 44f, Offset(52f, 52f), style = Stroke(10f))
            }
        }
        step.kind == TurnKind.WAYPOINT -> Picture(said, stopLetter(step.stop ?: 0)) {
            drawCircle(Color.White, 44f, Offset(52f, 52f), style = Stroke(6f))
        }
        step.kind == TurnKind.DESTINATION -> Picture(said) { flag() }
        step.kind == TurnKind.FERRY -> Picture(said) { ferry() }
        else -> Picture(said) { turn(step.kind) }
    }
}

/** Draws in a box of 104 x 104, with [text] in the middle. */
@Composable
private fun Picture(modifier: Modifier, text: String? = null, draw: DrawScope.() -> Unit) {
    androidx.compose.foundation.layout.BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val s = constraints.maxWidth / 104f
        Canvas(Modifier.matchParentSize()) { scale(s, s, Offset.Zero) { draw() } }
        if (text != null) SizedText(text, 60 * s, Color.White, FontWeight.Black)
    }
}

private fun DrawScope.turn(kind: TurnKind) {
    val shape = when (kind) {
        TurnKind.LEFT, TurnKind.RIGHT -> Shapes.left
        TurnKind.SLIGHT_LEFT, TurnKind.SLIGHT_RIGHT -> Shapes.slight
        TurnKind.SHARP_LEFT, TurnKind.SHARP_RIGHT -> Shapes.sharp
        TurnKind.KEEP_LEFT, TurnKind.KEEP_RIGHT -> Shapes.keep
        TurnKind.EXIT_LEFT, TurnKind.EXIT_RIGHT -> Shapes.exit
        TurnKind.U_TURN -> Shapes.uTurn
        TurnKind.CROSS_ROAD -> Shapes.cross
        else -> Shapes.ahead
    }
    scale(if (kind in RIGHT_HAND) -1f else 1f, 1f, Offset(52f, 52f)) {
        shape.other?.let { drawPath(parsed(it), Color.White, 0.5f, Stroke(shape.otherWidth)) }
        drawPath(parsed(shape.line), Color.White, style = Stroke(13f, join = StrokeJoin.Round))
        translate(shape.x, shape.y) { rotate(shape.turn, Offset.Zero) { scale(1.5f, 1.5f, Offset.Zero) { drawPath(Shapes.head, Color.White) } } }
    }
}

private fun DrawScope.flag() {
    drawPath(parsed("M30 96 V10"), Color.White, style = Stroke(8f, cap = StrokeCap.Round))
    val cell = 14f
    for (row in 0..2) for (column in 0..3) {
        val white = (row + column) % 2 == 0
        drawRect(if (white) Color.White else Color(0xFF0D1216), Offset(34 + column * cell, 12 + row * cell), androidx.compose.ui.geometry.Size(cell, cell))
    }
}

private fun DrawScope.ferry() {
    drawPath(parsed("M12 58 H92 L80 80 H24 Z M28 52 V34 H70 V52 Z M56 28 V16 H66 V28 Z"), Color.White)
    drawPath(parsed("M8 92 Q19 84 30 92 T52 92 T74 92 T96 92"), Color.White, style = Stroke(6f))
}

/** The arrows painted on one lane, in a box of 40 x 50: the one to follow, or all of them on a lane not to use. */
private fun DrawScope.lane(lane: Lane) {
    val s = minOf(size.width / 40f, size.height / 50f)
    val ways = lane.follow?.let { setOf(it) } ?: lane.ways.ifEmpty { setOf(LaneArrow.AHEAD) }
    translate((size.width - 40 * s) / 2, (size.height - 50 * s) / 2) {
        scale(s, s, Offset.Zero) {
            for (way in ways) {
                val (path, mirrored) = when (way) {
                    LaneArrow.AHEAD -> Shapes.laneAhead to false
                    LaneArrow.LEFT, LaneArrow.SHARP_LEFT -> Shapes.laneLeft to false
                    LaneArrow.RIGHT, LaneArrow.SHARP_RIGHT -> Shapes.laneLeft to true
                    LaneArrow.SLIGHT_LEFT, LaneArrow.MERGE_LEFT -> Shapes.laneSlight to false
                    LaneArrow.SLIGHT_RIGHT, LaneArrow.MERGE_RIGHT -> Shapes.laneSlight to true
                    LaneArrow.U_TURN -> Shapes.laneUTurn to false
                }
                scale(if (mirrored) -1f else 1f, 1f, Offset(20f, 25f)) { drawPath(path, Color.White, style = Stroke(6f)) }
            }
        }
    }
}
