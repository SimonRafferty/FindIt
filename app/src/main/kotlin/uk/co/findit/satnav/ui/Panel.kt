package uk.co.findit.satnav.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.ceil
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.Words
import uk.co.findit.satnav.online.FuelPrices
import uk.co.findit.satnav.core.Category
import uk.co.findit.satnav.core.Found
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.Listed
import uk.co.findit.satnav.core.OpenState
import uk.co.findit.satnav.core.OpeningHours
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.Poi
import uk.co.findit.satnav.core.PoiRules
import uk.co.findit.satnav.core.RoadWay
import uk.co.findit.satnav.core.Units

/** Text sized in pixels from the layout, so rows never overflow whatever the system font size. */
@Composable
fun SizedText(
    text: String,
    px: Float,
    colour: Color = LocalPalette.current.ink,
    weight: FontWeight = FontWeight.Bold,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    align: TextAlign = TextAlign.Start,
) {
    val size = with(LocalDensity.current) { px.toSp() }
    Text(
        text, modifier = modifier, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = colour, fontSize = size, lineHeight = size * 1.12f, fontWeight = weight, textAlign = align,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
        ),
    )
}

/** The panel lies over the lower part of the map, not beside it. */
val LocalUpright = compositionLocalOf { false }

/** The scale of a list row. Upright there is less height: that comes off the space between the lines, not off the letters. */
@Composable
internal fun rowScale(rowPx: Float, widthPx: Float) = minOf(rowPx / (if (LocalUpright.current) 104f else 124f), widthPx / 410f) // mock-up proportions

/** The Nearest-4 panel: four large rows, or one place's details. */
@Composable
fun Panel(model: FindItViewModel, modifier: Modifier) {
    val palette = LocalPalette.current
    val vehicle = model.vehicle ?: return
    val category = model.effective(model.category, vehicle)
    // Swallows touches: the map lies underneath.
    Box(modifier.background(palette.ui).pointerInput(Unit) { detectTapGestures { } }) {
        val details = model.details
        val park = model.parkDetails
        val recent = model.recentChosen
        if (model.trailsOpen) return@Box model.trails.page.let { if (it != null) LaneDetails(model, it) else TrailRows(model) }
        if (model.recentOpen) return@Box if (recent != null) RecentDetails(model, recent) else RecentRows(model)
        if (model.trip.parkingOpen) return@Box if (park != null) ParkDetails(model, park) else ParkRows(model)
        val waiting = when {
            !model.dataStatus.ready -> model.dataStatus.text
            model.fix == null -> "Waiting for GPS"
            model.rows.isEmpty() && !model.searched -> "Searching…"
            model.rows.isEmpty() -> if (model.aheadFilter && model.heading != null) "None ahead" else "None found"
            else -> null
        }
        when {
            details != null -> Details(model, details)
            waiting != null -> BoxWithConstraints(Modifier.fillMaxSize()) {
                // Readable at arm's length: a little larger than the place names in the rows.
                val u = minOf(constraints.maxHeight / 496f, constraints.maxWidth / 410f)
                SizedText(
                    waiting, 36 * u, modifier = Modifier.align(Alignment.Center).padding(16.dp),
                    maxLines = 5, align = TextAlign.Center,
                )
            }
            else -> Rows(model)
        }
    }
}

