package uk.co.findit.satnav.core

/**
 * Turns English spelling into a rough string of sounds, and measures how far apart two of them are.
 *
 * Speech recognition writes an unknown place name as whatever English words sound like it
 * ("pointings" for Poynings), so names are compared by sound. This is deliberately approximate: both
 * sides go through the same rules, so a rule that is wrong is usually wrong on both sides.
 *
 * One character is one sound. Consonants: p b t d k g f v s z m n l r w y h, T (th), S (sh), J (j), C (ch),
 * N (ng). Vowels: a (cat) e (bed) i (bit) o (hot) u (cup) A (far) E (see) I (eye) O (law) U (too)
 * W (cow) X (boy) Y (day) Q (go) @ (the a in "about").
 */
object SpokenSound {
    private const val VOWEL_LETTERS = "aeiouy"
    private const val VOWELS = "aeiouAEIOUWXYQ@"
    private const val CONSONANTS = "pbtdkgfvszmnlrwyhTSJCN"
    private const val SYMBOLS = CONSONANTS + VOWELS

    // ---- spelling to sound ----

    /** Small words the rules get wrong. */
    private val WORDS = mapOf(
        "the" to "T@", "of" to "ov", "a" to "@", "saint" to "s@nt", "st" to "s@nt", "one" to "wun", "two" to "tU", "to" to "tU",
        "eight" to "Yt", "height" to "hIt", "heights" to "hIts", "great" to "grYt", "quay" to "kE", "key" to "kE",
        "church" to "C@rC", "sea" to "sE", "view" to "vyU", "straight" to "strYt", "some" to "sum", "son" to "sun",
        "avenue" to "av@nyU", "isle" to "Il", "island" to "Il@nd", "castle" to "kas@l", "water" to "wOt@r", "court" to "kOrt",
        "head" to "hed", "bridge" to "briJ", "ridge" to "riJ", "borough" to "bur@", "llan" to "lan", "abbey" to "abE",
        "house" to "hWs", "field" to "fEld", "gardens" to "gArd@nz", "crescent" to "kres@nt", "hall" to "hOl", "wood" to "wUd",
        "woods" to "wUdz", "over" to "Qv@r", "city" to "sitE", "who" to "hU", "come" to "kum", "ham" to "ham",
    )

    /** Endings of place names that are really separate words, longest first, so "cagefoot" sounds like "cage foot". */
    private val ENDINGS = listOf(
        "borough" to "br@", "brough" to "br@", "burgh" to "br@", "bourne" to "b@rn", "minster" to "minst@r", "chester" to "Cest@r",
        "bridge" to "briJ", "church" to "C@rC", "thwaite" to "TwYt", "thorpe" to "TOrp", "cester" to "st@r", "castle" to "kas@l",
        "hampton" to "hampt@n", "worthy" to "w@rTE", "worth" to "w@rT", "mouth" to "m@T", "field" to "fEld", "hurst" to "h@rst",
        "stead" to "sted", "stone" to "st@n", "stoke" to "stQk", "combe" to "kUm", "coombe" to "kUm", "shire" to "S@r",
        "house" to "hWs", "leigh" to "lE", "wood" to "wUd", "gate" to "gYt", "foot" to "fUt", "ford" to "f@rd", "burn" to "b@rn",
        "borne" to "b@rn", "bury" to "b@rE", "berry" to "berE", "wick" to "wik", "wich" to "iC", "land" to "l@nd", "hill" to "hil",
        "hole" to "hQl", "head" to "hed", "well" to "wel", "brook" to "brUk", "stock" to "stok", "stow" to "stQ", "side" to "sId",
        "mere" to "mEr", "moor" to "mOr", "holme" to "hQm", "holm" to "hQm", "port" to "pOrt", "pool" to "pUl", "dale" to "dYl",
        "ness" to "nes", "wold" to "wQld", "ham" to "@m", "ton" to "t@n", "don" to "d@n", "ley" to "lE", "den" to "d@n", "by" to "bE",
    ).sortedByDescending { it.first.length }

