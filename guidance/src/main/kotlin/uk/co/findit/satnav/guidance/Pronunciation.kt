package uk.co.findit.satnav.guidance

/**
 * Names that the voices would say wrongly, and how to spell them so that they are said well: lines of "Towcester = Toaster"
 * (app/src/main/assets/pronunciation.txt), for all the voices alike. Only what is spoken changes, never what is shown.
 */
class Pronunciation(text: String) {
    private val said: Map<String, String> = text.lines().map { it.substringBefore('#').split('=') }.filter { it.size == 2 }
        .associate { (name, spoken) -> name.trim().lowercase() to spoken.trim() }.filter { (name, spoken) -> name.isNotEmpty() && spoken.isNotEmpty() }
    // The longest first, so that "Beaulieu Road" can have a line of its own beside "Beaulieu".
    private val names = if (said.isEmpty()) null else
        Regex("(?<![\\p{L}'])(${said.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }})(?![\\p{L}])", RegexOption.IGNORE_CASE)

    fun of(text: String): String = names?.replace(text) { said.getValue(it.value.lowercase()) } ?: text
}
