package uk.co.findit.satnav.core

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

enum class DistanceUnit { MILES, KILOMETRES }
enum class LengthUnit { FEET_INCHES, METRES }
enum class WeightUnit { KILOGRAMS, TONNES }

/** Everything is stored in metric; these convert for entry and display only. */
object Units {
    const val METRES_PER_MILE = 1609.344
    const val METRES_PER_YARD = 0.9144
    const val METRES_PER_INCH = 0.0254

    fun feetInchesToMetres(feet: Int, inches: Double): Double = (feet * 12 + inches) * METRES_PER_INCH

    /**
     * Whole inches, rounded UP (a hundredth of an inch of slack absorbs floating point), so a
     * vehicle size is never understated. Never gives "5 ft 12 in".
     */
    fun metresToFeetInches(metres: Double): Pair<Int, Int> {
        val total = ceil(metres / METRES_PER_INCH - 0.01).toInt()
        return total / 12 to total % 12
    }

    fun tonnesToKg(tonnes: Double): Double = tonnes * 1000
    fun kgToTonnes(kg: Double): Double = kg / 1000

    /** Both units side by side, so a typo is obvious: "2.05 m = 6 ft 9 in". */
    fun echoLength(metres: Double): String {
        val (ft, inch) = metresToFeetInches(metres)
        return "${fmt("%.2f", metres)} m = $ft ft $inch in"
    }

    fun echoWeight(kg: Double): String = "${kg.roundToInt()} kg = ${tonnesText(kg)} t"

    fun tonnesText(kg: Double): String = fmt("%.2f", kgToTonnes(kg)).trimEnd('0').trimEnd('.')

    /** A height limit as shown on a row: rounded DOWN, never claiming more room than there is. */
    fun formatLimit(metres: Double, unit: LengthUnit): String = when (unit) {
        LengthUnit.METRES -> fmt("%.1f", floor(metres * 10 + 1e-6) / 10) + " m"
        LengthUnit.FEET_INCHES -> {
            val inches = floor(metres / METRES_PER_INCH + 0.05).toInt()
            "${inches / 12}′${inches % 12}″"
        }
    }

    fun formatDistance(metres: Double, unit: DistanceUnit): String = when (unit) {
        DistanceUnit.MILES -> {
            val miles = metres / METRES_PER_MILE
            when {
                miles < 0.095 -> "${(metres / METRES_PER_YARD / 10).roundToInt() * 10} yd"
                miles < 9.95 -> fmt("%.1f", miles) + " mi"
                else -> "${miles.roundToInt()} mi"
            }
        }
        DistanceUnit.KILOMETRES -> when {
            metres < 995 -> "${(metres / 10).roundToInt() * 10} m"
            metres < 9950 -> fmt("%.1f", metres / 1000) + " km"
            else -> "${(metres / 1000).roundToInt()} km"
        }
    }

    fun formatSpeed(metresPerSecond: Double, unit: DistanceUnit): String = when (unit) {
        DistanceUnit.MILES -> "${(metresPerSecond * 3600 / METRES_PER_MILE).roundToInt()} mph"
        DistanceUnit.KILOMETRES -> "${(metresPerSecond * 3.6).roundToInt()} km/h"
    }

    private fun fmt(pattern: String, value: Double) = String.format(Locale.UK, pattern, value)
}
