package uk.co.findit.satnav.core

/**
 * Hands-free speech one question at a time: what kind of place, in which town, which one there. Every answer is
 * one of a short list, so it only has to sound more like the right entry than like the others. The recogniser never gets a name such
 * as "St Radigund's" right, but nothing else among the car parks of Canterbury sounds like what it writes.
 * Same thread rules as [SpokenPlaces].
 */
class SpokenSteps(private val places: SpokenPlaces, private val search: SearchDatabase) {
    /** What is looked for: a [kind] of place (key of a category) or a [brand]; [title] is how to say it. */
    data class Wish(
        val kind: String?, val brand: String?, val title: String,
        /** "Nearest" was said. */
        val nearest: Boolean = false,
        /** What came after "in" or "near". */
        val town: String? = null,
        /** What else was said, probably the name: "saint rate guns" car park. */
        val name: String? = null,
    )

    /** What an answer to "what are you looking for?" is about. */
    sealed class Said {
        class Place(val wish: Wish) : Said()
        data object Address : Said()
        data object Town : Said()
    }

    private val kinds: Map<String, String> by lazy { SpokenCommand.moreCategories + mapOf("park" to "parking", "eat" to "restaurant", "stay" to "hotel", "sleep" to "hotel") + places.categoryWords }
    private val brands: Map<String, String> by lazy { Brands.ALL.associateBy { SearchText.fold(it) }.filter { it.key.length >= 3 && it.key !in kinds } }
    private val kindSounds by lazy { kinds.keys.filter { it.length >= 3 }.associateWith(::sound) }
    private val brandSounds by lazy { brands.keys.associateWith(::sound) }

    /** Null: neither a kind of place nor a shop, or a street such as "Station Road Totnes". */
    fun wish(text: String): Said? {
        var words = essence(text)
        if (words.isEmpty()) return null
        val whole = words.joinToString(" ")
        if (whole in ADDRESS) return Said.Address
        if (whole in TOWN) return Said.Town
        // "Fuel near me": "me" has gone already.
        val nearest = words.any { it in NEAREST } || words.last() in LINKS
        if (nearest) words = essence(words.filter { it !in NEAREST }.dropLastWhile { it in LINKS }.joinToString(" "))
        // "Please", as it is often written.
        if (words.size > 2 && words.last() == "police") words = words.dropLast(1)
        if (words.isEmpty()) return null
        // "Car park in Canterbury": what is after the "in" is no part of the name.
        val link = words.indexOfFirst { it in LINKS }.takeIf { it > 0 && it < words.size - 1 }
        val head = if (link == null) words else words.take(link)
        val town = link?.let { words.drop(it + 1).joinToString(" ") }
        fun place(phrase: String, name: List<String>): Said {
            val kind = kinds[phrase]
            val brand = if (kind == null) brands.getValue(phrase) else null
            val called = essence(name.joinToString(" "))
            // "Taunton Tesco", "Taunton car park": a shop's name is all there is to it, so what is before it is where.
            val where = town ?: called.takeIf { it.isNotEmpty() && (kind == null || places.isTown(it)) }?.joinToString(" ")
            return Said.Place(Wish(kind, brand, brand ?: places.categoryTitles[kind] ?: phrase, nearest, where, called.joinToString(" ").takeIf { it.isNotEmpty() && it != where }))
        }
        // "Saint Radigund's car park": the kind comes last. The longest run of words that is one.
        for (n in minOf(4, head.size) downTo 1) {
            val end = head.takeLast(n).joinToString(" ")
            if (end in kinds || end in brands) return place(end, head.dropLast(n))
        }
        // "Tesco fuel station" ended in a kind; "tesco horsham" begins with a shop.
        for (n in minOf(4, head.size - 1) downTo 1) {
            val start = head.take(n).joinToString(" ")
            if (start in brands && head.last() !in STREETS) return place(start, emptyList()).let { s -> if (town == null) Said.Place((s as Said.Place).wish.copy(town = head.drop(n).joinToString(" "))) else s }
        }
        if (head.last() in STREETS) return null
        // Nothing is spelt like that: the whole of it by its sound, but only if nothing else is nearly as close.
        if (head.size > 4 || SENT.containsMatchIn(text)) return null
        val heard = sound(head.joinToString(" "))
        if (heard.size < 3 || places.isTown(head)) return null
        // Kinds of places are few and likely, shops are many: those must be closer.
        fun near(all: Map<String, ByteArray>, perSound: Int) = all.mapNotNull { (p, s) -> val limit = minOf(MOST_WRONG, minOf(s.size, heard.size) * perSound); SpokenSound.distance(s, heard, limit).takeIf { it <= limit }?.let { p to it } }
        val close = (near(kindSounds, KIND_PER_SOUND) + near(brandSounds, WRONG_PER_SOUND)).sortedBy { it.second }
        val best = close.firstOrNull() ?: return null
        val rival = close.firstOrNull { (kinds[it.first] ?: it.first) != (kinds[best.first] ?: best.first) }
        return if (rival == null || rival.second - best.second >= CLEARLY || kinds[best.first] in USUAL) place(best.first, emptyList()) else null
    }

