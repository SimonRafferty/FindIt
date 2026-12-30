package uk.co.findit.satnav.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uk.co.findit.satnav.DeviceActions
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.NearbyModel
import uk.co.findit.satnav.NearbyModel.Mode
import uk.co.findit.satnav.Screen
import uk.co.findit.satnav.nearby.Step

/** Sharing with other FindIts on the same Wi-Fi or hotspot: this device sends or receives. */
@Composable
fun NearbyPage(model: FindItViewModel, device: DeviceActions) {
    val nearby = model.nearby
    val sending = nearby.takers.any { it.ended == null }
    val busy = nearby.receiving || nearby.unfinished != null
    Page("Share with nearby devices", HeaderAction("Back") { model.back() }) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp), Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                    val other = nearby.sender.takeIf { nearby.mode != Mode.SEND }
                    BigButton("Send", Modifier.weight(1f), selected = nearby.mode == Mode.SEND, enabled = other == null && !busy, note = other?.let { "$it is sending" }) { nearby.send() }
                    BigButton("Receive", Modifier.weight(1f), selected = nearby.mode == Mode.RECEIVE, enabled = !sending) { nearby.receive() }
                }
                nearby.note?.let { Heading(it) }
                if (nearby.outdated.isNotEmpty()) Note("${nearby.outdated.joinToString(" and ")}: the FindIt there is too old to share with this one. Update it first.")
                when (nearby.mode) {
                    null -> Start(nearby, device)
                    Mode.SEND -> Sending(model, nearby)
                    Mode.RECEIVE -> Receiving(nearby, device)
                }
            }
            val stop = if (nearby.mode == Mode.SEND) sending else busy
            val import = nearby.mode == Mode.RECEIVE && !busy && nearby.offered != null
            if (stop || import) {
                Rule()
                Box(Modifier.padding(12.dp)) {
                    if (stop) BigButton(if (nearby.stopping) "Stopping…" else "Stop all transfers", Modifier.fillMaxWidth(), enabled = !nearby.stopping) { nearby.stopAll() }
                    else BigButton("Import", Modifier.fillMaxWidth(), selected = !nearby.nothingChosen, enabled = !nearby.nothingChosen) { nearby.import() }
                }
            }
        }
    }
}

@Composable
private fun Start(nearby: NearbyModel, device: DeviceActions) {
    Note("All devices must be on the same Wi-Fi, or on the hotspot of one of them, with this page open. No internet is needed. One device sends; any number can receive.")
    Choices { BigButton("Wi-Fi settings") { device.openWifi() } }
    Rule()
    var changing by remember { mutableStateOf<String?>(null) }
    val new = changing
    if (new == null) {
        Note("This device is called")
        Heading(nearby.name)
        BigButton("Change the name") { changing = nearby.name }
    } else {
        Field(new, KeyboardType.Text) { changing = it.take(30) }
        BigButton("Save", selected = true) { nearby.rename(new); changing = null }
    }
}

@Composable
private fun Sending(model: FindItViewModel, nearby: NearbyModel) {
    for (t in nearby.takers) {
        Heading(t.name + when { t.ended != null -> if (t.ended.isEmpty()) ": finished" else ": ${t.ended}"; t.lost -> ": connection lost, waiting for it"; else -> "" })
        for (s in t.steps) StepRow(s)
        if (t.steps.isEmpty() && t.ended == null) Note("Getting ready…")
        Rule()
    }
    Heading("What to offer")
    Note("Every FindIt on this Wi-Fi can take what is ticked, for as long as this page is open. Keep FindIt open on both devices.")
    for (r in nearby.rows) TickRow(r.title, r.note, r.ticked) { if (nearby.needsLanes(r.id)) model.open(Screen.TRAILS) else nearby.tick(r.id) }
    if (nearby.takers.none { it.ended == null }) Note("Now choose Receive on the other devices. ${nearby.name} is the name they see.")
}

