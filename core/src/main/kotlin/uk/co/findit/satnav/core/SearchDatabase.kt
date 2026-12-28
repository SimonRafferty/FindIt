package uk.co.findit.satnav.core

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.hypot

/** One line of search results. */
data class SearchResult(
    /** Null for postcodes and addresses, which aren't items of their own. */
    val id: Long?,
    val kind: Int,
    val type: String,
    val name: String,
    val context: String?,
    val at: LatLon,
    /** E.g. "number 12 not known": must be shown. */
    val note: String? = null,
    /** Another name of the same place, if that is what the typed words matched. */
    val matched: String? = null,
    val metres: Double,
    /** What was searched for instead, when the spelling was corrected: must be shown. */
    val corrected: String? = null,
    /** "Taunton coffee": the place it was looked for near, and how far from its middle this is. */
    val near: Near? = null,
) {
    class Near(val place: String, val metres: Double)

    /** A town, suburb, lake, hill, ... and not one exact place, as a farm or a house is. */
    val area: Boolean get() = kind == 5 || kind == 1 && type != "Farm" && type != "Isolated dwelling"
    val title: String get() = if (matched != null) "$matched ($name)" else name
}

/** Nearest street, town and postcode, for naming a point on the map. */
data class Described(val street: String?, val streetM: Double?, val town: String?, val postcode: String?) {
    /** The best short name, e.g. "Fore Street, Taunton". */
    val label: String
        get() = listOfNotNull(street.takeIf { (streetM ?: 1e9) < 300 }, town).joinToString(", ").ifEmpty { postcode ?: "Point on the map" }
}

/**
 * Searches search.sqlite. A faithful port of pipeline/mapsearch/search_ref.py: change that first,
 * then this. Blocks, so keep it off the UI thread; [keepGoing] stops a search by throwing.
 */
class SearchDatabase(private val db: SQLiteConnection, private val keepGoing: () -> Unit = {}) {
    private class Row(
        val id: Long, val kind: Int, val label: String, val name: String?, val alt: String?,
        val context: String?, val lat: Int, val lon: Int, val rank: Int,
    ) {
        val names: List<String> get() = listOf(name ?: "") + (alt?.split(" / ") ?: emptyList())
        val folded: List<String> by lazy { names.map { SearchText.fold(it) } }
    }

    /** Position in the units of the database: degrees x 100000. */
    private class P(val lat: Int, val lon: Int)

    init {
        val version = meta("schema_version")
        check(version == "1") { "search data version $version needs another FindIt version" }
    }

    fun meta(key: String): String? =
        rows("SELECT value FROM meta WHERE key=?", listOf(key)) { it.getText(0) }.firstOrNull()

    // ---- plumbing ----

    private fun <T> rows(sql: String, args: List<Any> = emptyList(), read: (SQLiteStatement) -> T): List<T> {
        keepGoing()
        return db.prepare(sql).use { s ->
            args.forEachIndexed { i, a -> if (a is String) s.bindText(i + 1, a) else s.bindLong(i + 1, (a as Number).toLong()) }
            val out = ArrayList<T>()
            while (s.step()) out.add(read(s))
            out
        }
    }

    private fun items(sql: String, args: List<Any>): List<Row> = rows(sql, args) { s ->
        fun text(i: Int) = if (s.isNull(i)) null else s.getText(i)
        Row(s.getLong(0), s.getInt(1), s.getText(2), text(3), text(4), text(5), s.getInt(6), s.getInt(7), s.getInt(8))
    }

    private fun e5(degrees: Double) = Math.rint(degrees * 100_000).toInt()

    /** SQL for the squared distance. The brackets matter: "i.lon--318900" would be a comment. */
    private fun distance(here: LatLon): String {
        val k = cos(Math.toRadians(here.lat)).let { it * it }
        val lat = e5(here.lat)
        val lon = e5(here.lon)
        return "((i.lat-($lat))*(i.lat-($lat)) + (i.lon-($lon))*(i.lon-($lon))*%.4f)".format(java.util.Locale.ROOT, k)
    }

    private fun metres(here: LatLon, lat: Int, lon: Int): Double = hypot(
        (lon / 1e5 - here.lon) * 111_200 * cos(Math.toRadians(here.lat)), (lat / 1e5 - here.lat) * 111_200,
    )

    private fun result(here: LatLon, r: Row, words: List<String>, note: String? = null): SearchResult {
        val best = if (r.name != null && r.alt != null) matchedName(r, words) else r.name
        return SearchResult(
            r.id, r.kind, r.label, r.name ?: r.label, r.context, LatLon(r.lat / 1e5, r.lon / 1e5), note,
            best.takeIf { it != r.name }, metres(here, r.lat, r.lon),
        )
    }

