package uk.co.findit.satnav.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.time.LocalDateTime
import kotlin.math.roundToInt
import uk.co.findit.satnav.DeviceActions
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.MapFingers
import uk.co.findit.satnav.Screen
import uk.co.findit.satnav.Words
import uk.co.findit.satnav.core.AutoZoom
import uk.co.findit.satnav.core.MotionState
import uk.co.findit.satnav.core.localAfter
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.trails.Shapes
import uk.co.findit.satnav.trails.TrailRecorder

private val Alert = Color(0xFFD3121B)

/**
 * Upright, what is kept from the vehicle's position down: its rear, or its trailer, and the copyright line, with a little to spare. Twice that while a [label] at the bottom reaches under it.
 */
fun belowVehicle(u: Float, towing: Boolean, label: Boolean, pxPerMm: Float, density: Float): Float {
    val vehicle = (if (towing) 99 else 52) * u + 20 * density
    val withLabel = vehicle + maxOf(66 * u, 15 * pxPerMm)
    return if (label) withLabel else maxOf(withLabel / 2, vehicle)
}

/** Whether what lies at the bottom of the map is too wide to stay beside the vehicle: see BottomOfMap in [MapOverlay]. */
fun labelUnderVehicle(model: FindItViewModel): Boolean = with(model) {
    trip.working != null || trip.active != null && guide.shown.offRoute && !trip.replanning && (trip.lost || motion != MotionState.MOVING)
}

/** A step farther away than this isn't the junction being shown. */
private const val JUNCTION_M = 200.0

/** The map, filling everything above the button bar. The panel lies over it: [frame] is what is left. */
@Composable
fun MapLayer(model: FindItViewModel, camera: MapCamera, frame: MapFrame, modifier: Modifier) {
    var problem by remember { mutableStateOf<String?>(null) }
    val fix = model.fix
    val home = remember { model.homePosition() }
    val guided = model.guide.state
    val moving = model.motion == MotionState.MOVING || guided.estimating
    val speed = if (model.motion == MotionState.MOVING) model.speed ?: 0.0 else 0.0
    val lane = model.trails.page.takeIf { model.panelOpen }
    val close = model.guide.atJunction
    // Until the vehicle is through it, the junction is the step, though guidance has gone on to the next one.
    val step = guided.step?.takeIf { !close || guided.stepM < JUNCTION_M }
    // On the road, and moving on between the GPS positions. The compass alone may turn the map.
    val wish = CameraWish(
        model.guide.position ?: fix?.position, model.guide.mapHeading ?: 0.0,
        // At a junction: from above, and near enough to see how it goes.
        if (close && step != null) AutoZoom.junction(guided.stepM, step.doneM - step.atM + 40)
        else if (close) camera.closeZoom else AutoZoom.approaching(speed, guided.stepM.takeIf { step != null && moving }),
        model.settings.tilted && !close, frame, moving,
        look = lane?.let { p -> Shapes.box(p.lines) }, quick = close,
    )
    val unit = model.settings.distanceUnit
    val route = model.trip.active
    // The waypoint being driven to says how far it still is.
    val next = route?.takeIf { guided.nextStop < it.stops.lastIndex }?.let { r ->
        r.route.legs.getOrNull(guided.nextStop - r.first)?.let { NextStop(it.points.last(), Units.formatDistance(model.guide.shown.toStopM, unit)) }
    }
    // A map that stays black is made afresh, a few times, with more patience each time: the device may just be slow.
    var attempt by remember { mutableStateOf(0) }
    Box(modifier) {
        key(attempt) { MapCanvas(
            camera, wish, home, model.mapFile, model.daytime, route, next, live = model.screen == Screen.MAIN, hidden = model.mapHidden,
            closedIn = model::closedIn, closuresVersion = Triple(model.online.trafficVersion, model.closures, model.vehicle),
            signsIn = model::signsIn, signsVersion = listOf(model.roadsVersion, model.vehicle, model.settings.lengthUnit),
            lanes = MapLanes(model.trails::onMap, listOf(model.trails.version, model.vehicle, model.settings.showUnverified).takeIf { model.showLanes }, lane),
            zones = model::zoneTints, zonesVersion = model.zonesVersion to model.vehicle,
            onProblem = { problem = it }, modifier = Modifier.fillMaxSize(),
            patienceMs = 20_000L shl attempt, onStuck = { if (attempt < 3) attempt++ },
        ) }
        val slop = with(LocalDensity.current) { 24.dp.toPx() }
        var corner by remember { mutableStateOf(Offset.Zero) }
        DisposableEffect(corner, frame, slop, camera) {
            val target = MapFingers.Target(corner.x + frame.left, corner.y + frame.top, corner.x + frame.right, corner.y + frame.bottom, slop, camera::pinch, model::setTilt)
            model.fingers.target = target
            onDispose { if (model.fingers.target === target) model.fingers.target = null }
        }
        Box(Modifier.fillMaxSize().onGloballyPositioned { corner = it.positionInWindow() }.mapGestures(model, camera))
        if (model.offerMaps && model.missingParts.isNotEmpty() && model.importState == null && route == null && lane == null)
            MapsNeeded(model, Modifier.align(Alignment.Center).padding(12.dp))
        else problem?.takeIf { route == null && lane == null }?.let {
            val palette = LocalPalette.current
            Box(
                Modifier.align(Alignment.Center).padding(24.dp).clip(RoundedCornerShape(12.dp)).background(palette.ui)
                    .press { model.open(Screen.SETTINGS) }.padding(20.dp),
            ) { SizedText(it, with(LocalDensity.current) { 24.dp.toPx() }, maxLines = 4, align = TextAlign.Center) }
        }
    }
}

