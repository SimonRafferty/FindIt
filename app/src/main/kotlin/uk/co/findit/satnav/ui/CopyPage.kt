package uk.co.findit.satnav.ui

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uk.co.findit.satnav.DeviceCopyModel
import uk.co.findit.satnav.DeviceCopyModel.Done
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.online.DeviceCopy

/** API keys and favourites, to and from the user's other device. A code, or what came with one, is never in screenshots or in the picture of the recent apps. */
@Composable
fun CopyPage(model: FindItViewModel) {
    val window = LocalActivity.current?.window
    val copy = model.copy
    val secret = copy.arrived != null || copy.opened != null
    DisposableEffect(window, secret) {
        if (secret) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    Page("Keys and favourites", back = HeaderAction("Back") { model.back() }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            val opened = copy.opened
            when {
                opened != null -> Contents(model, opened)
                copy.arrived != null -> AskCode(copy)
                else -> Unit
            }
            if (copy.working) Note("Working…")
            copy.note?.let { Heading(it) }
            if (model.planning.canUndoTake) {
                Heading("Favourites were overwritten from another device")
                BigButton("Undo", note = "Puts back those from before", enabled = !copy.working) { copy.undoFavourites() }
            }
        }
    }
}

@Composable
private fun AskCode(copy: DeviceCopyModel) {
    val palette = LocalPalette.current
    // Only here: nothing typed is kept when the page goes.
    var typed by remember { mutableStateOf("") }
    Heading("Enter the code that the other device shows")
    BasicTextField(
        typed, { if (it.length <= 30) typed = it }, Modifier.fillMaxWidth().border(2.dp, palette.line, RoundedCornerShape(10.dp)).padding(14.dp), singleLine = true,
        textStyle = TextStyle(color = palette.ink, fontSize = 40.sp, letterSpacing = 6.sp, fontFamily = FontFamily.Monospace), cursorBrush = SolidColor(palette.ink),
        // Of the kind for passwords, so the keyboard doesn't learn it; visible, as it has to be compared.
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
    )
    BigButton("Open", selected = true, enabled = !copy.working && DeviceCopy.tidy(typed).length >= DeviceCopy.CODE_LENGTH) { copy.open(typed) }
}

@Composable
private fun Contents(model: FindItViewModel, opened: DeviceCopyModel.Opened) {
    val copy = model.copy
    for (p in opened.providers) {
        Heading("API key: ${p.title}")
        val here = p in opened.here
        when (opened.doneKeys[p]) {
            Done.TAKEN -> Note("Saved on this device, encrypted. You can test it in Settings, Online.")
            Done.LEFT -> Note(if (here) "Yours is still in use." else "Not saved.")
            null -> {
                Note(if (here) "This device has a key for it already." else "This device has none yet.")
                Choices {
                    BigButton(if (here) "Replace it" else "Save it", enabled = !copy.working) { copy.takeKeys(p) }
                    BigButton(if (here) "Keep mine" else "Don't save it", enabled = !copy.working) { copy.leaveKeys(p) }
                }
            }
        }
    }
    val new = opened.favourites
    if (new != null) {
        Heading("Favourites")
        when (opened.doneFavourites) {
            Done.TAKEN -> Note("Saved.")
            Done.LEFT -> Note("Yours are as they were.")
            null -> {
                val mine = model.planning.favourites
                val lost = DeviceCopy.overwritten(mine, new)
                val coming = new.indices.filter { new[it].place != null }
                Note("There are ${coming.size} in the file, and ${mine.count { it.place != null }} on this device.")
                for (i in coming) Note("${new[i].name}: ${new[i].place!!.name}" + if (i in lost) "\n    overwrites ${mine[i].name}: ${mine[i].place!!.name}" else "")
                if (coming.isNotEmpty()) Choices {
                    BigButton(if (lost.isEmpty()) "Save them" else "Overwrite", enabled = !copy.working) { copy.takeFavourites() }
                    BigButton(if (lost.isEmpty()) "Don't save them" else "Keep mine", enabled = !copy.working) { copy.leaveFavourites() }
                }
            }
        }
    }
    if (opened.providers.isEmpty() && new == null) Note("There is nothing in this file.")
    if (copy.finished) DeleteTaken(model, uk.co.findit.satnav.trails.ReceivedKind.COPY)
}