    private fun point(here: LatLon, kind: Int, type: String, name: String, p: P, context: String? = null, note: String? = null) =
        SearchResult(null, kind, type, name, context, LatLon(p.lat / 1e5, p.lon / 1e5), note, null, metres(here, p.lat, p.lon))

    /** The name (any language) the typed words fit best; the display name wins a tie. */
    private fun matchedName(r: Row, words: List<String>): String {
        val scores = r.folded.map { name -> name.split(' ').let { parts -> words.count { w -> parts.any { it.startsWith(w) } } } }
        return r.names[scores.indexOf(scores.max())]
    }

    // ---- postcodes ----

    private class PostUnit(val letters: String, val at: P)

    private fun units(lat: Int, lon: Int, blob: ByteArray): List<PostUnit> {
        val b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        return List(blob.size / 6) {
            val letters = String(charArrayOf(b.get().toInt().toChar(), b.get().toInt().toChar()))
            PostUnit(letters, P(lat + b.getShort() * STEP, lon + b.getShort() * STEP))
        }
    }

    private class Sector(val name: String, val lat: Int, val lon: Int, val blob: ByteArray)

    private fun sectors(where: String, args: List<Any>): List<Sector> =
        rows("SELECT sector, lat, lon, units FROM postcode_sector WHERE $where", args) {
            Sector(it.getText(0), it.getInt(1), it.getInt(2), it.getBlob(3))
        }

    private fun shown(sector: String, letters: String) = "${sector.dropLast(1)} ${sector.last()}$letters"

    fun postcodes(text: String, here: LatLon, limit: Int = 10): List<SearchResult> {
        val match = POSTCODE.matchEntire(text.uppercase(java.util.Locale.ROOT).trim().split(SPACES).joinToString(" ")) ?: return emptyList()
        val outward = match.groupValues[1]
        val space = match.groupValues[2].isNotEmpty()
        val inward = match.groupValues[3]
        var where: String
        val args = ArrayList<Any>()
        if (inward.isNotEmpty()) { // the sector is known: "EX14 1" + letters
            where = "sector = ?"
            args.add(outward + inward[0])
        } else { // "TA1" also begins TA10..TA19
            where = "sector >= ? AND sector < ?"
            args.add(outward)
            args.add("$outward~")
        }
        if (space) { // "TA1 1" is not the same as "TA11"
            where += " AND length(sector) - 1 = ?"
            args.add(outward.length)
        }
        val found = ArrayList<SearchResult>()
        var weight = 0L
        var lats = 0L
        var lons = 0L
        for (s in sectors("$where ORDER BY sector", args)) {
            if (inward.isEmpty() && s.name.dropLast(1) == outward) {
                weight += s.blob.size
                lats += s.lat.toLong() * s.blob.size
                lons += s.lon.toLong() * s.blob.size
            }
            if (found.size < limit) {
                units(s.lat, s.lon, s.blob).filter { it.letters.startsWith(inward.drop(1)) }
                    .take(limit).forEach { found.add(point(here, 0, "Postcode", shown(s.name, it.letters), it.at)) }
            }
        }
        val district = if (weight == 0L) emptyList() else listOf( // offer the whole district first
            point(here, 0, "Postcode district", outward, P(Math.floorDiv(lats, weight).toInt(), Math.floorDiv(lons, weight).toInt())),
        )
        return (district + found).take(limit)
    }

    private fun postcodePosition(postcode: String): P? {
        val s = sectors("sector=?", listOf(postcode.dropLast(2))).firstOrNull() ?: return null
        return units(s.lat, s.lon, s.blob).firstOrNull { it.letters == postcode.takeLast(2) }?.at
    }

    private fun nearestPostcode(here: LatLon): String? {
        val lat = e5(here.lat)
        val lon = e5(here.lon)
        var best: Pair<String, Double>? = null
        for (reach in listOf(1000, 3000, 10_000, 40_000)) {
            best = null
            val near = sectors(
                "min_lat <= ? AND max_lat >= ? AND min_lon <= ? AND max_lon >= ?",
                listOf(lat + reach, lat - reach, lon + reach * 2, lon - reach * 2),
            )
            for (s in near) for (u in units(s.lat, s.lon, s.blob)) {
                val m = metres(here, u.at.lat, u.at.lon)
                if (best == null || m < best.second) best = shown(s.name, u.letters) to m
            }
            if (best != null && best.second <= reach * 1.1) break // nothing outside the box can be nearer
        }
        return best?.first
    }

    // ---- text ----

