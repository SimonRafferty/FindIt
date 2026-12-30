package uk.co.findit.satnav.online

/** A user's own key. Its text form hides it, so it can't slip into a log. */
class Secret(private val value: String) {
    fun reveal(): String = value
    override fun toString() = "(hidden)"

    companion object {
        /** What a user typed or pasted, or null when it can't be a key: it goes into a request header, so no odd characters. */
        fun typed(text: String): Secret? = text.trim().takeIf { t -> t.length in 8..512 && t.all { it.code in 0x21..0x7e } }?.let { Secret(it) }
    }
}

enum class KeyName(val id: String) {
    NATIONAL_HIGHWAYS("national-highways"), FUEL_FINDER_ID("fuel-finder-id"), FUEL_FINDER_SECRET("fuel-finder-secret"), TOMTOM("tomtom"),
}

interface KeyVault {
    operator fun get(name: KeyName): Secret?
    /** Null removes it. */
    operator fun set(name: KeyName, key: Secret?)
}

/** A service that gives out keys. Its keys only work together, so they are copied, replaced or left as one. */
enum class KeyProvider(
    val title: String, val names: List<KeyName>,
    /** May its keys go to the user's own other devices? Set to false if its terms turn out to forbid that. */
    val mayCopy: Boolean,
) {
    NATIONAL_HIGHWAYS("National Highways", listOf(KeyName.NATIONAL_HIGHWAYS), mayCopy = true),
    FUEL_FINDER("Fuel Finder", listOf(KeyName.FUEL_FINDER_ID, KeyName.FUEL_FINDER_SECRET), mayCopy = true),
    TOMTOM("TomTom", listOf(KeyName.TOMTOM), mayCopy = true),
}

/** All of the provider's keys, or null when one is missing. */
fun KeyVault.of(p: KeyProvider): Map<KeyName, Secret>? = p.names.mapNotNull { n -> this[n]?.let { n to it } }.toMap().takeIf { it.size == p.names.size }

/** All of them or none: if one can't be stored, what was there before comes back and the error goes on. */
fun KeyVault.put(p: KeyProvider, keys: Map<KeyName, Secret>) {
    val before = p.names.associateWith { this[it] }
    try {
        for (n in p.names) this[n] = keys.getValue(n)
    } catch (e: Exception) {
        for ((n, old) in before) runCatching { this[n] = old }
        throw e
    }
}
