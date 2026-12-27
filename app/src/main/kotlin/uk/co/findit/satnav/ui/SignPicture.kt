package uk.co.findit.satnav.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.DisplayMetrics
import uk.co.findit.satnav.LimitSigns
import uk.co.findit.satnav.core.Dimension

/** A small British limit sign: a white disc with a red ring, the figure, and arrows for what it limits. */
fun signPicture(face: LimitSigns.Face, metrics: DisplayMetrics): Bitmap {
    val size = ((if (face.loud) 44 else 30) * metrics.density).toInt()
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply { density = metrics.densityDpi }
    val canvas = Canvas(bitmap)
    val c = size / 2f
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    // A white edge keeps it apart from red roads.
    paint.color = Color.WHITE
    canvas.drawCircle(c, c, c, paint)
    paint.color = Color.rgb(0xC8, 0x10, 0x1A)
    canvas.drawCircle(c, c, c * 0.95f, paint)
    paint.color = Color.WHITE
    canvas.drawCircle(c, c, c * 0.77f, paint)

    paint.color = Color.BLACK
    paint.typeface = Typeface.DEFAULT_BOLD
    paint.textAlign = Paint.Align.CENTER
    val sideways = face.dimension == Dimension.WIDTH
    val widest = size * if (sideways) 0.5f else 0.7f
    paint.textSize = size * 0.42f
    paint.textSize = minOf(paint.textSize, paint.textSize * widest / paint.measureText(face.text))
    val middle = if (face.dimension == Dimension.LENGTH) c * 0.88f else c
    canvas.drawText(face.text, c, middle - (paint.ascent() + paint.descent()) / 2, paint)

    fun arrow(x: Float, y: Float, dx: Float, dy: Float) {
        // The point at x, y, looking along dx, dy.
        val long = size * 0.1f
        val half = size * 0.085f
        canvas.drawPath(Path().apply {
            moveTo(x, y)
            lineTo(x - dx * long + dy * half, y - dy * long + dx * half)
            lineTo(x - dx * long - dy * half, y - dy * long - dx * half)
            close()
        }, paint)
    }
    when (face.dimension) {
        Dimension.HEIGHT -> { arrow(c, c - size * 0.23f, 0f, 1f); arrow(c, c + size * 0.23f, 0f, -1f) }
        Dimension.WIDTH -> { arrow(c - size * 0.26f, c, 1f, 0f); arrow(c + size * 0.26f, c, -1f, 0f) }
        Dimension.LENGTH -> {
            val y = c + size * 0.2f
            canvas.drawRect(c - size * 0.16f, y - size * 0.02f, c + size * 0.16f, y + size * 0.02f, paint)
            arrow(c - size * 0.25f, y, -1f, 0f)
            arrow(c + size * 0.25f, y, 1f, 0f)
        }
        Dimension.WEIGHT -> Unit
    }
    return bitmap
}