    private fun match(
        here: LatLon, name: List<String>, town: List<String>, limit: Int, kinds: List<Int> = emptyList(), order: String? = null,
    ): List<Row> {
        fun terms(words: List<String>) = words.joinToString(" ") { "\"$it\"*" }
        var where = "item_fts MATCH ?"
        val args = arrayListOf<Any>(terms(name))
        if (town.isNotEmpty()) {
            where += " AND i.context_id IN (SELECT rowid FROM context_fts WHERE context_fts MATCH ?)"
            args.add(terms(town))
        }
        if (kinds.isNotEmpty()) where += " AND i.kind IN (${kinds.joinToString(",")})"
        args.add(limit)
        return items(
            "SELECT $COLUMNS FROM item_fts f JOIN item i ON i.id=f.rowid $JOINS WHERE $where ORDER BY ${order ?: distance(here)} LIMIT ?",
            args,
        )
    }

    private class Found(val rows: List<Row>, val name: List<String>, val town: List<String>)

    /** Nearest first; without a town, also tries reading "high street honiton" as name then town and the reverse. */
    private fun find(here: LatLon, name: List<String>, town: List<String>, limit: Int, kinds: List<Int> = emptyList()): Found {
        val rows = ArrayList(match(here, name, town, limit, kinds))
        var used = name to town
        if (town.isEmpty()) {
            val have = rows.mapTo(HashSet()) { it.id }
            val splits = (name.size - 1 downTo 1).map { name.take(it) to name.drop(it) } +
                (1 until name.size).map { name.drop(it) to name.take(it) }
            for ((first, rest) in splits) {
                if (rows.size >= limit) break
                val more = match(here, first, rest, limit, kinds).filter { it.id !in have }
                if (more.isNotEmpty() && have.isEmpty()) used = first to rest
                rows.addAll(more.take(limit - rows.size))
                more.mapTo(have) { it.id }
            }
        }
        return Found(rows, used.first, used.second)
    }

    private fun words(text: String) = SearchText.fold(text).split(' ').filter { it.isNotEmpty() }

    private fun text(text: String, here: LatLon, limit: Int): List<SearchResult> {
        var name = words(text.substringBefore(','))
        var town = words(text.substringAfter(',', ""))
        if (name.isEmpty()) {
            name = town
            town = emptyList()
        }
        if (name.isEmpty()) return emptyList()
        val found = find(here, name, town, limit)
        val wanted = found.name.joinToString(" ")
        val best = match(here, found.name, found.town, 200, listOf(PLACE, ROAD, FEATURE), "i.rank, ${distance(here)}")
        fun promoted(r: Row): Boolean = when {
            r.kind == ROAD || (r.kind == FEATURE && wanted in r.folded) -> wanted in r.folded
            r.rank <= 3 && r.folded.any { it.startsWith(wanted) } -> true
            else -> r.rank <= 5 && wanted in r.folded
        }
        val first = ArrayList(best.filter { promoted(it) }.take(5))
        if (found.town.isNotEmpty()) first.addAll(found.rows.filter { it.kind == STREET })
        val seen = first.mapTo(HashSet()) { it.id }
        return (first + found.rows.filter { it.id !in seen }).take(limit).map { result(here, it, found.name + found.town) }
    }

    // ---- addresses ----

    internal class Address(var number: String?, var street: String, var town: List<String>, val postcode: String?)

    private fun numbers(streetId: Long): Map<String, P> =
        rows("SELECT numbers FROM address WHERE street_id=?", listOf(streetId)) { it.getText(0) }.firstOrNull()
            ?.split('|')?.associate { e -> e.split(',').let { it[0] to P(it[1].toInt(), it[2].toInt()) } }.orEmpty()

    private fun numberPosition(r: Row, key: String): P? {
        val known = numbers(r.id)
        val offset = known[key] ?: key.takeIf { k -> k.all { it in '0'..'9' } }?.toIntOrNull()?.let { n ->
            known.entries.firstOrNull { (entry, _) -> // inside a mapped range such as 12-16
                val low = entry.substringBefore('-', "").toIntOrNull()
                val high = entry.substringAfter('-', "").toIntOrNull()
                low != null && high != null && n in low..high
            }?.value
        }
        return offset?.let { P(r.lat + it.lat, r.lon + it.lon) }
    }

    private fun streets(here: LatLon, street: String, town: List<String>): List<Row> {
        val words = words(street)
        if (words.isEmpty()) return emptyList()
        val found = find(here, words, words(town.joinToString(" ")), 300, listOf(STREET))
        val wanted = found.name.joinToString(" ")
        val place = found.town.joinToString(" ")
        // Exact name first, then "in the town" before "near the town".
        return found.rows.sortedWith(
            compareBy<Row>({ wanted !in it.folded }).thenBy {
                place.isNotEmpty() && !SearchText.fold((it.context ?: "").substringBefore(',')).startsWith(place)
            },
        )
    }