/**
 * The map's gestures with one finger (plan §6b): double tap for the panel; and, only when stopped,
 * dragging and a long press. A single tap does nothing. Those with two fingers are in [MapFingers].
 */
@Composable
private fun Modifier.mapGestures(model: FindItViewModel, camera: MapCamera): Modifier {
    val latest by rememberUpdatedState(model)
    val lastTap = remember { LongArray(1) }
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val finger = down.id
            var dragging = false
            var two = false
            // Until something else happens this may be a long press.
            val held = try {
                withTimeout(viewConfiguration.longPressTimeoutMillis) {
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty() || pressed.size > 1) break
                        if ((pressed[0].position - down.position).getDistance() > viewConfiguration.touchSlop) {
                            dragging = true
                            break
                        }
                    }
                    false
                }
            } catch (e: PointerEventTimeoutCancellationException) {
                true
            }
            if (held) {
                if (latest.canChange) camera.place(down.position)?.let { latest.pressedMap(it) }
                while (currentEvent.changes.any { it.pressed }) awaitPointerEvent()
                return@awaitEachGesture
            }
            if (currentEvent.changes.none { it.pressed }) {
                val now = down.uptimeMillis
                if (now - lastTap[0] < viewConfiguration.doubleTapTimeoutMillis) {
                    lastTap[0] = 0
                    latest.togglePanel()
                } else {
                    lastTap[0] = now
                }
                return@awaitEachGesture
            }
            while (true) {
                val pressed = currentEvent.changes.filter { it.pressed }
                if (pressed.isEmpty()) break
                if (pressed.size >= 2) {
                    two = true
                } else if (dragging && !two && pressed[0].id == finger && pressed[0].positionChanged() && latest.canChange) {
                    val by = pressed[0].position - pressed[0].previousPosition
                    camera.pan(by.x, by.y)
                }
                awaitPointerEvent()
            }
        }
    }
}

/**
 * Everything drawn over the visible part of the map: compass, New, the vehicle, warnings and the
 * strip with what is left to drive.
 */
