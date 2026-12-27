package uk.co.findit.satnav.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A big choice button, as in the vehicle and settings mock-ups: yellow when chosen. */
@Composable
fun BigButton(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    note: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    Column(
        modifier.clip(RoundedCornerShape(10.dp))
            .background(if (selected) palette.on else palette.ui)
            .border(2.dp, if (selected) palette.on else palette.line, RoundedCornerShape(10.dp))
            .press(enabled = enabled, onTap = onClick)
            .defaultMinSize(minWidth = 96.dp, minHeight = 60.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val ink = if (selected) palette.onInk else if (enabled) palette.ink else palette.soft
        Text(text, color = ink, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center)
        if (note != null) Text(note, color = ink, fontSize = 14.sp, textAlign = TextAlign.Center)
    }
}

enum class HeaderStyle { PLAIN, GO }

class HeaderAction(val text: String, val style: HeaderStyle = HeaderStyle.PLAIN, val onTap: () -> Unit)

/** The bar across the top of the full-screen pages: Back at the left, the main action at the right. */
@Composable
fun Header(title: String, back: HeaderAction?, actions: List<HeaderAction>) {
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth().background(palette.ui)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min = 76.dp), verticalAlignment = Alignment.CenterVertically) {
            if (back != null) HeaderButton(back)
            Text(
                title, Modifier.weight(1f).padding(horizontal = 14.dp), color = palette.ink,
                fontSize = 24.sp, fontWeight = FontWeight.Black, maxLines = 2,
            )
            actions.forEach { HeaderButton(it) }
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(palette.line))
    }
}

@Composable
private fun HeaderButton(action: HeaderAction) {
    val palette = LocalPalette.current
    val go = action.style == HeaderStyle.GO
    Box(Modifier.fillMaxHeight().width(2.dp).background(palette.line))
    Box(
        Modifier.fillMaxHeight().defaultMinSize(minWidth = 104.dp, minHeight = 76.dp)
            .background(if (go) palette.sign else palette.ui)
            .press(onTap = action.onTap).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            action.text, color = if (go) androidx.compose.ui.graphics.Color.White else palette.ink,
            fontSize = 22.sp, fontWeight = FontWeight.ExtraBold,
        )
    }
    Box(Modifier.fillMaxHeight().width(2.dp).background(palette.line))
}

/** A full screen: header on top, [content] below. */
@Composable
fun Page(title: String, back: HeaderAction?, actions: List<HeaderAction> = emptyList(), content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().background(LocalPalette.current.ui).imePadding()) {
        Header(title, back, actions)
        content()
    }
}

@Composable
fun Heading(text: String) {
    Text(text, color = LocalPalette.current.ink, fontSize = 19.sp, fontWeight = FontWeight.Bold)
}

@Composable
fun Note(text: String) {
    Text(text, color = LocalPalette.current.soft, fontSize = 16.sp)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Choices(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        content()
    }
}

@Composable
fun <T> PickOne(options: List<Pair<T, String>>, selected: T?, onPick: (T) -> Unit) {
    Choices { for ((value, label) in options) BigButton(label, selected = value == selected) { onPick(value) } }
}