    /** Results for something that looks like an address, else nothing. */
    private fun address(text: String, here: LatLon, limit: Int): List<SearchResult> {
        val a = parseAddress(text)
        val postcodeAt = a.postcode?.let { postcodePosition(it) }
        if (a.number == null && postcodeAt == null && ',' !in text) return emptyList()
        var house: String? = null
        var street = a.street
        var streets = if (street.isNotEmpty()) streets(here, street, a.town) else emptyList()
        if (a.number == null && a.town.isNotEmpty()) { // "Rose Cottage, Mill Lane[, town]"
            val second = streets(here, a.town[0], a.town.drop(1))
            val key = SearchText.fold(street)
            val known = second.filter { key in numbers(it.id) }
            val likeAStreet = words(a.town[0]).lastOrNull() in STREET_WORDS
            if (known.isNotEmpty() || (streets.isEmpty() && second.isNotEmpty() && likeAStreet)) {
                house = street
                street = a.town[0]
                streets = known.ifEmpty { second }
            }
        }
        val number = a.number
        if (number == null && house.isNullOrEmpty() && postcodeAt == null) return emptyList()
        val wanted = number ?: house?.takeIf { it.isNotEmpty() }?.let { SearchText.fold(it) }
        val missing = if (number != null) "number $number not known" else house?.takeIf { it.isNotEmpty() }?.let { "house name '$it' not known" }

        if (postcodeAt != null) { // the postcode says where; the street gives the label
            val there = LatLon(postcodeAt.lat / 1e5, postcodeAt.lon / 1e5)
            val row = streets.map { it to metres(there, it.lat, it.lon) }.filter { it.second < 3000 }.minByOrNull { it.second }?.first
            val shown = a.postcode.dropLast(3) + " " + a.postcode.takeLast(3)
            val context = row?.let { listOfNotNull(it.context, shown).joinToString(", ") }
            val exact = if (row != null && wanted != null) numberPosition(row, wanted) else null
            if (exact != null && metres(there, exact.lat, exact.lon) < 500) {
                return listOf(point(here, STREET, "Address", "${title(wanted!!)} ${row!!.name}", exact, context))
            }
            val note = if (row != null) missing else if (street.isNotEmpty()) "street not matched" else missing
            return listOf(
                point(here, if (row != null) STREET else 0, if (row != null) "Street" else "Postcode", row?.name ?: shown, postcodeAt, context, note),
            )
        }

        val found = ArrayList<SearchResult>()
        val others = ArrayList<SearchResult>()
        for (r in streets) {
            val at = wanted?.let { numberPosition(r, it) }
            if (at != null) {
                val label = if (number != null) "$number ${r.name}" else "${title(house!!)}, ${r.name}"
                found.add(point(here, STREET, "Address", label, at, r.context))
            } else {
                others.add(result(here, r, words(street), missing))
            }
        }
        return (found + others).take(limit)
    }

    // ---- categories ----

    private fun categories(text: String): List<Long> {
        val word = SearchText.fold(text)
        if (word.length < 3) return emptyList()
        return rows("SELECT DISTINCT category_id FROM category_word WHERE word >= ? AND word < ?", listOf(word, word + LAST)) { it.getLong(0) }
    }

    /** The nearest places of a kind, by the key of its category. */
    fun nearest(kind: String, here: LatLon): List<SearchResult> =
        rows("SELECT id FROM category WHERE key=?", listOf(kind)) { it.getLong(0) }.flatMap { nearby(it, here, 300) }

    /** Names of places of these [kinds] (keys of categories) within [metres], nearest first. */
    fun namedNear(here: LatLon, metres: Double, kinds: List<String>): List<String> = kinds.flatMap { key ->
        rows("SELECT id FROM category WHERE key=?", listOf(key)) { it.getLong(0) }.flatMap { nearby(it, here, 300) }.filter { it.metres < metres && it.name != it.type }.map { it.name }
    }.distinct()

    /** Towns and villages within [metres], the larger ones first. */
    fun townsNear(here: LatLon, metres: Double, limit: Int): List<String> {
        val lat = metres / 111_200 * 100_000
        val lon = lat / cos(Math.toRadians(here.lat))
        return rows(
            "SELECT i.name FROM item i WHERE i.id <= (SELECT max(item_id) FROM place_cell) AND i.kind = $PLACE AND i.rank <= 5 AND i.name IS NOT NULL " +
                "AND i.lat BETWEEN ? AND ? AND i.lon BETWEEN ? AND ? ORDER BY i.rank, ${distance(here)} LIMIT ?",
            listOf(e5(here.lat) - lat.toInt(), e5(here.lat) + lat.toInt(), e5(here.lon) - lon.toInt(), e5(here.lon) + lon.toInt(), limit),
        ) { it.getText(0) }.distinct()
    }

