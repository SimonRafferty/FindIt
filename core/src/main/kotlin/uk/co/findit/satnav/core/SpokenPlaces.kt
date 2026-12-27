package uk.co.findit.satnav.core

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln

/** How far the caller may trust the first place in the list. It must read the place back and get a yes in every case. */
enum class Sureness {
    /** One good match, and nothing else near it. The house number may still be unknown: see [SpokenPlace.gap]. */
    CLEAR,
    /** The first two are both likely: ask which. */
    CLOSE,
    /** Something was found but it may well be wrong, or part of what was said is missing from it. */
    UNSURE,
    /** Nothing worth offering. */
    NOTHING,
}

/** What was said but isn't in the place offered. Must be told to the driver. */
enum class SpokenGap { NONE, STREET_NOT_FOUND, NUMBER_NOT_KNOWN, TOWN_NOT_SAID }

data class SpokenPlace(
    /** The street or place in search.sqlite; null for a postcode. */
    val id: Long?,
    val kind: Int,
    /** E.g. "44 High Street", "Poynings". Without the house number if that isn't known. */
    val name: String,
    /** E.g. "Totnes, Devon". */
    val context: String?,
    val at: LatLon,
    val gap: SpokenGap,
    /** The part of what was heard that [gap] is about: "falcon road", "44". */
    val missing: String?,
    /** 0..1. The chances of all the places offered add up to less than 1: the rest is "none of these". */
    val confidence: Double,
    val metres: Double,
)

class SpokenMatch(val sureness: Sureness, val places: List<SpokenPlace>)

/**
 * Finds the places a driver may have said, by sound, in the existing search.sqlite (nothing in it
 * changes). Uses one index held in memory, of every settlement by sound: built by [prepare] on
 * first use. Streets are only ever compared inside the likely towns, and are read when needed.
 *
 * Everything is weighed in one currency, "sound cost": 100 = one clearly wrong consonant. Being far
 * away or tiny costs a little too, but at most about as much as one wrong sound, so a clear far match
 * beats a poor near one. Blocks: keep it off the UI thread. One instance must be used by one thread at a time.
 */
class SpokenPlaces(private val db: SQLiteConnection, private val keepGoing: () -> Unit = {}) {
    // Settlements, by position in these arrays.
    private var ids = IntArray(0)
    private var lats = IntArray(0)
    private var lons = IntArray(0)
    private var ranks = ByteArray(0)
    private var contexts = IntArray(0)
    private lateinit var places: SpokenSound.Index
    private var prepared = false

    /** Memory the index holds, for reporting. */
    val indexBytes: Int get() = places.bytes + ids.size * 17

    val categoryWords: Map<String, String> by lazy {
        rows("SELECT w.word, c.key FROM category_word w JOIN category c ON c.id=w.category_id") { it.getText(0) to it.getText(1) }.toMap()
    }

    /** How each kind of place is called: "Car park". */
    val categoryTitles: Map<String, String> by lazy { rows("SELECT key, label FROM category") { it.getText(0) to it.getText(1).substringBefore(" / ") }.toMap() }

    private fun <T> rows(sql: String, args: List<Any> = emptyList(), read: (SQLiteStatement) -> T): List<T> {
        keepGoing()
        return db.prepare(sql).use { s ->
            args.forEachIndexed { i, a -> if (a is String) s.bindText(i + 1, a) else s.bindLong(i + 1, (a as Number).toLong()) }
            val out = ArrayList<T>()
            while (s.step()) out.add(read(s))
            out
        }
    }