    /** The sounds of a whole name or phrase, with no gaps: "cage foot" and "cagefoot" come out alike. */
    fun of(words: List<String>): String {
        val out = StringBuilder()
        for (word in words) out.append(ofWord(word))
        // The same consonant either side of a join is said once.
        return buildString(out.length) { for (c in out) if (isEmpty() || last() != c) append(c) }
    }

    fun of(folded: String): String = of(folded.split(' ').filter { it.isNotEmpty() })

    private fun ofWord(word: String): String {
        WORDS[word]?.let { return it }
        for ((ending, sound) in ENDINGS) {
            val stem = word.length - ending.length
            if (stem >= 2 && word.endsWith(ending) && (0 until stem).any { word[it] in VOWEL_LETTERS }) {
                return ofStem(word.substring(0, stem)) + sound
            }
        }
        if (word.endsWith("s") && word.length > 5) { // Hastings-like plurals of the endings: "fields", "hills"
            val single = word.dropLast(1)
            ENDINGS.firstOrNull { (e, _) -> single.endsWith(e) && single.length - e.length >= 2 }
                ?.let { return ofWord(single) + "z" }
        }
        return letters(word)
    }

    /** The first part of a compound: a final e is silent and makes the vowel long, as in "cage-foot". */
    private fun ofStem(stem: String): String = WORDS[stem] ?: letters(stem).let {
        // A last s isn't a plural here: "Wis-borough".
        if (it.endsWith("z") && stem.endsWith("s") && isVowel(stem.getOrElse(stem.length - 2) { ' ' })) it.dropLast(1) + "s" else it
    }

    private fun isVowel(c: Char) = c in "aeiou"

