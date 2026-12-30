package uk.co.findit.satnav.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import kotlin.math.abs
import uk.co.findit.satnav.core.MotionState
import uk.co.findit.satnav.DeviceActions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.padding
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.Screen
import uk.co.findit.satnav.core.ButtonLayout
import uk.co.findit.satnav.core.CornerButton
import uk.co.findit.satnav.core.Category
import uk.co.findit.satnav.core.Fuel

private const val MIN_BUTTON_MM = 15f
private const val MAX_ROW_MM = 20f
/** A row of the places list in portrait, and of the buttons under it: still more than a fingertip. */
private const val LIST_ROW_MM = 11f

@Composable
fun FindItScreen(model: FindItViewModel, hasLocation: Boolean, device: DeviceActions, onVehicleReady: () -> Unit) {
    val metrics = LocalContext.current.resources.displayMetrics
    val density = LocalDensity.current
    val scale = model.settings.displayScale
    // Physical pixels per millimetre. Trust the panel's own figure only if it is believable.
    val believable = abs(metrics.xdpi - metrics.densityDpi) < 0.35f * metrics.densityDpi
    val pxPerMm = (if (believable) metrics.xdpi else metrics.densityDpi.toFloat()) / 25.4f * scale

    LaunchedEffect(model.vehicles.isNotEmpty()) { if (model.vehicles.isNotEmpty()) onVehicleReady() }
    BackHandler(enabled = model.screen != Screen.MAIN && model.vehicles.isNotEmpty()) { model.back() }
    BackHandler(enabled = model.screen == Screen.MAIN && model.panelOpen) { if (model.trails.page != null) model.trails.close() else model.closePanel() }

    FindItTheme(model.daytime) {
        val palette = LocalPalette.current
        CompositionLocalProvider(LocalDensity provides Density(density.density * scale, density.fontScale), LocalFeedback provides model::pressed) {
            Box(Modifier.fillMaxSize().background(palette.land).windowInsetsPadding(WindowInsets.safeDrawing)) {
                // The map stays alive under the other pages: starting it afresh takes seconds on a
                // slow head unit. But nothing of it is drawn: on one Android 10 unit the map's hole in the
                // window took the top of the page over it away as well.
                Box(Modifier.fillMaxSize().drawWithContent { if (!model.mapHidden) drawContent() }) {
                    Main(model, hasLocation, device, pxPerMm)
                }
                // A touch beside the buttons of a page must not press what lies under it on the map.
                if (model.screen != Screen.MAIN) Box(Modifier.fillMaxSize().blocked())
                when (model.screen) {
                    Screen.MAIN -> Unit
                    Screen.PLANNING -> PlanningPage(model)
                    Screen.FAVOURITES -> FavouritesPage(model)
                    Screen.COPY -> CopyPage(model)
                    Screen.RECEIVED -> ReceivedPage(model, device)
                    Screen.NEARBY -> NearbyPage(model, device)
                    Screen.DOWNLOAD -> DownloadPage(model)
                    Screen.CHOOSER -> Chooser(model)
                    Screen.TRAILS -> MyTrailsPage(model)
                    Screen.TOUR -> TourPageView(model)
                    Screen.SETTINGS -> SettingsPage(model, device)
                    Screen.VEHICLE_FORM -> VehicleForm(model)
                }
                val placed = model.screen == Screen.MAIN && model.fix != null
                LaunchedEffect(placed) { if (placed) model.mapSeen() }
                // On the map it is drawn there. Goes by itself.
                if (model.screen == Screen.SETTINGS || model.screen == Screen.COPY || model.screen == Screen.RECEIVED || model.screen == Screen.NEARBY || model.screen == Screen.DOWNLOAD) model.message?.let {
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(palette.warn).padding(14.dp)) { Heading(it) }
                }
                Dialogs(model)
                if (model.testPosition) {
                    Box(
                        Modifier.align(Alignment.TopCenter).background(Color(0xFFD3121B))
                            .padding(horizontal = 16.dp, vertical = 2.dp),
                    ) { SizedText("TEST POSITION", 3.5f * pxPerMm, Color.White, FontWeight.Black) }
                }
            }
        }
    }
}

/**
 * Landscape: panel over the left of the map (about 40 %). Portrait: panel over its lower half. The button bar runs along the bottom of both.
 */