    /** Builds the index of settlements. Takes a moment the first time; call it when voice input is switched on. */
    fun prepare() {
        if (prepared) return
        class Place(val id: Int, val lat: Int, val lon: Int, val rank: Int, val context: Int, val names: List<String>)
        // Settlements have the lowest ids, so this reads the start of the table and not all of it.
        val all = rows(
            "SELECT id, name, alt_name, lat, lon, rank, context_id FROM item " +
                "WHERE id <= (SELECT max(item_id) FROM place_cell) AND kind = 1 AND name IS NOT NULL",
        ) { s ->
            val other = if (s.isNull(2)) emptyList() else s.getText(2).split(" / ")
            Place(s.getInt(0), s.getInt(3), s.getInt(4), s.getInt(5), if (s.isNull(6)) 0 else s.getInt(6), listOf(s.getText(1)) + other)
        }
        ids = IntArray(all.size) { all[it].id }
        lats = IntArray(all.size) { all[it].lat }
        lons = IntArray(all.size) { all[it].lon }
        ranks = ByteArray(all.size) { all[it].rank.toByte() }
        contexts = IntArray(all.size) { all[it].context }
        val entries = ArrayList<Pair<String, Int>>(all.size * 5 / 4)
        all.forEachIndexed { i, p -> p.names.flatMap { sounds(words(it), true) }.distinct().forEach { entries.add(it to i) } }
        places = SpokenSound.Index(entries)
        prepared = true
    }

    /**
     * The places meant by [command], best first. [route]: points along the present route, if there
     * is one; a place near any of them counts as near.
     */
    fun match(command: SpokenCommand, here: LatLon, route: List<LatLon> = emptyList(), limit: Int = 4): SpokenMatch {
        prepare()
        postcode(command, here)?.let { return it }
        if (command.readings.isEmpty()) return SpokenMatch(Sureness.NOTHING, emptyList())
        return Search(here, route).run(command.readings, limit)
    }

    /** Only the towns and villages it may be: for the answer to "which town?". */
    fun towns(readings: List<SpokenReading>, here: LatLon, route: List<LatLon> = emptyList(), limit: Int = 4): SpokenMatch {
        prepare()
        return Search(here, route).towns(readings, limit)
    }

    /** Is there a town or village spelt just so? */
    fun isTown(words: List<String>): Boolean {
        prepare()
        val name = words.joinToString("")
        var found = false
        places.search(SpokenSound.encode(SpokenSound.of(words)), 7) { place, _ ->
            if (!found && ranks[place] <= 6) found = rows("SELECT name FROM item WHERE id=?", listOf(ids[place])) { it.getText(0) }.any { SearchText.fold(it).replace(" ", "") == name }
        }
        return found
    }

    /** The streets of a town found before. */
    fun streetNames(town: SpokenPlace): List<String> {
        prepare()
        val place = ids.indexOf(town.id?.toInt() ?: return emptyList())
        return if (place < 0) emptyList() else streets(place).filter { it.kind == SearchDatabase.STREET }.map { it.name }.distinct()
    }

    // ---- names to sounds ----

    private fun words(name: String) = SearchText.fold(name).split(' ').filter { it.isNotEmpty() }

    /** Every way a name may be said: as written, as in [SaidDifferently], and shortened ("Newcastle" upon Tyne). */
    private fun sounds(name: List<String>, town: Boolean): List<String> {
        val ways = arrayListOf(name)
        if (town && name.size >= 3) {
            val cut = name.indexOfFirst { it in LINKS }
            if (cut > 0) ways.add(name.take(cut))
        }
        if (name.size > 1 && name[0] == "the") ways.add(name.drop(1))
        return (ways + ways.flatMap { SaidDifferently.of(it) }).map { SpokenSound.of(it) }.filter { it.isNotEmpty() }.distinct()
    }

    // ---- postcodes ----

