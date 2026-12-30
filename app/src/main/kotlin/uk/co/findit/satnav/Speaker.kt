package uk.co.findit.satnav

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import uk.co.findit.satnav.core.Fixed
import uk.co.findit.satnav.guidance.ClipBook
import uk.co.findit.satnav.guidance.Cue
import uk.co.findit.satnav.guidance.FixedSpeech
import uk.co.findit.satnav.guidance.Phrases
import uk.co.findit.satnav.guidance.Pronunciation
import uk.co.findit.satnav.guidance.Sound
import uk.co.findit.satnav.guidance.soundOf

/** [speaker]: its number in the whole of Kokoro. */
enum class VoiceChoice(val title: String, val note: String, val speaker: Int?) {
    LILY("Lily", "woman", 23), ALICE("Alice", "woman", 20), EMMA("Emma", "woman", 21), ISABELLA("Isabella", "woman", 22),
    DANIEL("Daniel", "man", 24), FABLE("Fable", "man", 25), GEORGE("George", "man", 26), LEWIS("Lewis", "man", 27),
    CORI("Cori", "woman, for slow devices", null);

    val clips get() = name.lowercase()
}

/** Which voice speaks, and why not the chosen one, or not all of it. */
class VoiceStatus(val used: String, val why: String?)

/**
 * The bundled voices, through sherpa-onnx, and the chimes. What is said and when is decided by guidance alone.
 *
 * Nothing waits for them to make a sentence: they speak from ready-made clips, and from pieces with a road's name in them that
 * are made long before they are due. When such a piece isn't ready, the shorter sentence without names is said. The clips of
 * the others (Kokoro) come with the voices, those of Cori (Piper), for slow devices, with the app
 * (no. 110). Only one of the two is ever loaded. When memory gets short, the clips stay and only Kokoro goes: Cori then says what there is no clip for, nor a
 * shorter sentence. Sentences are made on one thread, played on another, and chimes sound on a third: they never wait. Use it from the main thread.
 */
class Speaker(private val context: Context) {
    private enum class Engine(val file: String) { KOKORO("kokoro/model"), FEMALE("female"), MALE("male") }
    /** [engine] makes sentences, as [speaker]; [book]: the clips of [title]. [own]: the engine makes that very voice, and isn't just helping out. */
    private class Voice(val folder: File, val engine: Engine, val speaker: Int, val book: ClipBook?, val own: Boolean, val title: String)

