package uk.co.findit.satnav

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.online.DataUpdates
import uk.co.findit.satnav.online.OnlineError
import uk.co.findit.satnav.online.android.Online

/**
 * Map data, closures and orders from the owner's repository. The user asks for them with "Download maps"; where [ON], FindIt
 * also looks by itself. Downloaded while FindIt runs, and put in use only while nothing is being driven, planned or imported.
 * The old data stays until the new has been opened. Main thread only.
 * [reopen] makes the app use the new files of a part, and says whether they could be opened.
 */
class UpdatesModel(
    private val scope: CoroutineScope, private val data: MapData, private val internet: OnlineModel, private val store: Store,
    private val today: () -> LocalDate, private val utcNow: () -> Instant, private val reopen: suspend (DataPart) -> Boolean,
    /** After every try to put data in use, whether it worked or not. */
    private val swapped: () -> Unit,
) {
    /** For the page: what is going on, or how the last try ended. */
    var state by mutableStateOf<String?>(null)
        private set
    /** Bytes here and bytes in all; null while nothing is being fetched. */
    var progress by mutableStateOf<Pair<Long, Long>?>(null)
        private set
    /** The user pressed the button, and it isn't done yet. It goes on after a break in the connection, or another start of FindIt. */
    var asked by mutableStateOf(store.downloadingMaps)
        private set
    /** The connection is paid for by the amount: the user has to say that it may be used. */
    var costs by mutableStateOf(false)
        private set
    /** They have, for this download. */
    private var anyway = false
    /** Since the last look at the list. */
    private var pressed = false
    private var job: Job? = null
    private var swap: Job? = null
    val swapping: Boolean get() = swap?.isActive == true
    /** Something has arrived and waits for a quiet moment. */
    private var waiting = false
    private var triedAt = 0L

    /** Several times a second. [idle]: no route, no planning and no import. */
    fun tick(elapsed: Long, idle: Boolean) {
        if (!ON && !asked) return
        val o = internet.online ?: return
        if (job?.isActive == true || swapping) return
        if (waiting) {
            if (idle) putInUse(o)
            if (idle || asked) return
        }
        if (triedAt != 0L && elapsed - triedAt < if (asked) AGAIN_MS else EVERY_MS) return
        triedAt = elapsed
        val metered = internet.metered()
        costs = asked && metered == true && !anyway
        if (metered == null) {
            if (asked) state = "Waiting for a connection. What has arrived is kept."
            return
        }
        val byHand = asked
        val first = byHand && pressed
        pressed = false
        val large = !metered || byHand && anyway
        job = scope.launch {
            val job = coroutineContext
            val day = today()
            val now = utcNow()
            if (byHand && progress == null) state = "Looking at what there is…"
            withContext(Dispatchers.IO) {
                if (first) o.data.forgive()
                o.data.look(now, atOnce = first)
                val all = o.data.wanted(day, byHand).flatten()
                val here = o.data.ready(day, byHand).flatMap { it.keys }.map { it.part.fingerprint }.toHashSet()
                val total = all.sumOf { it.part.bytes }
                // Large: only where the amount costs nothing, or the user agreed. It stops when that changes, and goes on another time.
                if (large) o.data.fetch(now, day, {
                    job.ensureActive()
                    if (internet.metered().let { it == null || it && !(byHand && anyway) }) throw DataUpdates.Paused()
                }, byHand) { part, done ->
                    if (done >= part.bytes) here += part.fingerprint
                    val before = all.filter { it.part.fingerprint in here && it.part.fingerprint != part.fingerprint }.sumOf { it.part.bytes }
                    tell(if (done >= part.bytes) "Unpacking: ${part.part.title}" else "Downloading: ${part.part.title}", before + done, total)
                }
            }
            settle(o, day, byHand)
        }
    }

    /** "Download maps". [costly]: also over a connection that is paid for by the amount. */
    fun start(costly: Boolean = false) {
        anyway = costly
        costs = false
        pressed = true
        ask(true)
        triedAt = 0
        state = "Looking at what there is…"
    }

    /** What has arrived is kept for the next time. */
    fun stop() {
        job?.cancel()
        ask(false)
        costs = false
        waiting = false
        progress = null
        state = "Stopped. What has arrived is kept."
    }

    private fun ask(on: Boolean) {
        asked = on
        store.downloadingMaps = on
    }

    private var toldAt = 0L
    private var told = ""

    /** From the thread that downloads: not for every block. */
    private fun tell(text: String, done: Long, total: Long) {
        val now = System.nanoTime() / 1_000_000
        if (now - toldAt < 1000 && text == told) return
        toldAt = now
        told = text
        scope.launch {
            if (job?.isActive != true) return@launch
            state = text
            progress = done to total
        }
    }

    private suspend fun settle(o: Online, day: LocalDate, byHand: Boolean) {
        val (missing, ready) = withContext(Dispatchers.IO) { o.data.wanted(day, byHand) to o.data.ready(day, byHand).map { it.keys.toList() } }
        val here = ready.flatten().map { it.part.fingerprint }.toSet()
        val left = missing.flatten().filter { it.part.fingerprint !in here }
        val problem = o.data.status.problem ?: o.data.download.problem?.takeIf { left.isNotEmpty() }
        // Asked for by the user it goes in use all at once, or when no more can come.
        val passing = problem != null && problem in PASSING
        val over = !passing && (left.isEmpty() || problem != null)
        waiting = ready.isNotEmpty() && (!byHand || over || left.isEmpty())
        progress = if (left.isEmpty()) null else missing.flatten().sumOf { it.part.bytes }.let { all -> all - left.sumOf { it.part.bytes - data.arrived(it.part) } to all }
        state = when {
            !o.data.known && o.data.status.problem == null -> "There are no maps to download yet."
            waiting -> "Here. It is put in use when no route is running."
            costs -> "This connection may charge for the amount: ${amount(left.sumOf { it.part.bytes })}. Wi-Fi is better."
            problem != null && passing -> "${problem.words}. It goes on by itself; what has arrived is kept."
            problem != null -> "${problem.words}." + if (left.isEmpty()) "" else " Still to come: ${left.joinToString(", ") { it.part.part.title }}."
            left.isEmpty() -> "Everything is up to date."
            else -> "Still to come: ${left.joinToString(", ") { it.part.part.title }}."
        }
        if (byHand && !waiting && over) {
            progress = null
            ask(false)
        }
    }

    private fun putInUse(o: Online) {
        waiting = false
        val byHand = asked
        swap = scope.launch {
            val job = coroutineContext
            val day = today()
            val refused = ArrayList<DataPart>()
            state = "Putting it in use…"
            progress = null
            try {
                withContext(Dispatchers.IO) {
                    fun opened(part: DataPart) = runBlocking { reopen(part) }
                    for (set in o.data.ready(day, byHand)) {
                        val names = set.keys.joinToString { it.part.part.key }
                        try {
                            data.update(set, day.plusDays(1), byHand, { job.ensureActive() }, ::opened)
                            Log.i(TAG, "New data in use: $names")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // A set that can't be used as a whole isn't tried again until the list has another.
                            Log.w(TAG, "New data refused: $names", e)
                            refused += set.keys.map { it.part.part }
                            set.keys.forEach { o.data.refuse(it.part) }
                        }
                    }
                }
            } finally {
                swapped()
            }
            settle(o, day, byHand)
            if (refused.isNotEmpty()) state = "This couldn't be used: ${refused.joinToString(", ") { it.title }}." + if (refused.any { it in data.installed }) " What was here before stays." else " Look for a new version of FindIt, then try again."
        }
    }

    companion object {
        /** Whether FindIt looks for new data by itself. The button works without it. */
        const val ON = BuildConfig.DATA_UPDATES
        private const val TAG = "FindIt"
        private const val EVERY_MS = 60_000L
        private const val AGAIN_MS = 10_000L
        /** These end by themselves. */
        private val PASSING = setOf(OnlineError.Kind.NO_CONNECTION, OnlineError.Kind.SERVER, OnlineError.Kind.TOO_MANY)

        private fun amount(bytes: Long) = if (bytes >= 1_000_000_000) String.format(java.util.Locale.UK, "%.1f GB", bytes / 1e9) else "${bytes / 1_000_000} MB"
    }
}