@Composable
private fun Rows(model: FindItViewModel) {
    val palette = LocalPalette.current
    val density = LocalDensity.current
    val here = model.fix?.position ?: return
    val vehicle = model.vehicle ?: return
    // With the GPS lost the figures are old: show them grey.
    val ink = if (model.gpsLost) palette.soft else palette.ink
    val now = model.trustedNow()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthPx = constraints.maxWidth.toFloat()
        val rowPx = constraints.maxHeight / 4f
        val u = rowScale(rowPx, widthPx)
        fun dp(px: Float) = with(density) { px.toDp() }
        Column {
            for (i in 0 until 4) {
                val row = model.rows.getOrNull(i)
                Column(Modifier.fillMaxWidth().height(dp(rowPx))) {
                    Box(
                        Modifier.fillMaxWidth().weight(1f)
                            .then(if (row != null) Modifier.press { model.showDetails(row) } else Modifier),
                    ) {
                        if (row != null) {
                            val category = row.kind
                            val poi = row.found.poi
                            val bearing = Geo.bearingDegrees(here, poi.position)
                            val tag = if (category == Category.FUEL) model.online.price(poi) else null
                            val value = when (category) {
                                Category.PARKING -> poi.maxHeightM?.let { Units.formatLimit(it, model.settings.lengthUnit) }
                                    ?: "?".takeIf { !poi.roadside && PoiRules.needsKnownHeight(vehicle) }
                                Category.CHARGING -> poi.maxKw?.let { "${it.toInt()}" }
                                Category.FUEL -> tag?.pence
                                else -> null
                            }
                            Row(
                                Modifier.fillMaxSize().padding(end = dp(16 * u)),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.width(dp(92 * u)), contentAlignment = Alignment.Center) {
                                    ArrowTo(model, bearing, Modifier.size(dp(72 * u)))
                                }
                                Column(Modifier.weight(1f)) {
                                    // Green: known to be open. Not while the figures are old.
                                    val open = now != null && !model.gpsLost && OpeningHours.stateAt(poi.openingHours, now) == OpenState.OPEN
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        SizedText(
                                            Units.formatDistance(
                                                Geo.distanceMetres(here, poi.position), model.settings.distanceUnit,
                                            ),
                                            42 * u, if (open) palette.open else ink, FontWeight.Black, Modifier.weight(1f),
                                        )
                                        // Its place is kept, so nothing moves when it appears.
                                        Box(Modifier.size(dp(34 * u))) {
                                            if (model.roads.check.isLongWay(poi.position)) {
                                                IconView(Icon.longWay, Modifier.fillMaxSize().semantics { contentDescription = "Long way round" }, ink)
                                            }
                                        }
                                    }
                                    SizedText(poi.label(category), 30 * u)
                                }
                                // The price column. With "All kinds", and for parking, an icon above the figure says which kind; beside it where rows are low.
                                val beside = LocalUpright.current
                                val pictured = model.allKinds || category == Category.PARKING
                                if (pictured && beside) IconView(iconFor(category, poi), Modifier.padding(end = dp(10 * u)).size(dp(46 * u)))
                                Column(horizontalAlignment = Alignment.End) {
                                    if (pictured && !beside) {
                                        IconView(iconFor(category, poi), Modifier.size(dp(46 * u)))
                                    }
                                    if (value != null) {
                                        Row {
                                            SizedText(value, 36 * u, if (tag?.old == true) palette.soft else palette.ink, FontWeight.ExtraBold, Modifier.alignByBaseline())
                                            if (category == Category.CHARGING) {
                                                SizedText(" kW", 24 * u, weight = FontWeight.ExtraBold, modifier = Modifier.alignByBaseline())
                                            }
                                        }
                                        tag?.let { SizedText(it.age, 22 * u, palette.soft) }
                                    }
                                }
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(dp(2f)).background(palette.line))
                }
            }
        }
    }
}

internal fun iconFor(category: Category, poi: Poi) = when (category) {
    Category.FUEL -> Icon.fuel
    Category.CHARGING -> Icon.plug
    Category.TOILETS -> Icon.toilets
    Category.COFFEE -> Icon.coffee
    Category.FAST_FOOD -> Icon.fastFood
    Category.PARKING -> if (poi.roadside) Icon.roadside else Icon.parking
}

@Composable
internal fun ArrowTo(model: FindItViewModel, bearing: Double, modifier: Modifier) {
    val palette = LocalPalette.current
    // Always as the map beside it is turned, also when only the compass turns it. Grey while nothing says which way is ahead (north is taken), or the position is old.
    // Read in here, so that a turn of the phone draws the arrow again and not the whole list.
    val heading = model.guide.mapHeading
    Arrow(Geo.relativeDegrees(bearing, heading ?: 0.0).toFloat(), if (heading == null || model.gpsLost) palette.soft else palette.ink, modifier)
}

@Composable
internal fun Arrow(degrees: Float, colour: Color, modifier: Modifier) {
    val path = PathParser().parsePathString("M36 4 L62 34 L45 34 L45 68 L27 68 L27 34 L10 34 Z").toPath()
    val direction = when {
        abs(degrees) <= 20 -> "Ahead"
        abs(degrees) > 120 -> "Behind"
        degrees > 0 -> "To the right"
        else -> "To the left"
    }
    Canvas(modifier.rotate(degrees).semantics { contentDescription = direction }) {
        val s = size.minDimension / 72f
        scale(s, s, pivot = Offset.Zero) { drawPath(path, colour) }
    }
}

