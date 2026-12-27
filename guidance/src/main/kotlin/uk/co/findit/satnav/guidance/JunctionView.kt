package uk.co.findit.satnav.guidance

/** When the map shows a junction or roundabout close up: from a few seconds before it until the vehicle is through it. */
class JunctionView {
    private var at: Step? = null
    /** It is being shown. */
    val on: Boolean get() = at != null

    /** [step]: what comes next on the route, null without one or off the route. */
    fun update(step: Step?, stepM: Double, alongM: Double, speedMps: Double): Boolean {
        val near = step != null && step.kind !in NONE && stepM <= (speedMps * SECONDS).coerceIn(NEAR_M, FAR_M)
        val old = at
        at = when {
            step == null -> null
            near -> step
            old == null -> null
            // Through it, and a little farther, so that the picture doesn't change in the middle of the turn.
            old !== step && alongM < old.doneM + BEHIND_M -> old
            old !== step && stepM < NEXT_M && step.kind !in NONE -> old
            old === step -> old
            else -> null
        }
        return on
    }

    private companion object {
        val NONE = setOf(TurnKind.CROSS_ROAD, TurnKind.WAYPOINT, TurnKind.DESTINATION)
        const val SECONDS = 6.0
        const val NEAR_M = 80.0
        const val FAR_M = 180.0
        const val BEHIND_M = 25.0
        /** The next one follows so closely that going back in between would only confuse. */
        const val NEXT_M = 150.0
    }
}
