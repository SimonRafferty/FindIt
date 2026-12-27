package uk.co.findit.satnav.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uk.co.findit.satnav.DeviceActions
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.NearbyModel
import uk.co.findit.satnav.Screen
import uk.co.findit.satnav.TrailsModel
import uk.co.findit.satnav.core.DataPart
import uk.co.findit.satnav.nearby.Session.State

/** Another FindIt on the same Wi-Fi or hotspot: what it is, what goes to it, and what comes from it. */
@Composable
fun NearbyPage(model: FindItViewModel, device: DeviceActions) {
    val nearby = model.nearby
    val s = nearby.shown
    Page(if (s == null) "Nearby devices" else s.name, HeaderAction("Back") { model.back() }, if (s == null) emptyList() else listOf(HeaderAction(if (s.ended == null) "Disconnect" else "Close") { nearby.hangUp() })) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), Arrangement.spacedBy(12.dp)) {
            nearby.note?.let { Heading(it) }
            if (s == null) Looking(nearby, device) else Connected(model, nearby, s)
        }
    }
}

@Composable
private fun Looking(nearby: NearbyModel, device: DeviceActions) {
    if (nearby.calling != null) Heading("Connecting to ${nearby.calling}…")
    else if (nearby.peers.isEmpty()) {
        Heading("Looking for another FindIt…")
        Note("Open this page on the other device too. Both must be on the same Wi-Fi, or one on the other's hotspot. No internet is needed.")
    } else {
        Heading("Touch the device to connect to")
        for (p in nearby.peers) BigButton(p.name, Modifier.fillMaxWidth()) { nearby.call(p) }
    }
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
    Rule()
    Note("If they don't find each other, type the address of the other device. This one is " + nearby.addresses.joinToString(" or ").ifEmpty { "not on any Wi-Fi" })
    var typed by remember { mutableStateOf("") }
    Field(typed, KeyboardType.Decimal) { t -> typed = t.filter { it.isDigit() || it == '.' }.take(15) }
    BigButton("Connect", enabled = nearby.calling == null && typed.count { it == '.' } == 3) { nearby.call(typed) }
}

@Composable
private fun Connected(model: FindItViewModel, nearby: NearbyModel, s: NearbyModel.Shown) {
    val palette = LocalPalette.current
    s.ended?.let { Heading(it) }
    s.result?.let { (ok, text) -> Text((if (ok) "✓ " else "") + text, color = if (ok) palette.ink else palette.danger, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
    if (s.ended != null) return ImportRows(model)
    when (s.state) {
        State.OPEN, State.ASKING, State.ASKED -> {
            Text(s.number, color = palette.ink, fontSize = 56.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, letterSpacing = 8.sp)
        }
        else -> Unit
    }
    when (s.state) {
        State.OPEN -> {
            Note("Both devices must show this number.")
            Choose(model, nearby)
            BigButton("Same number: send", selected = !nearby.nothing, enabled = !nearby.nothing) { nearby.send() }
            Note("Or wait here for what ${s.name} sends.")
        }
        State.ASKING -> Heading("Now press Accept on ${s.name}")
        State.ASKED -> {
            Heading("${s.name} wants to send you:")
            for (o in s.offered) Note(o)
            if (s.offersKeys) Note("You are asked before a key or favourite of yours is replaced.")
            Heading("Do both devices show the same number?")
            Choices {
                BigButton("Accept", selected = true) { nearby.answer(true) }
                BigButton("No thanks") { nearby.answer(false) }
            }
        }
        State.SENDING -> {
            Heading(if (s.lost) "Connection lost. Looking for ${s.name}…" else if (s.doing.isEmpty()) "Sending…" else "Sending: ${s.doing}")
            if (s.total > 0) Bar(s.done, s.total)
            Note(if (s.lost) "It carries on where it stopped, by itself." else "Keep the two devices near each other.")
        }
        State.RECEIVING -> {
            if (s.lost) {
                Heading("Connection lost. Looking for ${s.name}…")
                Note("It carries on where it stopped, by itself.")
            } else if (model.importState == null) Heading(s.doing.ifEmpty { "Receiving…" })
        }
        State.ENDED -> Unit
    }
    ImportRows(model)
}

/** What the other device lacks is ticked already. */
@Composable
private fun Choose(model: FindItViewModel, nearby: NearbyModel) {
    Heading("What to send")
    if (TrailsModel.SHARE_APP) Choices {
        for (p in DataPart.entries) if (p in nearby.installed) {
            val size = nearby.sizes[p]?.let { size(it) }.orEmpty()
            BigButton(p.title, selected = p in nearby.parts, note = if (nearby.upToDate(p)) "$size, already there" else "$size, new") { nearby.toggle(p) }
        }
    }
    Choices {
        if (nearby.parcels.isEmpty()) BigButton("Lanes and tours", note = "choose them") { model.open(Screen.TRAILS) }
        else BigButton(nearby.parcels.joinToString { it.title }, selected = true, note = "lanes and tours") { nearby.dropLanes() }
        BigButton("API keys", selected = nearby.withKeys, enabled = nearby.hasKeys, note = if (nearby.hasKeys) "only to your own devices" else "none here") { nearby.toggleKeys() }
        BigButton("Favourites", selected = nearby.withFavourites, enabled = nearby.hasFavourites, note = if (nearby.hasFavourites) null else "none here") { nearby.toggleFavourites() }
    }
}

@Composable
private fun Bar(done: Long, total: Long) {
    val palette = LocalPalette.current
    Box(Modifier.fillMaxWidth().height(18.dp).clip(RoundedCornerShape(9.dp)).background(palette.line)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth((done.toFloat() / total).coerceIn(0f, 1f)).background(palette.route))
    }
    Note("${size(done)} of ${size(total)}")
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
