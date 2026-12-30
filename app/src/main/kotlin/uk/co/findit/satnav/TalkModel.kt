package uk.co.findit.satnav

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import uk.co.findit.satnav.core.Category
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.SearchText
import uk.co.findit.satnav.core.SpokenCommand
import uk.co.findit.satnav.core.SpokenGap
import uk.co.findit.satnav.core.SpokenIntent
import uk.co.findit.satnav.core.SpokenMatch
import uk.co.findit.satnav.core.SpokenPlace
import uk.co.findit.satnav.core.SpokenSteps
import uk.co.findit.satnav.core.Sureness
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.SearchResult
import uk.co.findit.satnav.guidance.Cue

/**
 * Hands-free speech: "Hey Findit", what is wanted, one question at a time so that each answer is one of a short list, and a question that has to be answered with yes. Without a clear yes nothing
 * ever changes. Main thread only.
 */
class TalkModel(context: Context, private val scope: CoroutineScope, private val guide: GuidanceModel, private val app: App) {
    /** What it can do, all of it only after a yes. */
    interface App {
        /** Shows the nearest four of them, to be tapped instead of answering: only when "nearest" was said. */
        fun list(places: List<Place>)
        val hasRoute: Boolean
        /** A page with something to press is open, or a route is being worked out: not now. */
        val busy: Boolean
        suspend fun words(): Map<String, String>
        suspend fun match(c: SpokenCommand): SpokenMatch?
        val here: LatLon?
        /** Points along the present route. */
        fun ahead(): List<LatLon>
        suspend fun <T> step(what: (SpokenSteps) -> T): T?
        /** What is likely to be said here. */
        suspend fun likely(): String
        /** Shows the list; the nearest ones, the nearest first, and how far they are, in words. */
        suspend fun nearest(c: Category): List<Pair<Place, String>>
        suspend fun nearestOther(kind: String): List<Pair<Place, String>>
        fun go(place: Place, instead: Boolean)
        fun cancelRoute()
        fun mute(on: Boolean)
        fun show(text: String)
        /** Takes away what [show] has put there. */
        fun hush()
    }

    private val ears = Ears(context, ::woken) { trouble = it }
    private var talk: Job? = null
    /** The words for the first question, and for a yes or no. */
    private var kinds = ""
    /** Why it can't listen, for Settings. */
    var trouble by mutableStateOf<String?>(null)
        private set
    val allowed: Boolean get() = ears.allowed

    /** Only with the app on the screen: the microphone is never open unseen. */
    fun listen(on: Boolean) {
        listening = on
        if (on) {
            // The first time takes a moment, so not only when it is wanted.
            scope.launch { app.words(); kinds = app.step { it.likelyKinds() }.orEmpty() }
            return ears.start()
        }
        talk?.cancel()
        ears.stop()
    }

    /** Something was pressed: no more is asked, said or listened for, and nothing is changed by it. */
    fun drop() {
        if (talk?.isActive != true) return
        talk?.cancel()
        app.hush()
    }

    private var listening = false

    /**
     * Asks something the driver hasn't asked for. [answered] gets true or false, or null when there was no clear answer; nothing
     * when something is pressed first. False: it can't listen now, and nothing has been said.
     */
    fun offer(question: String, answered: (Boolean?) -> Unit): Boolean {
        if (!listening || !ears.allowed || trouble != null || talk?.isActive == true || app.busy) return false
        talk = scope.launch {
            ears.deaf = true // to its own voice, for the wake word
            val yes = try {
                unasked(question)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Talk: failed", e)
                null
            } finally {
                ears.deaf = false
            }
            app.hush()
            answered(yes)
        }
        return true
    }

    /** Whoever says nothing is left alone: it isn't asked again. */
    private suspend fun unasked(question: String): Boolean? {
        say(question)
        repeat(2) { again ->
            val text = hear(YES_NO)
            if (text.isEmpty()) return null
            when (SpokenCommand.parse(listOf(text), app.words()).intent) {
                SpokenIntent.YES -> return true
                SpokenIntent.NO, SpokenIntent.CANCEL -> return false
                else -> Unit
            }
            if (SearchText.fold(text).split(' ')[0] in NOES) return false
            if (again == 0) say(YES_OR_NO)
        }
        return null
    }