    /** Letter rules, longest spelling first. Digits are kept as themselves. */
    private fun letters(w: String): String {
        val out = StringBuilder()
        val n = w.length
        var i = 0
        fun at(k: Int): Char = if (k in 0 until n) w[k] else ' '
        fun has(s: String) = w.startsWith(s, i)
        fun put(sound: String, used: Int) { out.append(sound); i += used }
        fun syllableBefore() = out.any { it in VOWELS }
        /** Vowel, one consonant, then e (or -ing, -er...): the vowel is long. */
        fun long(): Boolean {
            val c = at(i + 1)
            if (c == ' ' || c in "aeiouwyxr" ) return c == 'r' && at(i + 2) == 'e' && i + 3 >= n
            return at(i + 2) == 'e' && (i + 3 >= n || (i + 4 >= n && at(i + 3) == 's'))
        }
        while (i < n) {
            val c = w[i]
            val end = i == n - 1
            if (i > 0 && c == w[i - 1] && c !in "eo") { i++; continue }
            when {
                i == 0 && (has("kn") || has("gn") || has("pn")) -> put("n", 2)
                i == 0 && has("wr") -> put("r", 2)
                i == 0 && has("ps") -> put("s", 2)
                i == 0 && has("ll") -> put("l", 2)
                i == 0 && c == 'x' -> put("z", 1)
                has("wh") -> put("w", 2)
                has("tch") -> put("C", 3)
                has("sch") -> put("sk", 3)
                has("chr") -> put("k", 2)
                has("ch") -> put("C", 2)
                has("sh") -> put("S", 2)
                has("th") || has("dd") && i > 0 && at(i + 2) == ' ' && at(i - 1) == 'y' -> put("T", 2)
                has("ph") -> put("f", 2)
                has("ck") -> put("k", 2)
                has("qu") -> put("kw", 2)
                has("dge") -> put("J", 3)
                has("dg") -> put("J", 2)
                has("tion") || has("sion") -> put("S@n", 4)
                has("ngh") -> put("N", 2)
                has("ng") && (i + 2 == n || !isVowel(at(i + 2)) || w.startsWith("ing", i + 2) || w.startsWith("er", i + 2)) -> put("N", 2)
                has("nk") || has("nc") && i + 2 == n -> put("Nk", 2)
                has("mb") && i + 2 == n -> put("m", 2)
                has("igh") -> put("I", 3)
                has("eigh") -> put("Y", 4)
                has("ough") || has("augh") -> put(if (at(i + 4) == 't') "O" else "uf", 4)
                has("gh") -> put(if (i == 0) "g" else "", 2)
                has("stle") -> put("s@l", 4)
                // vowels in pairs, and before r
                has("eau") -> put("Q", 3)
                has("ear") || has("eer") || has("ier") -> put("Er", 3)
                has("air") || has("are") && i + 3 == n -> put("er", 3)
                has("oor") || has("our") || has("oar") || has("ore") && i + 3 == n -> put("Or", 3)
                has("ee") || has("ea") || has("ie") && !end && i + 2 < n -> put("E", 2)
                has("ai") || has("ay") || has("ei") -> put("Y", 2)
                has("ey") -> put(if (syllableBefore()) "E" else "Y", 2)
                has("oa") || has("oe") -> put("Q", 2)
                has("oo") -> put("U", 2)
                has("ou") -> put("W", 2)
                has("ow") -> put(if (i + 2 == n) "Q" else "W", 2)
                has("oi") || has("oy") -> put("X", 2)
                has("au") || has("aw") -> put("O", 2)
                has("ew") || has("eu") -> put("yU", 2)
                has("ue") || has("ui") -> put("U", 2)
                has("ie") -> put("E", 2)
                has("ar") && !isVowel(at(i + 2)) -> put(if (syllableBefore()) "@r" else "Ar", 2)
                has("or") && !isVowel(at(i + 2)) -> put(if (syllableBefore()) "@r" else "Or", 2)
                (has("er") || has("ir") || has("ur") || has("yr")) && !isVowel(at(i + 2)) -> put("@r", 2)
                has("ere") && i + 3 == n -> put("Er", 3)
                has("ire") && i + 3 == n -> put("I@r", 3)
                (has("alk") || has("all") || has("alt") || has("ald")) && !syllableBefore() -> put("Ol", 2)
                c == 'e' && end -> { // silent, except as the only vowel; "-le" keeps a weak vowel before the l
                    if (!syllableBefore()) put("E", 1)
                    else {
                        if (n >= 3 && w[n - 2] == 'l' && at(n - 3) !in VOWEL_LETTERS && out.endsWith("l")) out.insert(out.length - 1, '@')
                        i++
                    }
                }
                c == 'e' && i == n - 2 && at(i + 1) == 's' && syllableBefore() -> put(if (out.last() in "szSJC") "i" else "", 1)
                c == 'a' && end -> put("@", 1)
                c == 'o' && end -> put(if (n == 2) "U" else "Q", 1)
                c == 'i' && end -> put("E", 1)
                c == 'y' && i == 0 && at(1) in "aeiou" -> put("y", 1)
                c == 'y' && end -> put(if (syllableBefore()) "E" else "I", 1)
                c in "aeiouy" && long() -> put(mapOf('a' to "Y", 'e' to "E", 'i' to "I", 'o' to "Q", 'u' to "U", 'y' to "I").getValue(c), 1)
                c in "aeou" && syllableBefore() && i == n - 2 && at(i + 1) in "nmlt" -> put("@", 1)
                c == 'y' -> put("i", 1)
                c == 'c' -> put(if (at(i + 1) in "eiy") "s" else "k", 1)
                c == 'g' && at(i + 1) == 'e' && i > 0 && i + 2 >= n - 1 -> put("J", 1)
                c == 'j' -> put("J", 1)
                c == 'x' -> put("ks", 1)
                c == 'q' -> put("k", 1)
                c == 's' && i > 0 && at(i - 1) in VOWEL_LETTERS && at(i + 1) in "aeiouy" -> put("z", 1)
                c == 's' && end && i > 0 && at(i - 1) !in "ptkfcsu" -> put("z", 1)
                else -> put(c.toString(), 1)
            }
        }
        return out.toString()
    }

    // ---- distance between sounds ----

