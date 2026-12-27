package uk.co.findit.satnav.core

/** The POI buttons. [key] matches `category.key` in pois.sqlite (CHARGING replaces FUEL for electric). */
enum class Category(val key: String, val genericLabel: String) {
    FUEL("fuel", "Fuel station"),
    CHARGING("charging", "Charger"),
    TOILETS("toilets", "Public"),
    COFFEE("coffee", "Café"),
    FAST_FOOD("fast_food", "Fast food"),
    PARKING("parking", "Parking"),
}

/** One row of the `poi` table. */
data class Poi(
    val id: Long,
    val position: LatLon,
    val name: String? = null,
    val brand: String? = null,
    val operator: String? = null,
    val openingHours: String? = null,
    val phone: String? = null,
    val address: String? = null,
    val sellsPetrol: Boolean? = null,
    val sellsDiesel: Boolean? = null,
    val hgv: String? = null,
    val access: String? = null,
    val maxHeightM: Double? = null,
    val parkingType: String? = null,
    val driveThrough: Boolean? = null,
    val sockets: String? = null,
    val maxKw: Double? = null,
    val capacity: Int? = null,
    /** There is a barrier or sign with no usable value: it may be lower than [maxHeightM]. */
    val heightUnknown: Boolean = false,
    /** Other points on the map that are this same place (see [FuelPairs]). */
    val alsoAt: List<LatLon> = emptyList(),
) {
    /** Along a street, not a car park: marked so, or worked out from its shape. */
    val roadside: Boolean get() = parkingType == "street_side" || parkingType == "lane" || roadsideByShape
    val roadsideByShape: Boolean get() = parkingType == "street_side_shape"

    /** Toilets never use the operator: that gives council names rather than the place. */
    fun label(category: Category): String =
        listOf(brand, name, operator.takeIf { category != Category.TOILETS })
            .firstOrNull { !it.isNullOrBlank() } ?: if (category == Category.PARKING && roadside) "Roadside parking" else category.genericLabel
}