    /** The towns that may have been said, the likeliest first. */
    fun towns(text: String, here: LatLon, route: List<LatLon> = emptyList()): SpokenMatch {
        val words = answer(text).let { w -> if (w.firstOrNull() in LINKS && w.size > 1) w.drop(1) else w }
        return if (words.isEmpty()) SpokenMatch(Sureness.NOTHING, emptyList()) else places.towns(SpokenCommand.readings(words, 0).map { it.copy(number = null) }.distinct(), here, route)
    }

    /** What there is of it in or near a town, from its middle outwards. */
    fun around(wish: Wish, at: LatLon): List<SearchResult> {
        val sorted = nearest(wish, at)
        return sorted.filter { it.metres < IN_TOWN_M }.ifEmpty { sorted.filter { it.metres < NEAR_TOWN_M }.take(4) }
    }

    /** The same however far away they are, the nearest first. */
    fun nearest(wish: Wish, at: LatLon): List<SearchResult> {
        val all = if (wish.kind != null) search.nearest(wish.kind, at) else SearchText.fold(wish.brand!!).let { b -> search.searchBox(wish.brand, at, MANY).filter { " $b " in " ${SearchText.fold(it.name)} " } }
        return all.sortedBy { it.metres }
    }

    /** The ones with a name to ask for, each name once. */
    fun named(list: List<SearchResult>) = list.filter { it.name != it.type }.distinctBy { key(it.name) }

    /** Which of the [list] was said: the likeliest three, none if nothing is anything like it. */
    fun pick(text: String, list: List<SearchResult>): List<SearchResult> {
        val said = answer(text).joinToString(" ")
        val heard = listOf(said, key(said)).filter { it.isNotEmpty() }.distinct().map(::sound).filter { it.isNotEmpty() }
        if (heard.isEmpty()) return emptyList()
        return list.map { r ->
            // "Car park" is said, or not, whether or not it is in the name.
            val names = key(r.name).let { k -> listOf(SearchText.fold(r.name), k, "$k ${r.type.lowercase(java.util.Locale.UK)}") }.distinct().map(::sound)
            r to names.minOf { n ->
                heard.minOf { h ->
                    // Per sound, so that a short name isn't close to everything.
                    val length = maxOf(n.size, h.size, 3)
                    val most = (AT_ALL * length).toInt()
                    SpokenSound.distance(n, h, most).let { if (it > most) Double.MAX_VALUE else it.toDouble() / length }
                }
            }
        }.filter { it.second <= AT_ALL }.sortedWith(compareBy({ it.second }, { it.first.metres })).take(3).map { it.first }
    }

    /** "Any", "I don't know": then the nearest to the middle. */
    fun any(text: String): Boolean = SearchText.fold(text).split(' ').let { w -> w.any { it in NEAREST || it in ANY } }

    // ---- what the recogniser is to expect ----