@Composable
fun MapOverlay(model: FindItViewModel, camera: MapCamera, hasLocation: Boolean, device: DeviceActions, frame: MapFrame, upright: Boolean, pxPerMm: Float) {
    val palette = LocalPalette.current
    val density = LocalDensity.current
    fun dp(px: Float) = with(density) { px.toDp() }
    val w = frame.right - frame.left
    val h = frame.bottom - frame.top
    val u = minOf(w / 600f, h / 496f).coerceIn(0.6f, 4f)
    val stopped = model.motion != MotionState.MOVING
    // Upright, one place's page leaves too little map for New and the settings as well: a warning would lie on the vehicle.
    val extras = stopped && !(upright && model.onePlaceOpen)
    val trip = model.trip
    val guided = model.guide.shown
    val active = trip.active
    // Android's own rule: ask only once there is a reason, and never while driving.
    LaunchedEffect(active != null && stopped) { if (active != null && stopped) device.askForNotifications() }

    // The vehicle is the position pointer; touching it (when stopped) opens the vehicle chooser.
    val vehicle = model.vehicle
    val at = camera.vehicleAt
    val page = model.trails.page.takeIf { model.panelOpen }
    if (vehicle != null && at != null && (page == null || at.x > frame.left && at.y < frame.bottom)) {
        val high = if (vehicle.isTowing) 150f * u else 104f * u
        val wide = 72f * u
        val touch = maxOf(wide, 15 * pxPerMm)
        // Its front half is on the position; a trailer hangs behind.
        val pivot = if (vehicle.isTowing) 0.34f else 0.5f
        Box(
            Modifier.offset { IntOffset((at.x - touch / 2).roundToInt(), (at.y - high * pivot).roundToInt()) }
                .size(dp(touch), dp(high))
                .pressOrDouble(onDouble = { model.togglePanel() }) { model.open(Screen.CHOOSER) }
                .semantics { contentDescription = "Vehicle: ${vehicle.name}" },
            contentAlignment = Alignment.Center,
        ) {
            // Read only where it is drawn: it changes at every frame while the map turns, and nothing else has to be done again then.
            val turned = { ((model.guide.mapHeading ?: 0.0) - camera.shownBearing).toFloat() }
            val tilted by remember(camera) { derivedStateOf { camera.shownTilt > 0.5 } }
            if (tilted && vehicle.baseType.motor) TiltedVehicle(vehicle, turned, { camera.shownTilt.toFloat() }, pivot, Modifier.size(dp(wide), dp(high)).graphicsLayer { alpha = if (model.gpsLost) 0.45f else 1f })
            else VehiclePicture(
                vehicle,
                Modifier.size(dp(wide), dp(high)).graphicsLayer {
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, pivot)
                    rotationZ = turned()
                    alpha = if (model.gpsLost) 0.45f else 1f
                },
            )
        }
    }

    Column(Modifier.offset { IntOffset(frame.left.roundToInt(), frame.top.roundToInt()) }.size(dp(w), dp(h))) {
      val offRoad = model.guide.offRoad.takeIf { active != null }
      val turn = active != null && (guided.step != null || offRoad != null)
      val next = trip.nextStop
      val sign = @Composable {
          if (offRoad != null) OffRoadBox(offRoad, next?.let { model.trails.position(it) }, model.settings.distanceUnit, u, upright, Modifier)
          else TurnBox(guided, active!!, model.settings.distanceUnit, u, upright, Modifier)
      }
      if (turn && upright) sign()
      BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
        val tall = constraints.maxHeight.toFloat()
        // Top left: Skip while a waypoint comes next, the compass, and when stopped the settings.
        val lane = next?.lane
        val skip = active != null && (guided.nextStop < active.stops.lastIndex || lane != null)
        val skipText = if (lane == null) "Skip ${stopLetter(guided.nextStop)}" else if (lane.isEnd) "Leave lane" else "Skip lane"
        val skipHigh = if (skip) maxOf(104 * u, 15 * pxPerMm) else 0f
        val gearHigh = maxOf(84 * u, 13 * pxPerMm)
        val trailsChip = model.trailsOpen && page == null && stopped
        val recording = page == null && (model.showLanes || model.trails.recording != TrailRecorder.State.OFF) // one that is running can always be stopped
        // Below them is Record, or on a lane's page Whole lane. Where the map is too low for a column, they are in a row.
        val below = 20 * density.density + (if (recording) recordHigh(u, pxPerMm) else if (page != null) maxOf(76 * u, 15 * pxPerMm) else 0f) + 20 * u
        val column = skipHigh + 74 * u + (if (extras) gearHigh + 10 * u else 0f) + if (trailsChip) gearHigh + 10 * u else 0f
        val inRow = column > tall - below
        var rowHigh by remember { mutableIntStateOf(0) }
        Column(Modifier.align(Alignment.TopStart), verticalArrangement = Arrangement.spacedBy(dp(10 * u))) {
            if (skip) {
                Box(
                    Modifier.size(dp(maxOf(164 * u, 22 * pxPerMm)), dp(skipHigh)).clip(RoundedCornerShape(bottomEnd = dp(16 * u))).background(palette.ui)
                        .press { trip.skipWaypoint() }.semantics { contentDescription = if (lane == null) "Skip waypoint ${stopLetter(guided.nextStop)}" else skipText },
                    contentAlignment = Alignment.Center,
                ) { SizedText(skipText, (if (lane == null) 34 else 30) * u, palette.ink, FontWeight.Black) }
            }
            val around = Modifier.padding(start = dp(10 * u), top = if (skip) 0.dp else dp(10 * u))
            val tools = @Composable {
                Compass({ -camera.shownBearing.toFloat() }, Modifier.size(dp(64 * u)))
                // My trails and tours is always under Settings, also where the compass is beside it.
                if (extras || trailsChip) Column(verticalArrangement = Arrangement.spacedBy(dp(10 * u))) {
                    if (extras) Box(
                        Modifier.square(dp(gearHigh)).press { model.open(Screen.SETTINGS) }.semantics { contentDescription = "Settings" },
                        contentAlignment = Alignment.Center,
                    ) { IconView(Icon.settings, Modifier.size(dp(48 * u))) }
                    if (trailsChip) Box(Modifier.square(dp(gearHigh)).press { model.open(Screen.TRAILS) }, contentAlignment = Alignment.Center) {
                        SizedText("My trails\n& tours", gearHigh * 0.18f, palette.ink, FontWeight.ExtraBold, maxLines = 2, align = TextAlign.Center)
                    }
                }
            }
            if (inRow) Row(around.onSizeChanged { rowHigh = it.height }, Arrangement.spacedBy(dp(10 * u)), Alignment.Top) { tools() }
            else Column(around, verticalArrangement = Arrangement.spacedBy(dp(10 * u))) { tools() }
        }

        // Top right: what to do next, and New under it, only when stopped.
        // As large as Settings, and as far from the edge.
        val newWide = gearHigh + 10 * u
        var corner by remember { mutableStateOf(IntSize.Zero) }
        Column(Modifier.align(Alignment.TopEnd).onSizeChanged { corner = it }, horizontalAlignment = Alignment.End) {
            if (turn && !upright) sign()
            // Not over the picture of a lane.
            if (extras && page == null) {
                val long = model.planning.pausedLong
                Box(
                    Modifier.padding(top = dp(10 * u), end = dp(10 * u)).size(dp(gearHigh)).clip(RoundedCornerShape(12.dp)).background(palette.sign)
                        .press { model.newRoute() },
                    contentAlignment = Alignment.Center,
                ) { SizedText(if (long) "Resume\nplan" else "New", gearHigh * (if (long) 0.22f else 0.36f), Color.White, FontWeight.Black, maxLines = 2, align = TextAlign.Center) }
            }
        }

        // Something the user can put right is shown in red and can be tapped.
        val fix = model.fix
        val fixIt: (() -> Unit)? = when {
            !hasLocation -> device::askForLocation
            model.locationOff -> device::openLocationSettings
            else -> null
        }
        val gps = when {
            !hasLocation -> "Location permission needed: tap here"
            model.locationOff -> "Location is switched off: tap here"
            fix == null -> "Waiting for GPS"
            guided.estimating && active != null -> "No GPS: estimating"
            model.gpsLost -> "GPS signal lost"
            else -> null
        }
        Column(
            Modifier.align(Alignment.TopCenter).padding(
                // Between the buttons and the sign, which never get smaller than a finger.
                // Under them all when they are in a row, as nothing is left between them.
                top = dp(if (inRow && trailsChip) skipHigh + 10 * u else if (inRow) maxOf(skipHigh + rowHigh + 20 * u, if (turn && !upright) 0f else corner.height + 10 * u) else skipHigh + 10 * u),
                // Standing still they are lower, under New: then beside Record, not behind it.
                start = dp(if (inRow && trailsChip) 94 * u + gearHigh else if (inRow) 10 * u + (if (extras && recording) recordHigh(u, pxPerMm) + 8 * density.density else 0f) else maxOf(100 * u, 13 * pxPerMm + 20 * u)),
                end = dp(if (inRow && !trailsChip && !(turn && !upright)) 10 * u else if (extras) newWide + 12 * u else if (turn && !upright) (if (offRoad != null) 206 else 188) * u else 20 * u),
            ),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(dp(8 * u)),
        ) {
            if (gps != null) {
                Chip(gps, 25 * u, if (fixIt == null) Modifier else Modifier.press(onTap = fixIt), if (fixIt == null) palette.ink else Alert)
            }
            model.guide.askSkip?.takeIf { skip }?.let { stop ->
                // Not answered, it goes away and the waypoint stays.
                Column(
                    Modifier.clip(RoundedCornerShape(12.dp)).background(palette.ui).padding(dp(14 * u)),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(dp(12 * u)),
                ) {
                    SizedText(if (lane != null) "$skipText?" else "Skip waypoint ${stopLetter(stop)}?", 34 * u, palette.ink, FontWeight.Black, maxLines = 2, align = TextAlign.Center)
                    Box(
                        Modifier.size(dp(210 * u), dp(maxOf(110 * u, 15 * pxPerMm))).clip(RoundedCornerShape(12.dp)).background(palette.sign).press { trip.skipWaypoint() },
                        contentAlignment = Alignment.Center,
                    ) { SizedText("Skip", 46 * u, Color.White, FontWeight.Black) }
                }
            }
            trip.quicker?.let { q ->
                // Not answered, it goes away and the route stays. A yes or no can also be said.
                Column(
                    Modifier.clip(RoundedCornerShape(12.dp)).background(palette.ui).padding(dp(14 * u)),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(dp(12 * u)),
                ) {
                    SizedText("Re-route? Saves ${q.minutes} min", 34 * u, palette.ink, FontWeight.Black, maxLines = 2, align = TextAlign.Center)
                    Row(horizontalArrangement = Arrangement.spacedBy(dp(16 * u))) {
                        for ((text, act) in listOf<Pair<String, () -> Unit>>("Yes" to { trip.takeQuicker() }, "No" to { trip.leaveQuicker() })) Box(
                            Modifier.size(dp(170 * u), dp(maxOf(110 * u, 15 * pxPerMm))).clip(RoundedCornerShape(12.dp)).background(palette.sign).press { act() },
                            contentAlignment = Alignment.Center,
                        ) { SizedText(text, 46 * u, Color.White, FontWeight.Black) }
                    }
                }
            }
            trip.warningAhead()?.let { ahead ->
                val left = (ahead.alongM - (trip.progress?.alongM ?: 0.0)).coerceAtLeast(0.0)
                // Without GPS nobody knows how far it still is.
                if (model.gpsLost) Chip("Ahead: ${ahead.text}", 27 * u, colour = palette.soft, lines = 3)
                else Chip(if (left < 20) ahead.text else "In ${Words.walk(left, model.settings.distanceUnit)}: ${ahead.text}", 27 * u, colour = Alert, lines = 3)
            }
            // Goes by itself: nothing to press.
            model.message?.let { Chip(it, 30 * u, lines = 5) }
        }

        // On a narrow map there is no room beside the copyright line.
        val lift = if (w < 235 * density.density + 350 * u) 18.dp else 0.dp
        BottomOfMap(
            above = lift, gap = dp(10 * u), corner = corner, modifier = Modifier.fillMaxSize(),
            left = {
                if (page != null) WholeLaneButton(camera, u, pxPerMm, Modifier)
                else if (recording) RecordButton(model, u, pxPerMm, Modifier)
            },
            target = {
                // The face is smaller than what can be pressed.
                if (camera.adjusted && page == null) Box(
                    Modifier.size(maxOf(72.dp, dp(13 * pxPerMm))).clip(CircleShape).press { camera.recentre() }.semantics { contentDescription = "Back to me" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(48.dp).clip(CircleShape).background(palette.ui).border(2.dp, palette.line, CircleShape), contentAlignment = Alignment.Center) {
                        IconView(Icon.target, Modifier.size(30.dp))
                    }
                }
            },
        ) {
            trip.closeInstead?.takeIf { trip.stuck == null }?.let { s ->
                // One each side of the vehicle, never on it.
                val side = Modifier.widthIn(max = dp(w / 2 - 52 * u))
                Row(Modifier.fillMaxWidth().padding(dp(8 * u)), Arrangement.SpaceBetween, Alignment.Bottom) {
                    Chip("Park nearby", 32 * u, side.press { model.openParkingChoices() }, tall = 16 * pxPerMm)
                    if (s.fitsAlone || s.result.canContinue) {
                        Chip(if (s.fitsAlone) "Continue, no trailer" else "Continue anyway", 32 * u, side.press { if (s.fitsAlone) trip.continueAnyway() else trip.askContinue() }, tall = 16 * pxPerMm)
                    }
                }
            }
            if (trip.working != null) {
                Row(
                    Modifier.clip(RoundedCornerShape(topStart = 12.dp)).background(palette.ui).press { trip.stopAsked() }.heightIn(min = dp(15 * pxPerMm)).padding(dp(14 * u)),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(dp(18 * u)),
                ) {
                    Column {
                        SizedText(trip.working.orEmpty(), 26 * u)
                        // One or two is ordinary; more means roads are in the way, and it can take a while.
                        if (trip.tries > 3) SizedText("${trip.tries} ways tried", 20 * u, palette.soft)
                    }
                    SizedText("Stop", 32 * u, Alert, FontWeight.Black)
                }
            } else if (active != null && page == null) {
                if (!guided.offRoute) {
                    // Beside the vehicle, not under it.
                    Strip(tall = w / 2 - 40 * u < 400 * u, guided.remainingM, guided.remainingS, guided.arrival?.toLocalDateTime() ?: localAfter(model.figuresTime(), guided.remainingS), model.settings.distanceUnit, u, old = model.gpsLost)
                } else if (trip.replanning) {
                    Box(Modifier.clip(RoundedCornerShape(topStart = 12.dp)).background(palette.ui).padding(dp(14 * u))) { SizedText("Finding\nanother way", 26 * u, palette.soft, maxLines = 2) }
                } else if (trip.lost || stopped) {
                    // It keeps trying by itself; this is for the impatient, and for a place it can't find a way from.
                    Column(
                        Modifier.clip(RoundedCornerShape(topStart = 12.dp)).background(palette.ui).press { trip.fromHere() }.heightIn(min = dp(15 * pxPerMm)).padding(dp(10 * u)),
                        verticalArrangement = Arrangement.spacedBy(dp(6 * u), Alignment.CenterVertically),
                    ) {
                        SizedText(if (trip.lost) "No way on found yet" else "Off the route", 26 * u)
                        SizedText("Route from here", 30 * u, palette.route, FontWeight.Black)
                    }
                }
            }
        }
        // Required by the map's licence, always.
        Box(Modifier.align(Alignment.BottomStart).background(palette.ui.copy(alpha = 0.7f)).padding(horizontal = 4.dp)) {
            SizedText("© OpenMapTiles © OpenStreetMap contributors", 11 * density.density, palette.soft, FontWeight.Normal)
        }
      }
    }
}

