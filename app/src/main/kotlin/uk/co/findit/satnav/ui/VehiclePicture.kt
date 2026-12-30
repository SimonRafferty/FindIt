package uk.co.findit.satnav.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import kotlin.math.cos
import kotlin.math.sin
import uk.co.findit.satnav.core.BaseType
import uk.co.findit.satnav.core.Vehicle

/** A top-down car or van, with a small trailer behind when towing. */
@Composable
fun VehiclePicture(vehicle: Vehicle, modifier: Modifier) {
    val van = vehicle.baseType.goods
    Canvas(modifier) {
        // Drawn in a 64-wide box: the vehicle is 102 tall, plus 48 for the trailer.
        val height = if (vehicle.isTowing) 150f else 102f
        val s = minOf(size.width / 64f, size.height / height)
        translate((size.width - 64f * s) / 2, (size.height - height * s) / 2) {
            scale(s, s, Offset.Zero) {
                when (vehicle.baseType) {
                    BaseType.BICYCLE -> bicycle()
                    BaseType.WALKING -> walker()
                    else -> body(van)
                }
                if (vehicle.isTowing) trailer()
            }
        }
    }
}

private fun DrawScope.box(x: Float, y: Float, w: Float, h: Float, radius: Float, colour: Color) =
    drawRoundRect(colour, Offset(x, y), Size(w, h), CornerRadius(radius, radius))

private val Tyre = Color(0xFF0D1216)
private val CarPaint = Color(0xFF2F5D46)
private val VanPaint = Color(0xFFD9DEE1)
private val Glass = Color(0xFF7FAFC9)
private val CarRoof = Color(0xFFE8ECE9)
private val VanRoof = Color(0xFF8A9298)

private fun DrawScope.body(van: Boolean) {
    box(6f, 0f, 52f, 96f, 9f, Tyre)
    box(9f, 3f, 46f, 90f, if (van) 5f else 7f, if (van) VanPaint else CarPaint)
    for (y in listOf(16f, 64f)) {
        box(3f, y, 6f, 20f, 2f, Tyre)
        box(55f, y, 6f, 20f, 2f, Tyre)
    }
    // A van has its windscreen well forward and a long plain roof.
    val screen = if (van) 14f else 32f
    drawPath(
        PathParser().parsePathString("M14 $screen L50 $screen L48 ${screen + 11} L16 ${screen + 11} Z").toPath(),
        Glass,
    )
    box(15f, screen + 14, 34f, if (van) 58f else 40f, 3f, if (van) VanRoof else CarRoof)
    drawCircle(Color(0xFFFFF3B0), 4f, Offset(17f, 7f))
    drawCircle(Color(0xFFFFF3B0), 4f, Offset(47f, 7f))
    drawCircle(Tyre, 6f, Offset(32f, 95f))
}

private val Skin = Color(0xFFE0B08C)
private val Coat = Color(0xFFD9541E)
private val Edge = Stroke(3f)

private fun DrawScope.shoulders(y: Float, half: Float) {
    drawOval(Coat, Offset(32f - half, y - 9f), Size(half * 2, 18f))
    drawOval(Tyre, Offset(32f - half, y - 9f), Size(half * 2, 18f), style = Edge)
}

/** From above: wheels and handlebar, and the rider with a helmet. */
private fun DrawScope.bicycle() {
    box(28.5f, 2f, 7f, 36f, 3.5f, Tyre)
    box(28.5f, 62f, 7f, 36f, 3.5f, Tyre)
    drawLine(Coat, Offset(32f, 26f), Offset(32f, 76f), 6f)
    drawLine(Tyre, Offset(12f, 27f), Offset(52f, 27f), 6f)
    for (side in listOf(-1f, 1f)) drawLine(Coat, Offset(32f + side * 15f, 50f), Offset(32f + side * 18f, 28f), 7f)
    shoulders(53f, 19f)
    drawOval(Color.White, Offset(23f, 38f), Size(18f, 24f))
    drawOval(Tyre, Offset(23f, 38f), Size(18f, 24f), style = Edge)
}