@Composable
private fun Receiving(nearby: NearbyModel, device: DeviceActions) {
    val waiting = nearby.unfinished
    if (nearby.receiving) {
        Heading("From ${nearby.from ?: waiting?.name}")
        if (nearby.lost) Note("Connection lost. It carries on where it stopped, by itself.")
        else if (nearby.preparing > 0) Note("The other device is getting its map data ready: ${size(nearby.preparing)} so far.")
        for (s in nearby.steps) StepRow(s)
        return
    }
    if (waiting != null) {
        Heading("Waiting for ${waiting.name}")
        Note("The import isn't finished. It carries on where it stopped as soon as ${waiting.name} offers the same again: choose Send there.")
        return Typed(nearby)
    }
    if (nearby.steps.isNotEmpty()) {
        for (s in nearby.steps) StepRow(s)
        if (nearby.tookFavourites) BigButton("Undo favourites", note = "Puts back those from before") { nearby.undoFavourites() }
        Rule()
    }
    val offered = nearby.offered
    when {
        nearby.from == null -> {
            Heading("Nothing is on offer yet")
            Note("On the other device, open this page and choose Send. Both must be on the same Wi-Fi, or one on the other's hotspot.")
            Choices { BigButton("Wi-Fi settings") { device.openWifi() } }
            Typed(nearby)
        }
        offered == null -> {
            Heading("Connecting to ${nearby.from}…")
            Note("Is this page open there, with Send chosen?")
            Typed(nearby)
        }
        else -> {
            Heading("${nearby.from} offers")
            if (offered.isEmpty()) Note("Nothing is ticked there yet.")
            for (r in offered) TickRow(r.title, r.note, r.ticked) { nearby.tick(r.id) }
        }
    }
}

@Composable
private fun Typed(nearby: NearbyModel) {
    Rule()
    Note("If the other device isn't found, type its address. This one is " + nearby.addresses.joinToString(" or ").ifEmpty { "not on any Wi-Fi" })
    var typed by remember { mutableStateOf("") }
    Field(typed, KeyboardType.Decimal) { t -> typed = t.filter { it.isDigit() || it == '.' }.take(15) }
    BigButton("Connect", enabled = typed.count { it == '.' } == 3) { nearby.call(typed) }
}

/** Something on offer. [ticked] null: no box, as there is nothing to be had. */
@Composable
internal fun TickRow(title: String, note: String, ticked: Boolean?, onTap: () -> Unit) {
    val palette = LocalPalette.current
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).press(enabled = ticked != null, onTap = onTap), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        Box(
            Modifier.size(36.dp).then(
                if (ticked == null) Modifier else Modifier.clip(RoundedCornerShape(6.dp)).background(if (ticked) palette.on else palette.ui).border(2.dp, if (ticked) palette.on else palette.ink, RoundedCornerShape(6.dp)),
            ),
            Alignment.Center,
        ) { if (ticked == true) Text("✓", color = palette.onInk, fontSize = 24.sp, fontWeight = FontWeight.Black) }
        Column(Modifier.weight(1f)) {
            Heading(title)
            if (note.isNotEmpty()) Note(note)
        }
    }
}

@Composable
private fun StepRow(s: Step) {
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp)) {
        Heading((if (s.state == Step.State.DONE) "✓ " else "") + s.title)
        if (s.state == Step.State.COMING || s.state == Step.State.WAITING) ProgressBar(s.done, s.total)
        val amount = if (s.total > 0) "${size(s.done)} of ${size(s.total)}" else ""
        val text = when (s.state) {
            Step.State.WAITING -> "Waiting" + if (s.total > 0) ", ${size(s.total)}" else ""
            Step.State.COMING -> listOf(amount, s.text).filter { it.isNotEmpty() }.joinToString(". ")
            Step.State.DONE -> s.text.ifEmpty { "Imported" }
            Step.State.FAILED -> s.text.ifEmpty { "Not imported" }
        }
        Note(text)
    }
}

@Composable
private fun Field(value: String, type: KeyboardType, onChange: (String) -> Unit) {
    val palette = LocalPalette.current
    BasicTextField(
        value, onChange, Modifier.fillMaxWidth().border(2.dp, palette.line, RoundedCornerShape(10.dp)).padding(14.dp), singleLine = true,
        textStyle = TextStyle(color = palette.ink, fontSize = 24.sp), cursorBrush = SolidColor(palette.ink), keyboardOptions = KeyboardOptions(keyboardType = type),
    )
}

@Composable
private fun Rule() = Box(Modifier.fillMaxWidth().height(2.dp).background(LocalPalette.current.line))
