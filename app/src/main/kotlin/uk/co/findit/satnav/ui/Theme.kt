package uk.co.findit.satnav.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** Colours from the main-screen mock-up (Mockups/Main screen/Main.dc.html). */
data class Palette(
    val land: Color,
    val ui: Color,
    val ink: Color,
    val soft: Color,
    val line: Color,
    val on: Color,
    val onInk: Color,
    val sign: Color,
    val route: Color,
    val warn: Color,
    val danger: Color,
    /** A station known to be open: large figures only. */
    val open: Color,
    val plan: PlanColours,
)

/** The coloured parts of the search screen (Mockups/Search screen, layout A). Each heading colour can be read on its own ground. */
data class PlanColours(
    val page: Color,
    /** Favourites. */
    val fav: Color, val favHead: Color,
    /** Previous destinations and results. */
    val old: Color, val oldHead: Color,
    /** The trip as it is. */
    val way: Color, val wayHead: Color,
    /** The one thing to press. */
    val go: Color, val goInk: Color,
    /** Small print on any of these grounds. */
    val soft: Color,
)

private val Day = Palette(
    land = Color(0xFFE9ECE4), ui = Color(0xFFFFFFFF), ink = Color(0xFF0D1216), soft = Color(0xFF49545C),
    line = Color(0xFFC3CACD), on = Color(0xFFFFD21F), onInk = Color(0xFF0D1216), sign = Color(0xFF00693A),
    route = Color(0xFF0F5FE0), warn = Color(0xFFFFF1B8), danger = Color(0xFFB3101A), open = Color(0xFF00853C),
    plan = PlanColours(
        page = Color(0xFFDFE3E5), fav = Color(0xFFE3EEFD), favHead = Color(0xFF093B80), old = Color(0xFFE8F1E2), oldHead = Color(0xFF1F4A12),
        way = Color(0xFFFDEECB), wayHead = Color(0xFF5F3B00), go = Color(0xFF0B4FC0), goInk = Color.White, soft = Color(0xFF3D474E),
    ),
)

private val Night = Palette(
    land = Color(0xFF11181C), ui = Color(0xFF0A0E11), ink = Color(0xFFF2F5F6), soft = Color(0xFFA9B4BA),
    line = Color(0xFF2F3A41), on = Color(0xFFE8B90C), onInk = Color(0xFF0A0E11), sign = Color(0xFF004D2B),
    route = Color(0xFF5AA2FF), warn = Color(0xFF3D3200), danger = Color(0xFFFF8A80), open = Color(0xFF4FD67F),
    plan = PlanColours(
        page = Color.Black, fav = Color(0xFF10233E), favHead = Color(0xFFA9CCFF), old = Color(0xFF17270F), oldHead = Color(0xFFBFE3A8),
        way = Color(0xFF33260A), wayHead = Color(0xFFFFD98A), go = Color(0xFF5AA2FF), goInk = Color(0xFF0A0E11), soft = Color(0xFFC0C9CE),
    ),
)

val LocalPalette = staticCompositionLocalOf { Day }

@Composable
fun FindItTheme(daytime: Boolean, content: @Composable () -> Unit) {
    val p = if (daytime) Day else Night
    val base = if (daytime) lightColorScheme() else darkColorScheme()
    val scheme = base.copy(
        primary = p.route, background = p.land, surface = p.ui, onBackground = p.ink, onSurface = p.ink,
        onSurfaceVariant = p.soft, outline = p.soft, surfaceContainerHigh = p.ui,
    )
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