    private fun nearby(category: Long, here: LatLon, limit: Int): List<SearchResult> {
        val count = rows("SELECT item_count FROM category WHERE id=?", listOf(category)) { it.getLong(0) }.first()
        val base = "SELECT $COLUMNS FROM category_item ci JOIN item i ON i.id=ci.item_id $JOINS WHERE ci.category_id=?"
        val order = "ORDER BY ${distance(here)} LIMIT ?"
        var found = emptyList<Row>()
        if (count <= ALL_ROWS_LIMIT) {
            found = items("$base $order", listOf(category, limit))
        } else {
            for (radius in listOf(3, 8, 20, 60, 200, 1000)) {
                found = items("$base AND (${cells("ci.cell", here, radius)}) $order", listOf(category, limit))
                // A full page whose farthest entry is inside the searched box is final.
                if (found.size == limit && metres(here, found.last().lat, found.last().lon) < radius * 900) break
            }
        }
        return found.map { result(here, it, emptyList()) }
    }

    /** Grid rows as cell ranges. Rows far outside the grid can't match, so they are left out. */
    private fun cells(column: String, here: LatLon, radius: Int): String {
        val row = Math.floorDiv(e5(here.lat), CELL_LAT)
        val col = Math.floorDiv(e5(here.lon) + LON_OFFSET, CELL_LON)
        return (row - radius..row + radius).joinToString(" OR ") { r ->
            "$column BETWEEN ${r.toLong() * ROW + col - radius} AND ${r.toLong() * ROW + col + radius}"
        }
    }

    // ---- the search box ----

    private fun once(text: String, here: LatLon, limit: Int): List<SearchResult> {
        address(text, here, limit).let { if (it.isNotEmpty()) return it }
        val codes = postcodes(text, here, limit)
        var found = text(text, here, limit)
        val categories = categories(text)
        if (categories.isNotEmpty()) {
            val seen = found.mapTo(HashSet()) { it.id }
            val all = ArrayList(found)
            for (c in categories.take(3)) nearby(c, here, limit).filterTo(all) { seen.add(it.id) }
            found = all.sortedBy { Math.rint(it.metres) }
        }
        // A full postcode beats everything; a road number beats a partial postcode.
        val road = found.any { it.kind == ROAD && SearchText.fold(it.name) == SearchText.fold(text) }
        return (if (road) found + codes else codes + found).take(limit)
    }

    /** What the search box shows. Spelling is only corrected when nothing at all is found. */
    fun search(text: String, here: LatLon, limit: Int = 30): List<SearchResult> {
        once(text, here, limit).let { if (it.isNotEmpty()) return it }
        val corrected = correct(text) ?: return emptyList()
        return once(corrected, here, limit).map { it.copy(corrected = corrected) }
    }

    // ---- "Taunton coffee" (not in the reference: search() is left as it is there) ----

    /**
     * [search], and a kind of place near a town or postcode as well: "tonbridge coffee", "coffee in tonbridge",
     * "parking near TN9". What is itself called that ("Newport Pagnell Services") stays first.
     */
    fun searchBox(text: String, here: LatLon, limit: Int = 30): List<SearchResult> {
        val found = asTyped(text, here, limit)
        // "Cafe Nero" is one place in London, "Caffè Nero" one round the corner. A town or street of just that
        // name stays; so does a shop that is near anyway.
        val first = found.firstOrNull()
        if (first != null && first.corrected == null && (first.kind != POI || first.near != null || found.minOf { it.metres } < CLOSE_BY_M)) return found
        val nearest = found.filter { it.corrected == null }.minOfOrNull { it.metres } ?: Double.MAX_VALUE
        val seen = found.mapNotNullTo(HashSet()) { it.id }
        val alike = soundingAlike(text).flatMap { other -> once(other, here, limit).map { it.copy(corrected = other) } }
            .filter { it.kind == POI && it.metres < nearest / 2 && (it.id == null || it.id !in seen && seen.add(it.id)) }.sortedBy { it.metres }
        return (alike + found).take(limit + 5)
    }

    /** The same text with words that sound the same and are in many more names: "caffe nero" for "cafe nero". */
    private fun soundingAlike(text: String): List<String> {
        val words = words(text)
        if (words.size > 6) return emptyList()
        return words.flatMapIndexed { i, w -> alike(w).map { (words.take(i) + it + words.drop(i + 1)).joinToString(" ") } }.take(4)
    }

    private val alikeKnown = HashMap<String, List<String>>()
    private fun alike(word: String): List<String> = if (word.length < 4 || word.any { it.isDigit() }) emptyList() else alikeKnown.getOrPut(word) {
        val sound = SearchText.soundsLike(word)
        val most = if (word.length >= 7) 1 else 0
        // With the same first two letters: that is few enough to look through while somebody types.
        rows("SELECT term, doc FROM item_vocab WHERE term >= ? AND term < ? AND doc >= ?", listOf(word.take(2), word.take(2) + LAST, MANY_NAMES)) { it.getText(0) to it.getLong(1) }
            .filter { it.first != word && SearchText.editDistance(sound, SearchText.soundsLike(it.first), most) <= most }.sortedByDescending { it.second }.take(2).map { it.first }
    }