/**
 * What lies along the bottom of the map without ever overlapping: [left] (Record) at the left, [right] (what is left to drive, or a
 * question) at the right, and the [target] above that. Record moves up when there is no room for it beside the right.
 */
@Composable
private fun BottomOfMap(
    above: Dp, gap: Dp, /** Size of what is in the top right corner. */ corner: IntSize, modifier: Modifier,
    left: @Composable () -> Unit, target: @Composable () -> Unit, right: @Composable ColumnScope.() -> Unit,
) = Layout(
    content = {
        Box { left() }
        Box { target() }
        Column(horizontalAlignment = Alignment.End, content = right)
    },
    modifier,
) { (l, t, r), limits ->
    val w = limits.maxWidth
    val h = limits.maxHeight
    val room = gap.roundToPx()
    val margin = 8.dp.roundToPx()
    val rightPart = r.measure(Constraints(maxWidth = w, maxHeight = h))
    val targetPart = t.measure(Constraints(maxWidth = w, maxHeight = h))
    val leftPart = l.measure(Constraints(maxWidth = (w - margin - if (targetPart.width > 0) targetPart.width + room else 0).coerceAtLeast(0), maxHeight = h))
    val rightTop = h - above.roundToPx() - rightPart.height
    // Above the copyright line, or above the right when that reaches so far.
    val leftTop = (if (margin + leftPart.width + room > w - rightPart.width) minOf(rightTop - room, h - 20.dp.roundToPx()) else h - 20.dp.roundToPx()) - leftPart.height
    val targetTop = rightTop - targetPart.height
    // On a low map beside the sign and New, not over them.
    val beside = if (targetTop < corner.height + room) w - corner.width - room else w
    val targetLeft = (beside - targetPart.width).coerceAtLeast(if (leftPart.width > 0) margin + leftPart.width + room else 0).coerceAtMost(w - targetPart.width)
    layout(w, h) {
        rightPart.place(w - rightPart.width, rightTop)
        leftPart.place(margin, leftTop)
        targetPart.place(targetLeft, targetTop)
    }
}

