package uk.co.findit.satnav.core

import java.text.Normalizer

/** Folding and spelling help for the search box: must match `fold` in pipeline/mapsearch/common.py exactly. */
object SearchText {
    private const val APOSTROPHES = "'’‘ʼ`´′"
    private val DOUBLED = Regex("(.)\\1")
    private val MARKS = Regex("\\p{M}")

    /** Lower case, no accents, no apostrophes, words separated by one space. */
    fun fold(text: String): String {
        val lower = text.filter { it !in APOSTROPHES }.lowercase(java.util.Locale.ROOT).replace("ß", "ss")
        val plain = MARKS.replace(Normalizer.normalize(lower, Normalizer.Form.NFKD), "")
        val out = StringBuilder(plain.length)
        for (c in plain) {
            if (c in APOSTROPHES) continue
            if (c.isLetterOrDigit()) out.append(c) else if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
        }
        return out.toString().trimEnd()
    }

    /** A rough phonetic form, so "campsight" is close to "campsite". */
    fun soundsLike(word: String): String =
        DOUBLED.replace(word.replace("ight", "ite").replace("ph", "f").replace("ck", "k"), "$1")

    /** Damerau-Levenshtein distance, giving up (limit + 1) as soon as it must exceed [limit]. */
    fun editDistance(a: String, b: String, limit: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > limit) return limit + 1
        var before: IntArray? = null
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            var least = i
            for (j in 1..b.length) {
                var cost = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + if (a[i - 1] != b[j - 1]) 1 else 0)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) cost = minOf(cost, before!![j - 2] + 1)
                current[j] = cost
                least = minOf(least, cost)
            }
            if (least > limit) return limit + 1
            before = previous
            previous = current
        }
        return previous[b.length]
    }
}