    /** 100 = one clearly wrong consonant. */
    private val index = IntArray(128) { SYMBOLS.indexOf(it.toChar()) } // digits and anything else: -1
    private const val OTHER = SYMBOLS.length
    private const val SIZE = OTHER + 1
    private val change = Array(SIZE) { IntArray(SIZE) { 110 } }
    private val leaveOut = IntArray(SIZE) { 75 }

    init {
        fun near(cost: Int, vararg pairs: String) = pairs.forEach { p ->
            change[index[p[0].code]][index[p[1].code]] = cost
            change[index[p[1].code]][index[p[0].code]] = cost
        }
        near(30, "pb", "td", "kg", "fv", "sz", "Tf", "CJ", "nN")
        near(40, "mn", "Tv", "Td", "sS", "SC", "gJ", "zJ", "SJ")
        near(50, "Tt", "Ts", "Ct", "Jd", "bv", "lw", "rw", "wv", "mN", "Tz", "yJ", "zS")
        near(60, "pt", "kt", "pk", "bd", "gd", "fp", "lr", "hf", "hT", "sf", "Cs", "Ck", "nl", "nd", "mb", "sC")
        // Vowels lie on a map of how open and how far back they are; close ones are easily confused.
        val map = mapOf(
            'E' to (1.0 to 0.0), 'i' to (.8 to .15), 'e' to (.5 to .15), 'a' to (.1 to .25), 'A' to (.0 to .7), 'o' to (.2 to 1.0),
            'O' to (.4 to 1.0), 'u' to (.3 to .55), 'U' to (.9 to .9), '@' to (.5 to .5), 'Y' to (.6 to .1), 'I' to (.3 to .35),
            'W' to (.25 to .6), 'Q' to (.6 to .9), 'X' to (.55 to .8),
        )
        for ((a, x) in map) for ((b, y) in map) {
            val far = kotlin.math.hypot(x.first - y.first, x.second - y.second)
            val cost = if (a == b) 0 else (12 + 45 * far).toInt()
            change[index[a.code]][index[b.code]] = if (a == '@' || b == '@') cost * 7 / 10 else cost
        }
        for (i in 0 until OTHER) change[i][i] = 0
        for (v in VOWELS) leaveOut[index[v.code]] = 50
        for (v in VOWELS) for (g in "wyr") { change[index[v.code]][index[g.code]] = 65; change[index[g.code]][index[v.code]] = 65 }
        mapOf('@' to 20, 'i' to 40, 'h' to 35, 'r' to 25, 't' to 50, 'd' to 50, 'l' to 55, 'w' to 40, 'y' to 30, 's' to 60, 'z' to 55)
            .forEach { (c, cost) -> leaveOut[index[c.code]] = cost }
        leaveOut[OTHER] = 150
        for (i in 0 until OTHER) { change[i][OTHER] = 200; change[OTHER][i] = 200 }
        change[OTHER][OTHER] = 0 // digits only meet themselves in practice; numbers are handled apart
    }

    /** Sounds as table indices, ready for [distance] and [Index]. */
    fun encode(sound: String): ByteArray = ByteArray(sound.length) {
        val c = sound[it].code
        (if (c < 128 && index[c] >= 0) index[c] else OTHER).toByte()
    }

    /**
     * The cost of losing or adding [sound] after [before] (-1 at the start). A t, d, p or k next to
     * another consonant is easily lost or imagined: "Storrington" / "sorrington", "Sompting" / "somting".
     */
    private fun lost(sound: Int, before: Int): Int =
        if (before in 0 until OTHER && sound < OTHER && SYMBOLS[sound] in "tdpk" && SYMBOLS[before] in "smnNlfpk") 30 else leaveOut[sound]

    /** The same for every sound that was heard. */
    private fun extras(heard: ByteArray) = IntArray(heard.size) { lost(heard[it].toInt(), if (it > 0) heard[it - 1].toInt() else -1) }

