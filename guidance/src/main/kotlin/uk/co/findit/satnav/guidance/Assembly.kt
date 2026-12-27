package uk.co.findit.satnav.guidance

/**
 * How a sentence becomes sound, whichever voice there is by then: from pieces that are there ([assemble]: whole, or without
 * its names), or else made ([make]). The voice can change while a sentence is being made, when memory gets short: then it is
 * done again with the new one, so that it is never lost.
 */
fun <V : Any, S : Any> soundOf(voice: () -> V?, assemble: (V) -> S?, make: (V) -> S?): S? {
    repeat(3) {
        val v = voice() ?: return null
        (assemble(v) ?: make(v))?.let { return it }
        if (voice() === v) return null
    }
    return null
}
