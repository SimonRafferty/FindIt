package uk.co.findit.satnav.core

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import java.time.LocalDate
import java.time.LocalDateTime

/** A POI with its straight-line range from the position it was searched from. */
data class Found(val poi: Poi, val distanceM: Double)

data class Search(
    val position: LatLon,
    val category: Category,
    val vehicle: Vehicle,
    val local: LocalDateTime?,
    /** Null means "All"; otherwise only POIs within [aheadHalfAngleDeg] of this heading. */
    val aheadHeadingDeg: Double? = null,
    val aheadHalfAngleDeg: Double = 60.0,
    val count: Int = 4,
    /** The official fuel station of each of these places, where known: tells one station from two, and which are shut. */
    val stations: (List<Poi>) -> Map<Long, Official> = { emptyMap() },
    /** Places the vehicle can't reach. */
    val isOut: (LatLon) -> Boolean = { false },
)

/** What Fuel Finder says about a station. */
data class Official(
    val id: String,
    /** Shut for good, or for days. */
    val closed: Boolean = false,
    /** Null: not given, or too old to go by. */
    val openingHours: String? = null,
    /** Nothing is known of its hours, and those of the map aren't to be believed either. */
    val hoursUnknown: Boolean = false,
)

/** Read-only access to pois.sqlite. Not thread-safe: use from one thread at a time. */
class PoiDatabase(private val db: SQLiteConnection) : AutoCloseable {
    val meta: Map<String, String> = query("SELECT key, value FROM meta") {
        buildMap { while (it.step()) put(it.getText(0), it.text(1) ?: "") }
    }

    // An optional column added after contract v1; older files don't have it.
    private val columns = COLUMNS + query("SELECT 1 FROM pragma_table_info('poi') WHERE name = 'height_unknown'") {
        if (it.step()) ", height_unknown" else ", 0"
    }

    private val categories: Map<String, Long> = query("SELECT key, id FROM category") {
        buildMap { while (it.step()) put(it.getText(0), it.getLong(1)) }
    }

    init {
        require(meta["schema_version"] == "1") { "Unsupported POI database version ${meta["schema_version"]}" }
        // Fails here, not mid-drive, if the SQLite in use has no R-tree or the table is missing.
        query("SELECT id FROM poi_rtree LIMIT 1") { it.step() }
    }

    /** When the data was built (UTC date). A GPS date before this is wrong. */
    private val builtOn: LocalDate? = meta["built_utc"]?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    /** [local] if it can be believed, else null. */
    fun trustedTime(local: LocalDateTime?): LocalDateTime? =
        local?.takeIf { builtOn?.let { built -> !it.toLocalDate().isBefore(built) } != false }

    /**
     * The nearest [Search.count] POIs that pass the rules. The search circle widens, ring by ring,
     * until enough qualify, so a filter can't starve the list while matches exist within 150 km.
     */
    fun nearest(search: Search): List<Found> {
        val local = trustedTime(search.local)
        val results = mutableListOf<Pair<Found, Double>>()
        val seen = HashSet<Long>() // points already listed, or part of a listed station
        var inner = 0.0
        for (radius in RADII_M) {
            for ((id, straight) in candidates(search, inner, radius)) {
                // Candidates are nearest-first: stop once nothing further can enter the top few.
                if (results.size >= search.count && straight * 0.8 > results[search.count - 1].second) break
                if (id in seen) continue
                val poi = (if (search.category == Category.FUEL) station(id, search, seen) else load(id)) ?: continue
                val distance = if (poi.id == id) straight else Geo.distanceMetres(search.position, poi.position)
                if (search.isOut(poi.position)) continue
                if (!PoiRules.suits(poi, search.category, search.vehicle, local)) continue
                results.add(Found(poi, distance) to PoiRules.sortDistance(poi, search.category, search.vehicle, distance))
                results.sortBy { it.second }
            }
            if (results.size >= search.count) break
            inner = radius
        }
        return results.take(search.count).map { it.first }
    }

