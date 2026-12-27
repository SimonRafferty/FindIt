package uk.co.findit.satnav.zones

import java.time.LocalDate
import uk.co.findit.satnav.core.BaseType
import uk.co.findit.satnav.core.Fuel
import uk.co.findit.satnav.core.Vehicle

/** What the rules need to know about a vehicle (contract, "Vehicle"). */
data class ZoneVehicle(
    val type: BaseType,
    /** Null = not known: every rule then answers "unknown". */
    val fuel: Fuel?,
    /** Euro 1 to 6, or null for "don't know" (counts as failing). */
    val euro: Int?,
    /** The vehicle's own maximum weight (V5C), without a trailer. */
    val weightKg: Double,
    val towing: Boolean = false,
    val motorhome: Boolean = false,
    /** For a car: pick-up, hard-top or van-bodied 4x4? Null = not asked, so both answers are tried. */
    val utility: Boolean? = null,
    /** Used only for exemptions. */
    val firstRegistered: LocalDate? = null,
    /** Both only when the owner said so. */
    val historicTax: Boolean = false,
    val original: Boolean = false,
) {
    companion object {
        /** A saved vehicle, plus the answers that only the zones need. */
        fun of(
            v: Vehicle, motorhome: Boolean = false, utility: Boolean? = null, firstRegistered: LocalDate? = null,
            historicTax: Boolean = false, original: Boolean = false,
        ) = ZoneVehicle(v.baseType, v.fuel, v.euroStandard, v.grossWeightKg, v.isTowing, motorhome, utility, firstRegistered, historicTax, original)
    }
}
