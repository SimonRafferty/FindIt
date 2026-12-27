package uk.co.findit.satnav.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser

/**
 * One path of an icon, in a 48 x 48 box. A null colour means the button's ink colour; a knockout
 * part is drawn in the button's background colour.
 */
class Part(
    val d: String,
    val fill: Boolean = false,
    val stroke: Float = 0f,
    val colour: Color? = null,
    val knockout: Boolean = false,
)

private fun circle(cx: Float, cy: Float, r: Float) = "M${cx - r} $cy a$r $r 0 1 0 ${2 * r} 0 a$r $r 0 1 0 ${-2 * r} 0 z"

/** The pictograms from the mock-up, plus a plug for electric vehicles. */
object Icon {
    private val speaker = Part("M6 18 H14 L25 9 V39 L14 30 H6 Z", fill = true, stroke = 4f)
    val soundOn = listOf(speaker, Part("M32 17 Q37 24 32 31 M38 11 Q47 24 38 37", stroke = 4f))
    /** Back to the vehicle, as on other maps. */
    val target = listOf(
        Part("M24 10 A14 14 0 1 1 23.99 10 Z", stroke = 4.4f), Part("M24 18.8 A5.2 5.2 0 1 1 23.99 18.8 Z", fill = true),
        Part("M24 3 V10 M24 38 V45 M3 24 H10 M38 24 H45", stroke = 4.4f),
    )
    val muted = listOf(speaker, Part("M32 18 L44 30 M44 18 L32 30", stroke = 4f))
    val fuel = listOf(
        Part("M9 42 V9 Q9 6 12 6 H25 Q28 6 28 9 V42 Z", fill = true, stroke = 4f),
        Part("M14 12 H23 V20 H14 Z", fill = true, knockout = true),
        Part("M5 42 H32 M28 24 H32 Q35 24 35 28 V34 Q35 38 38 38 T41 34 V18 L34 11", stroke = 4f),
    )
    val plug = listOf(
        Part("M17 4 V14 M31 4 V14", stroke = 6f),
        Part("M10 15 H38 V23 Q38 36 24 36 Q10 36 10 23 Z", fill = true),
        Part("M24 36 V45", stroke = 6f),
    )
    val toilets = listOf(
        Part(circle(13f, 8f, 5f), fill = true),
        Part("M6 15 H20 V29 H17.5 V44 H8.5 V29 H6 Z M23 4 h2.5 v40 h-2.5 Z", fill = true),
        Part(circle(36f, 8f, 5f), fill = true),
        Part("M32 15 H40 L45 32 H40.5 V44 H31.5 V32 H27 Z", fill = true),
    )
    val coffee = listOf(
        Part("M7 19 H34 V30 Q34 39 25 39 H16 Q7 39 7 30 Z", fill = true, stroke = 4f),
        Part("M34 22 H38 Q43 22 43 27 T38 32 H34 M5 44 H37 M15 5 Q12 9 15 13 M25 5 Q22 9 25 13", stroke = 4f),
    )
    val fastFood = listOf(
        Part("M5 21 Q5 7 24 7 T43 21 Z", fill = true),
        Part("M7 24.5 H41 Q44 24.5 44 27.5 T41 30.5 H7 Q4 30.5 4 27.5 T7 24.5 Z", fill = true),
        Part("M5 34 H43 V36 Q43 42 37 42 H11 Q5 42 5 36 Z", fill = true),
    )
    val parking = listOf(
        Part("M10 4 H38 Q44 4 44 10 V38 Q44 44 38 44 H10 Q4 44 4 38 V10 Q4 4 10 4 Z", fill = true, colour = Color(0xFF0B57C2)),
        Part("M17 38 V11 H26 Q34 11 34 19 T26 27 H17", stroke = 6f, colour = Color.White),
    )
    /** Spaces along a street: a small P above a car at the kerb. */
    val roadside = listOf(
        Part("M16 1 H32 Q35 1 35 4 V18 Q35 21 32 21 H16 Q13 21 13 18 V4 Q13 1 16 1 Z", fill = true, colour = Color(0xFF0B57C2)),
        Part("M21 17 V5 H25 Q29 5 29 8.5 T25 12 H21", stroke = 3f, colour = Color.White),
        Part("M4 38 V32 Q4 30 7 30 L12 29 L16 24 H30 L36 30 L42 31 Q44 32 44 34 V38 Z", fill = true),
        Part("${circle(13f, 38f, 4f)} ${circle(35f, 38f, 4f)}", fill = true),
        Part("M2 46 H46", stroke = 3f),
    )
    val trails = listOf(
        Part("M10 44 C10 32 24 30 21 21 S17 11 22 5 M27 44 C28 34 38 30 34 20 S28 11 31 5", stroke = 4.5f),
        Part("M19 39 V42 M26 27 V30 M27 14 V17", stroke = 4f),
    )
    /** Long way round. */
    val longWay = listOf(Part("M5 42 H31 Q40 42 40 34.5 T31 27 H17 Q8 27 8 19.5 T17 12 H30", stroke = 5.5f), Part("M29 3 L45 12 L29 21 Z", fill = true, stroke = 2f))
    val recent = listOf(Part(circle(24f, 24f, 19f), stroke = 5f), Part("M24 12 V25 L33 30", stroke = 5f))
    val star = listOf(Part("M24 6 L29.4 17.2 L41.6 18.8 L32.6 27.2 L34.8 39.2 L24 33.2 L13.2 39.2 L15.4 27.2 L6.4 18.8 L18.6 17.2 Z", stroke = 5f))
    val find = listOf(Part(circle(20f, 20f, 12f), stroke = 5f), Part("M30 30 L40 40", stroke = 5f))
    val close = listOf(Part("M12 12 L36 36 M36 12 L12 36", stroke = 5f))
    val back = listOf(Part("M30 10 L16 24 L30 38", stroke = 5f))
    val undo = listOf(Part("M18 8 L8 18 L18 28 M8 18 H28 A12 12 0 0 1 28 42", stroke = 5f))
    val tick = listOf(Part("M8 26 L18 36 L40 12", stroke = 5f))
    val pen = listOf(Part("M8 40 L10 30 L32 8 L40 16 L18 38 Z", stroke = 5f))
    val keys = listOf(Part("M6 12 H42 V36 H6 Z M14 20 H14.2 M24 20 H24.2 M34 20 H34.2 M16 28 H32", stroke = 5f))
    val settings = listOf(
        Part(circle(24f, 24f, 8f), stroke = 5f),
        Part("M24 3 V11 M24 37 V45 M3 24 H11 M37 24 H45 M9 9 L15 15 M33 33 L39 39 M39 9 L33 15 M15 33 L9 39", stroke = 6f),
    )
}

@Composable
fun IconView(
    parts: List<Part>,
    modifier: Modifier,
    tint: Color = LocalPalette.current.ink,
    background: Color = LocalPalette.current.ui,
) {
    val paths: List<Pair<Part, Path>> = remember(parts) { parts.map { it to PathParser().parsePathString(it.d).toPath() } }
    Canvas(modifier) {
        val s = size.minDimension / 48f
        scale(s, s, pivot = Offset.Zero) {
            for ((part, path) in paths) {
                val colour = if (part.knockout) background else part.colour ?: tint
                if (part.fill) drawPath(path, colour, style = Fill)
                if (part.stroke > 0) {
                    drawPath(path, colour, style = Stroke(part.stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
        }
    }
}