    fun likelyKinds(): String = hot(COMMANDS + listOf("an address", "a town", "nearest") + kinds.keys + Brands.ALL.take(160))
    fun likelyTowns(here: LatLon): String = hot(listOf("nearest", "cancel") + search.townsNear(here, 40_000.0, 250) + search.townsNear(here, 300_000.0, 500))
    fun likelyNames(list: List<SearchResult>): String = hot(listOf("nearest", "any", "cancel", "no") + list.take(150).flatMap { listOf(SearchText.fold(it.name), key(it.name)) })
    fun likelyStreets(town: SpokenPlace): String = hot(listOf("cancel", "no") + places.streetNames(town).take(700))

    private fun hot(phrases: List<String>) = phrases.map { t -> t.uppercase(java.util.Locale.UK).replace("&", " AND ").replace('’', '\'').replace(Regex("[^A-Z' ]"), " ").trim().replace(Regex(" +"), " ") }
        .filter { it.length > 1 }.distinct().joinToString("/")

    // ----

    /** All of it if there seem to be nothing but small words: "right and" was Brighton. */
    private fun answer(text: String) = essence(text).ifEmpty { SearchText.fold(text).split(' ').filter { it.isNotEmpty() } }
    private fun sound(text: String) = SpokenSound.encode(SpokenSound.of(text))

    /** A name without what they all have in common: "St Radigunds Car Park" is told from the others by "radigunds". */
    private fun key(name: String): String {
        val words = SearchText.fold(name).split(' ').filter { it.isNotEmpty() }
        return words.filter { it !in COMMON }.ifEmpty { words }.joinToString(" ")
    }

    companion object {
        /** The words that matter: without "um, I'm looking for a" before them and "please" after them. */
        fun essence(text: String): List<String> {
            val words = SearchText.fold(text).split(' ').filter { it.isNotEmpty() }
            val from = words.dropWhile { it in FILLERS }
            return from.dropLastWhile { it in FILLERS }
        }

        private val FILLERS = setOf(
            "um", "uh", "er", "erm", "ah", "oh", "hmm", "and", "so", "well", "right", "ok", "okay", "yes", "yeah", "please", "thanks", "thank", "you", "hey", "findit", "just", "maybe", "probably",
            "a", "an", "the", "some", "any", "one", "ones", "it", "its", "that", "thats", "this", "there", "is", "are", "was", "be", "i", "im", "id", "ill", "we", "were", "me", "us", "my", "lets",
            "want", "wanna", "need", "like", "would", "will", "can", "could", "think", "looking", "look", "search", "searching", "find", "show", "take", "get", "give", "go", "going", "drive", "navigate", "where", "wheres",
            "to", "for", "of", "called", "named", "try", "somewhere", "something", "do", "have", "got",
        )
        private val NEAREST = setOf("nearest", "closest", "nearby", "here")
        private val ANY = setOf("any", "anyone", "anything", "whichever", "whatever", "first", "know", "mind")
        private val LINKS = setOf("in", "near", "at", "around", "by")
        private val ADDRESS = setOf("address", "street", "road", "house", "street address", "postcode address", "a dress", "dress")
        private val TOWN = setOf("town", "village", "city", "place", "town or village")
        private val STREETS = setOf("road", "street", "lane", "close", "avenue", "way", "drive", "crescent", "terrace", "gardens", "hill", "row", "walk", "square", "grove")
        private val COMMON = setOf("car", "park", "parking", "carpark", "carparks", "the", "st", "saint", "and", "of", "station", "hotel", "campsite", "public")
        private val COMMANDS = listOf("cancel the route", "cancel", "mute", "unmute", "take me to", "add a stop at", "in", "near", "I'm looking for")

        private const val MOST_WRONG = 150
        private const val WRONG_PER_SOUND = 22
        private const val CLEARLY = 25
        private val USUAL = setOf("fuel", "parking", "toilets", "cafe", "charging", "fast_food")
        private const val KIND_PER_SOUND = 30
        private val SENT = Regex("\\b(?:take|bring|navigate|drive|go) (?:me |us )?to\\b", RegexOption.IGNORE_CASE)
        /** Per sound: more wrong than this is something else altogether. */
        private const val AT_ALL = 62.0
        private const val MANY = 80
        private const val IN_TOWN_M = 4_000.0
        private const val NEAR_TOWN_M = 25_000.0
    }
}
