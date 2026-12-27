package uk.co.findit.satnav

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.RoadAnswer
import uk.co.findit.satnav.core.RoadCheck
import uk.co.findit.satnav.core.RouteOptions
import uk.co.findit.satnav.core.VehicleFigures

/** Keeps the road distances of the listed places up to date, a few places at a time and only while a list is open. */
class RoadsModel(private val scope: CoroutineScope, private val router: Router, /** A place has turned out to be out of reach. */ private val onDropped: () -> Unit) {
    /** Replaced as a whole, so the search may read it on its own thread. */
    var check by mutableStateOf(RoadCheck())
        private set

    private var job: Job? = null
    private var holdsFor: Pair<VehicleFigures?, RouteOptions>? = null

    /** What is known holds for one vehicle and its route options, and for one set of maps. */
    fun useFor(figures: VehicleFigures?, options: RouteOptions) {
        if (holdsFor == figures to options) return
        forget()
        holdsFor = figures to options
    }

    fun forget() {
        job?.cancel()
        check = RoadCheck()
        holdsFor = null
    }

    /**
     * Asks for what isn't known yet: [shown] (its figure is on the screen), [listed], and then the [spares], which take the place of
     * any that can't be reached. Returns at once. While it is still busy nothing new is begun: the list calls again in seconds.
     */
    fun look(here: LatLon, heading: Double?, shown: LatLon?, listed: List<LatLon>, spares: suspend () -> List<LatLon>) {
        val (figures, options) = holdsFor ?: return
        if (figures == null || job?.isActive == true) return
        job = scope.launch {
            val began = SystemClock.elapsedRealtime()
            fun due(p: LatLon) = check.isDue(p, here, p == shown, SystemClock.elapsedRealtime())
            val rows = (listOfNotNull(shown) + listed).distinct().filter(::due)
            if (rows.isEmpty()) return@launch
            var any = false
            var dropped = false
            for (few in (rows + spares()).distinct().filter(::due).chunked(FEW)) {
                val found = router.roads(here, heading, few, figures, options, any) ?: return@launch // a route comes first
                any = any || found.values.any { it is RoadAnswer.Way }
                check = check.with(found)
                dropped = dropped || found.values.any { it is RoadAnswer.None }
                Log.i(TAG, "By road, ${found.size} places after ${SystemClock.elapsedRealtime() - began} ms: " + found.values.joinToString { (it as? RoadAnswer.Way)?.way?.metres?.toInt()?.toString() ?: it::class.simpleName.orEmpty() })
            }
            job = null
            if (dropped) onDropped()
        }
    }

    private companion object {
        const val TAG = "FindIt"
        /** Places in one call, which can't be broken off: a new route never waits for more than this. */
        const val FEW = 2
    }
}
