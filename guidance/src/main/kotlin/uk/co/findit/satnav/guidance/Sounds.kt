package uk.co.findit.satnav.guidance

import uk.co.findit.satnav.core.Units

enum class SoundMode { CHIMES_AND_VOICE, CHIMES, VOICE, SILENT;
    val chimes get() = this == CHIMES_AND_VOICE || this == CHIMES
    val voice get() = this == CHIMES_AND_VOICE || this == VOICE
}

/**
 * When the chimes sound before one junction: single at 200 m, double at 100 m. Above 50 mph both are
 * farther out, for the same warning time; fixed once the first has sounded, so braking doesn't move the second.
 */
class ChimePoints(
    /** Nearer than for a motor vehicle: see [GuidanceRoute.nearness]. */
    private val nearness: Double = 1.0,
) {
    enum class Due { SINGLE, DOUBLE }

    private var scale: Double? = null
    private var singleDone = false
    private var doubleDone = false
    /** False until the junction has been farther away than the point: nothing sounds late. */
    private var started = false

    fun singleM(speedMps: Double) = 200 * nearness * (scale ?: scaleAt(speedMps))
    fun doubleM(speedMps: Double) = 100 * nearness * (scale ?: scaleAt(speedMps))

    fun update(distanceM: Double, speedMps: Double): Due? {
        if (!started) {
            started = true
            // Already nearer than a point when the junction became the next one: that chime is left out.
            singleDone = distanceM < singleM(speedMps)
            doubleDone = distanceM < doubleM(speedMps)
            if (singleDone) scale = scaleAt(speedMps)
        }
        if (!doubleDone && distanceM <= doubleM(speedMps)) {
            singleDone = true
            doubleDone = true
            return Due.DOUBLE
        }
        if (!singleDone && distanceM <= singleM(speedMps)) {
            scale = scaleAt(speedMps)
            singleDone = true
            return Due.SINGLE
        }
        return null
    }

    /** Metres to go before the next chime, or null when both are done. */
    fun nextInM(distanceM: Double, speedMps: Double): Double? =
        if (!singleDone) distanceM - singleM(speedMps) else if (!doubleDone) distanceM - doubleM(speedMps) else null

    companion object {
        private const val FIFTY_MPH = 50 * Units.METRES_PER_MILE / 3600
        fun scaleAt(speedMps: Double) = maxOf(1.0, speedMps / FIFTY_MPH)
    }
}

/**
 * One voice, never interrupted and never talking over itself. What is to be said is worked out when
 * its turn comes, so distances are right and anything out of date is dropped.
 */
class SpeechScheduler(
    /** Seconds a text takes to say. The app may measure it; otherwise [estimate]. */
    val duration: (String) -> Double = ::estimate,
) {
    /** A sentence, and what to say instead of it when the voice doesn't have it ready: the same without names. [withinS]: it must begin so soon, or not at all. */
    class Words(val text: String, val shorter: String?, val withinS: Double? = null)

    private class Waiting(val sinceMs: Long, val words: () -> Words?)

    /** Goes before everything else: a limit still ahead, after the sound has been switched on again. */
    private var first: Waiting? = null
    /** The next instruction: only the newest matters. */
    private var turn: Waiting? = null
    /** Everything else, in order. */
    private val others = ArrayDeque<Waiting>()
    /** Said only when nothing else is waiting or due soon; otherwise dropped. */
    private var extra: Waiting? = null
    private var speaking: Int? = null
    private var speakingText = ""
    private var surelyOverMs = 0L
    private var lastId = 0

    fun offerTurn(nowMs: Long, words: () -> Words?) {
        turn = Waiting(nowMs, words)
        extra = null
    }

    fun offerFirst(nowMs: Long, text: () -> String?) {
        first = Waiting(nowMs) { text()?.let { Words(it, FixedSpeech.shorter(it)) } }
        extra = null
    }

    fun offer(nowMs: Long, text: () -> String?) {
        others.addLast(Waiting(nowMs) { text()?.let { Words(it, FixedSpeech.shorter(it)) } })
        extra = null
    }

    fun offerExtra(nowMs: Long, text: String) {
        if (first == null && turn == null && others.isEmpty()) extra = Waiting(nowMs) { Words(text, null) }
    }

    fun busy(nowMs: Long): Boolean = speaking != null && nowMs < surelyOverMs

    /**
     * What to say now, if anything. [quietS]: seconds until the next chime or instruction, which
     * other messages must not run into, unless they have already waited too long.
     */
    fun next(nowMs: Long, quietS: Double): Cue.Say? {
        if (busy(nowMs)) return null
        first?.let {
            first = null
            it.words()?.let { words -> return say(nowMs, words) }
        }
        turn?.let {
            turn = null
            it.words()?.let { words -> return say(nowMs, words) }
        }
        while (others.isNotEmpty()) {
            val first = others.first()
            val words = first.words().takeIf { nowMs - first.sinceMs < STALE_MS }
            if (words != null && duration(words.text) + 0.5 > quietS && nowMs - first.sinceMs < PATIENCE_MS) return null
            others.removeFirst()
            if (words != null) return say(nowMs, words)
        }
        extra?.let {
            // What belongs to the start of a trip (a charging zone, say) comes within a moment of it.
            if (nowMs - it.sinceMs < EXTRA_WAITS_MS) return null
            extra = null
            val words = it.words()
            if (words != null && nowMs - it.sinceMs < EXTRA_STALE_MS && duration(words.text) + 0.5 <= quietS) return say(nowMs, words)
        }
        return null
    }

    private fun say(nowMs: Long, words: Words): Cue.Say {
        speaking = ++lastId
        speakingText = words.text
        extra = null
        // In case the voice never reports that it has finished.
        surelyOverMs = nowMs + (duration(words.text) * 1500).toLong() + 3000
        return Cue.Say(lastId, words.text, words.shorter, words.withinS?.let { nowMs + (it * 1000).toLong() })
    }

    fun finished(id: Int) {
        if (id == speaking) speaking = null
    }

    /** A message that is no longer wanted. True when it is being said at this moment. */
    fun drop(text: String): Boolean {
        others.removeAll { it.words()?.text == text }
        if (speaking == null || speakingText != text) return false
        speaking = null
        return true
    }

    fun clear() {
        first = null
        turn = null
        extra = null
        others.clear()
    }

    /** Muted: also what is being said now is over. */
    fun stop() {
        clear()
        speaking = null
    }

    companion object {
        const val PATIENCE_MS = 20_000L
        const val STALE_MS = 60_000L
        const val EXTRA_WAITS_MS = 700L
        const val EXTRA_STALE_MS = 10_000L

        /** 2.5 words a second. */
        fun estimate(text: String): Double = 0.3 + text.split(' ', '-').size / 2.5
    }
}
