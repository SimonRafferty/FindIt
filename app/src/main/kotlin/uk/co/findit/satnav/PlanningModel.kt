package uk.co.findit.satnav

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.core.Favourite
import uk.co.findit.satnav.core.Favourites
import uk.co.findit.satnav.core.Fixed
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Listed
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.PlanDraft
import uk.co.findit.satnav.core.PlanningPause
import uk.co.findit.satnav.core.SearchResult
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.SearchDatabase
import uk.co.findit.satnav.online.DeviceCopy
import uk.co.findit.satnav.trails.TrailRow

/** A question over the planning screen or the map. */
sealed class Ask {
    /** Add as waypoint / Set as destination / Save as favourite. */
    class Choose(val place: Place, val note: String?, val state: PlaceState? = null) : Ask()
    /** Which of the five slots? */
    class Slot(val place: Place) : Ask()
    /** That favourite has a place already: it would be lost. */
    class Replace(val slot: Int, val place: Place) : Ask()
    class DeleteFavourite(val slot: Int) : Ask()
    class DeleteRecent(val place: Place) : Ask()
    class Rename(val slot: Int, val text: String) : Ask()
}

/** What has just happened to a favourite. It goes away by itself. */
class SavedFavourite(val slot: Int, val text: String, val failed: Boolean)

/** What the places data and the fuel prices say about a search result. */
class PlaceState(val row: Listed, val shut: Boolean, val price: OnlineModel.PriceTag?)

