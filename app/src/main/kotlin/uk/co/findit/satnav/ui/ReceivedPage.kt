package uk.co.findit.satnav.ui

import android.os.Build
import android.os.Environment
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import uk.co.findit.satnav.DeviceActions
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.ReceivedModel
import uk.co.findit.satnav.trails.ReceivedFile
import uk.co.findit.satnav.trails.ReceivedKind

/** Files that other devices sent, found by FindIt itself: whole names, dates, and only what can be opened here. */
@Composable
fun ReceivedPage(model: FindItViewModel, device: DeviceActions) {
    val received = model.received
    val title = when {
        received.kinds == setOf(ReceivedKind.LANES) -> "Import lanes and tours"
        received.kinds == setOf(ReceivedKind.COPY) -> "Import keys and favourites"
        ReceivedKind.LANES !in received.kinds -> "Import maps and voices"
        else -> "Received files"
    }
    var noPage by remember { mutableStateOf(false) }
    var noPicker by remember { mutableStateOf(false) }
    val again = HeaderAction("Look again") { received.look() }
    Page(title, HeaderAction("Back") { model.back() }, if (received.allowed && !received.looking) listOf(again) else emptyList()) {
        LazyColumn(Modifier.fillMaxSize()) {
            if (!received.allowed) item {
                Column(Modifier.padding(12.dp), Arrangement.spacedBy(10.dp)) {
                    Heading("FindIt needs your permission to look for files")
                    Note(if (Build.VERSION.SDK_INT >= 30) "Turn on the switch for FindIt, then come back." else "Press Allow when Android asks.")
                    Note("FindIt opens and deletes only what you tell it to.")
                    BigButton("Continue", selected = true) { noPage = !device.askForFiles() }
                    if (noPage) Note("This device has no page for that. Try Android's file picker below.")
                }
                Line()
            }
            items(received.files, key = { it.f.file.path }) { x ->
                // Only worth saying where there is a choice.
                val same = received.files.filter { it.no == null && it.f.kind == x.f.kind }
                FileRow(x, (x.f.made != null || x.f.savedMs != null) && same.size > 1 && same.first() === x, received.isDropped(x.f), { model.take(x.f) }) { model.deleteReceived(x.f) }
            }
            item {
                Column(Modifier.padding(12.dp), Arrangement.spacedBy(10.dp)) {
                    received.note?.let { Heading(it) }
                    if (received.looking) Note("Looking…")
                    else if (received.allowed && received.files.isEmpty()) Heading("Nothing found. If it's on a USB stick or a card, put that in, then press Look again.")
                    if (received.incomplete) Note("There is a lot on this device, so not all of it was looked through.")
                    Note("Free space on this device: ${size(received.freeBytes)}")
                    Choices {
                        BigButton("Android's file picker") { noPicker = !device.pickFiles() }
                        if (ReceivedKind.PACKAGE in received.kinds && !received.allowed) BigButton("Pick a folder") { noPicker = !device.pickDataFolder() }
                    }
                    if (noPicker) Note("This device has none.")
                }
            }
        }
    }
}

@Composable
private fun FileRow(x: ReceivedModel.Found, newest: Boolean, dropped: Boolean, onOpen: () -> Unit, onDelete: () -> Unit) {
    val palette = LocalPalette.current
    val f = x.f
    Column(Modifier.fillMaxWidth().padding(12.dp), Arrangement.spacedBy(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Heading(f.kind.title)
                if (newest) Text(
                    "Newest", Modifier.clip(RoundedCornerShape(6.dp)).background(palette.on).padding(horizontal = 8.dp, vertical = 2.dp),
                    color = palette.onInk, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                )
            }
            val saved = f.savedMs?.let { "Saved " + moment(ReceivedModel.local(it)) } ?: "Date not known"
            Text(listOfNotNull(saved, f.bytes?.let(::size)).joinToString(" · "), color = palette.ink, fontSize = 18.sp)
            f.made?.let { Note("Made on the other device " + moment(it)) }
            if (x.no == null && x.news.isNotEmpty()) Note("New: " + x.news.joinToString(", "))
            x.no?.let { Text(it, color = palette.danger, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            if (dropped) Note("Copied from a computer")
            else {
                Note(f.file.name)
                Note(place(f.file))
            }
        }
        Choices {
            if (x.no == null) BigButton("Import", selected = true, onClick = onOpen)
            DeleteButton(f, "Delete", onDelete)
        }
    }
    Line()
}

/** The second press does it: there is no way back. */
@Composable
private fun DeleteButton(f: ReceivedFile, text: String, onDelete: () -> Unit) {
    var sure by remember(f.file.path) { mutableStateOf(false) }
    BigButton(if (sure) "Press again to delete for good" else text) {
        if (sure) onDelete()
        sure = !sure
    }
}

/** Once what was in a received file is in, the file itself is only in the way. */
@Composable
fun DeleteTaken(model: FindItViewModel, kind: ReceivedKind) {
    val f = model.received.taken?.takeIf { it.kind == kind } ?: return
    Note("The received file isn't needed any more" + (f.bytes?.takeIf { it > 1_000_000 }?.let { ": it takes up ${size(it)}." } ?: "."))
    DeleteButton(f, "Delete the received file") { model.deleteReceived(f) }
    model.received.note?.let { Note(it) }
}

@Composable
private fun Line() = Box(Modifier.fillMaxWidth().height(2.dp).background(LocalPalette.current.line))

private fun moment(t: LocalDateTime): String {
    val time = DateTimeFormatter.ofPattern("HH:mm", Locale.UK).format(t)
    return when (t.toLocalDate()) {
        LocalDate.now() -> "today at $time"
        LocalDate.now().minusDays(1) -> "yesterday at $time"
        else -> DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK).format(t) + " at $time"
    }
}

/** "This device: Download/Quick Share". */
private fun place(f: File): String {
    val own = Environment.getExternalStorageDirectory().canonicalPath
    val folder = f.parent.orEmpty()
    return if (folder == own || folder.startsWith("$own/")) "This device: " + folder.removePrefix(own).trim('/').ifEmpty { "top folder" }
    else "USB stick or card: " + folder.split('/').filter { it.isNotEmpty() }.dropWhile { it == "storage" || it == "mnt" || it == "media_rw" }.drop(1).joinToString("/").ifEmpty { "top folder" }
}
