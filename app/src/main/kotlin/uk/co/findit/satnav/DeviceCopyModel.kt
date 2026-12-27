package uk.co.findit.satnav

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.co.findit.satnav.core.Favourite
import uk.co.findit.satnav.online.DeviceCopy
import uk.co.findit.satnav.online.KeyName
import uk.co.findit.satnav.online.KeyProvider
import uk.co.findit.satnav.online.Secret

/**
 * API keys and favourites that came from another device of the user's. Sending them is on the page Nearby devices.
 *
 * The code and the keys are only ever shown to, or kept for, this page: not in logs, messages or saved state.
 */
class DeviceCopyModel(
    private val scope: CoroutineScope, private val online: OnlineModel, private val planning: PlanningModel,
    private val nowMs: () -> Long,
) {
    /** A file has come from the other device; its code is asked for. */
    var arrived by mutableStateOf<ByteArray?>(null)
        private set
    /** What was in it. Nothing of it is in use until the user has said so. */
    var opened by mutableStateOf<Opened?>(null)
        private set
    var working by mutableStateOf(false)
        private set
    /** What has just happened, or why it didn't. */
    var note by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null

    enum class Done { TAKEN, LEFT }

    /** Nothing in it waits for an answer any more, and something of it was taken. */
    val finished: Boolean get() = opened?.run { providers.all { it in doneKeys } && (favourites == null || favourites.all { it.place == null } || doneFavourites != null) && (Done.TAKEN in doneKeys.values || doneFavourites == Done.TAKEN) } == true

    class Opened(
        internal val keys: Map<KeyProvider, Map<KeyName, Secret>>, val favourites: List<Favourite>?,
        /** Those that have a key on this device already. */
        val here: Set<KeyProvider>,
        val doneKeys: Map<KeyProvider, Done> = emptyMap(), val doneFavourites: Done? = null,
    ) {
        val providers: List<KeyProvider> get() = keys.keys.sorted()
        internal fun with(p: KeyProvider, how: Done) = Opened(keys, favourites, here, doneKeys + (p to how), doneFavourites)
        internal fun with(how: Done) = Opened(keys, favourites, here, doneKeys, how)
    }

    /** The page is opened, for [file]. */
    fun begin(file: ByteArray, code: String? = null) {
        end()
        // Before a code is asked for: one of 12 characters wouldn't even fit.
        note = DeviceCopy.wrongVersion(file)
        arrived = file.takeIf { note == null }
        // Straight from the other device the code comes along, and how that one's clock is set doesn't matter.
        if (code != null) open(code, DeviceCopy.madeMs(file) ?: nowMs())
    }

    /** The page is closed: nothing is left of what was opened. */
    fun end() {
        job?.cancel()
        working = false
        arrived = null
        opened = null
        note = null
    }

    fun open(typed: String, now: Long = nowMs()) = work {
        val file = arrived ?: return@work
        try {
            val c = withContext(Dispatchers.Default) { DeviceCopy.read(file, typed, now) }
            opened = Opened(c.keys, c.favourites, online.keysHere())
            arrived = null
        } catch (e: DeviceCopy.Refused) {
            note = e.message
        }
    }

    fun takeKeys(p: KeyProvider) = work {
        val keys = opened?.keys?.get(p) ?: return@work
        if (online.takeKeys(p, keys)) opened = opened?.with(p, Done.TAKEN) else note = "The ${p.title} key couldn't be stored. What was here before is still in use."
    }

    fun leaveKeys(p: KeyProvider) {
        opened = opened?.with(p, Done.LEFT)
    }

    fun takeFavourites() = work {
        val new = opened?.favourites ?: return@work
        if (planning.takeFavourites(new)) opened = opened?.with(Done.TAKEN) else note = "The favourites couldn't be saved. Is the storage of this device full? Yours are as they were."
    }

    fun leaveFavourites() {
        opened = opened?.with(Done.LEFT)
    }

    fun undoFavourites() = work {
        note = if (planning.undoTake()) "The favourites are as they were before" else "That couldn't be saved. Is the storage of this device full?"
    }

    /** One thing at a time. */
    private fun work(what: suspend () -> Unit) {
        if (working) return
        working = true
        note = null
        job = scope.launch {
            try {
                what()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only its kind: a message could hold what was being worked on.
                Log.w("FindIt", "Copy: ${e.javaClass.simpleName}")
                note = "That didn't work"
            }
            working = false
        }
    }
}