    /**
     * The fuel station the point [id] belongs to: one, also where the map has it twice. Its points are added to [seen].
     * Its official hours take the place of the map's. Null: it is shut, officially.
     */
    private fun station(id: Long, search: Search, seen: MutableSet<Long>): Poi? {
        val first = load(id) ?: return null
        val group = linkedMapOf(id to first)
        val todo = ArrayDeque(listOf(first))
        // All that hang together, so the answer is the same from whichever point it starts.
        while (todo.isNotEmpty()) {
            val around = Search(todo.removeFirst().position, Category.FUEL, search.vehicle, null)
            for ((other, _) in candidates(around, 0.0, FuelPairs.FAR_M)) {
                if (other !in group) load(other)?.let { group[other] = it; todo.add(it) }
            }
        }
        val points = group.values.toList()
        // Matched together with its neighbours: a station of theirs must not be taken for this one's.
        val around = Search(first.position, Category.FUEL, search.vehicle, null)
        val others = candidates(around, 0.0, NEIGHBOURS_M).filter { it.first !in group }.mapNotNull { load(it.first) }
        val official = search.stations(points + others)
        val joined = FuelPairs.join(points, official.filterKeys { it in group }.mapValues { it.value.id }).first { id in it.ids }
        seen += joined.ids
        val station = joined.ids.firstNotNullOfOrNull { official[it] } ?: return joined.poi
        return if (station.closed) null else joined.poi.copy(openingHours = if (station.hoursUnknown) null else station.openingHours ?: joined.poi.openingHours)
    }

    /**
     * Every car park (roadside spaces are not offered) within [ParkNearby.WITHIN_M] of [place] that suits the vehicle, nearest to the
     * place first. The Parking button's rules, with customers' car parks included: a place's own
     * car park is often one.
     */
    fun parkingNear(place: LatLon, vehicle: Vehicle, local: LocalDateTime?): List<Found> {
        val time = trustedTime(local)
        return candidates(Search(place, Category.PARKING, vehicle, local), 0.0, ParkNearby.WITHIN_M).mapNotNull { (id, distance) ->
            load(id)?.takeIf { !it.roadside && PoiRules.suits(it, Category.PARKING, vehicle, time) }?.let { Found(it, distance) }
        }
    }

    /** A place that was found by name: what is known of it here. [shut]: officially, for days or for good. */
    class Known(val row: Listed, val shut: Boolean)

    /** The place [name] (null: it has none) at [at], as one of [kinds]; null: not in this data. [search] gives the vehicle and the official stations. */
    fun known(at: LatLon, name: String?, kinds: List<Category>, search: Search): Known? {
        val wanted = name?.let(SearchText::fold)
        for (kind in kinds) {
            val here = search.copy(position = at, category = kind, aheadHeadingDeg = null)
            for ((id, metres) in candidates(here, 0.0, if (kind == Category.FUEL) FuelPairs.FAR_M else SAME_PLACE_M)) {
                val poi = load(id) ?: continue
                // The two sets of data don't have the middle of a car park at quite the same point.
                val names = listOfNotNull(poi.name, poi.brand).map(SearchText::fold)
                val same = if (wanted == null) names.isEmpty() else wanted in names
                if (!same && metres > SAME_POINT_M) continue
                val whole = if (kind == Category.FUEL) station(id, here, HashSet()) else poi
                return Known(Listed(Found(whole ?: poi, metres), kind), shut = whole == null)
            }
        }
        return null
    }

    /** The car park of [name] at [place]: near it and called the same, "Tesco" for "Tesco Extra". Its height isn't looked at: the route does that. */
    fun carParkOf(name: String, place: LatLon): LatLon? {
        val wanted = " ${SearchText.fold(name)} "
        val anyone = Vehicle("", "", BaseType.CAR, 1.0, 1.0, 3.0, 1000.0, fuel = Fuel.PETROL)
        return candidates(Search(place, Category.PARKING, anyone, null), 0.0, OWN_CAR_PARK_M).firstNotNullOfOrNull { (id, _) ->
            load(id)?.takeIf { p ->
                !p.roadside && listOfNotNull(p.name, p.brand).map { SearchText.fold(it).removeSuffix(" car park").removeSuffix(" parking") }.any { it.length >= 3 && wanted.startsWith(" $it ") }
            }?.position
        }
    }

    /** Is this the place of a car park, fuel station or charger? They are no use without driving in. */
    fun isDrivenInto(place: LatLon): Boolean {
        val anyone = Vehicle("", "", BaseType.CAR, 1.0, 1.0, 3.0, 1000.0, fuel = Fuel.PETROL)
        return listOf(Category.PARKING, Category.FUEL, Category.CHARGING)
            .any { candidates(Search(place, it, anyone, null), 0.0, SAME_PLACE_M).isNotEmpty() }
    }

