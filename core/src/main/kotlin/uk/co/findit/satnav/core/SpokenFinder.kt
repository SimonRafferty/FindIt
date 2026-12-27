package uk.co.findit.satnav.core

/**
 * What the driver may have said, in everything that can be typed into the search box as well: [SpokenPlaces] knows towns, streets
 * and postcodes by their sound, [SearchDatabase] shops, car parks and all other named places by their spelling.
 * What isn't spelt like anything is tried again as the shop, kind of place or car park near here that it sounds like.
 * Same thread rules as [SpokenPlaces].
 */
class SpokenFinder(private val places: SpokenPlaces, private val search: SearchDatabase) {
    /** The well-known names, by their sound. */
    private val names: Map<String, ByteArray> by lazy {
        (Brands.ALL + places.categoryWords.keys).map { SearchText.fold(it) }.filter { it.length >= 3 }.distinct().associateWith(::sound)
    }

    private val brands: List<String> by lazy { Brands.ALL.map { SearchText.fold(it) }.filter { it.length >= 3 } }
    private var local: Pair<LatLon, Map<String, ByteArray>>? = null

    fun find(command: SpokenCommand, here: LatLon, route: List<LatLon> = emptyList()): SpokenMatch {
        val bySound = places.match(command, here, route)
        if (command.postcodes.isNotEmpty() && bySound.places.isNotEmpty()) return bySound
        val texts = command.readings.sortedBy { it.alternative }.map { it.text }.filter { it.length >= 2 }.distinct().take(2)
        val first = bySound.places.firstOrNull()
        // A town, or a street with its number, found as it was said: SpokenPlaces weighs those better.
        val sure = first != null && first.gap == SpokenGap.NONE && texts.any { covers(it, "${first.name} ${first.context.orEmpty()}") }
        val spelt = texts.firstNotNullOfOrNull { exact(it, here).ifEmpty { null } }.orEmpty().map { offer(it, .8) }
        if (sure) return SpokenMatch(bySound.sureness, merged(bySound.places + spelt))
        val closeBy = spelt.filter { it.metres < FAR_M }
        if (closeBy.isEmpty() && bySound.sureness == Sureness.CLEAR && first!!.metres < FAR_M) return SpokenMatch(bySound.sureness, merged(bySound.places + spelt))
        // Nothing near is spelt like that: then it was probably heard wrongly.
        val heard = if (closeBy.isNotEmpty()) emptyList() else texts.firstNotNullOfOrNull { t -> asItSounds(t, here).firstNotNullOfOrNull { exact(it, here).filter { r -> spelt.isEmpty() || r.metres < FAR_M }.ifEmpty { null } } }.orEmpty().map { offer(it, .5) }
        val likely = bySound.places.filter { it.gap == SpokenGap.NONE }
        // Each of these is the nearest first; what only sounds like it comes after what was said.
        val all = if (closeBy.isNotEmpty()) spelt + likely else heard + likely.filter { it.metres < FAR_M && it.confidence >= .3 } + spelt + likely
        if (all.isEmpty()) return if (bySound.places.isEmpty()) loose(texts, here) else bySound
        return SpokenMatch(Sureness.CLOSE, merged(all))
    }

    private fun merged(all: List<SpokenPlace>) = all.distinctBy { it.id ?: it.name }.distinctBy { it.name to it.context }.take(LIMIT)
    private fun offer(r: SearchResult, confidence: Double) = SpokenPlace(r.id, r.kind, r.title, r.context, r.at, SpokenGap.NONE, null, confidence, r.metres)

    /** What the search box shows for it, as far as every word of it is there. */
    private fun exact(text: String, here: LatLon): List<SearchResult> = kindOfBrand(text, here).ifEmpty {
        written(text).firstNotNullOfOrNull { t ->
            search.searchBox(t, here, MANY).filter { r -> r.corrected == null && (r.near != null || covers(t, listOfNotNull(r.name, r.matched, r.context, r.type).joinToString(" "))) }.ifEmpty { null }
        }.orEmpty().distinctBy { it.name to it.context }
            // "Car park in Taunton" goes by the distance from Taunton, as in the search box.
            .let { rows -> if (rows.any { it.near != null }) rows else rows.sortedWith(compareBy({ it.kind != SearchDatabase.PLACE || SearchText.fold(it.name) != text }, { it.metres })) }.take(LIMIT)
    }

    /** "Tesco fuel station": the nearest of that kind with that name, and not a far one that is called just that. */
    private fun kindOfBrand(text: String, here: LatLon): List<SearchResult> {
        val brand = brands.filter { text.startsWith("$it ") }.maxByOrNull { it.length } ?: return emptyList()
        val kind = SpokenCommand.category(text.removePrefix("$brand "), places.categoryWords, false) ?: return emptyList()
        return search.nearest(kind, here).filter { covers(brand, it.name) && it.metres < FAR_M }.take(LIMIT)
    }

