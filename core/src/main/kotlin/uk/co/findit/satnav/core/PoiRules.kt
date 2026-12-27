package uk.co.findit.satnav.core

import java.time.LocalDateTime
import kotlin.math.abs

/** What is left out of a Nearest-4 list (plan §6): known closed, unsuitable or unreachable. */
object PoiRules {
    /** Car parks of unknown height in these types, or so named, or with a barrier of unknown
     *  height, are dropped for vehicles taller than 2 m. */
    private val LOW_PARKING_TYPES = setOf(
        "multi-storey", "underground", "rooftop", "roof", "garage", "garage_boxes", "carports", "sheds",
    )
    private val LOW_PARKING_NAMES = listOf("multi-storey", "multistorey", "multi storey", "underground")
    private const val UNKNOWN_HEIGHT_LIMIT_M = 2.0
    /** Heights are compared to the millimetre, so rounding can't make an equal height "too tall". */
    private const val HEIGHT_SLACK_M = 0.001

    /** `access` values meaning "not for passing drivers". */
    private val RESTRICTED_ACCESS = setOf(
        "private", "privated", "no", "permit", "residents", "residents_only", "employees", "employee", "staff",
        "students", "university", "school", "members", "bus", "tourist_bus", "coach", "psv", "taxi",
        "military", "police", "emergency", "delivery", "licence", "key", "centralkey", "motorcycle",
    )

    private fun access(poi: Poi) = poi.access?.split(';')?.map { it.trim() }.orEmpty()

    /** Not for passing drivers. */
    fun isRestricted(poi: Poi): Boolean = access(poi).any { it in RESTRICTED_ACCESS }

    /** [local] is null when the date can't be trusted: opening hours are then unknown. */
    fun suits(poi: Poi, category: Category, vehicle: Vehicle, local: LocalDateTime?): Boolean {
        if (isRestricted(poi)) return false
        if (category == Category.PARKING && "disabled" in access(poi)) return false
        if (local != null && OpeningHours.stateAt(poi.openingHours, local) == OpenState.CLOSED) return false
        return when (category) {
            Category.FUEL -> sellsFuel(poi, vehicle.fuel)
            Category.CHARGING -> canCharge(poi, vehicle)
            Category.PARKING -> canPark(poi, vehicle)
            else -> true
        }
    }

    /** Unknown counts as "sells it". */
    private fun sellsFuel(poi: Poi, fuel: Fuel) = when (fuel) {
        Fuel.PETROL -> poi.sellsPetrol != false
        Fuel.DIESEL -> poi.sellsDiesel != false
        Fuel.ELECTRIC -> false
    }


    fun canPark(poi: Poi, vehicle: Vehicle): Boolean {
        if (poi.parkingType == "layby") return false // a place to wait, not to park
        if (vehicle.baseType == BaseType.HGV && poi.hgv == "no") return false
        val height = vehicle.effectiveHeightM
        val limit = poi.maxHeightM
        // Equal is legal: only a vehicle strictly taller than the sign is kept out.
        if (limit != null && height > limit + HEIGHT_SLACK_M) return false
        val looksLow = poi.parkingType in LOW_PARKING_TYPES ||
            poi.name?.lowercase()?.let { name -> LOW_PARKING_NAMES.any { it in name } } == true
        val unknown = poi.heightUnknown || (limit == null && looksLow)
        return !(unknown && needsKnownHeight(vehicle))
    }

    /** Vehicles this tall are kept out of low-looking car parks, and shown "?" for the others. */
    fun needsKnownHeight(vehicle: Vehicle): Boolean =
        vehicle.effectiveHeightM > UNKNOWN_HEIGHT_LIMIT_M + HEIGHT_SLACK_M

    private fun canCharge(poi: Poi, vehicle: Vehicle): Boolean {
        val kw = poi.maxKw
        if (kw != null && kw < vehicle.minChargerKw) return false
        val offered = connectors(poi.sockets) ?: return true
        return vehicle.connectors.isEmpty() || offered.any { it in vehicle.connectors }
    }

    /**
     * Connectors named in the raw socket text, or null when it names none we recognise (unknown
     * counts as compatible). A recognised but different plug (e.g. Type 1 only) gives an empty set.
     */
    fun connectors(sockets: String?): Set<Connector>? {
        if (sockets.isNullOrBlank()) return null
        var recognised = false
        val found = mutableSetOf<Connector>()
        for (token in sockets.lowercase().split(';', ',', '|')) {
            if (token.trim().let { it.endsWith("=no") || it.endsWith("=0") || it.endsWith(":0") }) continue
            val t = token.replace(" ", "").replace("_", "")
            val connector = when {
                "type1" in t -> null // includes CCS1 ("type1_combo"), which doesn't fit European cars
                "ccs" in t || "combo" in t -> Connector.CCS
                "chademo" in t -> Connector.CHADEMO
                "type2" in t || "mennekes" in t -> Connector.TYPE2
                else -> null
            }
            if (connector != null) found.add(connector)
            if (connector != null || listOf("type1", "bs1363", "typee", "schuko", "cee").any { it in t }) {
                recognised = true
            }
        }
        return if (recognised) found else null
    }

    /** True if [bearingDeg] is within [halfAngleDeg] either side of the heading (works across north). */
    fun isAhead(bearingDeg: Double, headingDeg: Double, halfAngleDeg: Double): Boolean =
        abs(Geo.relativeDegrees(bearingDeg, headingDeg)) <= halfAngleDeg

    /**
     * Distance used for ordering. Large vehicles see car parks marked `hgv=yes` as a little nearer;
     * public toilets come before customers-only ones at similar distances.
     */
    fun sortDistance(poi: Poi, category: Category, vehicle: Vehicle, metres: Double): Double = when {
        category == Category.PARKING && vehicle.isLarge && poi.hgv in setOf("yes", "designated") -> metres * 0.8
        category == Category.TOILETS && poi.access == "customers" -> metres * 1.25
        else -> metres
    }
}
