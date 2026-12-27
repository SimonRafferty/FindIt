package uk.co.findit.satnav.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * Everything in the app that can be pressed goes through this file, so that no button is without its short vibration or blip:
 * PressTest looks whether `clickable` is used anywhere else. Dragging and zooming the map isn't a press.
 */

/** What a press feels like: see Feedback. */
val LocalFeedback = staticCompositionLocalOf<() -> Unit> { {} }

@Composable
fun Modifier.press(enabled: Boolean = true, role: Role? = null, onTap: () -> Unit): Modifier {
    val feedback = LocalFeedback.current
    return clickable(enabled = enabled, role = role) {
        feedback()
        onTap()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.pressOrHold(onHold: () -> Unit, onTap: () -> Unit): Modifier {
    val feedback = LocalFeedback.current
    return combinedClickable(
        hapticFeedbackEnabled = false,
        onLongClick = {
            feedback()
            onHold()
        },
    ) {
        feedback()
        onTap()
    }
}

/** For what lies on the map: one tap, or two quickly after each other. */
@Composable
fun Modifier.pressOrDouble(onDouble: () -> Unit, onTap: () -> Unit): Modifier {
    val feedback by rememberUpdatedState(LocalFeedback.current)
    val tap by rememberUpdatedState(onTap)
    val double by rememberUpdatedState(onDouble)
    return pointerInput(Unit) {
        detectTapGestures(onTap = { feedback(); tap() }, onDoubleTap = { feedback(); double() })
    }
}

/**
 * True for a moment after a button has appeared: what was there before has perhaps just been pressed, and a second tap meant
 * for that must not start or change a route.
 */
@Composable
fun justAppeared(): Boolean {
    var new by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(APPEARED_MS)
        new = false
    }
    return new
}

/** Keeps touches from what lies behind. */
fun Modifier.blocked(): Modifier = clickable(enabled = false) {}

/** An answer in one of Android's own dialogs. */
@Composable
fun PressText(text: String, onTap: () -> Unit) {
    val feedback = LocalFeedback.current
    TextButton({
        feedback()
        onTap()
    }) { Text(text) }
}

/**
 * A key of one of FindIt's own keyboards. It acts as soon as it is touched and doesn't wait for the finger to go, so quick
 * typing with two hands loses nothing; and it lights up for a moment. [onHold]: after half a second, besides [onTap].
 */
@Composable
fun PressKey(label: String, size: TextUnit, modifier: Modifier, onHold: (() -> Unit)? = null, onTap: () -> Unit) {
    val palette = LocalPalette.current
    val feedback by rememberUpdatedState(LocalFeedback.current)
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val scope = rememberCoroutineScope()
    var down by remember { mutableStateOf(false) }
    var flashes by remember { mutableIntStateOf(0) }
    val lit = down || flashes > 0
    fun pressed() {
        flashes++
        feedback()
        tap()
        scope.launch {
            delay(FLASH_MS)
            flashes--
        }
    }
    Box(
        modifier.background(if (lit) palette.on else palette.ui)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    down = true
                    try {
                        pressed()
                        try {
                            withTimeout(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() }
                        } catch (e: PointerEventTimeoutCancellationException) {
                            hold?.let {
                                feedback()
                                it()
                            }
                            waitForUpOrCancellation()
                        }
                    } finally {
                        down = false
                    }
                }
            }
            .semantics {
                role = Role.Button
                contentDescription = label
                onClick { pressed(); true }
            },
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (lit) palette.onInk else palette.ink, fontSize = size, fontWeight = FontWeight.ExtraBold) }
}

private const val FLASH_MS = 130L
private const val APPEARED_MS = 1_000L
