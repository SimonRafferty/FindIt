package uk.co.findit.satnav.online

import uk.co.findit.satnav.core.LatLon

internal object Lines {
    /** Pieces that touch, given in any order and either way round, as longer lines. It stops where three or more meet. */
    fun joined(pieces: List<List<LatLon>>): List<List<LatLon>> {
        val left = pieces.filter { it.size > 1 && it.first() != it.last() }.distinctBy { setOf(it.first(), it.last()) }.toMutableList()
        val ends = left.flatMap { listOf(it.first(), it.last()) }.groupingBy { it }.eachCount()
        val out = ArrayList<List<LatLon>>()
        while (left.isNotEmpty()) {
            var line = left.removeAt(0)
            // First on from its end, then the same from its other end.
            repeat(2) {
                while (ends[line.last()] == 2) {
                    val i = left.indexOfFirst { it.first() == line.last() || it.last() == line.last() }
                    if (i < 0) break
                    val more = left.removeAt(i)
                    line = line + (if (more.first() == line.last()) more else more.reversed()).drop(1)
                }
                line = line.reversed()
            }
            out.add(line)
        }
        return out
    }
}