    private fun asTyped(text: String, here: LatLon, limit: Int): List<SearchResult> {
        val usual = search(text, here, limit)
        var near = kindNear(text, here, limit)
        if (near.isEmpty() && (usual.isEmpty() || usual[0].corrected != null)) {
            near = correct(text)?.let { better -> kindNear(better, here, limit).map { it.copy(corrected = better) } }.orEmpty()
        }
        if (near.isEmpty()) return usual
        val typed = SearchText.fold(text)
        val (named, others) = usual.partition { SearchText.fold(it.title).startsWith(typed) }
        val seen = HashSet<Long>()
        return (named + near + others).filter { it.id == null || seen.add(it.id) }.take(limit + named.size)
    }

    private fun kindNear(text: String, here: LatLon, limit: Int): List<SearchResult> {
        val words = words(text)
        // The longest kind first: "car park" before "park". The last word may still be being typed.
        for (n in minOf(3, words.size - 1) downTo 1) {
            val ways = listOf(
                categories(words.takeLast(n).joinToString(" ")) to words.dropLast(n),
                exactCategories(words.take(n).joinToString(" ")) to words.drop(n),
            )
            for ((kinds, rest) in ways) {
                if (kinds.isEmpty()) continue
                val place = middle(rest.dropWhile { it in LINKS }.dropLastWhile { it in LINKS }, here) ?: continue
                val seen = HashSet<Long?>()
                return kinds.take(3).flatMap { nearby(it, place.at, limit) }.filter { it.metres < NEAR_M && seen.add(it.id) }
                    .sortedBy { it.metres }.take(limit)
                    .map { it.copy(metres = metres(here, e5(it.at.lat), e5(it.at.lon)), near = SearchResult.Near(place.name, it.metres)) }
            }
        }
        return emptyList()
    }

    /** "Coldharbour green lane": where green lanes are wanted. [place] is null for "green lanes" alone, which means here. */
    class LaneSearch(val at: LatLon, val place: String?, val corrected: String?)

    /** Null: [text] doesn't ask for green lanes. The last word may still be being typed. The lanes themselves are in other data. */
    fun lanesWanted(text: String, here: LatLon): LaneSearch? {
        val words = words(text)
        for (n in minOf(2, words.size) downTo 1) {
            val last = words.takeLast(n).joinToString(" ")
            val rest = when {
                LANE_WORDS.any { it == last || last.length >= LANE_LETTERS && it.startsWith(last) } -> words.dropLast(n)
                words.take(n).joinToString(" ") in LANE_WORDS -> words.drop(n)
                else -> continue
            }.dropWhile { it in LINKS }.dropLastWhile { it in LINKS || it == "me" }
            if (rest.isEmpty()) return LaneSearch(here, null, null)
            middle(rest, here)?.let { return LaneSearch(it.at, it.name, null) }
            val better = correct(rest.joinToString(" ")) ?: return null
            return middle(words(better), here)?.let { LaneSearch(it.at, it.name, "$better green lane") }
        }
        return null
    }

    /** What was [found] otherwise, with the [lanes] and the roads called Green Lane near that place: the nearest to it first, and the rest after them. */
    fun withLanes(found: List<SearchResult>, lanes: List<SearchResult>, wanted: LaneSearch, here: LatLon): List<SearchResult> {
        val roads = match(wanted.at, listOf("green", "lane"), emptyList(), 10, listOf(STREET)).map { result(here, it, emptyList()) }
        val (near, far) = (found.filter { it.corrected == null } + roads).distinctBy { it.id ?: it }.partition { Flat.metres(wanted.at, it.at) < NEAR_M }
        return (near.map { it.copy(near = wanted.place?.let { p -> SearchResult.Near(p, Flat.metres(wanted.at, it.at)) }) } + lanes)
            .map { it.copy(corrected = wanted.corrected) }.sortedBy { Flat.metres(wanted.at, it.at) } + far
    }

    private fun exactCategories(word: String): List<Long> =
        rows("SELECT DISTINCT category_id FROM category_word WHERE word = ?", listOf(word)) { it.getLong(0) }