    /** Fills [next], the row for one more sound of a name, and returns its least value. */
    private fun step(previous: IntArray, next: IntArray, sound: Int, before: Int, heard: ByteArray, extra: IntArray): Int {
        val row = change[sound]
        val drop = lost(sound, before)
        next[0] = previous[0] + drop
        var least = next[0]
        for (j in 1..heard.size) {
            val h = heard[j - 1].toInt()
            var best = previous[j - 1] + row[h]
            val a = previous[j] + drop
            if (a < best) best = a
            val b = next[j - 1] + extra[j - 1]
            if (b < best) best = b
            next[j] = best
            if (best < least) least = best
        }
        return least
    }

    private fun firstRow(extra: IntArray, row: IntArray) {
        row[0] = 0
        for (j in 1..extra.size) row[j] = row[j - 1] + extra[j - 1]
    }

    /** How far apart two sounds are, or [limit] + 1 when it is more than that. 100 = one clearly wrong consonant. */
    fun distance(name: ByteArray, heard: ByteArray, limit: Int): Int {
        var previous = IntArray(heard.size + 1)
        var next = IntArray(heard.size + 1)
        val extra = extras(heard)
        firstRow(extra, previous)
        for (i in name.indices) {
            if (step(previous, next, name[i].toInt(), if (i > 0) name[i - 1].toInt() else -1, heard, extra) > limit) return limit + 1
            val t = previous; previous = next; next = t
        }
        return minOf(previous[heard.size], limit + 1)
    }

    /**
     * Many names searched at once. Kept sorted, so names that begin alike share the work and a
     * beginning that is already too far off is skipped with everything that starts with it.
     */
    class Index(entries: List<Pair<String, Int>>) {
        private val owners: IntArray
        private val starts: IntArray
        private val sounds: ByteArray
        private val shared: ByteArray
        private val longest: Int
        val size: Int get() = owners.size

        /** Memory held, for reporting. */
        val bytes: Int get() = owners.size * 4 + starts.size * 4 + sounds.size + shared.size

        init {
            val sorted = entries.map { encode(it.first).let { e -> if (e.size > 120) e.copyOf(120) else e } to it.second }
                .sortedWith { a, b -> compare(a.first, b.first) }
            owners = IntArray(sorted.size) { sorted[it].second }
            starts = IntArray(sorted.size + 1)
            shared = ByteArray(sorted.size)
            for (i in sorted.indices) starts[i + 1] = starts[i] + sorted[i].first.size
            sounds = ByteArray(starts.last())
            for (i in sorted.indices) {
                sorted[i].first.copyInto(sounds, starts[i])
                if (i > 0) shared[i] = common(sorted[i - 1].first, sorted[i].first).toByte()
            }
            longest = sorted.maxOfOrNull { it.first.size } ?: 0
        }

        private fun compare(a: ByteArray, b: ByteArray): Int {
            for (i in 0 until minOf(a.size, b.size)) if (a[i] != b[i]) return a[i] - b[i]
            return a.size - b.size
        }

        private fun common(a: ByteArray, b: ByteArray): Int {
            var i = 0
            while (i < a.size && i < b.size && a[i] == b[i]) i++
            return i
        }

        /** Calls [found] with the owner and distance of every name within [limit] of [heard]. */
        fun search(heard: ByteArray, limit: Int, found: (owner: Int, distance: Int) -> Unit) {
            val rows = Array(longest + 1) { IntArray(heard.size + 1) }
            val extra = extras(heard)
            firstRow(extra, rows[0])
            var dead = Int.MAX_VALUE // names sharing this many sounds with the last one are already too far off
            for (i in owners.indices) {
                val same = shared[i].toInt()
                if (same >= dead) continue
                dead = Int.MAX_VALUE
                val start = starts[i]
                val length = starts[i + 1] - start
                for (d in same until length) {
                    if (step(rows[d], rows[d + 1], sounds[start + d].toInt(), if (d > 0) sounds[start + d - 1].toInt() else -1, heard, extra) > limit) {
                        dead = d + 1
                        break
                    }
                }
                if (dead == Int.MAX_VALUE && rows[length][heard.size] <= limit) found(owners[i], rows[length][heard.size])
            }
        }
    }
}
