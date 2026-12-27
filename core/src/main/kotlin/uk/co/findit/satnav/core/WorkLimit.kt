package uk.co.findit.satnav.core

/** Working it out took longer than it may. Nothing unchecked is ever given instead: there is no answer yet. */
class TookTooLong : RoutingRefused("Working out a route that is checked for this vehicle took too long, so there is none. Try a stop on the way.")

/**
 * What the work for one request may cost, in time and in calls to the engine. Everything that asks the engine goes
 * through [LimitedEngine], so no loop, however deep, can go past it. For one thread.
 */
class WorkLimit(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /** Calls to the engine since [begin]. */
    var calls = 0
        private set
    private var untilMs = Long.MAX_VALUE
    private var most = Int.MAX_VALUE
    private var extraMs = Long.MAX_VALUE
    /** When the time for improvements is over; null: none has been tried yet. */
    private var extraUntilMs: Long? = null
    private var aside = false

    /** [extraMs]: the part of it for what only makes a good route better, all improvements together. */
    fun begin(ms: Long, calls: Int, extraMs: Long) {
        untilMs = nowMs() + ms
        most = calls
        this.extraMs = extraMs
        extraUntilMs = null
        this.calls = 0
    }

    /** Before every call to the engine. */
    fun spend() {
        calls++
        if (!aside && (calls > most || nowMs() > untilMs)) throw TookTooLong()
    }

    /** Work that may fail or run out of time without harm: null then, and what has been found already stands. */
    fun <T> extra(work: () -> T?): T? {
        val now = nowMs()
        val until = extraUntilMs ?: (now + minOf(extraMs, Long.MAX_VALUE - now)).also { extraUntilMs = it }
        if (now >= until) return null
        val before = untilMs
        untilMs = minOf(before, until)
        return try {
            work()
        } catch (e: RoutingRefused) {
            null
        } catch (e: EngineError) {
            null
        } finally {
            untilMs = before
        }
    }

    /** A quick look at something else in the middle of the work: it neither counts nor can be refused. */
    fun aside(work: () -> Unit) {
        if (aside) return
        val began = nowMs()
        val before = calls
        aside = true
        try {
            work()
        } finally {
            aside = false
            calls = before
            val took = nowMs() - began
            if (untilMs < Long.MAX_VALUE - took) untilMs += took
            extraUntilMs = extraUntilMs?.let { if (it < Long.MAX_VALUE - took) it + took else it }
        }
    }
}

/** [engine], kept to [limit]. */
class LimitedEngine(private val engine: RouteEngine, private val limit: WorkLimit) : RouteEngine {
    override fun route(request: String): String = spent { engine.route(request) }
    override fun traceAttributes(request: String): String = spent { engine.traceAttributes(request) }
    override fun matrix(request: String): String = spent { engine.matrix(request) }

    private inline fun spent(call: () -> String): String {
        limit.spend()
        return call()
    }
}
