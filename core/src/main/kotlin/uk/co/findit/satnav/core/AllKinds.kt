package uk.co.findit.satnav.core

/** A row of the Nearest-4 list: the place, and the kind it is listed as. */
data class Listed(val found: Found, val kind: Category)

/**
 * The "All kinds" rows: the nearest fuel (or charger), toilets, coffee and fast food, ordered by
 * distance. Parking isn't included.
 */
object AllKinds {
    private const val ROWS = 4

    /** In the order a place claims a kind: a filling station with toilets is listed as fuel. */
    fun kinds(vehicle: Vehicle): List<Category> = listOf(
        if (vehicle.fuel == Fuel.ELECTRIC) Category.CHARGING else Category.FUEL,
        Category.COFFEE,
        Category.FAST_FOOD,
        Category.TOILETS,
    )

    /**
     * [nearest] holds, for each kind, the places that already pass the usual rules, nearest first
     * (at least [ROWS] each where they exist). A place appears once, so a later kind takes its next
     * one. A kind with nothing left is made up with the next-nearest place of the other kinds.
     */
    fun choose(kinds: List<Category>, nearest: Map<Category, List<Found>>): List<Listed> {
        val used = HashSet<Long>()
        val rows = mutableListOf<Listed>()
        for (kind in kinds) {
            val first = nearest[kind]?.firstOrNull { it.poi.id !in used } ?: continue
            used.add(first.poi.id)
            rows.add(Listed(first, kind))
        }
        val others = kinds.flatMap { kind -> nearest[kind].orEmpty().map { Listed(it, kind) } }
            .sortedBy { it.found.distanceM } // stable: ties keep the kind order above
        for (row in others) {
            if (rows.size >= ROWS) break
            if (used.add(row.found.poi.id)) rows.add(row)
        }
        return rows.sortedBy { it.found.distanceM }
    }
}