@Composable
private fun Main(model: FindItViewModel, hasLocation: Boolean, device: DeviceActions, pxPerMm: Float) {
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val landscape = width > height
        val buttons = barButtons(model)
        val grid = ButtonLayout.grid((width / pxPerMm).toDouble(), buttons.size, MIN_BUTTON_MM.toDouble(), mostRows = if (landscape) 1 else 2)
        val minPx = MIN_BUTTON_MM * pxPerMm
        // The map comes first. Across: one row, about a sixth of the screen. Upright: as high as a row of the places list, which on a
        // small screen is an eighth of what is above the buttons. The same with the list closed, so that no button moves when it opens.
        val listRow = LIST_ROW_MM * pxPerMm
        val rowPx = if (landscape) (height * 0.173f).coerceAtMost(MAX_ROW_MM * pxPerMm).coerceAtLeast(listRow) else minOf(listRow, height / (8 + grid.rows))
        val above = height - grid.rows * rowPx
        // Portrait: the map keeps at least half. One place's page has buttons that need more, for as long as it is open.
        val onePlace = model.onePlaceOpen
        val portraitPanel = if (onePlace) maxOf(above * 0.5f, minOf(4 * minPx, above * 0.72f)) else minOf(4 * listRow, above * 0.5f)
        fun dp(px: Float) = with(density) { px.toDp() }

        val panelW = if (model.panelShown && landscape) width * 0.4f else 0f
        val panelH = if (model.panelShown && !landscape) portraitPanel else 0f
        // While driving, a choice about the route waits in a strip under the map. An upright panel needs that room itself.
        val choice = if (waitsInStrip(model) && panelH == 0f) routeChoice(model, moving = true) else null
        val strip = choice?.let { StripSize((width - panelW) / pxPerMm, it.answers.size) }
        val stripH = strip?.let { it.heightMm * pxPerMm } ?: 0f
        val mapH = above - panelH - stripH
        // Upright, some labels at the bottom reach under the vehicle. Across there is room beside it, but for the copyright line.
        val clear = if (landscape) (if (model.vehicle?.isTowing == true) 99 else 52) * minOf((width - panelW) / 600f, mapH / 496f).coerceIn(0.6f, 4f) + 18 * density.density else belowVehicle(minOf(width / 600f, mapH / 496f), model.vehicle?.isTowing == true, labelUnderVehicle(model), pxPerMm, density.density)
        val frame = MapFrame(panelW, 0f, width, mapH, clear)
        val camera = remember { MapCamera() }

        Column(Modifier.fillMaxSize()) {
            // The map keeps its full size; the panel lies over part of it.
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                MapLayer(model, camera, frame, Modifier.fillMaxSize())
                MapOverlay(model, camera, hasLocation, device, frame, !landscape, pxPerMm)
                if (choice != null && strip != null) {
                    ChoiceStrip(choice, strip, pxPerMm, Modifier.align(Alignment.BottomEnd).width(dp(width - panelW)).height(dp(stripH)))
                }
                if (model.panelShown) {
                    val place = if (landscape) Modifier.align(Alignment.CenterStart).width(dp(panelW)).fillMaxHeight()
                    else Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(dp(panelH))
                    CompositionLocalProvider(LocalUpright provides !landscape) { Panel(model, place) }
                    val edge = if (landscape) Modifier.offset { IntOffset(panelW.toInt(), 0) }.width(2.dp).fillMaxHeight()
                    else Modifier.align(Alignment.BottomCenter).padding(bottom = dp(panelH)).fillMaxWidth().height(2.dp)
                    Box(edge.background(LocalPalette.current.line))
                }
            }
            ButtonBar(buttons, grid, width, rowPx)
        }
    }
}

