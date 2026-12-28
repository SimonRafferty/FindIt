package uk.co.findit.satnav.core

/** The last 25 destinations, newest first. Only final destinations go in (plan §6d). */
object RecentPlaces {
    const val MOST = 25
    private const val SAME_PLACE_M = 50.0

    fun add(list: List<Place>, new: Place): List<Place> =
        (listOf(new) + list.filter { Geo.distanceMetres(it.at, new.at) > SAME_PLACE_M }).take(MOST)
}

data class Favourite(val name: String, val place: Place?)

/** Five fixed slots. */
object Favourites {
    val empty = listOf("Home", "Work", "Fav 3", "Fav 4", "Fav 5").map { Favourite(it, null) }

    fun set(list: List<Favourite>, slot: Int, place: Place) = change(list, slot) { it.copy(place = place) }

    fun rename(list: List<Favourite>, slot: Int, name: String) =
        change(list, slot) { it.copy(name = name.trim().ifEmpty { "Fav ${slot + 1}" }) }

    /** The slot stays, with its plain name. */
    fun delete(list: List<Favourite>, slot: Int) = change(list, slot) { Favourite("Fav ${slot + 1}", null) }

    private fun change(list: List<Favourite>, slot: Int, how: (Favourite) -> Favourite) =
        list.mapIndexed { i, f -> if (i == slot) how(f) else f }
}

/** Everything on the planning screen that must survive a pause or a restart. */
data class PlanDraft(
    val waypoints: List<Place> = emptyList(),
    /** The active route's destination, if the screen was opened with one. */
    val destination: Place? = null,
    val searching: Boolean = false,
    val typed: String = "",
    val firstRow: Int = 0,
    /** How many of [waypoints] were taken from the route being guided. */
    val fromRoute: Int = 0,
) {
    /** "Set as destination" keeps only the waypoints added during this visit. */
    val added: List<Place> get() = waypoints.drop(fromRoute)

    /**
     * [stops]: what is left of the route being driven, its destination last. Waypoints taken from the route and passed since
     * go: they are not to come back by themselves.
     */
    fun followed(stops: List<Place>): PlanDraft {
        val left = waypoints.filterIndexed { i, w -> i >= fromRoute || stops.any { same(it, w) } }
        return copy(waypoints = left, fromRoute = fromRoute - (waypoints.size - left.size), destination = stops.lastOrNull() ?: destination)
    }

    /** Would "Update route" change anything? Not when something has been changed and changed back. */
    fun differs(stops: List<Place>): Boolean = (waypoints + listOfNotNull(destination)).let { mine -> mine.size != stops.size || mine.indices.any { !same(mine[it], stops[it]) } }

    private fun same(a: Place, b: Place) = a.at == b.at && a.name == b.name

    fun without(which: IntRange) = copy(waypoints = waypoints.filterIndexed { i, _ -> i !in which }, fromRoute = fromRoute - which.count { it < fromRoute })
}

/**
 * Whether planning is showing, paused or finished. Moving pauses it; stopping brings it back,
 * unless the vehicle was driven for more than five minutes: then "Resume plan" does.
 */
class PlanningPause(var draft: PlanDraft?) {
    /** Paused by moving off, or found in storage at the start. */
    var paused: Boolean = draft != null
        private set
    /** Too long ago to reopen by itself. */
    var long: Boolean = draft != null
        private set
    private var movingSince: Long? = null

    fun begin(new: PlanDraft) {
        draft = new
        paused = false
        long = false
    }

    fun resume() {
        paused = false
        long = false
        movingSince = null
    }

    /** The driver looks at something on the map meanwhile: only "Resume plan" brings it back. */
    fun setAside() {
        paused = true
        long = true
    }

    fun end() {
        draft = null
        paused = false
        long = false
    }

    /** Returns true when the planning screen should be showing. */
    fun update(moving: Boolean, now: Long): Boolean {
        if (draft == null) return false
        if (moving) {
            paused = true
            val since = movingSince ?: now.also { movingSince = it }
            if (now - since > LONG_DRIVE_MS) long = true
        } else {
            movingSince = null
            if (paused && !long) paused = false
        }
        return !paused
    }

    private companion object {
        const val LONG_DRIVE_MS = 5 * 60_000L
    }
}
