package uk.co.findit.satnav.core

/** "Park nearby": car parks close to a place, that the vehicle can really get to. */
object ParkNearby {
    const val WITHIN_M = 800.0
    const val MOST = 4

    /**
     * Tries [candidates] (nearest first) one by one and stops at four. [canReach] is a full route
     * plan; anything but a clear yes, an error included, leaves the car park out. [found] hears of
     * each one as it is confirmed. [keepGoing] stops the work by throwing.
     */
    fun confirm(candidates: List<Found>, keepGoing: () -> Unit, canReach: (Found) -> Boolean, found: (Found) -> Unit): List<Found> {
        val out = ArrayList<Found>()
        for (c in candidates) {
            if (out.size == MOST) break
            keepGoing()
            val ok = try {
                canReach(c)
            } catch (e: EngineError) {
                false
            } catch (e: RoutingRefused) {
                false
            } catch (e: org.json.JSONException) {
                false
            }
            if (ok) {
                out.add(c)
                found(c)
            }
        }
        return out
    }
}