    /** The middle of a town, village, suburb or postcode of exactly this name, perhaps with its county: "ashford surrey". */
    private fun middle(words: List<String>, here: LatLon): SearchResult? {
        if (words.isEmpty()) return null
        postcodes(words.joinToString(" "), here, 1).firstOrNull()?.let { return it }
        for (n in words.size downTo 1) {
            val name = words.take(n)
            val wanted = name.joinToString(" ")
            val place = match(here, name, words.drop(n), 200, listOf(PLACE), "i.rank, ${distance(here)}")
                .firstOrNull { it.rank <= 5 && wanted in it.folded } ?: continue
            // There is a hamlet called Shell, but "shell fuel" doesn't mean that one.
            if (place.rank > 2 && match(here, name, emptyList(), BRAND, listOf(POI)).count { wanted in it.folded } >= BRAND) return null
            return result(here, place, name)
        }
        return null
    }

    // ---- spelling ----

    private fun known(word: String): Boolean =
        listOf("category_word" to "word", "item_vocab" to "term", "context_vocab" to "term").any { (table, column) ->
            rows("SELECT 1 FROM $table WHERE $column >= ? AND $column < ? LIMIT 1", listOf(word, word + LAST)) { true }.isNotEmpty()
        }

    private fun correct(text: String): String? {
        var changed = false
        val out = text.split(',').map { part ->
            words(part).joinToString(" ") { word ->
                val better = if (word.length >= 4 && !word.all { it.isDigit() } && !known(word)) closest(word) else null
                if (better != null) changed = true
                better ?: word
            }
        }
        return if (changed) out.joinToString(", ") else null
    }

    /** Nearest spelling with the same first letter: category words, then common names. */
    private fun closest(word: String): String? {
        val limit = if (word.length <= 6) 1 else 2
        val lower = word.take(1)
        val upper = (word[0] + 1).toString()
        val candidates = rows("SELECT word FROM category_word WHERE word >= ? AND word < ?", listOf(lower, upper)) {
            it.getText(0) to 1_000_000_000L
        } + rows(
            "SELECT term, doc FROM item_vocab WHERE term >= ? AND term < ? AND length(term) BETWEEN ? AND ?",
            listOf(lower, upper, word.length - 2, word.length + 2),
        ) { it.getText(0) to it.getLong(1) }
        val sound = SearchText.soundsLike(word)
        var best: String? = null
        var bestDistance = limit + 1
        var bestCount = 0L
        for ((candidate, count) in candidates) {
            if (kotlin.math.abs(candidate.length - word.length) > 2) continue
            val d = minOf(
                SearchText.editDistance(word, candidate, limit),
                SearchText.editDistance(sound, SearchText.soundsLike(candidate), limit),
            )
            if (d <= limit && (d < bestDistance || (d == bestDistance && count > bestCount))) {
                best = candidate
                bestDistance = d
                bestCount = count
            }
        }
        return best
    }

    // ---- describe a point ----

    fun describe(here: LatLon): Described {
        val street = streetsNear(here, listOf(1, 3, 8, 20)).minByOrNull { it.second }
        var town: String? = null
        for (radius in listOf(1, 3, 8, 30)) {
            // Towns reach further than hamlets, so the distance is weighed by prominence.
            town = rows(
                "SELECT i.name FROM place_cell pc JOIN item i ON i.id=pc.item_id WHERE (${cells("pc.cell", here, radius)}) " +
                    "AND i.rank <= 5 ORDER BY ${distance(here)} * i.rank LIMIT 1",
            ) { it.getText(0) }.firstOrNull()
            if (town != null) break
        }
        val name = street?.let { s -> rows("SELECT name FROM item WHERE id=?", listOf(s.first)) { it.getText(0) }.firstOrNull() }
        return Described(name, street?.second, town, nearestPostcode(here))
    }

    /** (street, metres, point) from the first box that holds any. */
    private fun streetsNear(here: LatLon, radii: List<Int>): List<Triple<Long, Double, LatLon>> {
        for (radius in radii) {
            val out = ArrayList<Triple<Long, Double, LatLon>>()
            rows("SELECT cell, item_id, points FROM street_point WHERE ${cells("cell", here, radius)}") {
                Triple(it.getLong(0), it.getLong(1), it.getBlob(2))
            }.forEach { (cell, item, blob) ->
                val lat = (cell / ROW * CELL_LAT).toInt()
                val lon = (cell % ROW * CELL_LON - LON_OFFSET).toInt()
                val b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
                while (b.remaining() >= 4) {
                    val a = lat + (b.getShort().toInt() and 0xffff)
                    val o = lon + (b.getShort().toInt() and 0xffff)
                    out.add(Triple(item, metres(here, a, o), LatLon(a / 1e5, o / 1e5)))
                }
            }
            if (out.isNotEmpty()) return out
        }
        return emptyList()
    }