/** The POI bar, or the filter bar while the panel is in use (no Cancel/Resume on the filter bar). */
private fun barButtons(model: FindItViewModel): List<BarButton> {
    val muted = model.settings.muted
    val mute = BarButton(if (muted) "Unmute" else "Mute", if (muted) Icon.muted else Icon.soundOn, selected = muted) {
        model.toggleMute()
    }
    if (model.panelOpen && model.trailsOpen) {
        val page = model.trails.page
        val more = page != null && model.trip.otherLanes(page.lane)
        if (page != null) return listOfNotNull(
            mute,
            // With another lane on the route: before it or after it.
            (if (more) "Drive first" else "Proceed").let { BarButton(it, text = it, go = true, enabled = page.barred.isEmpty()) { model.driveLane() } },
            if (more) BarButton("Drive last", text = "Drive last", go = true, enabled = page.barred.isEmpty()) { model.driveLane(last = true) } else null,
            if (page.oneWay) null else BarButton("Swap ends", text = "Swap ends") { model.trails.swapEnds() },
            BarButton("Close", text = "Close", closes = true) { model.closeLane() },
        )
        if (model.filterBar) return listOf(
            mute,
            BarButton("My trails", text = "My trails", selected = model.settings.ownTrails) { model.toggleOwn() },
            BarButton("Found", text = "Found", selected = model.settings.foundTrails) { model.toggleFound() },
            BarButton("Any direction", text = "Any direction", selected = !model.aheadFilter && !model.onRoute) { model.chooseFilter(false) },
            BarButton("Ahead", text = "Ahead", selected = model.aheadFilter && !model.onRoute) { model.chooseFilter(true) },
            BarButton("On route", text = "On route", selected = model.onRoute, enabled = model.trip.active != null) { model.chooseOnRoute() },
            BarButton("Close", text = "Close", closes = true) { model.closePanel() },
        )
    }
    if (model.panelOpen && model.trip.parkingOpen) {
        return listOf(mute, BarButton("Back", text = "Back") { model.leaveParking() }, BarButton("Close", text = "Close", closes = true) { model.closePanel() })
    }
    if (model.panelOpen && model.recentOpen && model.filterBar) {
        return listOf(mute, BarButton("Close", text = "Close", closes = true) { model.closePanel() })
    }
    if (model.panelOpen && model.filterBar) {
        val ahead = model.aheadFilter
        return listOf(
            mute,
            BarButton("All kinds", text = "All kinds", selected = model.allKinds) { model.toggleAllKinds() },
            BarButton("Any direction", text = "Any direction", selected = !ahead) { model.chooseFilter(false) },
            BarButton("Ahead", text = "Ahead", selected = ahead) { model.chooseFilter(true) },
            BarButton("On route", text = "On route", enabled = false),
            BarButton("Close", text = "Close", closes = true) { model.closePanel() },
        )
    }
    val vehicle = model.vehicle
    fun poi(label: String, icon: List<Part>, category: Category) =
        BarButton(label, icon, selected = model.panelOpen && !model.recentOpen && !model.trailsOpen && !model.allKinds && model.category == category) {
            model.openCategory(category)
        }
    val electric = vehicle?.fuel == Fuel.ELECTRIC
    return listOfNotNull(
        mute,
        poi(if (electric) "Charging" else "Fuel", if (electric) Icon.plug else Icon.fuel, Category.FUEL),
        poi("Toilets", Icon.toilets, Category.TOILETS),
        poi("Coffee", Icon.coffee, Category.COFFEE),
        poi("Fast food", Icon.fastFood, Category.FAST_FOOD),
        poi("Parking", Icon.parking, Category.PARKING),
        BarButton("Trails", Icon.trails, selected = model.panelOpen && model.trailsOpen) { model.openTrails() }.takeIf { model.showLanes },
        BarButton("Recent destinations", Icon.recent, selected = model.panelOpen && model.recentOpen && model.foundPlaces.isEmpty()) { model.openRecent() },
        with(model.trip) {
            val corner = CornerButton.of(model.panelOpen, undo != null, active != null, saved != null)
            when (corner) {
                CornerButton.CLOSE -> BarButton("Close", text = "Close", closes = true) { model.closePanel() }
                CornerButton.UNDO -> BarButton("Undo: back to the old route", text = "Undo", selected = true, passing = corner.passing) { undoRecent() }
                CornerButton.CANCEL -> BarButton("Cancel route", text = "Cancel", danger = true) { cancelRoute() }
                CornerButton.RESUME -> BarButton("Resume route", text = "Resume", enabled = working == null, passing = corner.passing) { resume() }
                CornerButton.NONE -> BarButton("Cancel route", text = "Cancel", enabled = false)
            }
        },
    )
}