/** The look of the square buttons on the map. */
@Composable
private fun Modifier.square(size: Dp): Modifier = LocalPalette.current.let { p ->
    size(size).clip(RoundedCornerShape(12.dp)).background(p.ui).border(2.dp, p.line, RoundedCornerShape(12.dp))
}

@Composable
private fun Chip(text: String, px: Float, modifier: Modifier = Modifier, colour: Color = LocalPalette.current.ink, lines: Int = 2, tall: Float = 0f) {
    val palette = LocalPalette.current
    val pad = with(LocalDensity.current) { maxOf(px * 0.4f, (tall - px * 1.12f) / 2).toDp() }
    Box(
        // The caller's own padding goes round the outside.
        modifier.clip(RoundedCornerShape(10.dp)).background(palette.ui).border(3.dp, colour, RoundedCornerShape(10.dp))
            .padding(horizontal = with(LocalDensity.current) { (px * 0.7f).toDp() }, vertical = pad),
        contentAlignment = Alignment.Center,
    ) { SizedText(text, px, colour, FontWeight.ExtraBold, maxLines = lines, align = TextAlign.Center) }
}

/** "42 mi   1 h 10   14:32", in two rows when [tall]: distance and time left, and the clock time of arrival. Grey when [old]: the GPS is lost. */
@Composable
private fun Strip(tall: Boolean, metres: Double, seconds: Double, arrival: LocalDateTime, unit: uk.co.findit.satnav.core.DistanceUnit, u: Float, old: Boolean) {
    val palette = LocalPalette.current
    val ink = if (old) palette.soft else palette.ink
    Row(
        Modifier.clip(RoundedCornerShape(topStart = 12.dp)).background(palette.ui)
            .padding(with(LocalDensity.current) { (12 * u).toDp() }),
        horizontalArrangement = Arrangement.spacedBy(with(LocalDensity.current) { (22 * u).toDp() }), verticalAlignment = Alignment.Bottom,
    ) {
        val clock = @Composable { SizedText("%02d:%02d".format(arrival.hour, arrival.minute), 34 * u, ink, FontWeight.Black) }
        Column {
            SizedText(Units.formatDistance(metres, unit), 34 * u, ink, FontWeight.Black)
            if (tall) SizedText(Words.duration(seconds), 34 * u, ink, FontWeight.Black)
        }
        if (!tall) SizedText(Words.duration(seconds), 34 * u, ink, FontWeight.Black)
        clock()
    }
}

@Composable
private fun Compass(turn: () -> Float, modifier: Modifier) {
    val palette = LocalPalette.current
    val north = remember { PathParser().parsePathString("M26 4 L34 28 L26 24 L18 28 Z").toPath() }
    val south = remember { PathParser().parsePathString("M26 48 L31 29 L26 32 L21 29 Z").toPath() }
    Canvas(modifier.semantics { contentDescription = "North" }) {
        val s = size.minDimension / 52f
        scale(s, s, Offset.Zero) {
            drawCircle(palette.ui, 25f, Offset(26f, 26f))
            rotate(turn(), Offset(26f, 26f)) {
                drawPath(north, Alert)
                drawPath(south, palette.soft)
            }
        }
    }
}