/** The route planning screen: favourites, previous destinations, search and waypoints. */
class PlanningModel(
    private val scope: CoroutineScope,
    private val store: Store,
    private val search: SearchRepository,
    private val trip: TripModel,
    private val here: () -> LatLon?,
    private val close: () -> Unit,
    /** Said over the map, when no page with the favourites is open. */
    private val tell: (String) -> Unit,
    /** Said aloud, as the answer to something pressed. */
    private val confirm: (String) -> Unit,
    /** Open or not, prices, heights: by the ids of the results. */
    private val states: suspend (List<SearchResult>) -> Map<Long, PlaceState>,
    /** The green lanes near a place, nearest first; none while they are switched off. */
    private val lanesNear: suspend (LatLon) -> List<TrailRow>,
    /** Shows a lane on the map, with everything about it. */
    private val showLane: (TrailRow) -> Unit,
) {
    val pause = PlanningPause(store.plan)

    private var plan by mutableStateOf(pause.draft ?: PlanDraft())
    /** On the favourites page: the search for a favourite's place, which leaves a plan under way alone. */
    private var seek by mutableStateOf<PlanDraft?>(null)
    /** The favourite it is for. */
    private var seekFor = 0
    /** It was empty and was tapped to go there: once it has its place, what to do with it is asked. */
    private var thenUse = false
    /** For the search page: the name of the favourite a place is looked for. */
    val seekName: String? get() = if (seek != null) favourites[seekFor].name else null
    val draft: PlanDraft get() = seek ?: plan
    /** For the main screen: "Planning paused", and "Resume plan" on the New button. */
    var paused by mutableStateOf(pause.paused)
        private set
    var pausedLong by mutableStateOf(pause.long)
        private set
    var ask by mutableStateOf<Ask?>(null)
        private set
    var favourites by mutableStateOf(store.favourites)
        private set
    /** Favourites of another device took the place of these: "Undo" is offered. */
    var canUndoTake by mutableStateOf(store.favouritesBefore != null)
        private set
    var saved by mutableStateOf<SavedFavourite?>(null)
        private set
    private var savedJob: Job? = null
    /** A place chosen by a long press on the map: that it has been saved is also said aloud. */
    private var fromMap: Place? = null
    /** Favourites are written one after the other. */
    private val writing = Mutex()
    var results by mutableStateOf<List<SearchResult>>(emptyList())
        private set
    /** For those of the [results] that are in the places data. They come a moment after the results. */
    var known by mutableStateOf<Map<Long, PlaceState>>(emptyMap())
        private set
    /** Those of the [results] that are green lanes. */
    var lanes by mutableStateOf<Map<SearchResult, TrailRow>>(emptyMap())
        private set
    /** A lane from the results is shown on the map: closing it leads back to them. */
    var laneShown = false
        private set
    /** Said in place of the results. */
    var searchNote by mutableStateOf<String?>(null)
        private set
    var searching by mutableStateOf(false)
        private set
    var keysShown by mutableStateOf(true)
    private var searchJob: Job? = null

    /** New, or Resume plan. */
    fun open() {
        endSeek()
        if (pause.draft == null) {
            val r = trip.remaining
            val waypoints = r?.stops?.dropLast(1)?.map { it.wanted }.orEmpty()
            change(PlanDraft(waypoints, r?.stops?.last()?.wanted, fromRoute = waypoints.size))
        } else {
            pause.resume()
            follow()
            if (draft.searching && results.isEmpty()) look()
        }
        sync()
    }

    /** Returns true when the screen should be showing. */
    fun update(moving: Boolean, elapsed: Long): Boolean = pause.update(moving, elapsed).also {
        if (it) follow()
        if (it && draft.searching && results.isEmpty() && searchJob == null) look()
        sync()
    }

    /** What is left of the route being driven; empty without one. */
    private val stops: List<Place> get() = trip.remaining?.stops?.map { it.wanted }.orEmpty()

    /** The route has gone on while the plan was paused. */
    private fun follow() {
        val new = stops.takeIf { it.isNotEmpty() }?.let(plan::followed) ?: return
        if (new == plan) return
        plan = new
        pause.draft = new
        store.plan = new
    }

    /** Is there anything for "Update route" to do? */
    val changed: Boolean get() = stops.let { it.isNotEmpty() && plan.followed(it).differs(it) }

    private fun sync() {
        paused = pause.paused
        pausedLong = pause.long
    }

    private fun change(new: PlanDraft) {
        if (seek != null) {
            seek = new
            return
        }
        plan = new
        if (pause.draft == null || !pause.paused) pause.begin(new)
        store.plan = new
    }

    /** Finished with, or given up. */
    fun finish() {
        pause.end()
        store.plan = null
        plan = PlanDraft()
        results = emptyList()
        searchNote = null
        searchJob?.cancel()
        ask = null
        sync()
        close()
    }

    fun back() {
        when {
            ask != null -> ask = null
            seek != null -> endSeek()
            draft.searching -> change(draft.copy(searching = false))
            else -> finish()
        }
    }

    // ---- search ----

    fun startSearch() {
        keysShown = true
        change(draft.copy(searching = true))
    }

    fun type(text: String) {
        change(draft.copy(typed = text.take(80), firstRow = 0))
        look()
    }

    fun scrolledTo(row: Int) {
        if (row != draft.firstRow) change(draft.copy(firstRow = row))
    }

    private fun look() {
        searchJob?.cancel()
        val text = draft.typed.trim()
        if (text.length < 2) {
            results = emptyList()
            searchNote = null
            searching = false
            return
        }
        searching = true
        searchJob = scope.launch {
            delay(150) // still typing?
            val from = here()
            val began = SystemClock.elapsedRealtime()
            // Without a position nothing can be sorted by distance: the middle of the country stands in.
            val at = from ?: LatLon(52.5, -1.5)
            val found = HashMap<TrailRow, SearchResult>()
            // A favourite is one place, not a lane.
            when (val answer = search.search(text, at, if (seek != null) null else { w -> lanesNear(w.at).map { row -> laneResult(row, w, at).also { found[row] = it } } })) {
                is SearchRepository.Answer.Results -> {
                    // Their correction may have been added since.
                    lanes = answer.rows.filter { it.kind == SearchDatabase.LANE }.associateWith { r -> found.entries.first { it.value.copy(corrected = r.corrected) == r }.key }
                    results = answer.rows
                    val corrected = answer.rows.firstOrNull()?.corrected
                    searchNote = when {
                        answer.rows.isEmpty() -> "Nothing found"
                        corrected != null && answer.rows.any { it.corrected == null } -> "“$corrected” is nearer than “$text”: both are shown"
                        corrected != null -> "Nothing found for “$text”. Showing “$corrected”"
                        else -> null
                    }
                    Log.i("FindIt", "Search of ${text.length} characters: ${answer.rows.size} results in ${SystemClock.elapsedRealtime() - began} ms")
                }
                is SearchRepository.Answer.Failed -> {
                    results = emptyList()
                    searchNote = answer.why
                }
            }
            searching = false
            known = states(results)
        }
    }

    private fun laneResult(row: TrailRow, wanted: SearchDatabase.LaneSearch, from: LatLon) = SearchResult(
        null, SearchDatabase.LANE, "Green lane", row.name, null, row.at, "Closed by order".takeIf { row.closed }, null, Flat.metres(from, row.at),
        near = wanted.place?.let { SearchResult.Near(it, row.distanceM) },
    )

    // ---- choosing ----

    /** The lane's own page has its warnings and the buttons to drive it. The search waits behind it. */
    private fun look(lane: TrailRow) {
        pause.setAside()
        sync()
        laneShown = true
        showLane(lane)
    }

    /** The page of that lane is closed. True: back to the results. */
    fun laneClosed(): Boolean = laneShown.also { laneShown = false }

    /** That lane is driven. The search is over, but not stops that were being put together. */
    fun laneDriven() {
        if (laneClosed() && draft.added.isEmpty() && !changed) finish()
    }

    fun choose(r: SearchResult) {
        lanes[r]?.let { return look(it) }
        val place = Place(r.title, r.at, r.context, r.area)
        if (seek != null) askToSave(seekFor, place) else ask = Ask.Choose(place, r.note, r.id?.let { known[it] })
    }

    fun choose(place: Place) {
        ask = Ask.Choose(place, null)
    }

    fun dismiss() {
        ask = null
    }

    fun addWaypoint(place: Place) {
        ask = null
        change(draft.copy(waypoints = draft.waypoints + place, searching = false, typed = "", firstRow = 0))
        results = emptyList()
    }

    /**
     * What "Undo waypoint" takes away: the last of the waypoints, a green lane as a whole. The start of the lane that is the
     * destination isn't a waypoint to the driver. Null: there is nothing to undo.
     */
    val undoable: IntRange?
        get() {
            val all = draft.waypoints
            val last = all.indices.lastOrNull { i -> draft.destination?.let { trip.sameLane(all[i], it) } != true } ?: return null
            return if (last > 0 && trip.sameLane(all[last - 1], all[last])) last - 1..last else last..last
        }

    fun undoWaypoint() {
        undoable?.let { change(draft.without(it)) }
    }

    fun setDestination(place: Place) {
        val waypoints = draft.added
        finish()
        trip.setDestination(place, waypoints)
    }

    fun updateRoute() {
        val waypoints = draft.waypoints
        finish()
        trip.updateWaypoints(waypoints)
    }

    // ---- favourites ----

    /** What to do with it; an empty one is given its place first. */
    fun tapFavourite(slot: Int) {
        val place = favourites[slot].place
        if (place != null) return use(slot, place)
        seekFavourite(slot)
        thenUse = true
    }

    private fun use(slot: Int, place: Place) = choose(place.copy(name = favourites[slot].name, detail = place.name))

    fun askSlot(place: Place, pressedOnMap: Boolean = false) {
        fromMap = place.takeIf { pressedOnMap }
        ask = Ask.Slot(place)
    }

    /** Its place is looked for on the search page, for the favourites page. */
    fun seekFavourite(slot: Int) {
        endSeek()
        saved = null
        seekFor = slot
        thenUse = false
        seek = PlanDraft(searching = true)
        keysShown = true
    }

    val seeking: Boolean get() = seek != null

    /** The favourites page, or its search, is closed. */
    fun endSeek() {
        if (seek == null) return
        seek = null
        searchJob?.cancel()
        searching = false
        results = emptyList()
        searchNote = null
    }

    /** Asks first when the favourite has another place already. */
    fun askToSave(slot: Int, place: Place) {
        if (favourites[slot].place.let { it == null || it == place }) saveTo(slot, place) else ask = Ask.Replace(slot, place)
    }

    /** Afterwards the favourites are in view, with what has been saved marked. */
    fun saveTo(slot: Int, place: Place) {
        ask = null
        if (seek != null && thenUse) use(slot, place)
        endSeek()
        if (draft.searching) change(draft.copy(searching = false))
        save(slot, { "Saved to ${it[slot].name}" }, aloud = Fixed.savedAs(slot).takeIf { place === fromMap }) { Favourites.set(it, slot, place) }
    }

    fun askDeleteFavourite(slot: Int) {
        if (favourites[slot].place != null) ask = Ask.DeleteFavourite(slot)
    }

    fun deleteFavourite(slot: Int) {
        ask = null
        val name = favourites[slot].name
        save(slot, { "$name is cleared" }) { Favourites.delete(it, slot) }
    }

    fun askRename(slot: Int) {
        ask = Ask.Rename(slot, favourites[slot].name)
    }

    fun typeName(text: String) {
        (ask as? Ask.Rename)?.let { ask = Ask.Rename(it.slot, text.take(20)) }
    }

    fun rename() {
        (ask as? Ask.Rename)?.let { r -> save(r.slot, { "Renamed to ${it[r.slot].name}" }) { Favourites.rename(it, r.slot, r.text) } }
        ask = null
    }

    fun forgetFavourites() {
        save(-1, { "The favourites are cleared" }) { Favourites.empty }
    }

    /** Those of the user's other device take their places; what was here is kept for one [undoTake]. False: nothing has changed. */
    suspend fun takeFavourites(new: List<Favourite>): Boolean = swap(before = { it }) { DeviceCopy.merged(it, new) }

    /** Back to how they were before that. */
    suspend fun undoTake(): Boolean = swap(before = { null }) { store.favouritesBefore ?: it }

    /** All of it or none, also when the page that asked for it is closed meanwhile: what is shown must be what was written. */
    private suspend fun swap(before: (List<Favourite>) -> List<Favourite>?, how: (List<Favourite>) -> List<Favourite>): Boolean = withContext(NonCancellable) {
        writing.withLock {
            val new = how(favourites)
            val undo = before(favourites)
            withContext(Dispatchers.IO) { store.saveFavourites(new, undo) }.also {
                if (it) {
                    favourites = new
                    canUndoTake = undo != null
                }
            }
        }
    }

    /** Shown as saved only once it has been written. What was kept for "Undo" goes: it would take this change away as well. */
    private fun save(slot: Int, said: (List<Favourite>) -> String, aloud: String? = null, how: (List<Favourite>) -> List<Favourite>) {
        scope.launch {
            writing.withLock {
                val new = how(favourites)
                val done = withContext(Dispatchers.IO) { store.saveFavourites(new, before = null) }
                if (done) {
                    favourites = new
                    canUndoTake = false
                }
                if (done && aloud != null) confirm(aloud)
                show(SavedFavourite(slot, if (done) said(new) else "That could not be saved. Is the storage of this device full?", !done))
            }
        }
    }

    private fun show(s: SavedFavourite) {
        saved = s
        tell(s.text)
        savedJob?.cancel()
        savedJob = scope.launch {
            delay(if (s.failed) 8000 else 4000)
            saved = null
        }
    }

    fun askDeleteRecent(place: Place) {
        ask = Ask.DeleteRecent(place)
    }

    fun deleteRecent(place: Place) {
        trip.forget(place)
        ask = null
    }
}
