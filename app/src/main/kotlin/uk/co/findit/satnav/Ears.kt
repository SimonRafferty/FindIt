package uk.co.findit.satnav

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlin.concurrent.thread

/**
 * Listens for "Hey Findit", and when asked for one sentence. Everything on the device: nothing is stored or sent.
 *
 * One small model does both. In a loud cab the wake word's listener loses its way after a while, so up to
 * three take turns, each begun afresh every few seconds; as many as the device has the time for. Use it from the main thread.
 */
class Ears(private val context: Context, private val onWake: () -> Unit, private val onTrouble: (String?) -> Unit) {
    /** One sentence, wanted by [done]: empty when nothing was said. */
    private class Wanted(val seconds: Double, val done: (String) -> Unit)

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var current: Any? = null
    @Volatile private var wanted: Wanted? = null
    /** Words likely to be said, separated by "/": the recogniser then prefers them to others that sound alike. */
    @Volatile var likely = ""
    /** Not for its own ears: a conversation is going on. */
    @Volatile var deaf = false

    val allowed: Boolean get() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun start() {
        if (current != null || !allowed) return
        val mine = Any()
        current = mine
        deaf = false
        wanted = null
        thread(name = "ears") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
            while (current === mine) {
                try {
                    listen(mine)
                } catch (e: Throwable) { // also a library that can't be loaded
                    Log.w(TAG, "Ears: stopped", e)
                    tell(mine) { onTrouble("The microphone can't be used just now: ${e.message}. It is tried again.") }
                }
                // Another app may have the microphone, for a telephone call say.
                val until = SystemClock.elapsedRealtime() + AGAIN_MS
                while (current === mine && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
            }
        }
    }

    fun stop() {
        current = null
        wanted = null
    }

    /** The next sentence, for at most so many [seconds]. [done] comes on the main thread, unless [stop] is called before. */
    fun sentence(seconds: Double, done: (String) -> Unit) {
        wanted = Wanted(seconds, done)
    }

    /** The sentence isn't wanted any more. */
    fun forget() {
        wanted = null
    }

    private fun tell(mine: Any, what: () -> Unit) = main.post { if (current === mine) what() }

    /** The microphone, or in the emulator's build what it is given instead: see DevFeed. */
    interface Source {
        fun start()
        /** Waits for it. */
        fun read(into: ShortArray): Int
        /** Throws away what has been waiting. */
        fun skip()
        fun close()
    }

