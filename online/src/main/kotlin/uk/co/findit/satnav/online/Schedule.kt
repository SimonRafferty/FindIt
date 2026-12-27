package uk.co.findit.satnav.online

import java.io.File
import java.time.Duration
import java.time.Instant
import org.json.JSONException
import org.json.JSONObject

/** How one source is doing, kept between runs. */
data class SourceStatus(
    val lastGood: Instant? = null, val lastTry: Instant? = null, val failures: Int = 0,
    val problem: OnlineError.Kind? = null, val notBefore: Instant? = null,
)

/** Decides when each source may be asked again. Failures wait longer each time, up to an hour. */
class Schedule(
    private val file: File,
    /** Something from 0 up to this. */
    private val some: (Long) -> Long = { kotlin.random.Random.nextLong(it) },
) {
    private val states = HashMap<String, SourceStatus>()

    init {
        try {
            if (file.exists()) {
                val o = JSONObject(file.readText())
                for (id in o.keys()) {
                    val s = o.getJSONObject(id)
                    fun time(key: String) = if (s.has(key)) Instant.ofEpochSecond(s.getLong(key)) else null
                    states[id] = SourceStatus(
                        time("good"), time("try"), s.optInt("failures"),
                        OnlineError.Kind.entries.firstOrNull { it.name == s.optString("problem") }, time("notBefore"),
                    )
                }
            }
        } catch (e: JSONException) {
            states.clear()
        }
    }

    @Synchronized
    fun status(id: String): SourceStatus = states[id] ?: SourceStatus()

    @Synchronized
    fun due(id: String, every: Duration, now: Instant): Boolean {
        val s = status(id)
        // A time in the future comes from a clock that was wrong: it must not block the source.
        val wait = s.notBefore?.takeIf { it > now && it <= now.plus(LONGEST) }
        val last = s.lastGood?.takeIf { it <= now }
        return wait == null && (s.failures > 0 || last == null || last.plus(every) <= now)
    }

    @Synchronized
    fun good(id: String, now: Instant) = put(id, SourceStatus(lastGood = now, lastTry = now))

    @Synchronized
    fun failed(id: String, e: OnlineError, now: Instant) {
        val old = status(id)
        val failures = old.failures + 1
        // Refused three times running: it is the key.
        val again = old.failures >= 2 && (old.problem == OnlineError.Kind.FORBIDDEN || old.problem == OnlineError.Kind.KEY_REFUSED)
        val kind = if (e.kind == OnlineError.Kind.FORBIDDEN && again) OnlineError.Kind.KEY_REFUSED else e.kind
        val wait = when (kind) {
            // Signal comes and goes on the road. But what broke off halfway used up data, and would again.
            OnlineError.Kind.NO_CONNECTION -> Duration.ofMinutes(if (e.partly) listOf(1L, 2L, 5L, 10L)[minOf(failures, 4) - 1] else 1)
            OnlineError.Kind.KEY_REFUSED, OnlineError.Kind.NO_KEY -> LONGEST
            else -> Duration.ofMinutes(minOf(60L, 1L shl minOf(failures, 6)))
        }
        val asked = e.retryAfterS?.let { Duration.ofSeconds(it) } ?: Duration.ZERO
        // Another device with the same key would otherwise ask at the same moment again.
        val apart = if (kind == OnlineError.Kind.TOO_MANY) Duration.ofSeconds(5 + some(55)) else Duration.ZERO
        put(id, old.copy(lastTry = now, failures = failures, problem = kind, notBefore = now.plus(minOf(maxOf(wait, asked) + apart, LONGEST))))
    }

    /** Begun, whatever comes of it. */
    @Synchronized
    fun tried(id: String, now: Instant) = put(id, status(id).copy(lastTry = now))

    /** After a key was changed: ask again at once. */
    @Synchronized
    fun reset(id: String) = put(id, status(id).copy(failures = 0, problem = null, notBefore = null, lastGood = null))

    private fun put(id: String, s: SourceStatus) {
        states[id] = s
        val o = JSONObject()
        for ((k, v) in states) {
            o.put(k, JSONObject().put("failures", v.failures).apply {
                v.lastGood?.let { put("good", it.epochSecond) }
                v.lastTry?.let { put("try", it.epochSecond) }
                v.problem?.let { put("problem", it.name) }
                v.notBefore?.let { put("notBefore", it.epochSecond) }
            })
        }
        try {
            file.replaceWith(o.toString())
        } catch (e: java.io.IOException) {
            // Only costs an extra request after a restart.
        }
    }

    private companion object {
        val LONGEST: Duration = Duration.ofHours(12)
    }
}
