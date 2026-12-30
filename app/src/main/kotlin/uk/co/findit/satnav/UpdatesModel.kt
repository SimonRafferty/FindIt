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
 * Map data, closures and orders from the owner's repository. The user asks for them with "Download"; where [ON], FindIt
 * also looks by itself. Downloaded while FindIt runs, and put in use only while nothing is being driven, planned or imported.
 * The old data stays until the new has been opened, unless there isn't room for both. Main thread only.
 * [reopen] makes the app use the new files of a part, and says whether they could be opened.
 */
class UpdatesModel(
    private val scope: CoroutineScope, private val data: MapData, private val internet: OnlineModel, private val store: Store,
    private val today: () -> LocalDate, private val utcNow: () -> Instant,
    /** From any thread: nothing needs the map data just now. */
    private val mayRelease: () -> Boolean,
    /** The files of a part are to be let go of: they are about to be deleted. */
    private val letGo: suspend (DataPart) -> Unit,
    private val reopen: suspend (DataPart) -> Boolean,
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
    /** A download that the user asked for, or putting one in use. */
    val busy: Boolean get() = asked || swapping || stopping

    /** What there is, to choose from; null: not known yet. */
    var choices by mutableStateOf<List<DataUpdates.Choice>?>(null)
        private set
    var ticked by mutableStateOf<Set<DataPart>>(emptySet())
        private set
    var looking by mutableStateOf(false)
        private set
    var stopping by mutableStateOf(false)
        private set
    private var only: Set<DataPart>? = store.downloadParts?.let { keys -> DataPart.entries.filter { it.key in keys }.toSet() }
    /** Taken out of use to make room. */
    private val gone = java.util.Collections.synchronizedSet(HashSet<DataPart>())

    /** Reads the list, for the page. */
    fun look() {
        val o = internet.online
        if (busy || looking) return
        state = null
        choices = null
        if (o == null) { state = "Not ready yet. Try again in a moment."; return }
        looking = true
        scope.launch {
            val day = today()
            val now = utcNow()
            val found = withContext(Dispatchers.IO) {
                job?.join()
                o.data.forgive()
                o.data.look(now, atOnce = true)
                o.data.choices(day, byHand = true)
            }
            looking = false
            choices = found
            ticked = found.filter { it.state == DataUpdates.Choice.State.NEW }.flatMap { it.ids }.toSet()
            val problem = o.data.status.problem
            if (problem != null) state = "${problem.words}." + if (found.isEmpty()) "" else " This is what there was the last time."
            else if (found.isEmpty()) state = "There are no maps to download yet."
        }
    }

    fun tick(c: DataUpdates.Choice) {
        ticked = if (c.ids.any { it in ticked }) ticked - c.ids else ticked + c.ids
    }

    /** There isn't room for a new one beside the old. */
    fun tight(c: DataUpdates.Choice) = c.parts.any { data.tight(it.part.part, c.room) }
    /** Something has arrived and waits for a quiet moment. */
    private var waiting = false
    private var triedAt = 0L

    /** Several times a second. [idle]: no route, no planning and no import. */
    fun tick(elapsed: Long, idle: Boolean) {
        if (!ON && !asked || stopping) return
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
        val only = only.takeIf { byHand }
        job = scope.launch {
            val job = coroutineContext
            val day = today()
            val now = utcNow()
            if (byHand && progress == null) state = "Looking at what there is…"
            withContext(Dispatchers.IO) {
                if (first) o.data.forgive()
                o.data.look(now, atOnce = first)
                val all = o.data.wanted(day, byHand, only).flatten()
                val here = o.data.ready(day, byHand, only).flatMap { it.keys }.map { it.part.fingerprint }.toHashSet()
                val total = all.sumOf { it.part.bytes }
                // Large: only where the amount costs nothing, or the user agreed. It stops when that changes, and goes on another time.
                if (large) o.data.fetch(now, day, {
                    job.ensureActive()
                    if (internet.metered().let { it == null || it && !(byHand && anyway) }) throw DataUpdates.Paused()
                }, byHand, only, { parts, lack -> byHand && room(parts, lack) }) { part, done ->
                    if (done >= part.bytes) here += part.fingerprint
                    val before = all.filter { it.part.fingerprint in here && it.part.fingerprint != part.fingerprint }.sumOf { it.part.bytes }
                    tell(if (done >= part.bytes) "Unpacking: ${part.part.title}" else "Downloading: ${part.part.title}", before + done, total)
                }
            }
            settle(o, day, byHand)
        }
    }

    /** From the thread that downloads. While a route runs the old data stays, and this waits. */
    private fun room(parts: List<DataPart>, lack: () -> Long): Boolean = try {
        data.makeRoom(parts, lack, { mayRelease() || throw DataUpdates.Paused() }, { part ->
            gone += part
            runBlocking { letGo(part) }
        }) { data.discardUnfinished() }
        true
    } catch (e: MapData.NoRoom) {
        short = e.message
        false
    }

    @Volatile private var short: String? = null

    /** "Import": what is ticked. */
    fun import() {
        if (busy || ticked.isEmpty()) return
        only = ticked
        store.downloadParts = ticked.map { it.key }.toSet()
        start()
    }

    /** [costly]: also over a connection that is paid for by the amount. */
    fun start(costly: Boolean = false) {
        short = null
        anyway = costly
        costs = false
        pressed = true
        ask(true)
        triedAt = 0
        state = "Looking at what there is…"
    }

    /** By the user: it isn't to go on, so nothing of it is left. */
    fun stop() {
        if (stopping) return
        stopping = true
        job?.cancel()
        ask(false)
        costs = false
        waiting = false
        progress = null
        state = "Stopping…"
        scope.launch {
            job?.join()
            swap?.join()
            withContext(Dispatchers.IO) { data.downloads.discardUnfinished() }
            stopping = false
            state = "Stopped." + missing()
        }
    }

    private fun missing(): String {
        val none = gone.filter { it !in data.installed }
        return if (none.isEmpty()) "" else " To make room the old data was deleted, so this device has none now of: ${none.joinToString(", ") { it.title }}."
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
        val only = only.takeIf { byHand }
        val (missing, ready) = withContext(Dispatchers.IO) { o.data.wanted(day, byHand, only) to o.data.ready(day, byHand, only).map { it.keys.toList() } }
        val here = ready.flatten().map { it.part.fingerprint }.toSet()
        val left = missing.flatten().filter { it.part.fingerprint !in here }
        val problem = o.data.status.problem ?: o.data.download.problem?.takeIf { left.isNotEmpty() }
        if (problem != null) Log.w(TAG, "Download: $problem, ${o.data.trouble}")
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
            problem != null -> (short?.takeIf { problem == OnlineError.Kind.NO_ROOM }?.replaceFirstChar { it.uppercase() } ?: problem.words) + "." + missing() + if (left.isEmpty()) "" else " Still to come: ${left.joinToString(", ") { it.part.part.title }}."
            left.isEmpty() -> if (byHand) "All imported." else "Everything is up to date."
            else -> "Still to come: ${left.joinToString(", ") { it.part.part.title }}."
        }
        if (byHand && !waiting && over) {
            progress = null
            ask(false)
            // Neither half files nor anything that can't be used.
            withContext(Dispatchers.IO) { data.downloads.discardUnfinished() }
        }
    }

    private fun putInUse(o: Online) {
        waiting = false
        val byHand = asked
        swap = scope.launch {
            val job = coroutineContext
            val day = today()
            val refused = ArrayList<DataPart>()
            val only = only.takeIf { byHand }
            state = "Putting it in use…"
            progress = null
            try {
                withContext(Dispatchers.IO) {
                    fun opened(part: DataPart) = runBlocking { reopen(part) }
                    for (set in o.data.ready(day, byHand, only)) {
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
            // The old data has gone, so what there was no room for may fit now.
            if (byHand && refused.isEmpty() && o.data.download.problem == OnlineError.Kind.NO_ROOM) {
                o.data.again()
                triedAt = 0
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