    private class Mic : Source {
        private val block = ShortArray(RATE / 10)
        @Suppress("MissingPermission") // looked at in start()
        private val mic = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), RATE * 2 * 4),
        )

        override fun start() {
            check(mic.state == AudioRecord.STATE_INITIALIZED) { "it can't be opened" }
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "another app has it" }
        }

        override fun read(into: ShortArray): Int = mic.read(into, 0, into.size).also { check(it > 0) { "it stopped (error $it)" } }

        override fun skip() {
            while (mic.read(block, 0, block.size, AudioRecord.READ_NON_BLOCKING) == block.size) Unit
        }

        override fun close() {
            runCatching { mic.stop() }
            mic.release()
        }
    }

    private class Listener(val stream: OnlineStream, var bornAt: Long)

    private fun listen(mine: Any) {
        val name = "epoch-12-avg-2-chunk-16-left-64"
        val model = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(encoder = "ears/encoder-$name.int8.onnx", decoder = "ears/decoder-$name.onnx", joiner = "ears/joiner-$name.int8.onnx"),
            tokens = "ears/tokens.txt", numThreads = 1,
        )
        val mic = DevFeed.ears(context) ?: Mic()
        var spotter: KeywordSpotter? = null
        var recogniser: OnlineRecognizer? = null
        val listeners = ArrayList<Listener>()
        fun clear() {
            listeners.forEach { it.stream.release() }
            listeners.clear()
        }
        try {
            val spot = KeywordSpotter(context.assets, KeywordSpotterConfig(modelConfig = model, keywordsFile = "ears/keywords.txt", keywordsScore = 1f, keywordsThreshold = 0.1f, numTrailingBlanks = 1)).also { spotter = it }
            val silence = EndpointConfig(EndpointRule(false, NOTHING_SAID_S, 0f), EndpointRule(true, SENTENCE_OVER_S, 0f), EndpointRule(false, 0f, 20f))
            val rec = OnlineRecognizer(context.assets, OnlineRecognizerConfig(modelConfig = model.copy(modelingUnit = "bpe", bpeVocab = "ears/bpe.vocab"), hotwordsScore = LIKELY, endpointConfig = silence, enableEndpoint = true, decodingMethod = "modified_beam_search", maxActivePaths = 8)).also { recogniser = it }
            mic.start()
            tell(mine) { onTrouble(null) }
            val block = ShortArray(RATE / 10)
            var many = MOST
            var total = 0L
            var wokeAt = -RATE * 10L
            var busy = 0L
            var heardFor = 0
            while (current === mine) {
                val n = mic.read(block)
                total += n
                wanted?.let { w ->
                    clear()
                    val text = sentence(mine, mic, rec, w)
                    if (wanted === w) wanted = null
                    tell(mine) { w.done(text) }
                    busy = 0
                    heardFor = 0
                }
                if (deaf) {
                    clear()
                    continue
                }
                val began = SystemClock.elapsedRealtimeNanos()
                val sound = heard(block, n)
                val life = if (many == 1) Long.MAX_VALUE else (if (many == 2) 4.0 else 4.5).times(RATE).toLong()
                // Born one after the other, so that one of them is always neither too young nor too old.
                while (listeners.size < many) listeners.add(Listener(spot.createStream(), total - if (many == 1) 0 else life * listeners.size / many))
                var word = ""
                for (i in listeners.indices) {
                    if (total - listeners[i].bornAt >= life) {
                        listeners[i].stream.release()
                        listeners[i] = Listener(spot.createStream(), total)
                    }
                    val s = listeners[i].stream
                    s.acceptWaveform(sound, RATE)
                    while (spot.isReady(s)) {
                        spot.decode(s)
                        spot.getResult(s).keyword.takeIf { it.isNotEmpty() }?.let {
                            word = it
                            spot.reset(s)
                        }
                    }
                }
                if (word.isNotEmpty() && total - wokeAt > RATE * 1.5) {
                    wokeAt = total
                    Log.i(TAG, "Ears: woken by $word")
                    // Until the conversation is over.
                    deaf = true
                    tell(mine) { onWake() }
                }
                busy += SystemClock.elapsedRealtimeNanos() - began
                heardFor += n
                if (heardFor >= 10 * RATE) {
                    // What it costs on this device decides how many there can be: the map and the voice need the time more.
                    val each = busy / 1e9 * RATE / heardFor / many
                    val can = (SHARE / each).toInt().coerceIn(1, MOST)
                    if (can != many) {
                        Log.i(TAG, "Ears: %.0f %% of a processor each, so $can".format(each * 100))
                        // Up only with room to spare, so that it doesn't go to and fro.
                        if (can < many || each * (many + 1) < SHARE * 0.8) many = if (can < many) can else many + 1
                        clear()
                    }
                    busy = 0
                    heardFor = 0
                }
            }
        } finally {
            mic.close()
            clear()
            spotter?.release()
            recogniser?.release()
        }
    }

    /** Until the end of a sentence, or until nothing has been said for a while. */
    private fun sentence(mine: Any, mic: Source, rec: OnlineRecognizer, w: Wanted): String {
        // What has waited in the microphone was said, or beeped, before the question was over. What comes while the list of
        // likely words is read in, which takes a slow device a moment, belongs to the answer.
        mic.skip()
        var stream = rec.createStream(likely)
        try {
            val block = ShortArray(RATE / 10)
            var left = (w.seconds * RATE).toLong()
            while (current === mine && wanted === w && left > 0) {
                val n = mic.read(block)
                left -= n
                stream.acceptWaveform(heard(block, n), RATE)
                while (rec.isReady(stream)) rec.decode(stream)
                if (rec.isEndpoint(stream)) {
                    if (words(rec, stream).isNotEmpty() || left < NOTHING_SAID_S * RATE) break
                    // It has only made something of the silence: nothing has been said yet.
                    stream.release()
                    stream = rec.createStream(likely)
                    left = minOf(left, (NOTHING_SAID_S * RATE).toLong())
                }
            }
            // The last word needs a little sound behind it.
            stream.acceptWaveform(FloatArray(RATE / 2), RATE)
            while (rec.isReady(stream)) rec.decode(stream)
            return words(rec, stream)
        } finally {
            stream.release()
        }
    }

    /** What was said, without the "AND" that the model likes to put before it. */
    private fun words(rec: OnlineRecognizer, stream: OnlineStream): String = rec.getResult(stream).text.trim().split(' ').dropWhile { it in FILLERS }.joinToString(" ")

    /** With a trace of noise: in perfect silence, which some microphones give between words, the model hears words of its own. */
    private fun heard(block: ShortArray, n: Int) = FloatArray(n) { block[it] / 32768f + (random.nextFloat() - 0.5f) * TRACE }

    private val random = java.util.Random()

    private companion object {
        const val TAG = "FindIt"
        /** As measured in data/wake-work/hot.py. */
        const val LIKELY = 1.5f
        const val TRACE = 0.001f
        val FILLERS = setOf("AND", "UH", "UM", "OH", "")
        const val RATE = 16_000
        const val AGAIN_MS = 5_000L
        /** Listeners for the wake word, and what part of one processor core they may take together. */
        const val MOST = 3
        const val SHARE = 0.6
        const val NOTHING_SAID_S = 6f
        const val SENTENCE_OVER_S = 1.2f
    }
}