    /** The search box's own guess, spelling corrected: better than nothing, and it is asked about anyway. */
    private fun loose(texts: List<String>, here: LatLon): SpokenMatch {
        val rows = texts.firstNotNullOfOrNull { t -> written(t).firstNotNullOfOrNull { search.searchBox(it, here).ifEmpty { null } } }.orEmpty().take(LIMIT)
        return SpokenMatch(if (rows.isEmpty()) Sureness.NOTHING else Sureness.UNSURE, rows.map { SpokenPlace(it.id, it.kind, it.title, it.context, it.at, SpokenGap.NONE, null, .3, it.metres) })
    }

    /** Words are written out as they are said: "saint", "b and q". */
    private fun written(text: String): List<String> {
        val joined = text.replace(LETTERS, "$1 $2")
        return if (joined != text) listOf(joined) else listOf(text, text.replace(SAINT, "st")).distinct()
    }

    private fun covers(text: String, place: String): Boolean {
        val there = SearchText.fold(place).split(' ')
        return SearchText.fold(text).split(' ').filter { it !in SMALL }.all { w -> there.any { it == w || w.length >= 4 && it == w + "s" || it.length >= 4 && w == it + "s" || w == "saint" && it == "st" } }
    }

    // ---- by sound ----

    private fun sound(text: String) = SpokenSound.encode(SpokenSound.of(text))

    /** [text] with one run of its words replaced by the well-known name it sounds like, the best first. */
    private fun asItSounds(text: String, here: LatLon): List<String> {
        val words = text.split(' ')
        // A new list only after a good way: it takes a while to make.
        val near = (local?.takeIf { Geo.distanceMetres(it.first, here) < LOCAL_M / 3 }
            ?: (here to (search.namedNear(here, LOCAL_M, listOf("parking", "attraction", "campsite", "services")) + search.townsNear(here, LOCAL_M, 250)).map { SearchText.fold(it) }.filter { it.length >= 5 }.distinct().associateWith(::sound)).also { local = it }).second
        // What is a well-known name already stays.
        val fixed = BooleanArray(words.size)
        for (from in words.indices) for (to in from + 1..minOf(words.size, from + 3)) if (words.subList(from, to).joinToString(" ") in names) fixed.fill(true, from, to)
        val out = ArrayList<Pair<String, Int>>()
        for (from in words.indices) for (to in from + 1..minOf(words.size, from + 5)) {
            if ((from until to).any { fixed[it] }) continue
            val heard = sound(words.subList(from, to).joinToString(" "))
            if (heard.size < 3) continue
            val limit = minOf(MOST_WRONG, heard.size * WRONG_PER_SOUND)
            for (list in listOf(names, near)) for ((name, s) in list) {
                val d = SpokenSound.distance(s, heard, limit)
                // The more of what was said it explains, the better.
                if (d <= limit) out.add((words.take(from) + name + words.drop(to)).joinToString(" ") to d - heard.size * 10)
            }
        }
        return out.sortedBy { it.second }.map { it.first }.distinct().take(4)
    }

    companion object {
        private const val LIMIT = 4
        private const val LOCAL_M = 30_000.0
        private const val MOST_WRONG = 150
        private const val WRONG_PER_SOUND = 22
        /** So many rows are looked through: the search box puts places that only begin like it first. */
        private const val MANY = 80
        private const val FAR_M = 60_000.0
        private val LETTERS = Regex("\\b([a-z]) and ([a-z])\\b")
        private val SAINT = Regex("\\bsaint\\b")
        private val SMALL = setOf("the", "a", "in", "at", "near", "of", "and", "on", "to", "by")

        private val COMMANDS = listOf(
            "TAKE ME TO", "NAVIGATE TO", "ADD A STOP AT", "ADD A STOP", "CANCEL THE ROUTE", "STOP NAVIGATION", "CANCEL", "NEAREST", "FUEL STATION", "YES", "NO", "MUTE", "UNMUTE",
            "HIGH STREET", "STATION ROAD", "CAR PARK", "SAINT",
        )

        /** What is likely to be said here, for the recogniser: separated by "/", in its letters. */
        fun likely(places: SpokenPlaces, search: SearchDatabase, here: LatLon): String =
            (COMMANDS + places.categoryWords.keys + Brands.ALL.take(160) + search.townsNear(here, 40_000.0, 250)).map { t ->
                t.uppercase(java.util.Locale.UK).replace("&", " AND ").replace('’', '\'').replace(Regex("[^A-Z' ]"), " ").trim().replace(Regex(" +"), " ")
            }.filter { it.length > 1 }.distinct().joinToString("/")
    }
}
