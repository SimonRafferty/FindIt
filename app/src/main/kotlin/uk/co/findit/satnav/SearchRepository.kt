package uk.co.findit.satnav

import android.util.Log
import androidx.sqlite.SQLiteConnection
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.Described
import uk.co.findit.satnav.core.SpokenCommand
import uk.co.findit.satnav.core.SpokenFinder
import uk.co.findit.satnav.core.SpokenMatch
import uk.co.findit.satnav.core.SpokenPlaces
import uk.co.findit.satnav.core.SpokenSteps
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.SearchDatabase
import uk.co.findit.satnav.core.SearchResult

/** search.sqlite, one query at a time and off the UI thread. */
class SearchRepository(private val data: MapData) {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val thread = Dispatchers.IO.limitedParallelism(1)
    private var connection: SQLiteConnection? = null

    /** Checked between queries, so that typing on doesn't wait for a search nobody wants now. */
    private var keepGoing: () -> Unit = {}
    private var database: SearchDatabase? = null

    sealed class Answer {
        class Results(val rows: List<SearchResult>) : Answer()
        class Failed(val why: String) : Answer()
    }

    /** [lanes]: the green lanes near a place, for "Coldharbour green lane"; null leaves them out. */
    suspend fun search(text: String, here: LatLon, lanes: (suspend (SearchDatabase.LaneSearch) -> List<SearchResult>)? = null): Answer {
        val found = use { it.searchBox(text, here) }
        val wanted = if (lanes == null || found == null) null else use { it.lanesWanted(text, here) }
        val near = wanted?.let { lanes!!(it) }.orEmpty()
        return answer(if (near.isEmpty()) found else use { it.withLanes(found!!, near, wanted!!, here) })
    }

    private fun answer(rows: List<SearchResult>?): Answer = rows
        ?.let { Answer.Results(it) } ?: Answer.Failed(if (data.folder(DataPart.SEARCH) == null) MISSING else DAMAGED)

    private var spoken: SpokenPlaces? = null
    private fun spokenIn(connection: SQLiteConnection) = spoken ?: SpokenPlaces(connection) { keepGoing() }.also { spoken = it }

    /** For hands-free speech: the words for kinds of places, and by the way the towns by their sound, which takes a moment the first time. */
    suspend fun spokenWords(): Map<String, String> = use { spokenIn(connection!!).run { prepare(); categoryWords } }.orEmpty()

    private var finder: SpokenFinder? = null
    private fun finderIn(search: SearchDatabase) = finder ?: SpokenFinder(spokenIn(connection!!), search).also { finder = it }
    private var steps: SpokenSteps? = null

    /** For hands-free speech, one question at a time. Null: no search data. */
    suspend fun <T> step(what: (SpokenSteps) -> T): T? {
        val began = android.os.SystemClock.elapsedRealtime()
        return use { what(steps ?: SpokenSteps(spokenIn(connection!!), it).also { s -> steps = s }) }.also { Log.i("FindIt", "Speech step in ${android.os.SystemClock.elapsedRealtime() - began} ms") }
    }

    private var likely: Pair<LatLon, String>? = null

    /** What is likely to be said near here, for the recogniser. */
    suspend fun likely(here: LatLon): String {
        likely?.takeIf { uk.co.findit.satnav.core.Flat.metres(it.first, here) < 10_000 }?.let { return it.second }
        return use { SpokenFinder.likely(spokenIn(connection!!).also { s -> s.prepare() }, it, here) }?.also { likely = here to it }.orEmpty()
    }

    /** What the driver may have said, as the search box would find it, and by its sound. [route]: places along it count as near. */
    suspend fun match(c: SpokenCommand, here: LatLon, route: List<LatLon>): SpokenMatch? {
        val began = android.os.SystemClock.elapsedRealtime()
        return use { finderIn(it).find(c, here, route) }.also { Log.i("FindIt", "Matched by sound in ${android.os.SystemClock.elapsedRealtime() - began} ms: ${it?.sureness}") }
    }

    suspend fun describe(at: LatLon): Described? = use { it.describe(at) }

    /** For "close as possible", which runs on the routing thread. */
    fun streetPointsBlocking(at: LatLon, radiusM: Double) = kotlinx.coroutines.runBlocking { use { it.streetPoints(at, radiusM) } }.orEmpty()

    /** Named or numbered roads near a place, nearest first, with how far away they are: for naming a recording. */
    suspend fun streets(at: LatLon): List<Pair<String, Double>> =
        use { it.streetPoints(at, 300.0) }.orEmpty().map { it.name to uk.co.findit.satnav.core.Flat.metres(at, it.at) }

    suspend fun attribution(): String? = use { it.meta("attribution") }

    suspend fun reload() = withContext(thread) { close() }
    suspend fun opens(): Boolean = use { true } == true

    private suspend fun <T> use(query: (SearchDatabase) -> T): T? = withContext(thread) {
        val job = currentCoroutineContext()
        job.ensureActive()
        val folder = data.folder(DataPart.SEARCH) ?: return@withContext null
        try {
            keepGoing = { job.ensureActive() }
            val open = database ?: SearchDatabase(MapData.openDatabase(File(folder, MapData.SEARCH)).also { connection = it }) { keepGoing() }
                .also { database = it }
            query(open)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("FindIt", "Search failed", e)
            close()
            null
        }
    }

    private fun close() {
        runCatching { connection?.close() }
        connection = null
        database = null
        spoken = null
        finder = null
        steps = null
    }

    private companion object {
        const val MISSING = "There is no search data. Import it in Settings, Import and share."
        const val DAMAGED = "The search data can't be read. Import it again in Settings, Import and share."
    }
}
