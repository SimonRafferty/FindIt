package uk.co.findit.satnav.core

import java.time.LocalDate

/** Base vehicle type. "Towing a trailer" is a separate flag on top (plan §5.3). The last two go by [PathPlanner]. */
enum class BaseType {
    CAR, COMMERCIAL, HGV, BICYCLE, WALKING;

    val motor: Boolean get() = this != BICYCLE && this != WALKING
    /** Rules for goods vehicles may hold for it. */
    val goods: Boolean get() = this == COMMERCIAL || this == HGV
    /** Suggested in the form, mph. */
    val usualMph: Double get() = when (this) {
        BICYCLE -> 12.0
        WALKING -> 3.0
        else -> Vehicle.DEFAULT_CRUISE_MPH
    }
    /** How near a turn is announced and chimed, against a motor vehicle: about as long before it. */
    val nearness: Double get() = when (this) {
        BICYCLE -> 0.5
        WALKING -> 0.2
        else -> 1.0
    }
}

enum class Fuel { PETROL, DIESEL, ELECTRIC }

/** Stored for later (super unleaded / premium diesel); only STANDARD is offered now. */
enum class FuelGrade { STANDARD }

enum class Connector(val label: String) { CCS("CCS"), TYPE2("Type 2"), CHADEMO("CHAdeMO") }

/** All lengths in metres, weights in kilograms. */
data class Trailer(
    val heightM: Double,
    val widthM: Double,
    val lengthM: Double,
    /** Vehicle plus trailer. */
    val trainWeightKg: Double,
)

/** What only the rules of clean air zones need, all from the V5C and its owner. Null: not known, and then nothing is assumed. */
data class ZoneDetails(
    val motorhome: Boolean? = null,
    /** For a car: a pick-up, or van-bodied. */
    val vanBody: Boolean? = null,
    val firstRegistered: LocalDate? = null,
    /** Taxed as a historic vehicle. */
    val historicTax: Boolean? = null,
    /** From 30 years old: as it was built, and no longer made. */
    val original: Boolean? = null,
)

data class Vehicle(
    val id: String,
    val name: String,
    val baseType: BaseType,
    val heightM: Double,
    /** Body width, excluding mirrors (UK width limits are measured that way). */
    val widthM: Double,
    val lengthM: Double,
    val grossWeightKg: Double,
    /** Present only when towing. */
    val trailer: Trailer? = null,
    /** Euro emission standard 1..6, or null for "don't know". */
    val euroStandard: Int? = null,
    val fuel: Fuel,
    val fuelGrade: FuelGrade = FuelGrade.STANDARD,
    val connectors: Set<Connector> = emptySet(),
    val minChargerKw: Int = 0,
    val showTrails: Boolean = baseType == BaseType.CAR && trailer == null,
    /** Used only to work out times, never to choose the road. */
    val cruiseMph: Double = DEFAULT_CRUISE_MPH,
    val zone: ZoneDetails = ZoneDetails(),
    /** For a bicycle: cycle paths and quiet roads rather than the direct way. */
    val quiet: Boolean = true,
) {
    val isTowing: Boolean get() = trailer != null
    val effectiveHeightM: Double get() = maxOf(heightM, trailer?.heightM ?: 0.0)

    /** Commercial, HGV and towing vehicles prefer car parks marked for large vehicles. */
    val isLarge: Boolean get() = baseType.goods || isTowing

    companion object {
        /** 90 km/h: the 2024 average on England's motorways and main A roads. Shown as 56. */
        const val DEFAULT_CRUISE_MPH = 55.9

        /** Without an engine: its sizes and weight matter to no rule, only that they fit everywhere. */
        fun unpowered(id: String, name: String, type: BaseType, mph: Double, quiet: Boolean, fuel: Fuel) =
            Vehicle(id, name, type, 1.0, 0.7, 2.0, 100.0, fuel = fuel, showTrails = false, cruiseMph = mph, quiet = quiet)

        /** Stands in until the user enters a vehicle, so that nobody has to. A family car, on the large side. */
        val ORDINARY = Vehicle("ordinary-car", "Ordinary car", BaseType.CAR, 1.6, 1.85, 4.5, 2000.0, fuel = Fuel.PETROL)
    }
}

/**
 * Plausible bounds for entered figures, copied from the speed-limit gauge
 * (LENGTH_RANGE_M, WEIGHT_RANGE_T and the (2, 30) m vehicle-length bound in its D-TRO parser).
 */
object VehicleRanges {
    val cruiseMph = 20..90
    val heightWidthM = 1.0..10.0
    val vehicleLengthM = 2.0..30.0
    /** Trailers can be shorter than the 2 m vehicle minimum. */
    val trailerLengthM = 1.0..30.0
    val weightKg = 500.0..60_000.0

    /** A goods vehicle over this is an HGV. */
    const val HGV_THRESHOLD_KG = 3500.0

    fun suggestsHgv(type: BaseType, grossKg: Double) = type == BaseType.COMMERCIAL && grossKg > HGV_THRESHOLD_KG
}
