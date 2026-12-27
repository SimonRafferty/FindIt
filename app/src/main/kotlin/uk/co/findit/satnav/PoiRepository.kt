package uk.co.findit.satnav

import android.content.Context
import android.util.Log
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.core.Category
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.core.Found
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Listed
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.PoiDatabase
import uk.co.findit.satnav.core.Search
import uk.co.findit.satnav.core.SearchResult
import uk.co.findit.satnav.core.Vehicle

/**
 * Reads pois.sqlite: the one from the installed map data, or else the one in the app's external
 * files folder, where version 0.2 kept it and `adb push` can put it. The SQLite
 * library is the bundled one, because Android's own doesn't promise R-tree on every version.
 *
 * The file can be overwritten under our feet, so every read is guarded: a database error closes it
 * and reports it as damaged, and it is opened again once the file changes.
 */
class PoiRepository(private val context: Context, private val data: MapData) {
    data class Status(val ready: Boolean, val text: String, val builtOn: LocalDate? = null)

    class Answer(val status: Status, val rows: List<Listed>)

    private val legacy = File(context.getExternalFilesDir(null) ?: context.filesDir, FILE_NAME)
    private val file: File get() = data.folder(DataPart.PLACES)?.let { File(it, FILE_NAME) } ?: legacy

    // The connection isn't thread-safe: everything runs one at a time.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val thread: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var database: PoiDatabase? = null
    private var openedStamp = ""
    private var damagedStamp = ""

    /** (Re)opens the database if the file has appeared or changed. */
    suspend fun refresh(): Status = withContext(thread) { openIfChanged() }

    suspend fun search(search: Search, allKinds: Boolean): Answer = withContext(thread) {
        val status = openIfChanged()
        val open = database ?: return@withContext Answer(status, emptyList())
        try {
            val rows = if (allKinds) {
                open.allKinds(search)
            } else {
                open.nearest(search).map { Listed(it, search.category) }
            }
            Answer(status, rows)
        } catch (e: Exception) {
            Log.w(TAG, "Place data failed during a search", e)
            damagedStamp = openedStamp
            close()
            Answer(Status(false, DAMAGED), emptyList())
        }
    }

    /** What is known of places that were found by name, by their ids in the search data. */
    suspend fun known(results: List<SearchResult>, search: Search): Map<Long, PoiDatabase.Known> = withContext(thread) {
        openIfChanged()
        val out = HashMap<Long, PoiDatabase.Known>()
        try {
            for (r in results) {
                currentCoroutineContext().ensureActive() // typed on: nobody wants the rest
                database?.known(r.at, r.name.takeIf { it != r.type }, KINDS[r.type] ?: continue, search)?.let { out[r.id ?: return@let] = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Place data failed during a search", e)
        }
        out
    }

    /** Car parks near a place, that suit the vehicle ("Park nearby"). */
    suspend fun parkingNear(place: LatLon, vehicle: Vehicle, local: LocalDateTime?): List<Found> = withContext(thread) {
        openIfChanged()
        try {
            database?.parkingNear(place, vehicle, local).orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Place data failed during a search", e)
            emptyList()
        }
    }

    /** Which places are car parks, fuel stations or chargers, and which have a car park of their own. Without place data: none that is known. */
    suspend fun marked(places: List<Place>): List<Place> = withContext(thread) {
        openIfChanged()
        try {
            places.map { p ->
                val driveIn = p.driveIn || database?.isDrivenInto(p.at) == true
                p.copy(driveIn = driveIn, carPark = if (driveIn || p.area || p.lane != null) null else database?.carParkOf(p.name, p.at))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Place data failed during a search", e)
            places
        }
    }

    /** New place data has been installed: the old file goes, 0.2's included. */
    suspend fun reload() = withContext(thread) {
        close()
        damagedStamp = ""
        if (file != legacy) legacy.delete()
    }

    private fun open(path: File): PoiDatabase {
        val connection = BundledSQLiteDriver().open(path.absolutePath, SQLITE_OPEN_READONLY)
        return try {
            PoiDatabase(connection)
        } catch (e: Exception) {
            connection.close()
            throw e
        }
    }

    private fun openIfChanged(): Status {
        if (!file.exists()) {
            close()
            return Status(false, "No place data. Import it in Settings, Import and share.")
        }
        val stamp = "${file.path}:${file.length()}:${file.lastModified()}"
        if (stamp == damagedStamp) return Status(false, DAMAGED)
        if (stamp != openedStamp) {
            close()
            try {
                database = open(file)
                openedStamp = stamp
            } catch (e: Exception) {
                Log.w(TAG, "Place data can't be opened", e)
                return Status(false, DAMAGED)
            }
        }
        val meta = database!!.meta
        return Status(
            true,
            "Places: ${meta["region"] ?: "unknown region"}, OSM ${meta["osm_timestamp"]?.take(10) ?: "?"}",
            meta["built_utc"]?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
        )
    }

    fun attribution(): String =
        runCatching { database?.meta?.get("attribution") }.getOrNull() ?: "© OpenStreetMap contributors (ODbL)"

    private fun close() {
        runCatching { database?.close() }
        database = null
        openedStamp = ""
    }

    private companion object {
        const val FILE_NAME = "pois.sqlite"
        const val TAG = "FindIt"
        /** What the search data calls them. A bakery or a café can be either. */
        val KINDS = mapOf(
            "Fuel" to listOf(Category.FUEL), "EV charging" to listOf(Category.CHARGING), "Toilets" to listOf(Category.TOILETS),
            "Car park" to listOf(Category.PARKING), "Fast food" to listOf(Category.FAST_FOOD, Category.COFFEE),
            "Cafe" to listOf(Category.COFFEE, Category.FAST_FOOD), "Bakery shop" to listOf(Category.COFFEE, Category.FAST_FOOD),
        )
        const val DAMAGED = "Place data is damaged. Import it again."
    }
}