/** From above, with an arrow in front: nobody's front can be told from above. */
private fun DrawScope.walker() {
    val arrow = PathParser().parsePathString("M32 4 L50 30 L32 22 L14 30 Z").toPath()
    drawPath(arrow, Coat)
    drawPath(arrow, Tyre, style = Edge)
    shoulders(56f, 24f)
    drawCircle(Skin, 12f, Offset(32f, 54f))
    drawCircle(Tyre, 12f, Offset(32f, 54f), style = Edge)
}

private fun DrawScope.trailer() {
    drawLine(Tyre, Offset(32f, 96f), Offset(32f, 110f), 5f)
    box(13f, 108f, 38f, 40f, 4f, Color.White)
    box(15f, 110f, 34f, 36f, 3f, VanRoof)
    box(8f, 120f, 6f, 16f, 2f, Tyre)
    box(50f, 120f, 6f, 16f, 2f, Tyre)
}

// ---- in the tilted view ----

/** A flat piece of the picture. [on]: what is painted on it, drawn right after it. Corners as (right, ahead, up) in the units above. */
private class Face(val corners: List<FloatArray>, val colour: Color, val on: List<Face> = emptyList())

private fun at(x: Float, ahead: Float, up: Float) = floatArrayOf(x, ahead, up)

/** The side of a vehicle, pulled out to its width. [edges]: the colour of the surface from each corner to the next. */
private fun solid(half: Float, side: List<Pair<Float, Float>>, edges: List<Color>, paint: Color, sides: List<List<Pair<Float, Float>>>, sideColours: List<Color>, rear: List<Face>): List<Face> {
    val faces = ArrayList<Face>()
    for (x in listOf(-half, half)) {
        fun flat(p: List<Pair<Float, Float>>) = p.map { (a, z) -> at(x, a, z) }.let { if (x < 0) it.reversed() else it }
        faces.add(Face(flat(side), paint.shaded(0.8f), sides.zip(sideColours) { p, c -> Face(flat(p), c) }))
    }
    for (i in side.indices) {
        val (a, z) = side[i]
        val (b, y) = side[(i + 1) % side.size]
        // The first edge is the rear.
        faces.add(Face(listOf(at(-half, a, z), at(half, a, z), at(half, b, y), at(-half, b, y)).reversed(), edges[i], if (i == 0) rear else emptyList()))
    }
    return faces
}

private fun Color.shaded(k: Float) = Color(red * k, green * k, blue * k, alpha)

private fun wheel(ahead: Float): List<Pair<Float, Float>> = List(8) { i ->
    val a = Math.PI * i / 4 + 0.39
    ahead + 9f * cos(a).toFloat() to 9f + 9f * sin(a).toFloat()
}

/** Painted on the rear, which is at [ahead]. */
private fun rear(ahead: Float, x1: Float, x2: Float, z1: Float, z2: Float, colour: Color) =
    Face(listOf(at(x1, ahead, z1), at(x2, ahead, z1), at(x2, ahead, z2), at(x1, ahead, z2)).reversed(), colour)

private val Lamp = Color(0xFFD3121B)

private val VanSolid: List<Face> = solid(
    23f, listOf(-42f to 4f, -42f to 42f, 31f to 42f, 41f to 26f, 48f to 21f, 48f to 4f),
    listOf(VanPaint.shaded(0.72f), VanPaint, Glass, VanPaint.shaded(0.95f), VanPaint.shaded(0.7f), Tyre), VanPaint,
    listOf(listOf(18f to 24f, 18f to 38f, 30f to 38f, 38f to 24f), wheel(33f), wheel(-26f)), listOf(Glass.shaded(0.85f), Tyre, Tyre),
    listOf(rear(-42f, -18f, -2f, 24f, 37f, Glass.shaded(0.8f)), rear(-42f, 2f, 18f, 24f, 37f, Glass.shaded(0.8f)), rear(-42f, -22f, -18f, 10f, 20f, Lamp), rear(-42f, 18f, 22f, 10f, 20f, Lamp)),
)