    private fun postcode(command: SpokenCommand, here: LatLon): SpokenMatch? {
        if (command.postcodes.isEmpty()) return null
        val search = SearchDatabase(db, keepGoing)
        fun find(code: String) = search.postcodes(code, here, 2).firstOrNull { it.name.filter { c -> c != ' ' } == code }
        fun offer(r: SearchResult, gap: SpokenGap, missing: String?, confidence: Double) =
            SpokenPlace(r.id, r.kind, r.name, r.context, r.at, gap, missing, confidence, r.metres)

        val exact = command.postcodes.mapNotNull { find(it) }.distinctBy { it.name }
        // "44 High Street BN44 3YE": the ordinary address search already does this, with its own notes.
        val before = command.readings.firstOrNull { it.words.size > 1 || it.number != null }
        if (exact.size == 1 && before != null) {
            val r = search.search("${before.text}, ${exact[0].name}", here, 1).firstOrNull()
            if (r != null) {
                val note = r.note
                val gap = if (note == null) SpokenGap.NONE else if (note.startsWith("number")) SpokenGap.NUMBER_NOT_KNOWN else SpokenGap.STREET_NOT_FOUND
                val missing = if (gap == SpokenGap.NUMBER_NOT_KNOWN) before.number else before.text.takeIf { note != null }
                return SpokenMatch(if (note == null) Sureness.CLEAR else Sureness.UNSURE, listOf(offer(r, gap, missing, .9)))
            }
        }
        if (exact.isNotEmpty()) {
            return SpokenMatch(
                if (exact.size == 1) Sureness.CLEAR else Sureness.CLOSE,
                exact.take(4).map { offer(it, SpokenGap.NONE, null, .9 / exact.size) },
            )
        }
        // No such postcode: try one letter or digit that sounds like another. Never certain.
        val near = command.postcodes.flatMap { code ->
            code.indices.flatMap { i ->
                CONFUSED.filter { code[i] in it }.flatMap { set -> set.filter { it != code[i] }.map { code.replaceRange(i, i + 1, "$it") } }
            }
        }.distinct().mapNotNull { find(it) }.sortedBy { it.metres }.take(4)
        return SpokenMatch(if (near.isEmpty()) Sureness.NOTHING else Sureness.UNSURE, near.map { offer(it, SpokenGap.NONE, null, .5 / near.size) })
    }

    // ---- places and streets ----

    /** A street, or a smaller place, in or near a town. */
    private class Street(val id: Long, val kind: Int, val name: String, val context: String?, val lat: Int, val lon: Int, val words: List<String>, val sounds: List<ByteArray>)