/** Tapping a row shows this. It closes itself after about 10 s. */
@Composable
private fun Details(model: FindItViewModel, row: Listed) {
    val poi = row.found.poi
    val here = model.fix?.position
    val metres = here?.let { Geo.distanceMetres(it, poi.position) } ?: row.found.distanceM
    val tag = if (row.kind == Category.FUEL) model.online.price(poi) else null
    val way = here?.let { model.roads.check.way(poi.position, it) }
    val unit = model.settings.distanceUnit
    // What may make the trip useless comes first, then which garage it is.
    val about = listOfNotNull(
        when {
            model.roads.check.noWay(poi.position) -> "No way there found for this vehicle"
            model.roads.check.failed(poi.position) -> "Distance by road can't be worked out"
            else -> null
        },
        model.trustedNow()?.let { shutting(poi, it, way, metres) },
    ) + if (row.kind == Category.FUEL) model.online.aboutStation(poi) else emptyList()
    val browser = LocalUriHandler.current
    // Somewhere to park isn't wanted for a car park, or at the pumps.
    val parkable = row.kind !in setOf(Category.PARKING, Category.FUEL, Category.CHARGING)
    PlaceDetails(
        poi.label(row.kind), if (way != null) "${Units.formatDistance(way.metres, unit)} by road" else "${Units.formatDistance(metres, unit)} straight line", about + tag?.lines.orEmpty() + detailLines(model, row.found, row.kind),
        // Not a thing to do while driving.
        link = if (tag != null && model.canChange) "Report a discrepancy" to { runCatching { browser.openUri(FuelPrices.REPORT_A_PRICE) } } else null,
        linkAfter = about.size + (tag?.lines?.size ?: 0),
        routed = model.trip.active != null, onGo = { model.go(row, it) }, onPark = if (parkable) ({ model.parkNear(row) }) else null,
        onCancel = { model.showDetails(null) },
    )
}

/** A note when it shuts soon, or before the vehicle can be there. [way]: null while that isn't known; then [straightM] must do. */
internal fun shutting(poi: Poi, now: LocalDateTime, way: RoadWay?, straightM: Double): String? {
    // The engine reckons with a free road at full speed.
    val seconds = way?.let { it.seconds * 1.25 + 300 } ?: (straightM / SLOW_MPS)
    val driveMin = ceil(seconds / 60).toLong()
    val at = OpeningHours.shutsWithin(poi.openingHours, now, maxOf(SOON_MIN.toLong(), driveMin).toInt()) ?: return null
    val time = "%02d:%02d".format(at.hour, at.minute)
    return if (at < now.plusMinutes(driveMin)) "Shuts $time, perhaps before you can get there" else "Shuts $time"
}

/** A car park from the Park nearby list. */
@Composable
private fun ParkDetails(model: FindItViewModel, found: Found) {
    val near = model.trip.parking?.near ?: return
    PlaceDetails(
        found.poi.label(Category.PARKING), "${walk(model, found)} to ${near.name}", detailLines(model, found, Category.PARKING),
        // In place of a stop that can't be reached it can only be that stop.
        routed = model.trip.active != null && model.trip.parking?.instead == null,
        onGo = { model.goToPark(found, it) }, onPark = null, onCancel = { model.showParkDetails(null) },
    )
}

/** A previous destination: what to do with it. */
@Composable
private fun RecentDetails(model: FindItViewModel, place: Place) {
    val metres = model.fix?.position?.let { Geo.distanceMetres(it, place.at) }
    PlaceDetails(
        place.name, metres?.let { Units.formatDistance(it, model.settings.distanceUnit) } ?: "–", listOfNotNull(place.detail),
        routed = model.trip.active != null, onGo = { model.goTo(place, it) }, onPark = null, onCancel = { model.chooseRecent(null) },
    )
}

private fun walk(model: FindItViewModel, found: Found) = "~${Words.walk(found.distanceM, model.settings.distanceUnit).replace("yards", "yd")} walk"

/**
 * One place, and the large buttons for it. Without a route: Go. With one ([routed]): the next
 * waypoint, or the destination instead of the present one ([onGo] is told true).
 */
