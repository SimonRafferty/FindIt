package uk.co.findit.satnav

import uk.co.findit.satnav.core.Fixed
import uk.co.findit.satnav.core.Dimension
import uk.co.findit.satnav.core.DistanceUnit
import uk.co.findit.satnav.core.FailReason
import uk.co.findit.satnav.core.InForce
import uk.co.findit.satnav.core.LengthUnit
import uk.co.findit.satnav.core.PlanResult
import uk.co.findit.satnav.core.RecordKind
import uk.co.findit.satnav.core.SizeLimit
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.core.WeightUnit
import uk.co.findit.satnav.core.ZoneKind
import uk.co.findit.satnav.core.ZoneMeeting

/** Sentences that several screens share. */
object Words {

    /** "width limit 6'6" on Mill Lane", in the user's own units. */
    fun limit(l: SizeLimit, s: Settings): String {
        val dimension = l.dimension
        val limit = l.limit
        // Weights are worded by the order itself: "No goods vehicles over 7.5 t, Snake Road".
        if (dimension == null || limit == null || dimension == Dimension.WEIGHT) return l.text
        return "${dimension.key} limit ${Units.formatLimit(limit, s.lengthUnit)} on ${l.road ?: "an unnamed road"}"
    }

    /** The vehicle's own figure, rounded up so that it never looks smaller than it is. */
    fun own(d: Dimension, value: Double, s: Settings): String = when {
        d == Dimension.WEIGHT -> weight(value)
        s.lengthUnit == LengthUnit.METRES -> "%.2f m".format(java.util.Locale.UK, value)
        else -> Units.metresToFeetInches(value).let { "${it.first}′${it.second}″" }
    }

    private fun weight(tonnes: Double) = "${Units.tonnesText(tonnes * 1000)} t"

    /** First sentences of "Can't reach…". */
    fun cantReach(stuck: Stuck, s: Settings): List<String> {
        val r = stuck.result
        val cant = if (stuck.atStart) "Can't set off from here" else if (r.noWayOut) "Can't get out again from ${stuck.stop.wanted.name}" else "Can't reach ${stuck.stop.wanted.name}"
        val out = ArrayList<String>()
        val first = r.limits.firstOrNull()
        if (first == null) {
            out.add("$cant: ${why(r)}.")
        } else {
            out.add("$cant: ${limit(first, s)}.")
            first.dimension?.let {
                val whose = if (stuck.vehicle.isTowing) "Your vehicle with its trailer is" else "Your vehicle is"
                out.add("$whose ${own(it, stuck.trip.figures[it], s)}.")
            }
            val others = different(r.limits.map { limit(it, s) }).drop(1)
            // All of them: "Continue" passes every one.
            if (others.isNotEmpty()) out.add("$ALSO${others.joinToString("; ")}.")
        }
        if (stuck.fitsAlone) out.add("Without the trailer you would fit.")
        // How old the files are is left out: it would only push the real reason aside.
        out.addAll(r.messages.unchecked)
        return out
    }

    /** Each text once: one limit can lie on several pieces of a road, whose name may be in capitals on some. */
    fun different(texts: List<String>): List<String> = texts.distinctBy { it.lowercase() }

    const val ALSO = "Also: "

    /** Said when a new route has to go into a zone. "This route enters the Bristol clean air zone. £9 may apply." */
    fun enters(z: ZoneMeeting): String {
        val cost = when (z.kind) {
            ZoneKind.MAY_BAN -> "This vehicle may not be allowed there."
            else -> z.pence?.let { "£${if (it % 100 == 0) "${it / 100}" else "%.2f".format(java.util.Locale.UK, it / 100.0)} may apply." } ?: "A charge may apply."
        }
        return "This route ${if (z.toll || z.always) "uses" else "enters"} the ${z.spoken}. $cost"
    }

    /** "Road closed ahead on the A38" */
    fun ahead(r: InForce): String {
        r.zone?.let { z ->
            val means = when (z.kind) {
                ZoneKind.BAN -> "not allowed for this vehicle"
                ZoneKind.MAY_BAN -> "it may not be allowed for this vehicle"
                ZoneKind.CHARGE -> "there is a charge"
                else -> "there may be a charge"
            }
            return "${z.spoken.replaceFirstChar { it.uppercase() }} ahead: $means"
        }
        val what = when (r.kind) {
            RecordKind.CLOSURE -> "Road closed ahead"
            RecordKind.LIMIT -> "${r.dimension?.key?.replaceFirstChar { it.uppercase() } ?: "Size"} limit ahead"
            else -> "No way through ahead"
        }
        return what + r.road?.let { " on ${if (NUMBERED.matches(it)) "the " else ""}$it" }.orEmpty()
    }

    fun newRoute(r: InForce, longerS: Double): String {
        val minutes = Math.round(longerS / 60)
        return "${ahead(r)}. ${if (minutes >= 1) Fixed.longer(minutes) else Fixed.NEW_ROUTE}"
    }

    private val NUMBERED = Regex("[ABM]\\d.*")

    private fun why(r: PlanResult.Unreachable): String = when (r.reason) {
        FailReason.STOP_CLOSED, FailReason.STOP_LIMIT, FailReason.STOP_BARRED -> r.text.removeSuffix(".")
        FailReason.STOP_NOT_FOR_VEHICLE -> "the road there is private, or not for this vehicle"
        FailReason.NO_ROAD -> "there is no road near it in the map"
        FailReason.NO_PATH -> "no road that is open to this vehicle leads there"
        FailReason.TOO_MANY_TRIES -> "too many roads on the way are closed or restricted for this vehicle. Try a stop on the way"
        FailReason.NOT_CHECKED -> "the route could not be checked for closures and limits, so it is not shown"
    }

    /** "350 yards" or "280 m", for short walks. */
    fun walk(metres: Double, unit: DistanceUnit): String {
        val shown = if (unit == DistanceUnit.MILES) metres / Units.METRES_PER_YARD else metres
        val step = if (shown < 100) 10 else 50
        val rounded = maxOf(step, (Math.round(shown / step) * step).toInt())
        return when {
            metres > 1500 -> Units.formatDistance(metres, unit)
            unit == DistanceUnit.MILES -> "$rounded yards"
            else -> "$rounded m"
        }
    }

    fun duration(seconds: Double): String {
        val minutes = Math.round(seconds / 60).toInt()
        return if (minutes < 60) "$minutes min" else "${minutes / 60} h ${"%02d".format(minutes % 60)}"
    }
}
