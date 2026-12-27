package uk.co.findit.satnav.online

import uk.co.findit.satnav.core.FuelPairs
import uk.co.findit.satnav.core.Poi

/** Which garage it is: its own name with the address below, or only the address when no name is known. */
object StationText {
    private const val NAME_MAX = 60
    private const val ADDRESS_MAX = 120

    /** [station]: the Fuel Finder station matched to [poi], if any. The map's own text goes first. */
    fun about(poi: Poi, station: FuelStation?): List<String> {
        val brands = listOfNotNull(poi.brand, station?.brand)
        val name = listOfNotNull(poi.name, station?.name).firstOrNull { saysMore(it, brands) && plain(it) != plain(poi.operator) }
        // Without a brand the name is the title already.
        val shown = name?.takeIf { !poi.brand.isNullOrBlank() || it != poi.name }
        val address = listOfNotNull(poi.address, station?.address).filter { it.isNotBlank() }.maxByOrNull { fullness(it) }
        return listOfNotNull(shown?.let { tidy(it, NAME_MAX) }, address?.let { tidy(it, ADDRESS_MAX) }).filter { it.isNotEmpty() }.distinct()
    }

    /** "Shell Petrol Station" says no more than "Shell"; "Shell Highland" does. */
    private fun saysMore(name: String, brands: List<String>): Boolean {
        val known = brands.flatMap { words(it) } + GENERIC
        // Compared whole too, for "Pay less" and "Payless".
        return words(name).any { it !in known } && brands.none { plain(it) == plain(name) }
    }

    /** More parts besides the postcode, then a postcode, then more letters. Equal: the first one, the map's. */
    private fun fullness(address: String): Int {
        val parts = FuelPairs.withoutPostcode(address).split(',').count { p -> p.any { it.isLetter() } }
        return parts * 1000 + (if (FuelPairs.postcode(address) != null) 500 else 0) + minOf(address.length, 400)
    }

    /** Plain, not too long, and no shouting: "HIGH STREET, RH1 1AA" becomes "High Street, RH1 1AA". */
    fun tidy(text: String, most: Int): String = Untrusted.words(text, most).split(", ").joinToString(", ") { part ->
        // A part with small letters is as somebody typed it.
        if (part.any { it.isLowerCase() }) part else part.split(' ').withIndex().joinToString(" ") { (i, w) -> word(w, first = i == 0) }
    }

    private fun word(w: String, first: Boolean): String {
        val letters = w.filter { it.isLetter() }
        return when {
            w.any { it.isDigit() } || letters in INITIALS -> w // A38, RH1, BP
            letters in SMALL && !first -> w.lowercase()
            letters !in SHORT && letters.length in 2..3 && letters.none { it in "AEIOUY" } -> w // MFG
            else -> w.lowercase().let { l ->
                // A capital at the start and after a hyphen or bracket, but not after an apostrophe.
                l.mapIndexed { i, c -> if (i == 0 || l[i - 1] in "-(/&") c.uppercaseChar() else c }.joinToString("")
            }
        }
    }

    private fun words(t: String) = t.lowercase().replace("'", "").replace("’", "").split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
    private fun plain(t: String?) = t.orEmpty().lowercase().filter { it.isLetterOrDigit() }

    private val GENERIC = setOf("petrol", "diesel", "fuel", "fuels", "fuelling", "filling", "service", "services", "station", "garage", "forecourt", "pfs", "hgv", "the", "ltd", "limited", "plc", "uk")
    private val INITIALS = setOf("BP", "EG", "UK", "MSA", "HGV", "LPG", "PFS", "SF", "SSP", "MOD")
    private val SMALL = setOf("AND", "OF", "THE", "ON", "IN", "BY", "UPON", "AT", "LE")
    private val SHORT = setOf("ST", "RD", "LTD", "MR", "MRS", "DR", "NR", "PLC")
}