@Composable
private fun PlaceDetails(
    title: String, distance: String, lines: List<String>, routed: Boolean, onGo: (instead: Boolean) -> Unit, onPark: (() -> Unit)?, onCancel: () -> Unit,
    /** Something to open in the browser, shown after this many of the lines. */
    link: Pair<String, () -> Unit>? = null, linkAfter: Int = 0,
) {
    val palette = LocalPalette.current
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val u = minOf(constraints.maxHeight / 496f, constraints.maxWidth / 410f)
        fun dp(px: Float) = with(density) { px.toDp() }
        Column {
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState())
                    .padding(horizontal = dp(22 * u), vertical = dp(14 * u)),
            ) {
                SizedText(title, 42 * u, weight = FontWeight.Black, maxLines = 2)
                SizedText(distance, 34 * u, weight = FontWeight.ExtraBold, maxLines = 2)
                Spacer(Modifier.height(dp(8 * u)))
                for (line in lines.take(linkAfter)) SizedText(line, 23 * u, palette.soft, maxLines = 3)
                link?.let { (text, open) -> SizedText(text, 25 * u, palette.route, modifier = Modifier.press(onTap = open).padding(vertical = dp(14 * u)), maxLines = 2) }
                for (line in lines.drop(linkAfter)) SizedText(line, 23 * u, palette.soft, maxLines = 3)
            }
            // The largest go across the whole panel. All of them reach the 15 mm rule.
            if (routed) {
                WideButton("Waypoint", "next stop, then on as planned", 108 * u, u, palette.sign, Color.White) { onGo(false) }
                Box(Modifier.fillMaxWidth().height(dp(2f)).background(palette.line))
                WideButton("Destination", "instead of the present route", 108 * u, u, palette.ui, palette.ink) { onGo(true) }
                Box(Modifier.fillMaxWidth().height(dp(2f)).background(palette.line))
            } else {
                WideButton("Go", null, 130 * u, u, palette.sign, Color.White) { onGo(false) }
            }
            Row(Modifier.fillMaxWidth().height(dp((if (routed) 100 else 112) * u))) {
                if (onPark != null) {
                    Box(Modifier.weight(1f).fillMaxHeight().press(onTap = onPark), contentAlignment = Alignment.Center) {
                        SizedText("Park nearby", 34 * u, weight = FontWeight.ExtraBold, maxLines = 2, align = TextAlign.Center)
                    }
                    Box(Modifier.width(dp(2f)).fillMaxHeight().background(palette.line))
                }
                Box(Modifier.weight(1f).fillMaxHeight().press(onTap = onCancel), contentAlignment = Alignment.Center) {
                    SizedText("Cancel", 38 * u, weight = FontWeight.ExtraBold)
                }
            }
        }
    }
}

@Composable
private fun WideButton(text: String, note: String?, high: Float, u: Float, back: Color, ink: Color, onTap: () -> Unit) {
    val height = with(LocalDensity.current) { high.toDp() }
    Column(
        Modifier.fillMaxWidth().height(height).background(back).press(onTap = onTap),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        SizedText(text, (if (note == null) 62 else 46) * u, ink, FontWeight.Black)
        note?.let { SizedText(it, 22 * u, ink) }
    }
}

/** Four plain rows: a large first line, a second line, and something at the right. */
private class PlainRow(val first: String, val second: String, val right: String?, val mark: String?, val onTap: () -> Unit)

@Composable
private fun PlainRows(rows: List<PlainRow>, note: String?) {
    val palette = LocalPalette.current
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val rowPx = constraints.maxHeight / 4f
        val u = rowScale(rowPx, constraints.maxWidth.toFloat())
        fun dp(px: Float) = with(density) { px.toDp() }
        Column {
            for (i in 0 until 4) {
                val row = rows.getOrNull(i)
                Box(Modifier.fillMaxWidth().height(dp(rowPx))) {
                    if (row != null) {
                        Row(
                            Modifier.fillMaxSize().press(onTap = row.onTap).padding(horizontal = dp(20 * u)),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                SizedText(row.first, 38 * u, weight = FontWeight.Black)
                                SizedText(row.second, 29 * u)
                                row.mark?.let { SizedText(it, 23 * u, palette.soft) }
                            }
                            row.right?.let { SizedText(it, 36 * u, weight = FontWeight.ExtraBold) }
                        }
                    } else if (i == rows.size && note != null) {
                        SizedText(note, 28 * u, palette.soft, modifier = Modifier.align(Alignment.Center).padding(dp(12 * u)), maxLines = 3, align = TextAlign.Center)
                    }
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(dp(2f)).background(palette.line))
                }
            }
        }
    }
}