    private fun woken() {
        if (talk?.isActive == true) return
        talk = scope.launch {
            try {
                if (app.busy) guide.chime(Cue.Chime.DEAF) else converse()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Talk: failed", e)
                app.show("That didn't work. Nothing has changed.")
                guide.chime(Cue.Chime.DEAF)
            } finally {
                ears.deaf = false
            }
        }
    }

    // ---- hearing and saying ----

    /** [likely]: what the answer will probably be one of. */
    private suspend fun hear(likely: String): String {
        ears.likely = likely
        guide.chime(Cue.Chime.LISTEN)
        app.show("Listening…")
        delay(CHIME_MS)
        val text = suspendCancellableCoroutine { c ->
            c.invokeOnCancellation { ears.forget() }
            ears.sentence(LONGEST_S) { if (c.isActive) c.resume(it) }
        }
        app.show(if (text.isEmpty()) "Nothing heard" else "Heard: ${text.lowercase()}")
        guide.record("heard", "text" to text)
        return text
    }

    private suspend fun say(text: String) {
        guide.record("talk", "text" to text)
        app.show(text)
        // A "yes" counts only for a question that was heard.
        check(guide.sayAndWait(text)) { "not said: $text" }
        delay(ECHO_MS)
    }

    private sealed class Answer {
        data object Yes : Answer()
        data object No : Answer()
        data object Stop : Answer()
        /** Neither: something else is wanted. */
        class Instead(val text: String) : Answer()
    }

    /** Asks until there is a clear answer, twice at most. */
    private suspend fun ask(question: String): Answer {
        say(question)
        repeat(2) { again ->
            val text = hear(YES_NO)
            val c = SpokenCommand.parse(listOf(text), app.words())
            when (c.intent) {
                SpokenIntent.YES -> return Answer.Yes
                SpokenIntent.NO -> return Answer.No
                SpokenIntent.CANCEL -> return Answer.Stop
                SpokenIntent.GO, SpokenIntent.ADD_STOP, SpokenIntent.NEAREST -> return Answer.Instead(text)
                else -> Unit
            }
            val words = SearchText.fold(text).split(' ')
            // "No, that's in Kent": the no is what matters. A yes with more behind it isn't clear.
            if (words[0] in NOES) return Answer.No
            if (again == 0) say(YES_OR_NO)
        }
        return Answer.Stop
    }

    // ---- the conversation ----

    private suspend fun converse() {
        if (kinds.isEmpty()) kinds = app.step { it.likelyKinds() }.orEmpty()
        var text = ""
        repeat(ROUNDS) { round ->
            if (text.isEmpty()) {
                say(if (round == 0) WHAT else WHAT_AGAIN)
                text = hear(kinds)
                if (text.isEmpty()) return if (round == 0) guide.chime(Cue.Chime.DEAF) else say(UNCHANGED)
            }
            text = answer(text, last = round == ROUNDS - 1) ?: return
        }
        say(UNCHANGED)
    }