    private val audio = context.getSystemService(AudioManager::class.java)
    private val memory = context.getSystemService(ActivityManager::class.java)
    /** What this device has shown it can do: it is measured once. */
    private val prefs = context.getSharedPreferences("voice", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val making = Executors.newSingleThreadExecutor { Thread(it, "voice") }
    private val playing = Executors.newSingleThreadExecutor { Thread(it, "sound") }
    private val ringing = Executors.newSingleThreadExecutor { Thread(it, "chimes") }
    /** Cori's clips, once they have been taken out of the app. */
    @Volatile private var coris: ClipBook? = null
    private val opus = OpusClips()
    /** Told of on the main thread: a sentence was left out, being so many milliseconds too late. */
    var onLate: ((Long) -> Unit)? = null

    private val pronunciation = Pronunciation(context.assets.open("pronunciation.txt").bufferedReader().use { it.readText() })

    @Volatile private var asked: Pair<File?, VoiceChoice>? = null
    /** The voice to use; null: none is installed. */
    @Volatile private var wanted: Voice? = null
    /** When there wasn't enough memory for Kokoro any more; null: there is, as far as is known. */
    @Volatile private var shortSince: Long? = null
    /** Between [warmUp] and [rest]. */
    @Volatile private var guiding = false
    // Changed on the voice thread only.
    private var tts: OfflineTts? = null
    @Volatile private var loaded: Voice? = null
    private val restNow = Runnable { if (!guiding && wanted?.engine == Engine.KOKORO) inBackground { if (!guiding) release() } }

    /** What has been made last, oldest first: whole sentences by their text, for Kokoro pieces by their key. */
    private val ready = object : LinkedHashMap<String, Sound>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Sound>) = size > if (wanted?.book != null) KEPT_PIECES else KEPT
    }
    /** The sentence to have ready next: an older one still waiting to be made is skipped. */
    @Volatile private var preparing: String? = null
    /** Jobs on the voice thread. */
    private val jobs = AtomicInteger()
    /** Goes up at every stop: whatever was asked for before that is no longer said. */
    private val turn = AtomicInteger()

    private val plays = AtomicInteger()
    /** Speech or a chime is being played or about to be: the blip of a button keeps out of its way. */
    val sounding: Boolean get() = plays.get() > 0

    var status by mutableStateOf<VoiceStatus?>(null)
        private set

    private val navigation = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    /** Other sound gets quieter for a moment; it doesn't stop. */
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(navigation).build()
    private val letGo = Runnable { if (plays.get() == 0) audio.abandonAudioFocusRequest(focus) }

    init {
        for (thread in listOf(playing, ringing)) thread.execute { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        inBackground {
            coris = unpacked("cori")
            // What earlier versions had put there.
            File(context.noBackupFilesDir, "clips").listFiles()?.filter { "-talk." in it.name }?.forEach { it.delete() }
            settle()
        }
        // The app was ended while the voice was being loaded: by that, or by something else.
        if (prefs.getBoolean(OPENING, false)) prefs.edit().putInt(FAILED, prefs.getInt(FAILED, 0) + 1).remove(OPENING).apply()
        context.applicationContext.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onConfigurationChanged(c: Configuration) = Unit
            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = tooMuch()
            @Deprecated("Deprecated in Java") // newer Android sends only some of them: see checkMemory()
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) = when {
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                    level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> tooMuch()
                // Out of sight, which alone is no shortage; but without a route nothing is lost by it.
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> restNow.run()
                else -> Unit
            }
        })
    }

    val hasVoice: Boolean get() = wanted != null
    /** It speaks from clips and pieces: [prepareNext]. Otherwise [prepare]. */
    val slow: Boolean get() = wanted?.book != null

    // ---- which voice ----

    /** [folder]: the installed voices, or null. */
    fun use(folder: File?, choice: VoiceChoice) {
        // The library ends the app when a file is missing, so look first.
        val new = folder?.takeIf { complete(it) } to choice
        if (new == asked) return
        asked = new
        settle()
    }

    /** The user has chosen a voice, perhaps the same again: whatever was against it is tried afresh. */
    fun tryAgain() {
        shortSince = null
        prefs.edit().remove(SPEED).remove(OPENING).remove(FAILED).apply()
        settle()
    }

    /** From either thread, so that a sentence being made can go on with the new voice at once. */
    @Synchronized
    private fun settle() {
        val (folder, choice) = asked ?: return
        val old = wanted
        if (folder == null) {
            wanted = null
            status = null
        } else {
            var why: String? = null
            var engine = Engine.FEMALE
            var book: ClipBook? = null
            if (choice.speaker != null) {
                if (hasKokoro(folder) && !hasClips(folder, choice)) {
                    why = "${choice.title} comes with the new voices: get them in Import and share."
                } else if (hasKokoro(folder)) {
                    why = against()
                    if (why == null) {
                        book = old?.takeIf { it.folder == folder && it.title == choice.title }?.book ?: book(folder, choice)
                        if (book != null && shortSince != null) why = "There is too little free memory now, so road names are left out. That is tried again later."
                        else if (book != null) engine = Engine.KOKORO else why = "Cori is used: the clips of ${choice.title} can't be read. Install the voices again."
                    }
                } else {
                    why = "${choice.title} comes with the next voice package: install it in Import and share."
                    if (choice == VoiceChoice.DANIEL && File(folder, "male.onnx").isFile) engine = Engine.MALE
                }
            }
            val used = when { book != null -> choice.title; engine == Engine.MALE -> "The northern man"; else -> VoiceChoice.CORI.title }
            wanted = if (book == null && engine == Engine.FEMALE) Voice(folder, engine, 0, coris, true, used) else Voice(folder, engine, choice.speaker ?: 0, book, book == null || engine == Engine.KOKORO, used)
            status = VoiceStatus(used, why)
            Log.i(TAG, "Voice in use: $used" + why?.let { " ($it)" }.orEmpty())
        }
        // Pieces that go with the same clips stay.
        if (old?.book == null || old.book !== wanted?.book) synchronized(ready) { ready.clear() }
        preparing = null
        // The old one goes at once; the new one is loaded when guidance starts.
        inBackground { if (loaded !== wanted) release() }
    }

    /** Why this device can't use Lily or Daniel, as far as is known; null: nothing against it. */
    private fun against(): String? = when {
        !Process.is64Bit() -> "this device is 32-bit, which leaves too little memory for the chosen voice."
        memory.isLowRamDevice -> "this device has too little memory for the chosen voice."
        prefs.getInt(FAILED, 0) >= 2 -> "the chosen voice failed to start twice. Choose it again to try once more."
        prefs.getFloat(SPEED, 0f) > SLOWEST -> "this device is too slow for the chosen voice."
        else -> null
    }?.let { "Cori is used: $it" }

    /** Gives Kokoro's memory back. The clips go on. */
    @Synchronized
    private fun tooMuch() {
        if (wanted?.engine != Engine.KOKORO) return
        shortSince = SystemClock.elapsedRealtime()
        settle()
    }

    /** Now and then: Android doesn't always tell, and nothing may be made for a long while. */
    fun checkMemory() {
        if (loaded?.engine == Engine.KOKORO && tight(0)) tooMuch()
    }

    /** Guidance is over: the big voice goes after a while, unless it is needed again. */
    fun rest() {
        guiding = false
        main.removeCallbacks(restNow)
        main.postDelayed(restNow, RESTS_MS)
    }

    private fun tight(needed: Long): Boolean = ActivityManager.MemoryInfo().also(memory::getMemoryInfo).let { it.lowMemory || it.availMem - it.threshold < needed }

    private fun book(folder: File, choice: VoiceChoice): ClipBook? = try {
        ClipBook(File(folder, "clips/${choice.clips}.bin"), File(folder, "clips/${choice.clips}.tsv"), opus)
    } catch (e: IOException) {
        Log.w(TAG, "No clips of ${choice.title}", e)
        null
    } catch (e: RuntimeException) {
        Log.w(TAG, "Broken clips of ${choice.title}", e)
        null
    }

    // ---- making ready ----

    private fun inBackground(work: () -> Unit) {
        jobs.incrementAndGet()
        making.execute {
            try {
                work()
            } finally {
                jobs.decrementAndGet()
            }
        }
    }

    /** Loads the voice ahead of the first sentence: that takes a second or more. */
    fun warmUp() {
        guiding = true
        main.removeCallbacks(restNow)
        if (shortSince?.let { SystemClock.elapsedRealtime() - it > SHORT_MS } == true && !tight(KOKORO_BYTES)) {
            shortSince = null
            settle()
        }
        // The second time only if the first has shown that this voice can't be used.
        inBackground { repeat(2) { val v = wanted; if (v == null || !v.own || open(v) != null) return@inBackground } }
    }

    /** Has a sentence ready for when it is due. */
    fun prepare(text: String) {
        val voice = wanted ?: return
        if (text == preparing || synchronized(ready) { text in ready }) return
        preparing = text
        inBackground { if (text == preparing) make(voice, text) }
    }

    /** Makes the first of these that isn't there yet; one at a time, and only while there is nothing else to do. */
    fun prepareNext(texts: List<String>) {
        val voice = wanted?.takeIf { it.own } ?: return
        if (jobs.get() > 0) return
        val next = texts.firstOrNull { compose(voice, it) == null } ?: return
        inBackground { if (voice === wanted) make(voice, next) }
    }

    /** Seconds this sentence takes, if that is known. */
    fun seconds(text: String): Double? {
        val voice = wanted ?: return null
        if (voice.book == null) return synchronized(ready) { ready[text] }?.seconds
        val pieces = compose(voice, text) ?: return null
        // As in ClipBook.join, near enough.
        return pieces.sumOf { (key, _) -> voice.book.seconds(key) ?: synchronized(ready) { ready[key] }?.seconds ?: 0.0 } + 0.13 * (pieces.size - 1)
    }

    /** The pieces of this sentence, if every one of them is there. */
    private fun compose(voice: Voice, text: String): List<Pair<String, Char>>? {
        val book = voice.book ?: return null
        return FixedSpeech.pieces(text) { it in book || synchronized(ready) { it in ready } }
    }

    /** Not on the main thread: unpacking the clips takes a moment. [made]: those of the pieces that were made on this device. */
    private fun join(book: ClipBook, pieces: List<Pair<String, Char>>, made: Map<String, Sound> = emptyMap()): Sound? = try {
        val began = SystemClock.elapsedRealtime()
        ClipBook.join(pieces.map { (key, after) -> (book.read(key) ?: made[key]?.samples ?: return null) to after }, book.rate)
            .also { Log.i(TAG, "Voice: ${pieces.size} pieces put together in ${SystemClock.elapsedRealtime() - began} ms") }
    } catch (e: IOException) {
        Log.w(TAG, "Can't read a clip", e)
        null
    }

    // ---- saying ----

    /** Says it, or [shorter] when it isn't ready and that is, but nothing once it is later than [untilMs]; then calls [done] on the main thread, whatever happens. */
    fun say(text: String, shorter: String? = null, untilMs: Long? = null, done: () -> Unit) {
        val mine = turn.get()
        plays.incrementAndGet()
        wanted?.let { fromPieces(it, text, shorter) }?.let { return play(mine, untilMs, done, it) }
        val began = SystemClock.elapsedRealtime()
        inBackground {
            val sound = soundOf({ wanted.takeIf { mine == turn.get() } }, { v -> fromPieces(v, text, shorter)?.invoke() }, { inParts(it, text) })
            val late = SystemClock.elapsedRealtime() - began
            if (late > 300) Log.i(TAG, "Voice: a sentence was ready $late ms late")
            play(mine, untilMs, done) { sound }
        }
    }

    /** From clips, and pieces made ahead; without its names when those aren't there. What comes back puts it together. */
    private fun fromPieces(voice: Voice, text: String, shorter: String?): (() -> Sound?)? {
        val book = voice.book ?: return null
        val whole = compose(voice, text)
        val pieces = whole ?: shorter?.let { compose(voice, it) } ?: return null
        val clips = pieces.count { it.first in book }
        // Kept now: by the time it is said they may have made room for others.
        val made = synchronized(ready) { pieces.mapNotNull { (key, _) -> if (key in book) null else ready[key]?.let { key to it } } }.toMap()
        if (clips + pieces.count { it.first in made } < pieces.size) return null
        Log.i(TAG, "Voice: ${if (whole == null) "the shorter sentence, " else ""}from $clips ready-made clips" + if (clips < pieces.size) " and ${pieces.size - clips} made ahead" else "")
        return { join(book, pieces, made) }
    }

    /** To hear a voice before choosing it. False: it has no clip, so only the one in use can be heard. */
    fun hear(choice: VoiceChoice): Boolean {
        val folder = asked?.first?.takeIf(::hasKokoro) ?: return false
        val book = book(folder, choice) ?: return false
        val pieces = FixedSpeech.pieces(Fixed.SAMPLE) { it in book } ?: return false
        stop()
        plays.incrementAndGet()
        play(turn.get(), null, {}) { join(book, pieces) }
        return true
    }

    fun chime(chime: Cue.Chime) {
        plays.incrementAndGet()
        val mine = turn.get()
        val until = SystemClock.elapsedRealtime() + LATE_CHIME_MS
        ringing.execute {
            try {
                playNow(chimes.getValue(chime), mine, until)
            } finally {
                plays.decrementAndGet()
            }
        }
    }

    fun stop() {
        turn.incrementAndGet()
        preparing = null
    }

    // ---- on the voice thread ----

    private fun release() {
        tts?.release()
        tts = null
        loaded = null
    }

    private fun open(voice: Voice): OfflineTts? {
        if (voice !== wanted) return null
        if (voice === loaded) return tts
        release()
        val folder = voice.folder
        val kokoro = voice.engine == Engine.KOKORO
        if (kokoro && tight(KOKORO_BYTES)) {
            tooMuch()
            return null
        }
        // Its threads take over this priority. Kokoro has time: the map and a new route go first.
        Process.setThreadPriority(if (kokoro) Process.THREAD_PRIORITY_DEFAULT + 5 else Process.THREAD_PRIORITY_DEFAULT)
        val began = SystemClock.elapsedRealtime()
        // Should the app be ended by it twice, it isn't tried again by itself.
        if (kokoro) prefs.edit().putBoolean(OPENING, true).commit()
        val espeak = "$folder/espeak-ng-data"
        val model = if (kokoro) OfflineTtsModelConfig(
            kokoro = OfflineTtsKokoroModelConfig(
                model = "$folder/kokoro/model.onnx", voices = "$folder/kokoro/voices.bin", tokens = "$folder/kokoro/tokens.txt", dataDir = espeak,
                lexicon = "$folder/kokoro/lexicon-gb-en.txt",
                // Without it the British voices speak with American sounds.
                lang = "en",
            ),
            numThreads = if (Runtime.getRuntime().availableProcessors() >= 8) 4 else 2,
        ) else OfflineTtsModelConfig(
            vits = OfflineTtsVitsModelConfig(model = "$folder/${voice.engine.file}.onnx", tokens = "$folder/${voice.engine.file}.tokens.txt", dataDir = espeak),
            numThreads = 2,
        )
        val opened = OfflineTts(null, OfflineTtsConfig(model = model))
        tts = opened
        loaded = voice
        Log.i(TAG, "Voice opened in ${SystemClock.elapsedRealtime() - began} ms")
        if (kokoro) {
            if (!prefs.contains(SPEED)) measure(opened, voice)
            prefs.edit().remove(OPENING).remove(FAILED).commit()
            if (prefs.getFloat(SPEED, 0f) > SLOWEST) {
                if (voice === wanted) settle()
                return null
            }
            if (!guiding) main.post { if (!guiding) rest() }
        }
        return opened
    }

    /** Seconds of work for a second of speech: the better of two, as something else may have been going on. */
    private fun measure(tts: OfflineTts, voice: Voice) {
        val speed = (1..2).minOf {
            val began = SystemClock.elapsedRealtime()
            val made = tts.generate("Turn left onto Mill Lane, towards the town centre.", numberOf(voice), 1f)
            (SystemClock.elapsedRealtime() - began) / 1000f / (made.samples.size.toFloat() / made.sampleRate).coerceAtLeast(0.1f)
        }
        Log.i(TAG, String.format(Locale.UK, "Voice: %.2f of real time on this device", speed))
        prefs.edit().putFloat(SPEED, speed).commit()
    }

    /** Only the sentences that aren't there yet are made: "Is that right?" is a clip, the place before it isn't. */
    private fun inParts(voice: Voice, text: String): Sound? {
        val parts = FixedSpeech.sentences(text)
        if (!voice.own || voice.book == null || parts.size < 2) return make(voice, text)
        for (part in parts) if (compose(voice, part) == null) make(voice, part) ?: return null
        return fromPieces(voice, text, null)?.invoke() ?: make(voice, text)
    }

    private fun make(voice: Voice, text: String): Sound? {
        val book = voice.book.takeIf { voice.own }
        val kokoro = voice.engine == Engine.KOKORO
        val key = if (book != null) FixedSpeech.key(text) else text
        synchronized(ready) { ready[key] }?.let { return it }
        if (kokoro && tight(0)) {
            tooMuch()
            return null
        }
        return try {
            val made = (open(voice) ?: return null).generate(Phrases.spelt(pronunciation.of(Phrases.british(text))), if (kokoro) numberOf(voice) else 0, 1f)
            if (made.samples.isEmpty()) return null
            val sound = if (book != null) {
                // Cut and as loud as the clips, to fit between them.
                val s = ClipBook.trimmed(made.samples, made.sampleRate)
                val gain = if (kokoro) book.gain else evened(s)
                Sound(FloatArray(s.size) { (s[it] * gain).coerceIn(-0.98f, 0.98f) }, made.sampleRate)
            } else {
                // These voices differ a lot in loudness.
                val gain = (LOUD / (made.samples.maxOf { abs(it) } + 1e-4f)).coerceAtMost(6f)
                Sound(FloatArray(made.samples.size) { made.samples[it] * gain }, made.sampleRate)
            }
            if (voice === wanted) synchronized(ready) { ready[key] = sound }
            sound
        } catch (e: Exception) {
            Log.w(TAG, "The voice can't say this", e)
            null
        }
    }

    /** Cori's sentences differ in loudness: to the measure of the clips, as in tools/make_voice.py. */
    private fun evened(samples: FloatArray): Float {
        val voiced = samples.filter { abs(it) > 0.02f }
        return if (voiced.isEmpty()) 1f else (CLIP_LOUD / sqrt(voiced.sumOf { it * it.toDouble() } / voiced.size)).toFloat().coerceAtMost(6f)
    }

    /** ClipBook reads from files, so the clips in the app are copied out, once for each version of the app. */
    private fun unpacked(name: String): ClipBook? = try {
        val folder = File(context.noBackupFilesDir, "clips")
        val mark = File(folder, "$name.from")
        val version = BuildConfig.VERSION_CODE.toString()
        if (!mark.isFile || mark.readText() != version) {
            folder.mkdirs()
            mark.delete()
            for (file in listOf("$name.bin", "$name.tsv")) context.assets.open("clips/$file").use { from -> File(folder, file).outputStream().use(from::copyTo) }
            mark.writeText(version)
        }
        ClipBook(File(folder, "$name.bin"), File(folder, "$name.tsv"))
    } catch (e: IOException) {
        Log.w(TAG, "No clips: $name", e)
        null
    } catch (e: RuntimeException) {
        Log.w(TAG, "Broken clips: $name", e)
        null
    }

    // ---- playing ----

    /** After [plays] has gone up. */
    private fun play(mine: Int, untilMs: Long?, done: () -> Unit, sound: () -> Sound?) = playing.execute {
        try {
            if (mine == turn.get()) sound()?.let { playNow(it, mine, untilMs) }
        } finally {
            plays.decrementAndGet()
            main.post(done)
        }
    }

    private fun playNow(sound: Sound, mine: Int, untilMs: Long?) {
        if (mine != turn.get() || sound.samples.isEmpty()) return
        val late = SystemClock.elapsedRealtime() - (untilMs ?: Long.MAX_VALUE)
        if (late > 0) {
            Log.i(TAG, "Sound: left out, $late ms too late")
            main.post { onLate?.invoke(late) }
            return
        }
        main.removeCallbacks(letGo)
        // Refused during a telephone call, for instance.
        if (audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return
        try {
            val track = AudioTrack.Builder().setAudioAttributes(navigation)
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sound.rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(sound.samples.size * 4).build()
            try {
                track.write(sound.samples, 0, sound.samples.size, AudioTrack.WRITE_BLOCKING)
                track.play()
                val end = SystemClock.elapsedRealtime() + (sound.seconds * 1000).toLong() + TAIL_MS
                while (mine == turn.get() && SystemClock.elapsedRealtime() < end) Thread.sleep(20)
            } finally {
                track.release()
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Can't play a sound", e)
        } finally {
            main.postDelayed(letGo, 300)
        }
    }

    private val chimes = mapOf(
        Cue.Chime.SINGLE to chime(0.45f, 880.0 to 0.0),
        Cue.Chime.DOUBLE to chime(0.45f, 880.0 to 0.0, 1174.7 to 0.2),
        Cue.Chime.LISTEN to chime(0.45f, 1046.5 to 0.0, 1396.9 to 0.09),
        Cue.Chime.DEAF to chime(0.3f, 523.3 to 0.0),
        Cue.Chime.SOFT to chime(0.22f, 587.3 to 0.0, 440.0 to 0.16),
    )

    /** Bell-like notes: hertz, and seconds from the start. */
    private fun chime(loud: Float, vararg notes: Pair<Double, Double>): Sound {
        val sound = FloatArray(((notes.last().second + 0.45) * RATE).toInt())
        for ((hertz, from) in notes) for (i in (from * RATE).toInt() until sound.size) {
            val t = i.toDouble() / RATE - from
            val swell = minOf(1.0, t / 0.005) * minOf(1.0, (sound.size - i) / (0.05 * RATE))
            sound[i] += (loud * swell * exp(-t * 9) * (sin(2 * PI * hertz * t) + 0.25 * sin(4 * PI * hertz * t))).toFloat()
        }
        return Sound(sound, RATE)
    }

    companion object {
        private const val TAG = "FindIt"
        private const val KEPT = 12
        private const val KEPT_PIECES = 40
        private const val LOUD = 0.9f
        private const val CLIP_LOUD = 0.12
        /** A chime later than this means nothing any more. */
        private const val LATE_CHIME_MS = 700L
        private const val RATE = 22_050
        /** Until the last of it has really been heard. */
        private const val TAIL_MS = 150L
        private const val SPEED = "speed"
        private const val OPENING = "opening"
        private const val FAILED = "failed"
        /** After the end of guidance: another route may follow. */
        private const val RESTS_MS = 120_000L
        /** After a shortage of memory, Kokoro is tried again at the start of a route this much later. */
        private const val SHORT_MS = 600_000L
        /** Seconds of work for a second of speech. Slower than this, the pieces of the next turns wouldn't be ready in time. */
        private const val SLOWEST = 1.5f
        /** What Kokoro takes, and some room. */
        private const val KOKORO_BYTES = 800_000_000L

        private fun hasKokoro(folder: File) = listOf("model.onnx", "voices.bin", "tokens.txt", "lexicon-gb-en.txt").all { File(folder, "kokoro/$it").isFile }

        private fun hasClips(folder: File, v: VoiceChoice) = listOf("bin", "tsv").all { File(folder, "clips/${v.clips}.$it").isFile }

        /** The newer packages have only the British speakers, from the first of them on. The older ones have all 54. */
        private fun numberOf(voice: Voice) = if (File(voice.folder, "kokoro/voices.bin").length() == BRITISH * STYLE_BYTES) voice.speaker - FIRST_BRITISH else voice.speaker
        private const val FIRST_BRITISH = 20
        private const val BRITISH = 8
        private const val STYLE_BYTES = 510L * 256 * 4

        /** Any package: the one with eight Kokoro voices, that with only Lily and Daniel, or the first, with the northern man. */
        fun complete(folder: File): Boolean {
            fun piper(name: String) = File(folder, "$name.onnx").isFile && File(folder, "$name.tokens.txt").isFile
            val clips = listOf(VoiceChoice.LILY, VoiceChoice.DANIEL, VoiceChoice.CORI).all { hasClips(folder, it) }
            return piper("female") && (hasKokoro(folder) && clips || piper("male")) &&
                File(folder, "espeak-ng-data/phontab").isFile && File(folder, "espeak-ng-data/en_dict").isFile
        }

        /** The licence of Kokoro, as it came with it. */
        fun licence(folder: File?): String? = folder?.let { File(it, "kokoro/LICENSE") }?.takeIf { it.isFile }?.readText()
    }
}