/** Car parks near a place, appearing as the way to each is confirmed. */
@Composable
private fun ParkRows(model: FindItViewModel) {
    val list = model.trip.parking ?: return
    val vehicle = model.vehicle ?: return
    PlainRows(
        list.rows.map { f ->
            PlainRow(
                walk(model, f), f.poi.label(Category.PARKING),
                f.poi.maxHeightM?.let { Units.formatLimit(it, model.settings.lengthUnit) } ?: "?".takeIf { PoiRules.needsKnownHeight(vehicle) },
                "Customers".takeIf { f.poi.access == "customers" },
            ) { model.showParkDetails(f) }
        },
        when {
            !list.done -> "Checking which car parks near ${list.near.name} can be reached…"
            list.rows.isEmpty() -> "None found within half a mile of ${list.near.name}"
            else -> null
        },
    )
}

/** The last destinations, four at a time; swiping settles on whole screenfuls. */
@Composable
private fun RecentRows(model: FindItViewModel) {
    // Or, in the same way, what was asked for by voice.
    val found = model.foundPlaces.isNotEmpty()
    val recents = if (found) model.foundPlaces else model.trip.recents
    val here = model.fix?.position
    if (recents.isEmpty()) return PlainRows(emptyList(), "No previous destinations yet")
    val pages = rememberPagerState { (recents.size + 3) / 4 }
    VerticalPager(pages, Modifier.fillMaxSize()) { page ->
        PlainRows(
            recents.drop(page * 4).take(4).map { p ->
                PlainRow(
                    here?.let { Units.formatDistance(Geo.distanceMetres(it, p.at), model.settings.distanceUnit) } ?: "–", p.name, null, p.detail.takeIf { found },
                ) { model.chooseRecent(p) }
            },
            null,
        )
    }
}

private const val SOON_MIN = 30
/** 30 mph. */
private const val SLOW_MPS = 13.4

internal fun hoursLine(poi: Poi, now: LocalDateTime?): String {
    val open = now?.let { OpeningHours.stateAt(poi.openingHours, it) }
    return when {
        poi.openingHours == null -> "Opening hours unknown"
        now != null && OpeningHours.mayDifferToday(poi.openingHours, now) -> "Hours: ${OpeningHours.brief(poi.openingHours.orEmpty())}; may differ today: bank holiday"
        open == OpenState.OPEN -> "Open now: ${OpeningHours.brief(poi.openingHours.orEmpty())}"
        else -> "Hours: ${OpeningHours.brief(poi.openingHours.orEmpty())}"
    }
}

private fun detailLines(model: FindItViewModel, found: Found, category: Category): List<String> {
    val poi = found.poi
    val lines = mutableListOf<String>()
    val fuel = category == Category.FUEL // its name and address are at the top already
    poi.name?.takeIf { it != poi.label(category) && !fuel }?.let { lines.add(it) }
    poi.operator?.takeIf { it != poi.label(category) }?.let { lines.add("Operator: $it") }
    poi.address?.takeIf { !fuel }?.let { lines.add(it) }
    lines.add(hoursLine(poi, model.trustedNow()))
    poi.phone?.let { lines.add("Phone: $it") }
    if (category == Category.PARKING) {
        if (poi.roadside) lines.add("Roadside: check the signs for permits and time limits")
        if (!poi.roadside || poi.maxHeightM != null) lines.add(
            poi.maxHeightM?.let { "Height limit ${Units.formatLimit(it, model.settings.lengthUnit)}" }
                ?: "Height limit not known",
        )
        if (poi.heightUnknown) lines.add("Has a barrier or sign of unknown height")
        when {
            poi.roadsideByShape -> lines.add("Type: not marked, but its shape looks like roadside spaces")
            poi.roadside -> Unit
            else -> lines.add("Type: ${poi.parkingType?.replace('_', ' ') ?: "not known"}")
        }
    }
    if (category == Category.FUEL) {
        fun said(value: Boolean?) = when (value) {
            true -> "yes"
            false -> "no"
            null -> "not known"
        }
        lines.add("Petrol: ${said(poi.sellsPetrol)}, diesel: ${said(poi.sellsDiesel)}")
    }
    if (category == Category.CHARGING) {
        lines.add("Sockets: ${poi.sockets ?: "not known"}")
        poi.maxKw?.let { lines.add("Up to ${it.toInt()} kW") }
    }
    poi.hgv?.let { lines.add("HGV: $it") }
    if (poi.access == "customers") lines.add("Customers only")
    if (poi.driveThrough == true) lines.add("Drive-through")
    return lines
}
