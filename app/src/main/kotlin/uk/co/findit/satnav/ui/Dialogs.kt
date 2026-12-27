package uk.co.findit.satnav.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uk.co.findit.satnav.Ask
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.Why
import uk.co.findit.satnav.Words
import uk.co.findit.satnav.core.MotionState

/** MAIN: what is mostly wanted, as on the search screen. */
internal enum class Look { GO, MAIN, PLAIN, DANGER }

internal class Answer(val text: String, val look: Look = Look.PLAIN, val enabled: Boolean = true, val note: String? = null, val onTap: () -> Unit)

/** A box over the screen, with its answers in a row, or one above the other where there's no width. */
@Composable
private fun Dialog(title: String, lines: List<String>, answers: List<Answer>, middle: @Composable () -> Unit = {}) {
    val palette = LocalPalette.current
    // Swallows touches, so that nothing behind it can be pressed.
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0x8C000000)).blocked(), contentAlignment = Alignment.Center) {
        val row = maxWidth > 640.dp
        Column(
            Modifier.padding(12.dp).widthIn(max = 780.dp).fillMaxWidth().heightIn(max = maxHeight - 24.dp)
                .clip(RoundedCornerShape(16.dp)).background(palette.ui).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, color = palette.ink, fontSize = 27.sp, fontWeight = FontWeight.Black, lineHeight = 31.sp)
            for (l in lines) Text(l, color = palette.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, lineHeight = 25.sp)
            middle()
            if (row && answers.size <= 5) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { for (a in answers) AnswerButton(a, Modifier.weight(1f)) }
            } else {
                for (a in answers) AnswerButton(a, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun AnswerButton(a: Answer, modifier: Modifier) {
    val palette = LocalPalette.current
    // It may lie on the very place that was tapped.
    val held = a.look == Look.MAIN && justAppeared()
    val back = when {
        !a.enabled -> palette.ui
        a.look == Look.GO -> palette.sign
        a.look == Look.MAIN -> palette.plan.go
        else -> palette.ui
    }
    val ink = when {
        !a.enabled -> palette.soft
        a.look == Look.GO -> Color.White
        a.look == Look.MAIN -> palette.plan.goInk
        a.look == Look.DANGER -> palette.danger
        else -> palette.ink
    }
    Column(
        modifier.clip(RoundedCornerShape(12.dp)).background(back)
            .border(3.dp, if (back != palette.ui) back else palette.line, RoundedCornerShape(12.dp))
            .press(enabled = a.enabled && !held, onTap = a.onTap).heightIn(min = 92.dp).padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Text(a.text, color = ink, fontSize = 21.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center, lineHeight = 24.sp)
        a.note?.let { Text(it, color = palette.soft, fontSize = 14.sp, textAlign = TextAlign.Center) }
    }
}

/** Whatever is being asked, over everything else. Never while moving: see [ChoiceStrip]. */
@Composable
fun Dialogs(model: FindItViewModel) {
    if (model.motion == MotionState.MOVING) return
    val planning = model.planning
    val trip = model.trip
    when (val ask = planning.ask) {
        is Ask.Choose -> Dialog(
            ask.place.name, listOfNotNull(ask.place.detail, ask.note?.let { it.replaceFirstChar { c -> c.uppercase() } }) +
                ask.state?.let { s -> listOfNotNull(warningOf(model, s), hoursLine(s.row.found.poi, model.trustedNow())) + s.price?.lines.orEmpty() }.orEmpty(),
            listOf(
                Answer("Set as destination", Look.MAIN) { planning.setDestination(ask.place) },
                Answer("Add as waypoint") { planning.addWaypoint(ask.place) },
                Answer("Save as favourite") { planning.askSlot(ask.place) },
                Answer("Cancel") { planning.dismiss() },
            ),
        ) { if (trip.active != null) Note("Set as destination deletes the current route and starts guiding at once.") }
        is Ask.Slot -> Dialog(
            "Save as favourite", listOf(ask.place.name), listOf(Answer("Cancel") { planning.dismiss() }),
        ) {
            planning.favourites.forEachIndexed { i, f ->
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).border(2.dp, LocalPalette.current.line, RoundedCornerShape(10.dp))
                        .press { planning.askToSave(i, ask.place) }.heightIn(min = 58.dp).padding(horizontal = 14.dp, vertical = 5.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Heading(f.name)
                    Note(f.place?.name ?: "Empty")
                }
            }
        }
        is Ask.Replace -> Dialog(
            "Replace ${planning.favourites[ask.slot].name}?", listOf("Now: ${planning.favourites[ask.slot].place?.name.orEmpty()}", "New: ${ask.place.name}"),
            listOf(Answer("Replace", Look.DANGER) { planning.saveTo(ask.slot, ask.place) }, Answer("Cancel") { planning.dismiss() }),
        )
        is Ask.DeleteFavourite -> Dialog(
            "Clear ${planning.favourites[ask.slot].name}?", listOf(planning.favourites[ask.slot].place?.name.orEmpty(), "It stays in the list, empty."),
            listOf(Answer("Clear", Look.DANGER) { planning.deleteFavourite(ask.slot) }, Answer("Cancel") { planning.dismiss() }),
        )
        is Ask.DeleteRecent -> Dialog(
            "Delete ${ask.place.name}?", listOf("It is removed completely."),
            listOf(Answer("Delete", Look.DANGER) { planning.deleteRecent(ask.place) }, Answer("Cancel") { planning.dismiss() }),
        )
        is Ask.Rename -> Box(Modifier.fillMaxSize().background(LocalPalette.current.ui).blocked()) {
            Column(Modifier.fillMaxSize()) {
                Header("Name: ${ask.text}|", HeaderAction("Cancel") { planning.dismiss() }, listOf(HeaderAction("Save", HeaderStyle.GO) { planning.rename() }))
                Box(Modifier.weight(1f))
                Keyboard(ask.text) { planning.typeName(it) }
            }
        }
        null -> if (!waitsInStrip(model)) routeChoice(model, moving = false)?.let { Dialog(it.title, it.lines, it.answers) }
    }
}

/** A choice about the route that only the driver can make. */
class RouteChoice internal constructor(internal val title: String, internal val lines: List<String>, internal val answers: List<Answer>)

/**
 * Does the choice wait in the strip, leaving the map in view? Always while moving; and when a check on the way
 * has put it up, at every stop too, unless the driver has asked to read all of it.
 */
fun waitsInStrip(model: FindItViewModel): Boolean =
    !model.canChange || model.trip.stuck?.why == Why.RECHECKED && !model.trip.readingAll

fun routeChoice(model: FindItViewModel, moving: Boolean): RouteChoice? {
    val trip = model.trip
    return if (trip.working != null) null else if (trip.short != null) stopsShort(model) else unreachable(model, moving)
}

/** What [ChoiceStrip] needs, in millimetres: its buttons are never under 15 mm. */
class StripSize(widthMm: Float, answers: Int) {
    /** Words beside the buttons where there is the width for it, otherwise above them. */
    val beside = widthMm * 0.62f / answers >= 16
    val columns = if (beside) answers else minOf(answers, (widthMm / 20).toInt().coerceAtLeast(1))
    val rows = (answers + columns - 1) / columns
    val heightMm = if (beside) 17f else 14.5f + 16f * rows
}

/** The choice as a strip under the map while driving: it waits, and covers neither the map nor the way. */
@Composable
fun ChoiceStrip(choice: RouteChoice, size: StripSize, pxPerMm: Float, modifier: Modifier) {
    val palette = LocalPalette.current
    val gap = with(LocalDensity.current) { (0.5f * pxPerMm).toDp() }
    val words = @Composable { m: Modifier ->
        Box(m.padding(horizontal = gap * 3), contentAlignment = Alignment.CenterStart) {
            SizedText((listOf(choice.title) + choice.lines).joinToString(" "), 3.1f * pxPerMm, palette.ink, FontWeight.ExtraBold, maxLines = 4)
        }
    }
    val buttons = @Composable { m: Modifier ->
        Column(m.padding(gap), verticalArrangement = Arrangement.spacedBy(gap)) {
            for (some in choice.answers.chunked(size.columns)) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (a in some) {
                        val go = a.look == Look.GO && a.enabled
                        Box(
                            Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(8.dp)).background(if (go) palette.sign else palette.ui)
                                .border(2.dp, if (go) palette.sign else palette.line, RoundedCornerShape(8.dp)).press(enabled = a.enabled, onTap = a.onTap),
                            contentAlignment = Alignment.Center,
                        ) {
                            val text = if (a.enabled || a.note == null) a.text else a.note
                            SizedText(text, 3f * pxPerMm, if (go) Color.White else if (a.enabled) palette.ink else palette.soft, FontWeight.ExtraBold, maxLines = 3, align = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
    Box(modifier.background(palette.ui)) {
        if (size.beside) Row { words(Modifier.weight(0.38f).fillMaxHeight()); buttons(Modifier.weight(0.62f).fillMaxHeight()) }
        else Column { words(Modifier.fillMaxWidth().height(with(LocalDensity.current) { (14.5f * pxPerMm).toDp() })); buttons(Modifier.fillMaxWidth().weight(1f)) }
        Box(Modifier.fillMaxWidth().height(2.dp).background(palette.line))
    }
}

/** The route found doesn't go all the way: said, with the reason, before it starts. */
private fun stopsShort(model: FindItViewModel): RouteChoice? {
    val trip = model.trip
    val route = trip.short ?: return null
    return RouteChoice(
        "Not all the way to ${route.stops.last().wanted.name}".takeIf { route.stops.size == 1 } ?: "Not all the way to every stop", route.texts,
        listOf(Answer("Go", Look.GO) { trip.acceptShort() }, Answer("Cancel") { trip.leaveShort() }),
    )
}

/** No legal way to a stop. */
private fun unreachable(model: FindItViewModel, moving: Boolean): RouteChoice? {
    val trip = model.trip
    val stuck = trip.stuck ?: return null
    if (trip.parkingOpen) return null
    val unit = model.settings.distanceUnit
    val closest = trip.closest
    if (closest != null) {
        val lines = listOfNotNull("It can't be driven out of without reversing or turning round.".takeIf { !closest.canDriveOut })
        return RouteChoice(
            "Stops ${Words.walk(closest.walkM, unit)} short${closest.road?.let { ", on $it" } ?: ""}.", lines,
            listOf(Answer("Go", Look.GO) { trip.acceptClosest() }, Answer("Back") { trip.leaveStuck() }),
        )
    }
    val words = Words.cantReach(stuck, model.settings)
    val parking = trip.parking
    val none = parking != null && parking.done && parking.rows.isEmpty()
    // On the move there is room for two limits. "Continue" passes them all, so with more it waits until they can be read.
    val limits = Words.different(stuck.result.limits.map { Words.limit(it, model.settings) }).size
    return RouteChoice(
        words.first(), if (moving) words.filter { it.startsWith(Words.ALSO) } else words.drop(1),
        listOfNotNull(
            if (stuck.atStart) null else Answer("Close as possible", Look.GO) { trip.closeAsPossible() },
            if (stuck.atStart) null else Answer(
                "Park nearby", enabled = !none,
                note = if (none) "None found within half a mile" else if (parking?.rows.isNullOrEmpty()) "Checking…" else null,
            ) { model.openParkingChoices() },
            when {
                stuck.fitsAlone -> Answer("Continue, no trailer") { trip.continueAnyway() }
                stuck.result.canContinue ->
                    if (moving && limits > 2) {
                        if (model.motion == MotionState.MOVING) Answer("Continue anyway", enabled = false, note = "Stop to see all $limits limits") {}
                        else Answer("See all $limits limits") { trip.readAll() }
                    }
                    else Answer("Continue anyway") { trip.continueAnyway() }
                else -> null
            },
            if (stuck.isWaypoint) Answer("Skip") { trip.skipStop() } else null,
            Answer("Back") { trip.leaveStuck() },
        ),
    )
}