    /** Streets of the towns asked about lately, so that a second try is quick. */
    private val streetsOf = object : LinkedHashMap<Int, List<Street>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<Street>>) = size > 24
    }

    /** The same names turn up in town after town. */
    private val streetSounds = object : LinkedHashMap<List<String>, List<ByteArray>>(1024, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<String>, List<ByteArray>>) = size > 20_000
    }

    private class Candidate(
        val key: Long, val cost: Double, val kind: Int, val name: String, val context: String?,
        val lat: Int, val lon: Int, val gap: SpokenGap, val missing: String?, val number: String?,
        /** The street is a poor match, only near the town that was said, or in another town that sounds like it: never certain. */
        val doubtful: Boolean = false,
    )

    /** [sound] is the part of [cost] that comes from the name, not from where or what the place is. */
    private class Town(val place: Int, val cost: Double, val sound: Double)

    private inner class Search(val here: LatLon, route: List<LatLon>) {
        private val hereLat = e5(here.lat)
        private val hereLon = e5(here.lon)
        // Every few points is plenty: "near" is a matter of kilometres.
        private val along = route.filterIndexed { i, _ -> i % maxOf(1, route.size / 60) == 0 }.map { e5(it.lat) to e5(it.lon) }
        private val best = HashMap<Long, Candidate>()
        private val heardTowns = HashMap<List<String>, List<Town>>()
        private val heardSounds = HashMap<String, Map<Int, Int>>()
        private val names = HashMap<Int, Pair<String, String?>>()

        fun run(readings: List<SpokenReading>, limit: Int): SpokenMatch {
            for (r in readings) {
                val late = LATER_ALTERNATIVE * minOf(r.alternative, 3)
                asTown(r, late)
                splits(r, late)
                if (r.words.size > 1 || r.number != null) asStreetNearby(r, late)
            }
            // Likeliest towns first, so that most of the rest needn't have their streets read at all.
            for (job in jobs.sortedBy { it.town.cost + it.late }) inTown(job)
            // "None of these": what the sounds would cost if nothing in the country was meant.
            val none = readings.minOf { NOTHING_START + NOTHING_PER_SOUND * SpokenSound.of(it.words).length + LATER_ALTERNATIVE * minOf(it.alternative, 3) }
            return decide(merge(best.values.sortedBy { it.cost }), none, limit)
        }

        fun towns(readings: List<SpokenReading>, limit: Int): SpokenMatch {
            for (r in readings) asTown(r, 0.0, doubt = .6)
            // It is a town, so there is no great chance of "none of these".
            val none = readings.minOf { NOTHING_START + NOTHING_PER_SOUND * SpokenSound.of(it.words).length } + ONLY_TOWNS
            return decide(merge(best.values.sortedBy { it.cost }), none, limit)
        }

        private fun keep(c: Candidate) {
            val old = best[c.key]
            if (old == null || c.cost < old.cost) best[c.key] = c
        }

        // ---- the whole text as a town ----

        /** [doubt]: how much more being far away or tiny counts for a name that isn't quite what was heard. */
        private fun asTown(r: SpokenReading, late: Double, doubt: Double = 0.0) {
            // A number with no street ("44 Totnes") isn't an address, so don't quietly drop it.
            val extra = if (r.number != null) NUMBER_IGNORED else 0.0
            for (t in towns(r.words)) {
                val (name, context) = nameOf(t.place)
                keep(
                    Candidate(
                        ids[t.place].toLong(), t.cost + late + extra + if (t.sound > EXACT) doubt * (t.cost - t.sound) else 0.0, SearchDatabase.PLACE, name, context, lats[t.place], lons[t.place],
                        if (r.number != null) SpokenGap.STREET_NOT_FOUND else SpokenGap.NONE, r.number, null,
                    ),
                )
            }
        }

        // ---- a street, then its town (or the other way round) ----

        /** A town whose streets are to be compared with [street]. */
        private inner class Job(
            val reading: SpokenReading, val street: List<String>, val ways: List<ByteArray>, val town: Town, val late: Double,
            /** The words are the very name of some other town. */
            val exactElsewhere: Boolean,
        )

        private val jobs = ArrayList<Job>()

        private fun splits(r: SpokenReading, late: Double) {
            val w = r.words
            for (k in 1..minOf(MOST_TOWN_WORDS, w.size - 1)) {
                val town = w.takeLast(k)
                val street = w.dropLast(k).dropLastWhile { it in JOINERS }
                if (street.isNotEmpty() && !(k == 1 && town[0] in STREET_TYPES)) addJobs(r, street, town, late)
                if (w[k - 1] !in STREET_TYPES) {
                    val rest = w.drop(k)
                    if (rest.last() in STREET_TYPES) addJobs(r, rest, w.take(k), late + TOWN_FIRST)
                }
            }
        }

        private fun addJobs(r: SpokenReading, street: List<String>, town: List<String>, late: Double) {
            // "The High Street" is usually plain "High Street", but "The Street" is a name of its own.
            val ways = listOf(street) + if (street.size > 2 && street[0] == "the") listOf(street.drop(1)) else emptyList()
            val heard = ways.map { SpokenSound.encode(SpokenSound.of(it)) }
            val towns = towns(town)
            val exact = towns.any { it.sound <= EXACT }
            towns.take(TOWNS_PER_SPLIT).forEach { jobs.add(Job(r, street, heard, it, late, exact && it.sound > EXACT)) }
        }

        private fun inTown(job: Job) {
            val t = job.town
            // Even a perfect street couldn't bring this near the best so far.
            if (t.cost + job.late > (best.values.minOfOrNull { it.cost } ?: Double.MAX_VALUE) + HOPELESS) return
            keepGoing()
            val r = job.reading
            val late = job.late
            val heard = job.ways
            val spelt = job.street.joinToString("")
            val length = heard.minOf { it.size }
            val limit = minOf(STREET_LIMIT_MOST, STREET_LIMIT_START + STREET_LIMIT_PER_SOUND * length)
            // "Road" matching "Road" says nothing, so only the rest of the name counts towards being sure.
            val ownLength = SpokenSound.of(job.street.dropLastWhile { it in STREET_TYPES }.ifEmpty { job.street }).length
            val sureLimit = SURE_START + SURE_PER_SOUND * ownLength
            val (townName, townContext) = nameOf(t.place)
            val folded = SearchText.fold(townName)
            var found = false
            for (s in streets(t.place)) {
                var d = limit + 1
                for (i in heard.indices) for (sound in s.sounds) d = minOf(d, SpokenSound.distance(sound, heard[i], limit))
                if (d > limit) continue
                // "High Street, Dartington, Totnes" belongs to Dartington first, and to Totnes less.
                val part = s.context?.split(", ")?.indexOfFirst { SearchText.fold(it) == folded } ?: -1
                val km = metres(lats[t.place], lons[t.place], s.lat, s.lon) / 1000
                val outside = when (part) { 0 -> 0.0; -1 -> 40 + minOf(60.0, 10 * km); else -> 25.0 }
                val cost = t.cost + d + spelling(spelt, s.words) + outside + late + if (s.kind == SearchDatabase.PLACE) 30.0 else 0.0
                found = true
                keep(Candidate(s.id, cost, s.kind, s.name, s.context, s.lat, s.lon, SpokenGap.NONE, null, r.number, job.exactElsewhere || d > sureLimit || part < 0 && km > 1.5))
            }
            if (!found) { // offer the town, and say that the street isn't in it
                val tiny = if (ranks[t.place] >= 6) STREET_IN_TINY_PLACE else 0.0
                val cost = t.cost + NOTHING_PER_SOUND * length + STREET_MISSING + tiny + late
                keep(
                    Candidate(
                        ids[t.place].toLong(), cost, SearchDatabase.PLACE, townName, townContext, lats[t.place], lons[t.place],
                        SpokenGap.STREET_NOT_FOUND, (listOfNotNull(r.number) + job.street).joinToString(" "), null,
                    ),
                )
            }
        }

        // ---- a street with no town said ----

        private fun asStreetNearby(r: SpokenReading, late: Double) {
            if (r.words.last() !in STREET_TYPES) return
            val sound = SpokenSound.encode(SpokenSound.of(r.words))
            val limit = minOf(STREET_LIMIT_MOST, STREET_LIMIT_START + STREET_LIMIT_PER_SOUND * sound.size)
            val spelt = r.words.joinToString("")
            // By sound close by; by spelling anywhere.
            val near = streetsOf.getOrPut(HERE) { load(hereLat, hereLon, NEARBY_KM) }
            val far = rows(
                "SELECT $COLUMNS FROM item_fts f JOIN item i ON i.id=f.rowid LEFT JOIN context c ON c.id=i.context_id WHERE item_fts MATCH ? AND i.kind=2 " +
                    "ORDER BY (i.lat-($hereLat))*(i.lat-($hereLat)) + (i.lon-($hereLon))*(i.lon-($hereLon))*0.4 LIMIT 12",
                listOf(r.words.joinToString(" ") { "\"$it\"" }),
            ) { street(it) }
            for (s in near + far) {
                val d = s.sounds.minOf { SpokenSound.distance(it, sound, limit) }
                if (d > limit) continue
                val cost = d + spelling(spelt, s.words) + away(s.lat, s.lon) + TOWN_MISSING + late
                keep(Candidate(s.id, cost, s.kind, s.name, s.context, s.lat, s.lon, SpokenGap.TOWN_NOT_SAID, null, r.number))
            }
        }

        // ---- towns by sound ----

        private fun towns(said: List<String>): List<Town> = heardTowns.getOrPut(said) {
            keepGoing()
            // "Totnes Devon": the county narrows it down instead of being part of the name.
            val county = COUNTIES.firstOrNull { it.size < said.size && said.takeLast(it.size) == it }
            val name = if (county == null) said else said.dropLast(county.size).dropLastWhile { it in JOINERS }
            if (name.isEmpty()) return@getOrPut emptyList()
            val inCounty = county?.let { c ->
                rows("SELECT rowid FROM context_fts WHERE context_fts MATCH ?", listOf(c.joinToString(" ") { "\"$it\"" })) { it.getInt(0) }.toHashSet()
            }
            val ways = (listOf(name) + if (name.size > 1 && name[0] == "the") listOf(name.drop(1)) else emptyList()).map { SpokenSound.of(it) }.distinct()
            val costs = HashMap<Int, Int>()
            // Alternatives are often the same sounds in another spelling, so searches are kept by sound.
            for (way in ways) for ((place, d) in heardSounds.getOrPut(way) {
                val sound = SpokenSound.encode(way)
                val limit = minOf(TOWN_LIMIT_MOST, TOWN_LIMIT_START + TOWN_LIMIT_PER_SOUND * sound.size)
                HashMap<Int, Int>().also { found ->
                    places.search(sound, limit) { place, d -> if (d < (found[place] ?: Int.MAX_VALUE)) found[place] = d }
                }
            }) if (d < (costs[place] ?: Int.MAX_VALUE)) costs[place] = d
            val spelt = name.joinToString("")
            costs.map { (place, d) ->
                val elsewhere = if (inCounty != null && contexts[place] !in inCounty) WRONG_COUNTY else 0.0
                Town(place, d + away(lats[place], lons[place]) + SMALL[ranks[place].toInt().coerceIn(0, 9)] + elsewhere, d.toDouble())
            }.sortedBy { it.cost }.take(TOWNS_CHECKED)
                .map { t -> spelling(spelt, words(nameOf(t.place).first)).let { Town(t.place, t.cost + it, t.sound + it) } }.sortedBy { it.cost }
        }

        private fun nameOf(place: Int): Pair<String, String?> = names.getOrPut(place) {
            rows("SELECT i.name, c.text FROM item i LEFT JOIN context c ON c.id=i.context_id WHERE i.id=?", listOf(ids[place])) {
                it.getText(0) to if (it.isNull(1)) null else it.getText(1)
            }.first()
        }

        // ---- costs that aren't sounds ----

        /** Far away is less likely, but only slowly: 10 km 15, 50 km 45, 300 km 90. */
        private fun away(lat: Int, lon: Int): Double {
            var m = metres(hereLat, hereLon, lat, lon)
            for ((a, o) in along) m = minOf(m, metres(a, o, lat, lon))
            return FAR * ln(1 + m / 15_000)
        }

        /** A little for a different spelling, which only matters between names that sound alike. */
        private fun spelling(said: String, name: List<String>): Double =
            SPELLING * SearchText.editDistance(said, name.joinToString(""), 4).toDouble()

        // ---- deciding ----

        /** One entry for a street that the database holds in pieces, or for a place found twice. */
        private fun merge(sorted: List<Candidate>): List<Candidate> {
            val out = ArrayList<Candidate>()
            for (c in sorted) {
                if (out.size >= 30) break
                if (out.none { it.name == c.name && metres(it.lat, it.lon, c.lat, c.lon) < 1500 }) out.add(c)
            }
            return out
        }

        private fun decide(found: List<Candidate>, none: Double, limit: Int): SpokenMatch {
            if (found.isEmpty()) return SpokenMatch(Sureness.NOTHING, emptyList())
            val floor = minOf(none, found[0].cost)
            val chances = found.map { exp((floor - it.cost) / SPREAD) }
            val total = chances.sum() + exp((floor - none) / SPREAD)
            val offered = found.zip(chances).map { (c, chance) -> offer(c, chance / total) }
                .filter { it.confidence >= WORTH_OFFERING }.take(limit)
            if (offered.isEmpty()) return SpokenMatch(Sureness.NOTHING, emptyList())
            val first = offered[0]
            val second = offered.getOrNull(1)?.confidence ?: 0.0
            val complete = first.gap == SpokenGap.NONE || first.gap == SpokenGap.NUMBER_NOT_KNOWN
            val sureness = when {
                first.confidence >= CERTAIN && complete && !found[0].doubtful -> Sureness.CLEAR
                second >= first.confidence * RIVAL && first.confidence + second >= .5 -> Sureness.CLOSE
                else -> Sureness.UNSURE
            }
            return SpokenMatch(sureness, offered)
        }

        private fun offer(c: Candidate, confidence: Double): SpokenPlace {
            val at = c.number?.let { number(c, it) }
            val lat = at?.first ?: c.lat
            val lon = at?.second ?: c.lon
            val noNumber = c.number != null && at == null
            return SpokenPlace(
                c.key, c.kind, if (at != null) "${c.number} ${c.name}" else c.name, c.context, LatLon(lat / 1e5, lon / 1e5),
                if (noNumber && c.gap == SpokenGap.NONE) SpokenGap.NUMBER_NOT_KNOWN else c.gap,
                if (noNumber && c.missing == null) c.number else c.missing,
                confidence, metres(hereLat, hereLon, lat, lon),
            )
        }
    }

    // ---- reading streets ----

    private fun street(s: SQLiteStatement): Street {
        val name = s.getText(2)
        val all = listOf(name) + if (s.isNull(3)) emptyList() else s.getText(3).split(" / ")
        val words = words(name)
        return Street(
            s.getLong(0), s.getInt(1), name, if (s.isNull(4)) null else s.getText(4), s.getInt(5), s.getInt(6), words,
            streetSounds.getOrPut(all) { all.flatMap { sounds(words(it), false) }.distinct().map { SpokenSound.encode(it) } },
        )
    }

    private fun streets(place: Int): List<Street> = streetsOf.getOrPut(place) {
        val km = when (ranks[place].toInt()) { 1 -> 9; 2 -> 5; 3 -> 3; else -> 2 }
        load(lats[place], lons[place], km).filter { it.id != ids[place].toLong() }
    }

    /** Streets and settlements within about [km], from the grid the database already has. */
    private fun load(lat: Int, lon: Int, km: Int): List<Street> {
        val row = Math.floorDiv(lat, CELL_LAT)
        val col = Math.floorDiv(lon + LON_OFFSET, CELL_LON)
        val found = LinkedHashSet<Long>()
        for (r in row - km..row + km) {
            val range = listOf<Any>(r.toLong() * ROW + col - km, r.toLong() * ROW + col + km)
            rows("SELECT item_id FROM street_point WHERE cell BETWEEN ? AND ?", range) { found.add(it.getLong(0)) }
            rows("SELECT item_id FROM place_cell WHERE cell BETWEEN ? AND ?", range) { found.add(it.getLong(0)) }
        }
        val out = ArrayList<Street>(found.size)
        for (group in found.sorted().chunked(500)) { // in id order: the rows lie together on disk
            out += rows("SELECT $COLUMNS FROM item i LEFT JOIN context c ON c.id=i.context_id WHERE i.id IN (${group.joinToString(",")}) AND i.name IS NOT NULL") { street(it) }
        }
        return out
    }

    /** The house, if the database has its number: the same rule as [SearchDatabase], including ranges such as 12-16. */
    private fun number(c: Candidate, wanted: String): Pair<Int, Int>? {
        if (c.kind != SearchDatabase.STREET) return null
        val entries = rows("SELECT numbers FROM address WHERE street_id=?", listOf(c.key)) { it.getText(0) }.firstOrNull()?.split('|') ?: return null
        val n = wanted.toIntOrNull()
        val entry = entries.firstOrNull { it.substringBefore(',') == wanted } ?: entries.firstOrNull { e ->
            val key = e.substringBefore(',')
            val low = key.substringBefore('-', "").toIntOrNull()
            val high = key.substringAfter('-', "").toIntOrNull()
            n != null && low != null && high != null && n in low..high
        } ?: return null
        val parts = entry.split(',')
        return c.lat + parts[1].toInt() to c.lon + parts[2].toInt()
    }

    private companion object {
        const val COLUMNS = "i.id, i.kind, i.name, i.alt_name, c.text, i.lat, i.lon"
        const val CELL_LAT = 1000
        const val CELL_LON = 1500
        const val LON_OFFSET = 1_000_000
        const val ROW = 10_000
        const val HERE = -1

        // How much may differ and still be looked at, as start + per sound, up to a most.
        const val TOWN_LIMIT_START = 60
        const val TOWN_LIMIT_PER_SOUND = 22
        const val TOWN_LIMIT_MOST = 240
        const val STREET_LIMIT_START = 50
        const val STREET_LIMIT_PER_SOUND = 20
        const val STREET_LIMIT_MOST = 330

        // Costs (100 = one clearly wrong consonant).
        const val FAR = 30.0
        val SMALL = doubleArrayOf(0.0, 0.0, 5.0, 15.0, 30.0, 40.0, 60.0, 90.0, 90.0, 90.0) // by rank: city, town, village, ...
        const val SPELLING = 6.0
        const val LATER_ALTERNATIVE = 8.0
        const val TOWN_FIRST = 25.0
        const val TOWN_MISSING = 40.0
        const val STREET_MISSING = 40.0
        const val STREET_IN_TINY_PLACE = 30.0
        const val NUMBER_IGNORED = 120.0
        const val WRONG_COUNTY = 120.0
        const val NOTHING_START = 90.0
        const val NOTHING_PER_SOUND = 14.0
        const val ONLY_TOWNS = 40.0

        // Turning costs into chances.
        const val SPREAD = 28.0
        const val CERTAIN = .75
        const val RIVAL = .3
        const val WORTH_OFFERING = .03

        /** The town was heard as good as exactly. */
        const val EXACT = 7.0
        // A street whose own name is further off than this is never certain, however good the town.
        const val SURE_START = 40
        const val SURE_PER_SOUND = 10
        /** So much dearer than the best that its chance is lost in the rounding. */
        const val HOPELESS = 110.0
        const val MOST_TOWN_WORDS = 5
        const val TOWNS_PER_SPLIT = 6
        const val TOWNS_CHECKED = 40
        const val NEARBY_KM = 8

        val LINKS = setOf("upon", "on", "in", "under", "le", "by", "next", "de", "super", "juxta", "with", "cum")
        val JOINERS = setOf("in", "near", "at", "of", "by", "on")
        val STREET_TYPES = setOf(
            "road", "street", "lane", "close", "avenue", "way", "drive", "court", "place", "terrace", "crescent", "gardens", "hill",
            "row", "walk", "square", "grove", "rise", "view", "mews", "park", "green", "path", "track", "parade", "yard", "heol", "ffordd", "stryd",
        )

        /** Letters and digits that are taken for each other when said. */
        val CONFUSED = listOf("BDEPTVGC3", "MN", "FSX", "AHJK8", "IY59", "QU", "O0", "I1", "S5")

        val COUNTIES = listOf(
            "west sussex", "east sussex", "sussex", "kent", "surrey", "hampshire", "dorset", "devon", "cornwall", "somerset", "wiltshire",
            "berkshire", "oxfordshire", "buckinghamshire", "hertfordshire", "essex", "suffolk", "norfolk", "cambridgeshire", "bedfordshire",
            "northamptonshire", "warwickshire", "worcestershire", "gloucestershire", "herefordshire", "shropshire", "staffordshire",
            "leicestershire", "rutland", "lincolnshire", "nottinghamshire", "derbyshire", "cheshire", "lancashire", "cumbria", "north yorkshire",
            "west yorkshire", "south yorkshire", "east riding", "yorkshire", "durham", "northumberland", "isle of wight", "greater london",
            "greater manchester", "powys", "gwynedd", "pembrokeshire", "carmarthenshire", "ceredigion", "monmouthshire", "conwy", "denbighshire",
            "flintshire", "anglesey", "fife", "highland", "moray", "aberdeenshire", "angus", "perthshire", "stirlingshire", "argyll", "ayrshire",
            "lanarkshire", "scottish borders", "east lothian", "west lothian", "midlothian", "dumfries and galloway",
        ).map { it.split(' ') }.sortedByDescending { it.size }

        fun e5(degrees: Double) = Math.rint(degrees * 100_000).toInt()

        fun metres(latA: Int, lonA: Int, latB: Int, lonB: Int): Double =
            hypot((lonB - lonA) * 1.112 * cos(Math.toRadians(latA / 1e5)), (latB - latA) * 1.112)
    }
}