    /** Null: finished. Empty: something has to be said again. Otherwise what was said instead of an answer. */
    private suspend fun answer(text: String, last: Boolean): String? {
        val plain = SearchText.fold(text)
        if (END_ROUTE.containsMatchIn(plain) && app.hasRoute) {
            when (val a = ask("Cancel the route?")) {
                Answer.Yes -> {
                    app.cancelRoute()
                    say("Route cancelled.")
                }
                is Answer.Instead -> return a.text
                else -> say(UNCHANGED)
            }
            return null
        }
        if (plain == "mute" || plain == "unmute" || plain == "be quiet") {
            app.mute(plain != "unmute")
            guide.chime(Cue.Chime.DEAF)
            return null
        }
        val c = SpokenCommand.parse(listOf(text), app.words())
        if (c.intent == SpokenIntent.CANCEL || c.intent == SpokenIntent.NO) {
            say(UNCHANGED)
            return null
        }
        if (c.intent == SpokenIntent.YES || c.intent == SpokenIntent.NOTHING) return again(last)
        val wish = when {
            c.intent == SpokenIntent.ADD_STOP || c.asStop -> SpokenIntent.ADD_STOP
            c.intent == SpokenIntent.GO -> SpokenIntent.GO
            else -> SpokenIntent.PLACE_ONLY
        }
        return when (val said = app.step { it.wish(text) }) {
            is SpokenSteps.Said.Place -> look(said.wish, wish)
            SpokenSteps.Said.Address -> address(wish)
            SpokenSteps.Said.Town -> {
                when (val t = town(TOWN)) {
                    is Area.In -> offer(place(t.town), "${t.town.full()}.", wish).second
                    is Area.Instead -> t.text
                    else -> null
                }
            }
            null -> if (c.intent == SpokenIntent.NEAREST && c.category != null) look(SpokenSteps.Wish(c.category, null, c.heard, nearest = true), wish)
            else if (c.readings.isEmpty() && c.postcodes.isEmpty()) "" else outright(c, last)
        }
    }

    // ---- one question at a time ----

    private sealed class Area {
        class In(val town: SpokenPlace) : Area()
        data object Nearest : Area()
        class Instead(val text: String) : Area()
        /** Given up, and said so. */
        data object Stop : Area()
    }

    private fun SpokenPlace.full() = listOfNotNull(name, context).joinToString(", ")
    private fun place(p: SpokenPlace) = Place(p.name, p.at, p.context, area = p.kind == 1 || p.kind == 5)
    private suspend fun refused(text: String) = SpokenCommand.parse(listOf(text), app.words()).intent == SpokenIntent.NO
    private suspend fun stop(text: String) = SpokenCommand.parse(listOf(text), app.words()).intent == SpokenIntent.CANCEL

    /** Asks for a town until there is one. Only one that was heard clearly isn't asked about: it is named in what is said next. [said]: it has been said already. */
    private suspend fun town(question: String, said: String? = null, before: String = ""): Area {
        val here = app.here ?: return Area.Stop.also { say("I don't know where you are yet.") }
        val likely = app.step { it.likelyTowns(here) }.orEmpty()
        val refused = HashSet<Long?>()
        repeat(TRIES) { n ->
            val text = said.takeIf { n == 0 } ?: run {
                say((if (n == 0) before else "") + question)
                hear(likely)
            }
            if (text.isNotEmpty()) {
                if (stop(text)) return Area.Stop.also { say(UNCHANGED) }
                if (question == AREA && app.step { it.any(text) } == true) return Area.Nearest
                val m = app.step { it.towns(text, here, app.ahead()) }
                val found = m?.places.orEmpty().filter { it.id !in refused }
                if (m?.sureness == Sureness.CLEAR && found.isNotEmpty() && found[0] === m.places[0]) return Area.In(found[0])
                for ((i, p) in found.take(3).withIndex()) when (val a = ask((if (i > 0) "Or " else "") + p.full() + ". Is that right?")) {
                    Answer.Yes -> return Area.In(p)
                    Answer.No -> refused.add(p.id)
                    Answer.Stop -> return Area.Stop.also { say(UNCHANGED) }
                    is Answer.Instead -> return Area.Instead(a.text)
                }
            }
            say(SORRY)
        }
        return Area.Stop
    }

