package uk.co.findit.satnav.core

/**
 * Sentences that are always the same. They are spoken from ready-made clips, so they stand here once: the app uses these
 * constants, and so does the list from which the clips are made (guidance's FixedSpeech).
 */
object Fixed {
    const val PROCEED = "Proceed on the highlighted route."
    const val UNCHECKED_ROAD = "This road is not checked for your vehicle. Watch the signs."
    const val UNCHECKED_LANE = "The roads on this part are not checked. Watch for signs."
    const val FINDING = "Finding another way."
    const val NO_WAY_YET = "No way on found yet. Still looking."
    const val NO_WAY_ROUND_YET = "No way round found yet. Still looking."
    const val NO_WAY_ROUND = "There is no way round."
    const val NO_SHORT_WAY_ROUND = "There is no short way round."
    const val NO_WAY_FROM_LANE = "There is no way on by road from here. The lane stays."
    const val NO_WAY_PAST = "There is no way past this waypoint, so it stays."
    const val ROUTE_CHANGED = "The route has changed."
    /** Only when the road ahead really is shut, not when the destination just lies behind. */
    const val NO_WAY_THROUGH = "No way through ahead."
    const val TURN_ROUND = "Turn around when possible."
    const val NEW_ROUTE = "New route."
    const val SAME_TIME = "New route, about the same time."
    const val CLOSED_HERE = "This road is closed."
    const val OFF_ROAD = "Off-road guidance."
    const val ARRIVED = "You have arrived."
    const val LANE_ENDS = "The lane ends here."
    const val CLOSEST = "This is as close as you can get."
    const val NOTHING_AFTER = "There is nothing after it on this route."
    const val MAY_CHARGE = "A charge may apply."
    const val MAY_BAN = "This vehicle may not be allowed there."

    fun ends(yards: Boolean) = if (yards) "Lane ends in 200 yards" else "Lane ends in 200 metres"
    fun longer(minutes: Long) = "New route, $minutes minute${if (minutes == 1L) "" else "s"} longer."
    fun faster(minutes: Long) = "Faster route, saves $minutes minutes."

    /** [slot] from 0. */
    fun savedAs(slot: Int) = "Location saved as favourite ${listOf("one", "two", "three", "four", "five")[slot]}."

    /** For the voice settings: "Hear it". */
    const val SAMPLE = "In a quarter of a mile, at the roundabout, take the second exit, A thirty-eight."

    // In place of a sentence with a name in it, when that one isn't ready in time.
    const val LEFT_LANE = "You have left the lane."
    const val LEFT_OUT = "A stop can't be reached, so it is left out."
    const val AS_CLOSE = "Going as close as possible."
    const val ENTERS_ZONE = "This route enters a charging zone."
    const val USES_TOLL = "This route uses a toll road."
    const val CHARGE_AHEAD = "A charge may apply ahead."
    const val BAN_AHEAD = "An area ahead may not allow this vehicle."
    const val CROSSING = "Crossing a road ahead."
}
