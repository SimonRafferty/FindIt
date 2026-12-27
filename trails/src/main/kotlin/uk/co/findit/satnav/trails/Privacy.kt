package uk.co.findit.satnav.trails

import uk.co.findit.satnav.core.Flat

/** What the user agrees to send along. Everything is left out unless chosen. */
data class ShareChoice(
    /** When each point was passed, and when the trail was made. */
    val times: Boolean = false,
    /** Of recordings: FindIt names them after the roads where they began. */
    val names: Boolean = false,
    /** The first and the last 200 m of recordings. */
    val ends: Boolean = false,
    /** A tour's stops, which come from the favourites and previous destinations. */
    val stops: Boolean = false,
)

/** Takes out of trails and tours what would tell others where somebody lives, and when they were away. */
internal object Privacy {
    /** The trail to send, or null when nothing is left of it. [n]: its number, for a new name. */
    fun trail(t: MyTrail, c: ShareChoice, n: Int, nowMillis: Long): MyTrail? {
        val own = t.origin == TrailOrigin.RECORDED
        var out = t
        if (own && !c.ends) {
            val segments = cutStart(cutStart(t.segments).asReversed().map { it.asReversed() }).asReversed().map { it.asReversed() }
            if (segments.sumOf { s -> Flat.length(s.map { it.at }) } < LEAST_M) return null
            // The fitted line has the ends as well.
            out = out.copy(segments = segments, matched = null)
        }
        if (own && !c.names) out = out.copy(name = "Recorded trail $n")
        if (!c.times) out = out.copy(segments = out.segments.map { s -> s.map { it.copy(utcMillis = null) } }, createdMillis = nowMillis, addedMillis = nowMillis, extra = out.extra.filterKeys { "time" !in it.lowercase() })
        return out
    }

    /** Leaves out everything until it is first 200 m away from where it began, as the crow flies. */
    private fun cutStart(segments: List<List<TrailPoint>>): List<List<TrailPoint>> {
        val start = segments.firstOrNull { it.isNotEmpty() }?.first()?.at ?: return emptyList()
        var away = false
        return segments.map { s -> s.filter { p -> away = away || Flat.metres(start, p.at) >= CUT_M; away } }.filter { it.size > 1 }
    }

    /** [sent]: the trails that go along, by their ids. Lanes that don't go leave the tour. */
    fun tour(t: Tour, c: ShareChoice, sent: Map<String, MyTrail>, nowMillis: Long): Tour = t.copy(
        createdMillis = if (c.times) t.createdMillis else nowMillis,
        items = t.items.mapNotNull { item ->
            when (item) {
                is TourItem.Stop -> item.takeIf { c.stops }
                is TourItem.Lane -> if (item.ref is TrailRef.Mine) sent[item.ref.id]?.let { item.copy(name = it.name) } else item
            }
        },
    )

    private const val CUT_M = 200.0
    private const val LEAST_M = 100.0
}