    /** A kind of place or a shop: where, and then which one. As in [answer]. */
    private suspend fun look(w: SpokenSteps.Wish, wish: SpokenIntent): String? {
        if (w.nearest && w.town == null) return nearest(w, wish)
        val title = w.title.replaceFirstChar { it.uppercase() }
        val town = when (val t = town(AREA, w.town, "$title. ")) {
            is Area.In -> t.town
            Area.Nearest -> return nearest(w, wish)
            is Area.Instead -> return t.text
            Area.Stop -> return null
        }
        val all = app.step { it.around(w, town.at) }.orEmpty()
        if (all.isEmpty()) {
            say("${town.name}. I can't find one near there.")
            return null
        }
        val named = app.step { it.named(all) }.orEmpty()
        // A shop's name says nothing about which one, and with one or two there is nothing to choose.
        if (w.kind == null || named.size < 3) return choose(all, "${town.name}. The nearest to the middle is ", wish)
        val likely = app.step { it.likelyNames(named) }.orEmpty()
        val refused = HashSet<Long?>()
        repeat(TRIES) { n ->
            val text = w.name.takeIf { n == 0 } ?: run {
                say((if (n == 0) "${town.name}. " else "") + WHICH)
                hear(likely)
            }
            if (text.isNotEmpty()) {
                if (stop(text)) {
                    say(UNCHANGED)
                    return null
                }
                // Not that town.
                if (refused(text)) return look(w.copy(town = null), wish)
                if (app.step { it.any(text) } == true) {
                    app.list(all.map(::place))
                    return choose(all, "The nearest to the middle is ", wish)
                }
                val found = app.step { it.pick(text, named) }.orEmpty().filter { it.id !in refused }
                for ((i, r) in found.withIndex()) {
                    val (settled, next) = offer(place(r), (if (i > 0) "Or " else "") + r.title + (if (i == 0) ", ${town.name}." else "."), wish)
                    if (settled) return next
                    refused.add(r.id)
                }
            }
            if (n < TRIES - 1) say(SORRY)
        }
        return choose(all, "The nearest to the middle is ", wish)
    }

    private fun place(r: SearchResult) = Place(r.title, r.at, r.context, r.area)

    /** Offers the first three. */
    private suspend fun choose(list: List<SearchResult>, before: String, wish: SpokenIntent): String? {
        for ((i, r) in list.take(3).withIndex()) {
            val (settled, next) = offer(place(r), (if (i == 0) before else "Or ") + listOfNotNull(r.title, r.context).joinToString(", ") + ".", wish)
            if (settled) return next
        }
        say(UNCHANGED)
        return null
    }

    private suspend fun nearest(w: SpokenSteps.Wish, wish: SpokenIntent): String? {
        val here = app.here
        if (w.kind != null || here == null) return nearest(SpokenCommand(SpokenIntent.NEAREST, category = w.kind, asStop = wish == SpokenIntent.ADD_STOP, heard = w.title))
        val all = app.step { it.nearest(w, here) }.orEmpty()
        if (all.isEmpty()) {
            say("I can't find one near here.")
            return null
        }
        app.list(all.map(::place))
        return choose(all, "The nearest is ", wish)
    }

    private suspend fun address(wish: SpokenIntent): String? {
        val town = when (val t = town(TOWN)) {
            is Area.In -> t.town
            is Area.Instead -> return t.text
            else -> return null
        }
        val likely = app.step { it.likelyStreets(town) }.orEmpty()
        repeat(TRIES) { n ->
            say((if (n == 0) "${town.name}. " else "") + STREET)
            val text = hear(likely)
            if (text.isNotEmpty()) {
                if (stop(text)) {
                    say(UNCHANGED)
                    return null
                }
                if (refused(text)) return address(wish)
                // With the town behind it, it is an address like any other. Only those in or near that town.
                val m = app.match(SpokenCommand.parse(listOf(text + " in " + town.name)))
                for ((i, p) in m?.places.orEmpty().filter { it.gap != SpokenGap.STREET_NOT_FOUND && Flat.metres(it.at, town.at) < STREETS_M }.take(3).withIndex()) {
                    val (settled, next) = offer(place(p), said(p, i), wish)
                    if (settled) return next
                }
            }
            say(SORRY)
        }
        return null
    }

    /** All of it said in one go: "take me to Exeter". Only what fits well; otherwise it is asked step by step. */
    private suspend fun outright(c: SpokenCommand, last: Boolean): String? {
        val m = app.match(c)
        val p = m?.places?.firstOrNull()?.takeIf { m.sureness == Sureness.CLEAR || it.confidence >= SURE_ENOUGH } ?: return again(last)
        val (settled, next) = offer(place(p), said(p, 0), c.intent)
        return if (settled) next else if (last) again(true) else ""
    }