    /** Ids between the two radii (and in the Ahead wedge), nearest first. */
    private fun candidates(search: Search, inner: Double, outer: Double): List<Pair<Long, Double>> {
        val heading = search.aheadHeadingDeg
        val box = if (heading == null) {
            Geo.boxAround(search.position, outer)
        } else {
            Geo.sectorBox(search.position, outer, heading, search.aheadHalfAngleDeg)
        }
        val done = Geo.boxInside(search.position, inner)
        val categoryId = categories[search.category.key] ?: return emptyList()
        // CROSS JOIN keeps SQLite searching the spatial index first, and naming the category id lets
        // it use poi_category's primary key (joining on poi_id alone scans the whole table).
        val sql = "SELECT p.id, p.lat, p.lon FROM poi_rtree r CROSS JOIN poi p ON p.id = r.id " +
            "CROSS JOIN poi_category pc ON pc.category_id = ? AND pc.poi_id = p.id " +
            "WHERE r.max_lat >= ? AND r.min_lat <= ? AND r.max_lon >= ? AND r.min_lon <= ? " +
            "AND NOT (r.min_lat >= ? AND r.max_lat <= ? AND r.min_lon >= ? AND r.max_lon <= ?)"
        val found = query(sql) { s ->
            s.bindLong(1, categoryId)
            s.bindDouble(2, box.minLat)
            s.bindDouble(3, box.maxLat)
            s.bindDouble(4, box.minLon)
            s.bindDouble(5, box.maxLon)
            s.bindDouble(6, done.minLat)
            s.bindDouble(7, done.maxLat)
            s.bindDouble(8, done.minLon)
            s.bindDouble(9, done.maxLon)
            val list = ArrayList<Pair<Long, Double>>()
            while (s.step()) {
                val where = LatLon(s.getDouble(1), s.getDouble(2))
                val distance = Geo.distanceMetres(search.position, where)
                if (distance > outer || (inner > 0 && distance <= inner)) continue
                if (heading != null &&
                    !PoiRules.isAhead(Geo.bearingDegrees(search.position, where), heading, search.aheadHalfAngleDeg)
                ) {
                    continue
                }
                list.add(s.getLong(0) to distance)
            }
            list
        }
        return found.sortedBy { it.second }
    }

    /** Throws if the file is damaged: a full integrity check and one real search. */
    fun validate() {
        val verdict = query("PRAGMA quick_check(1)") { if (it.step()) it.getText(0) else "" }
        check(verdict == "ok") { "integrity check failed: $verdict" }
        val anyone = Vehicle("check", "check", BaseType.CAR, 2.0, 2.0, 4.0, 2000.0, fuel = Fuel.DIESEL)
        nearest(Search(LatLon(52.5, -1.5), Category.FUEL, anyone, null))
    }

    fun load(id: Long): Poi? = query("SELECT $columns FROM poi WHERE id = ?") { s ->
        s.bindLong(1, id)
        if (!s.step()) return@query null
        Poi(
            id = s.getLong(0),
            position = LatLon(s.getDouble(1), s.getDouble(2)),
            name = s.text(3),
            brand = s.text(4),
            operator = s.text(5),
            openingHours = s.text(6),
            phone = s.text(7),
            address = s.text(8),
            sellsPetrol = s.flag(9),
            sellsDiesel = s.flag(10),
            hgv = s.text(11),
            access = s.text(12),
            maxHeightM = if (s.isNull(13)) null else s.getDouble(13),
            parkingType = s.text(14),
            driveThrough = s.flag(15),
            sockets = s.text(16),
            maxKw = if (s.isNull(17)) null else s.getDouble(17),
            capacity = if (s.isNull(18)) null else s.getLong(18).toInt(),
            heightUnknown = s.flag(19) == true,
        )
    }

    /** The "All kinds" rows (see [AllKinds]); [Search.category] is ignored. */
    fun allKinds(search: Search): List<Listed> {
        val kinds = AllKinds.kinds(search.vehicle)
        return AllKinds.choose(kinds, kinds.associateWith { nearest(search.copy(category = it, count = 4)) })
    }

    override fun close() = db.close()

    private fun <T> query(sql: String, use: (SQLiteStatement) -> T): T {
        val statement = db.prepare(sql)
        try {
            return use(statement)
        } finally {
            statement.close()
        }
    }

    private fun SQLiteStatement.text(column: Int): String? = if (isNull(column)) null else getText(column)
    private fun SQLiteStatement.flag(column: Int): Boolean? = if (isNull(column)) null else getLong(column) != 0L

    private companion object {
        /** Two points this close are the same place. */
        const val SAME_PLACE_M = 25.0
        private const val OWN_CAR_PARK_M = 250.0
        /** As good as the same point, whatever the names. */
        const val SAME_POINT_M = 4.0
        /** Twice as far as a station is ever matched to a place. */
        const val NEIGHBOURS_M = 300.0
        val RADII_M = doubleArrayOf(3e3, 10e3, 30e3, 70e3, 150e3)
        const val COLUMNS = "id, lat, lon, name, brand, operator, opening_hours, phone, address, " +
            "sells_petrol, sells_diesel, hgv, access, maxheight_m, parking_type, drive_through, " +
            "sockets, max_kw, capacity"
    }
}
