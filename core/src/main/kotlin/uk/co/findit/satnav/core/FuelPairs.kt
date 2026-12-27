package uk.co.findit.satnav.core

/**
 * OpenStreetMap has some fuel stations twice: the forecourt and the shop, or an old point and a new one. This shows
 * such a pair as one. In doubt both stay, because the station across the road is a different one to a driver.
 * The same rule is in pipeline/build_pois.py (join_fuel_pairs): change both together.
 */
object FuelPairs {
    /** Up to here two points of one brand are one station, unless their details say otherwise. */
    private const val CLOSE_M = 30.0
    /**
     * From 30 m on, stations facing each other across a road begin (32 and 39 m), and they have names of their own.
     * Points without one are the same station up to here; at 43 m the next real twins follow.
     */
    const val FAR_M = 42.0

    private val POSTCODE = Regex("\\b[A-Z]{1,2}\\d[A-Z\\d]? ?\\d[A-Z]{2}\\b", RegexOption.IGNORE_CASE)

    /** The postcode in [address], without its space. */
    fun postcode(address: String): String? = POSTCODE.find(address)?.value?.replace(" ", "")?.uppercase()

    fun withoutPostcode(address: String): String = POSTCODE.replace(address, "")

    /**
     * [group]: all points near each other. [stations]: the official station each was matched to, where known.
     * The fullest one of a pair stays, with its gaps filled; one with an official station goes first.
     */
    fun join(group: List<Poi>, stations: Map<Long, String> = emptyMap()): List<Joined> {
        val out = ArrayList<Joined>()
        for (p in group.sortedWith(compareBy({ it.id !in stations }, { -details(it) }, { it.id }))) {
            val same = out.withIndex().filter { (_, j) ->
                val ours = j.ids.firstNotNullOfOrNull { stations[it] }
                val theirs = stations[p.id]
                (ours == null || theirs == null || ours == theirs) && isOne(j.poi, p)
            }.minByOrNull { (_, j) -> Geo.distanceMetres(j.poi.position, p.position) }
            if (same == null) out.add(Joined(p, listOf(p.id))) else out[same.index] = Joined(fill(same.value.poi, p), same.value.ids + p.id)
        }
        return out
    }

    /** A station, and the points it was made of. */
    class Joined(val poi: Poi, val ids: List<Long>)

    fun isOne(a: Poi, b: Poi): Boolean {
        val metres = Geo.distanceMetres(a.position, b.position)
        if (metres > FAR_M || !sameBrand(a, b)) return false
        // A private pump beside a public station must not hide it.
        if (PoiRules.isRestricted(a) != PoiRules.isRestricted(b)) return false
        val names = listOf(ownName(a), ownName(b))
        if (metres > CLOSE_M && names.any { it.isNotEmpty() }) return false
        if (names.all { it.isNotEmpty() } && names[0] != names[1]) return false
        val phones = listOf(a, b).map { p -> p.phone.orEmpty().substringBefore(';').filter { it.isDigit() }.takeLast(9) }
        if (phones.all { it.length == 9 } && phones[0] != phones[1]) return false
        val there = a.address
        val here = b.address
        return there.isNullOrBlank() || here.isNullOrBlank() || sameAddress(there, here)
    }

    private fun sameBrand(a: Poi, b: Poi): Boolean {
        val brands = listOf(plain(a.brand), plain(b.brand))
        if (brands.all { it.isNotEmpty() }) return brands[0] == brands[1]
        val ours = setOf(plain(a.brand), plain(a.name)) - ""
        val theirs = setOf(plain(b.brand), plain(b.name)) - ""
        return ours.isEmpty() || theirs.isEmpty() || ours.any { it in theirs }
    }

    private fun sameAddress(a: String, b: String): Boolean {
        val codes = listOf(postcode(a), postcode(b))
        if (codes[0] != null && codes[0] == codes[1]) return true
        val whole = listOf(plain(a), plain(b))
        if (whole[0] in whole[1] || whole[1] in whole[0]) return true
        // One wrong letter in a postcode: the rest is the same.
        val rest = listOf(a, b).map { plain(withoutPostcode(it)) }
        return rest[0].isNotEmpty() && rest[0] == rest[1]
    }

    /** The name, if it isn't just the brand. */
    private fun ownName(p: Poi) = plain(p.name).takeIf { it != plain(p.brand) }.orEmpty()

    private fun plain(t: String?) = t.orEmpty().lowercase().filter { it.isLetterOrDigit() }

    private fun details(p: Poi) =
        listOf(p.address, p.phone, p.brand, p.name, p.openingHours, p.operator, p.sellsPetrol, p.sellsDiesel, p.hgv, p.access).count { it != null }

    private fun fill(a: Poi, b: Poi) = a.copy(
        name = a.name ?: b.name, brand = a.brand ?: b.brand, operator = a.operator ?: b.operator,
        openingHours = a.openingHours ?: b.openingHours, phone = a.phone ?: b.phone, address = a.address ?: b.address,
        // A yes from either: one pump without petrol says nothing about the others.
        sellsPetrol = if (b.sellsPetrol == true) true else a.sellsPetrol, sellsDiesel = if (b.sellsDiesel == true) true else a.sellsDiesel,
        hgv = a.hgv ?: b.hgv, access = a.access ?: b.access,
        alsoAt = a.alsoAt + b.position,
    )
}