    private suspend fun again(last: Boolean): String? {
        say(SORRY)
        return if (last) null else ""
    }

    private suspend fun nearest(c: SpokenCommand): String? {
        val kind = Category.entries.firstOrNull { it.key == c.category } ?: Category.COFFEE.takeIf { c.category == "cafe" }
        val found = (if (kind != null) app.nearest(kind) else app.nearestOther(c.category?.replace('_', ' ') ?: c.heard))
        if (found.isEmpty()) {
            say("I can't find one near here.")
            return null
        }
        for ((i, one) in found.take(3).withIndex()) {
            val (settled, next) = offer(one.first, (if (i == 0) "The nearest is " else "Or ") + "${one.first.name}, ${one.second}.", if (app.hasRoute) SpokenIntent.ADD_STOP else SpokenIntent.GO)
            if (settled) return next
        }
        say(UNCHANGED)
        return null
    }

    private fun said(p: SpokenPlace, i: Int): String {
        val name = listOfNotNull(p.name, p.context).joinToString(", ")
        return when {
            i > 0 -> "Or $name."
            p.gap == SpokenGap.NUMBER_NOT_KNOWN -> "I don't know number ${p.missing}, only the street: $name."
            p.gap == SpokenGap.STREET_NOT_FOUND -> "I can't find that street, only $name."
            else -> "$name."
        }
    }

    /**
     * Asks whether [place] is what is wanted, and does it after a yes. First: is the matter settled? Not after a no: it may be
     * another place. Second: as in [answer].
     */
    private suspend fun offer(place: Place, found: String, wish: SpokenIntent): Pair<Boolean, String?> {
        val question = when {
            !app.hasRoute -> "Shall I go there?"
            wish == SpokenIntent.ADD_STOP -> "Shall I add it as a stop?"
            wish == SpokenIntent.GO -> "Shall I change the destination?"
            else -> "Is that right?"
        }
        when (val a = ask("$found $question")) {
            Answer.Yes -> Unit
            Answer.No -> return false to null
            Answer.Stop -> {
                say(UNCHANGED)
                return true to null
            }
            is Answer.Instead -> return true to a.text
        }
        if (app.hasRoute && wish == SpokenIntent.PLACE_ONLY) {
            when (val a = ask("Shall I change the destination?")) {
                Answer.Yes -> app.go(place, instead = true)
                Answer.No -> when (val b = ask("Shall I add it as a stop?")) {
                    Answer.Yes -> app.go(place, instead = false)
                    is Answer.Instead -> return true to b.text
                    else -> say(UNCHANGED)
                }
                is Answer.Instead -> return true to a.text
                Answer.Stop -> say(UNCHANGED)
            }
            return true to null
        }
        app.go(place, instead = !app.hasRoute || wish == SpokenIntent.GO)
        return true to null
    }

    private companion object {
        const val TAG = "FindIt"
        const val LONGEST_S = 12.0
        /** The chime isn't to be heard by its own ears. */
        const val CHIME_MS = 450L
        const val ECHO_MS = 200L
        const val ROUNDS = 4
        const val TRIES = 3
        const val SURE_ENOUGH = .5
        const val STREETS_M = 12_000.0
        const val YES_NO = "YES/NO/YES PLEASE/NO THANKS/CANCEL"
        val NOES = setOf("no", "nope", "nah", "naw")
        val END_ROUTE = Regex("^(?:please )?(?:cancel|council|counsel|stop|end) (?:the |this |my )?(?:route|root|navigation|navigating|guidance|journey|trip)\\b")
        // As they stand in tools/make_voice.py, PROMPTS: so there are clips of them.
        const val YES_OR_NO = "Please say yes or no."
        const val WHAT = "What are you looking for?"
        const val WHAT_AGAIN = "Say a kind of place, a shop, an address or a town."
        const val AREA = "In which area? Say a town, or nearest."
        const val TOWN = "Which town?"
        const val WHICH = "Which one? Say its name, or nearest."
        const val STREET = "Which street, and what number?"
        const val SORRY = "Sorry, I didn't catch that."
        const val UNCHANGED = "OK, nothing has changed."
    }
}