private val CarSolid: List<Face> = solid(
    23f, listOf(-42f to 4f, -42f to 20f, -33f to 22f, -23f to 34f, 7f to 34f, 19f to 22f, 45f to 18f, 48f to 14f, 48f to 4f),
    listOf(CarPaint.shaded(0.75f), CarPaint, Glass.shaded(0.85f), CarRoof, Glass, CarPaint, CarPaint.shaded(0.9f), CarPaint.shaded(0.7f), Tyre), CarPaint,
    listOf(listOf(-28f to 23f, -21f to 32f, 6f to 32f, 14f to 23f), wheel(31f), wheel(-26f)), listOf(Glass.shaded(0.8f), Tyre, Tyre),
    listOf(rear(-42f, -21f, -13f, 13f, 18f, Lamp), rear(-42f, 13f, 21f, 13f, 18f, Lamp)),
)

private val TrailerSolid: List<Face> = solid(
    19f, listOf(-97f to 6f, -97f to 28f, -57f to 28f, -57f to 6f), listOf(VanRoof, Color.White, VanRoof.shaded(0.8f), Tyre), VanPaint,
    listOf(wheel(-77f)), listOf(Tyre), listOf(rear(-97f, -17f, -12f, 9f, 14f, Lamp), rear(-97f, 12f, 17f, 9f, 14f, Lamp)),
)

private val Shade = Color(0x55000000)
private fun ground(half: Float, from: Float, to: Float) = listOf(at(-half, from, 0f), at(half, from, 0f), at(half, to, 0f), at(-half, to, 0f))

/**
 * The same vehicle in the tilted view, standing on the map: a few flat faces, seen from as high as the map is. [turned]: degrees
 * to the right of straight up; [pivot]: where in the height of the picture its position is.
 */
@Composable
fun TiltedVehicle(vehicle: Vehicle, turned: () -> Float, tilt: () -> Float, pivot: Float, modifier: Modifier) {
    val solid = if (vehicle.baseType == BaseType.CAR) CarSolid else VanSolid
    val towing = vehicle.isTowing
    val path = remember { Path() }
    Canvas(modifier) {
        val s = size.width / 64f
        val cosT = cos(Math.toRadians(turned().toDouble())).toFloat()
        val sinT = sin(Math.toRadians(turned().toDouble())).toFloat()
        val cosP = cos(Math.toRadians(tilt().toDouble())).toFloat()
        val sinP = sin(Math.toRadians(tilt().toDouble())).toFloat()
        /** How far from the eye. */
        fun depth(p: FloatArray): Float = EYE + (p[1] * cosT - p[0] * sinT) * sinP - p[2] * cosP
        fun screen(p: FloatArray): Offset {
            val k = EYE / depth(p) * s
            return Offset(size.width / 2 + (p[0] * cosT + p[1] * sinT) * k, size.height * pivot - ((p[1] * cosT - p[0] * sinT) * cosP + p[2] * sinP) * k)
        }
        fun outline(corners: List<FloatArray>): List<Offset> = corners.map(::screen)
        fun fill(o: List<Offset>, colour: Color) {
            path.rewind()
            o.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
            path.close()
            drawPath(path, colour)
        }
        /** Seen from its front? */
        fun faces(o: List<Offset>): Boolean = o.indices.sumOf { i -> val a = o[i]; val b = o[(i + 1) % o.size]; (a.x * b.y - b.x * a.y).toDouble() } > 0
        fun draw(all: List<Face>) {
            for (f in all.sortedByDescending { f -> f.corners.sumOf { depth(it).toDouble() } / f.corners.size }) {
                val o = outline(f.corners)
                if (!faces(o)) continue
                fill(o, f.colour)
                path.rewind()
                o.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
                path.close()
                drawPath(path, Tyre, style = Stroke(1.4f * s, join = StrokeJoin.Round))
                for (d in f.on) fill(outline(d.corners), d.colour)
            }
        }
        fill(outline(ground(27f, -46f, 52f)), Shade)
        if (!towing) return@Canvas draw(solid)
        fill(outline(ground(22f, -100f, -54f)), Shade)
        val bar = { drawLine(Tyre, screen(at(0f, -42f, 7f)), screen(at(0f, -57f, 7f)), 5f * s) }
        // Whichever is farther away first.
        if (cosT >= 0) { draw(solid); bar(); draw(TrailerSolid) } else { draw(TrailerSolid); bar(); draw(solid) }
    }
}

/** From the eye to the vehicle, in units of the picture: near enough to make the far end a little smaller. */
private const val EYE = 330f
