package uk.co.findit.satnav.core

/** What the driver asked for. */
enum class SpokenIntent {
    /** "Take me to ...", "navigate to ...". */
    GO,
    /** "Add a stop at ...", "via ...". */
    ADD_STOP,
    /** "Nearest fuel". [SpokenCommand.category] says which. */
    NEAREST,
    YES,
    NO,
    CANCEL,
    /** Only a place was said: the caller must ask "destination or stop?". */
    PLACE_ONLY,
    /** Nothing usable, or the alternatives disagree about yes and no. */
    NOTHING,
}

/** One way of reading the place text of one alternative. */
data class SpokenReading(
    /** House number, e.g. "44" or "12a". */
    val number: String?,
    /** Folded words without the number. */
    val words: List<String>,
    /** Which alternative it came from; the recogniser lists its favourite first. */
    val alternative: Int,
) {
    val text: String get() = (listOfNotNull(number) + words).joinToString(" ")
}

/**
 * The recogniser's alternatives turned into an intent and the words of the place.
 * Nothing is looked up here, except that categories are recognised from the words given.
 */
class SpokenCommand(
    val intent: SpokenIntent,
    /** Every distinct reading of the place, best first. Empty for yes, no, cancel and nearest. */
    val readings: List<SpokenReading> = emptyList(),
    /** Key of the category in search.sqlite ("fuel"), for [SpokenIntent.NEAREST]; null if it isn't one we know. */
    val category: String? = null,
    /** "Add the nearest fuel": it is to be a stop. */
    val asStop: Boolean = false,
    /** What was heard, for "I heard ...". */
    val heard: String = "",
    /** A whole postcode without its space, if one was said, and the readings' words are then what came before it. */
    val postcodes: List<String> = emptyList(),
) {
    companion object {
        private const val POLITE = "(?:please |can you |could you |i want to |id like to |lets )*"
        private val WAKE = Regex("^(?:hey|hay|hello|ok|okay|a)? ?(?:find it|findit|find its|finder)\\b ?")
        private val STOP = Regex(
            "^$POLITE(?:(?:add|at|had|and) (?:a |another )(?:stop|stock|step)(?: off)?|add (?:stop|stock|step)(?: off)?|make a stop|stop(?: off)?|go via|via|(?:add )?(?:a )?waypoint)" +
                "(?: (?:at|in|by|for|to|near|via|the))? (?=.)",
        )
        private val GO = Regex(
            "^$POLITE(?:(?:take|get|bring|drive|guide|direct) (?:me|us)(?: (?:to|too|two|2|back to))?|(?:me|us) to|" +
                "(?:navigate|navigation|directions?|drive|go|head|route)(?: me)? (?:to|too|two|2)|navigate|" +
                "(?:set |new |change )*destination(?: to)?|where is|find(?: me)?|show me)(?: (?=.)|$)",
        )
        private val NEAREST = Regex("^(?:(?:the|my|a|to|for|at|where is|wheres|find|find me|show me) )*(?:nearest|closest|nearby|next) (.+)$")
        private val YES = setOf(
            "yes", "yeah", "yep", "yup", "aye", "yes please", "ok", "okay", "go ahead", "yes go ahead", "correct", "thats right",
            "yes thats right", "that is right", "yes it is", "sure", "do it", "yes do it", "go there", "yes go there", "yes yes",
        )
        private val NO = setOf("no", "nope", "nah", "no thanks", "no thank you", "wrong", "thats wrong", "no thats wrong", "not that", "no no", "naw")
        private val CANCEL = setOf("cancel", "council", "counsel", "cancelled", "stop", "cancel that", "forget it", "never mind", "nevermind", "stop listening", "go away", "quit", "cancel cancel")

        /** Said, but not in the search database's own words (which are single words and short phrases). */
        internal val moreCategories: Map<String, String> get() = MORE_CATEGORIES - MISHEARD_FUEL
        private val MORE_CATEGORIES = mapOf(
            "fuel station" to "fuel", "gas station" to "fuel", "garage for fuel" to "fuel", "petrol garage" to "fuel", "service station" to "services",
            "charging point" to "charging", "charge point" to "charging", "charging station" to "charging", "electric charger" to "charging",
            "ladies" to "toilets", "gents" to "toilets", "public toilet" to "toilets", "coffee shop" to "cafe", "tea shop" to "cafe",
            "somewhere to eat" to "restaurant", "place to eat" to "restaurant", "somewhere to park" to "parking", "place to park" to "parking",
            "place to stay" to "hotel", "a and e" to "hospital", "motorway service" to "services",
            // As our own small recogniser writes them.
            "field" to "fuel", "feel" to "fuel", "fewer" to "fuel", "few all" to "fuel",
        )

        private val MISHEARD_FUEL = setOf("field", "feel", "fewer", "few all")

        private val UNITS = listOf(
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve", "thirteen",
            "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen",
        ).withIndex().associate { it.value to it.index }
        private val TENS = listOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
            .withIndex().associate { it.value to (it.index + 2) * 10 } + ("fourty" to 40)
        /** Only trusted straight after "number". */
        private val MISHEARD_NUMBERS = mapOf("to" to 2, "too" to 2, "for" to 4, "ate" to 8, "won" to 1, "tree" to 3, "free" to 3, "sex" to 6, "nein" to 9)
        private val ORDINALS = mapOf(
            "1st" to "first", "2nd" to "second", "3rd" to "third", "4th" to "fourth", "5th" to "fifth", "6th" to "sixth",
            "7th" to "seventh", "8th" to "eighth", "9th" to "ninth", "10th" to "tenth",
        )
        private val ABBREVIATED = mapOf("rd" to "road", "ave" to "avenue", "ln" to "lane", "dr" to "drive", "cres" to "crescent", "upr" to "upper", "gt" to "great", "lt" to "little")
        private val HOUSE = Regex("^[0-9]{1,4}[a-z]?$")
        private val POSTCODE = Regex("^([a-z]{1,2}[0-9][a-z0-9]?)([0-9][a-z]{2})$")

        /** Letters as said, for spelt-out postcodes. */
        private val LETTERS: Map<String, Char> = mapOf(
            "alpha" to 'a', "alfa" to 'a', "bravo" to 'b', "charlie" to 'c', "delta" to 'd', "echo" to 'e', "foxtrot" to 'f', "golf" to 'g',
            "hotel" to 'h', "india" to 'i', "juliet" to 'j', "juliett" to 'j', "kilo" to 'k', "lima" to 'l', "mike" to 'm', "november" to 'n',
            "oscar" to 'o', "papa" to 'p', "quebec" to 'q', "romeo" to 'r', "sierra" to 's', "tango" to 't', "uniform" to 'u', "victor" to 'v',
            "whiskey" to 'w', "whisky" to 'w', "xray" to 'x', "yankee" to 'y', "zulu" to 'z',
            "bee" to 'b', "be" to 'b', "sea" to 'c', "see" to 'c', "dee" to 'd', "ee" to 'e', "eff" to 'f', "gee" to 'g', "aitch" to 'h',
            "eye" to 'i', "jay" to 'j', "kay" to 'k', "el" to 'l', "ell" to 'l', "em" to 'm', "en" to 'n', "oh" to 'o', "pea" to 'p', "pee" to 'p',
            "queue" to 'q', "cue" to 'q', "are" to 'r', "ess" to 's', "tea" to 't', "tee" to 't', "you" to 'u', "ex" to 'x', "why" to 'y', "zed" to 'z',
        )

        /**
         * [categoryWords]: folded word or phrase to category key, from the search database.
         * [alternatives]: the recogniser's texts, best first; blanks are ignored.
         */
        fun parse(alternatives: List<String>, categoryWords: Map<String, String> = emptyMap()): SpokenCommand {
            val texts = alternatives.map { WAKE.replaceFirst(SearchText.fold(it), "").trim() }.filter { it.isNotEmpty() }.distinct()
            if (texts.isEmpty()) return SpokenCommand(SpokenIntent.NOTHING)
            answer(texts)?.let { return SpokenCommand(it, heard = texts[0]) }

            // The first alternative with a clear request decides; a plain place only if none has one.
            val split = texts.map { split(it) }
            val chosen = split.firstOrNull { it.first != SpokenIntent.PLACE_ONLY }?.first ?: SpokenIntent.PLACE_ONLY
            val places = split.filter { it.first == chosen }.map { it.second }.filter { it.isNotEmpty() }.distinct()
            for (place in places) {
                val kind = NEAREST.matchEntire(place)?.groupValues?.get(1) ?: continue
                val key = places.firstNotNullOfOrNull { p -> NEAREST.matchEntire(p)?.let { category(it.groupValues[1], categoryWords) } }
                return SpokenCommand(SpokenIntent.NEAREST, category = key, asStop = chosen == SpokenIntent.ADD_STOP, heard = kind)
            }
            // "Fuel" and "take me to a car park" are the nearest one too. Only the exact words: anything else may be a name.
            places.firstNotNullOfOrNull { p -> categoryWords[p.removePrefix("a ").removePrefix("the ")] ?: MORE_CATEGORIES[p.removePrefix("a ").removePrefix("the ")].takeIf { p !in MISHEARD_FUEL } }?.let {
                return SpokenCommand(SpokenIntent.NEAREST, category = it, asStop = chosen == SpokenIntent.ADD_STOP, heard = places[0])
            }
            if (places.isEmpty()) return SpokenCommand(if (chosen == SpokenIntent.PLACE_ONLY) SpokenIntent.NOTHING else chosen)
            val codes = LinkedHashSet<String>()
            val readings = places.flatMapIndexed { n, p ->
                val (before, code) = postcode(p.split(' '))
                if (code != null) codes.add(code)
                if (before.isEmpty()) emptyList() else readings(before, n)
            }
            return SpokenCommand(chosen, readings.distinctBy { it.number to it.words }, heard = places[0], postcodes = codes.toList())
        }

        /** Yes, no or cancel, only as the whole of what was said, and only if no alternative contradicts it. */
        private fun answer(texts: List<String>): SpokenIntent? {
            fun of(text: String) = when (text.removeSuffix(" please")) {
                in YES -> SpokenIntent.YES
                in NO -> SpokenIntent.NO
                in CANCEL -> SpokenIntent.CANCEL
                else -> null
            }
            val first = of(texts[0]) ?: return null
            val all = texts.mapNotNull { of(it) }.toSet()
            return when {
                all.size == 1 -> first
                SpokenIntent.YES in all -> SpokenIntent.NOTHING // "yes" changes the route: never guess it
                else -> SpokenIntent.NO // no and cancel both leave the route alone
            }
        }

        private fun split(text: String): Pair<SpokenIntent, String> {
            STOP.find(text)?.let { return SpokenIntent.ADD_STOP to text.substring(it.range.last + 1).removeSuffix(" please").trim() }
            GO.find(text)?.let { return SpokenIntent.GO to text.substring(it.range.last + 1).removeSuffix(" please").trim() }
            if (text.startsWith("add ")) {
                val rest = text.removePrefix("add ")
                if (NEAREST.matches(rest)) return SpokenIntent.ADD_STOP to rest
            }
            return SpokenIntent.PLACE_ONLY to text.removeSuffix(" please").trim()
        }

        internal fun category(text: String, words: Map<String, String>, bySound: Boolean = true): String? {
            val plain = text.removeSuffix(" to me").removeSuffix(" near me").removeSuffix(" nearby").removePrefix("public ").trim()
            val all = MORE_CATEGORIES + words
            (all[plain] ?: all[plain.removeSuffix("s")] ?: all[plain + "s"])?.let { return it }
            if (!bySound) return null
            // A near miss by sound ("few all"), but only a very near one: categories are short words.
            val heard = SpokenSound.encode(SpokenSound.of(plain))
            val limit = minOf(60, heard.size * 12)
            return all.entries.filter { it.key.length >= 4 }
                .map { it.value to SpokenSound.distance(SpokenSound.encode(SpokenSound.of(it.key)), heard, limit) }
                .filter { it.second <= limit }.minByOrNull { it.second }?.first
        }

        /** A whole postcode at the end, however it was spaced or spelt out, and the words before it. */
        internal fun postcode(words: List<String>): Pair<List<String>, String?> {
            val pieces = words.map { w ->
                when {
                    w.length <= 2 && w.all { it in 'a'..'z' } && w !in LETTERS -> w
                    w in LETTERS -> LETTERS.getValue(w).toString()
                    w in UNITS && UNITS.getValue(w) < 10 || w == "to" || w == "for" -> (UNITS[w] ?: if (w == "to") 2 else 4).toString()
                    w in TENS -> "~${TENS[w]}"
                    w.any { it.isDigit() } && w.length <= 7 -> w
                    else -> null
                }
            }
            // The longest run at the end that makes a postcode; "44" may come as "forty four".
            for (from in 0 until words.size) {
                val run = pieces.subList(from, words.size)
                if (run.any { it == null } || run.size > 8) continue
                val text = run.joinToString("").replace(Regex("~([2-9])0([1-9])(?=[0-9])"), "$1$2").replace("~", "")
                if (POSTCODE.matches(text)) return words.take(from) to text.uppercase(java.util.Locale.ROOT)
            }
            return words to null
        }

        /** "forty four", "one hundred and two", "double four", "one two five" at [from]: the value and how many words it took. */
        private fun number(w: List<String>, from: Int): Pair<Int, Int>? {
            var i = from
            if (i < w.size && w[i] == "double" && i + 1 < w.size) return UNITS[w[i + 1]]?.takeIf { it in 1..9 }?.let { it * 11 to 2 }
            fun small(): Int? {
                val ten = w.getOrNull(i)?.let { TENS[it] }
                if (ten != null) {
                    i++
                    val unit = w.getOrNull(i)?.let { UNITS[it] }?.takeIf { it in 1..9 } ?: return ten
                    i++
                    return ten + unit
                }
                return w.getOrNull(i)?.let { UNITS[it] }?.also { i++ }
            }
            var value = if (w.getOrNull(i) == "a" && w.getOrNull(i + 1) == "hundred") { i++; 1 } else small() ?: return null
            if (w.getOrNull(i) == "hundred") {
                i++
                value *= 100
                val back = i
                if (w.getOrNull(i) == "and") i++
                val rest = small()
                if (rest != null) value += rest else i = back
            } else {
                // Digit by digit: "one two five".
                while (value in 1..99 && i < w.size && (UNITS[w[i]] ?: 10) < 10) { value = value * 10 + UNITS.getValue(w[i]); i++ }
            }
            return if (value > 0) value to i - from else null
        }

        /** With and without the opening number read as a house number: "seven sisters road", "four marks". */
        internal fun readings(raw: List<String>, alternative: Int): List<SpokenReading> {
            var w = raw.map { ORDINALS[it] ?: ABBREVIATED[it] ?: it }
            // The database writes "St Mary" and "High Street"; "st" as the last word can only be Street.
            w = w.mapIndexed { i, x -> if (x == "saint") "st" else if (x == "st" && i > 0 && i == w.size - 1) "street" else x }
            val said = w[0] == "number" || w[0] == "no" && w.size > 1
            if (said) w = w.drop(1)
            if (w.isEmpty()) return emptyList()
            fun letter(rest: List<String>) = rest.size > 1 && rest[0].length == 1 && rest[0][0] in 'a'..'h'
            val out = ArrayList<SpokenReading>()
            fun add(number: String?, rest: List<String>) { if (rest.isNotEmpty()) out.add(SpokenReading(number, rest, alternative)) }
            val spoken = number(w, 0) ?: MISHEARD_NUMBERS[w[0]]?.takeIf { said }?.let { it to 1 }
            when {
                HOUSE.matches(w[0]) -> {
                    val rest = w.drop(1)
                    if (letter(rest) && w[0].last().isDigit()) add(w[0] + rest[0], rest.drop(1))
                    add(w[0], rest)
                    // The recogniser writes "7 oaks" and "3 bridges" for places.
                    if (!said) w[0].toIntOrNull()?.let { n -> UNITS.entries.firstOrNull { it.value == n && n > 0 } }?.let { add(null, listOf(it.key) + rest) }
                }
                spoken != null -> {
                    val rest = w.drop(spoken.second)
                    if (letter(rest)) add("${spoken.first}${rest[0]}", rest.drop(1))
                    add("${spoken.first}", rest)
                    if (!said) add(null, w)
                }
                else -> add(null, w)
            }
            return out
        }
    }
}