    /** Points on named streets within [radiusM], nearest first, spread out: candidates for "close as possible". */
    fun streetPoints(here: LatLon, radiusM: Double, limit: Int = 24): List<Place> {
        val reach = (radiusM / 900).toInt() + 1
        val near = streetsNear(here, listOf(reach)).filter { it.second <= radiusM }.sortedBy { it.second }
        val chosen = ArrayList<Triple<Long, Double, LatLon>>()
        val perStreet = HashMap<Long, Int>()
        val gap = radiusM / 12
        for (p in near) {
            if (chosen.size >= limit) break
            if ((perStreet[p.first] ?: 0) >= 3 || chosen.any { Flat.metres(it.third, p.third) < gap }) continue
            perStreet.merge(p.first, 1, Int::plus)
            chosen.add(p)
        }
        return chosen.map { c ->
            Place(rows("SELECT name FROM item WHERE id=?", listOf(c.first)) { if (it.isNull(0)) "" else it.getText(0) }.firstOrNull().orEmpty(), c.third)
        }
    }

    companion object {
        const val PLACE = 1
        const val STREET = 2
        const val ROAD = 3
        const val POI = 4
        const val FEATURE = 5
        /** A green lane: not in this data, see [lanesWanted]. */
        const val LANE = 6
        private val LANE_WORDS = setOf("green lane", "green lanes", "greenlane", "greenlanes", "byway", "byways", "trails")
        /** "green l" is enough to know. */
        private const val LANE_LETTERS = 7
        /** Farther than this from the middle of a town isn't near it. */
        const val NEAR_M = 16_000.0
        /** What is found this near needs no other spelling tried. */
        private const val CLOSE_BY_M = 5_000.0
        /** A word in so many names is a common one. */
        private const val MANY_NAMES = 20
        /** So many of one name are a chain. */
        private const val BRAND = 20
        private val LINKS = setOf("in", "near", "nearest", "at", "by", "around", "close", "to", "the")
        private const val STEP = 4
        private const val CELL_LAT = 1000
        private const val CELL_LON = 1500
        private const val LON_OFFSET = 1_000_000
        private const val ROW = 10_000
        private const val ALL_ROWS_LIMIT = 30_000
        private const val LAST = "\uDBFF\uDFFF"
        private const val COLUMNS = "i.id, i.kind, t.label, i.name, i.alt_name, c.text, i.lat, i.lon, i.rank"
        private const val JOINS = "JOIN type t ON t.id=i.type_id LEFT JOIN context c ON c.id=i.context_id"
        private val SPACES = Regex("\\s+")
        private val POSTCODE = Regex("^([A-Z]{1,2}[0-9][A-Z0-9]?)(?:( +)?([0-9][A-Z]{0,2}))?$")
        private val END_POSTCODE = Regex("(?:^|[ ,])([A-Z]{1,2}[0-9][A-Z0-9]?) *([0-9][A-Z]{2})\\s*$", RegexOption.IGNORE_CASE)
        private val FLAT = Regex("^(?:flat|apartment|apt|unit|suite|room)\\.?\\s*[0-9a-z]{1,4}\\b", RegexOption.IGNORE_CASE)
        private val HOUSE_NUMBER = Regex("^([0-9]{1,5}[a-z]?(?: ?- ?[0-9]{1,5}[a-z]?)?)(?![0-9a-z])\\s*(.*)$", RegexOption.IGNORE_CASE)
        private val STREET_WORDS = setOf(
            "road", "rd", "street", "st", "lane", "close", "avenue", "way", "drive", "court", "place", "terrace", "crescent",
            "gardens", "hill", "row", "walk", "square", "grove", "rise", "view", "mews", "park", "heol", "ffordd", "stryd", "lon", "maes",
        )

        private fun title(s: String) = s.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

        internal fun parseAddress(text: String): Address {
            val parts = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            var postcode: String? = null
            var number: String? = null
            if (parts.isNotEmpty()) END_POSTCODE.find(parts.last())?.let { m ->
                postcode = (m.groupValues[1] + m.groupValues[2]).uppercase(java.util.Locale.ROOT)
                parts[parts.size - 1] = parts.last().take(m.range.first).trim(' ', ',')
                parts.removeAll { it.isEmpty() }
            }
            while (parts.isNotEmpty() && FLAT.containsMatchIn(parts[0])) { // the flat doesn't move the destination
                parts[0] = FLAT.replaceFirst(parts[0], "").trim()
                if (parts[0].isEmpty()) parts.removeAt(0)
            }
            if (parts.isNotEmpty()) HOUSE_NUMBER.find(parts[0])?.let { m ->
                number = m.groupValues[1].lowercase(java.util.Locale.ROOT).filter { !it.isWhitespace() }
                parts[0] = m.groupValues[2].trim()
                if (parts[0].isEmpty()) parts.removeAt(0)
            }
            return Address(number, parts.firstOrNull().orEmpty(), parts.drop(1), postcode)
        }
    }
}
