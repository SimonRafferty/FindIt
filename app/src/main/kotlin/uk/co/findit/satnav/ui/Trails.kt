package uk.co.findit.satnav.ui

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import uk.co.findit.satnav.BuildInfo
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.LanePage
import uk.co.findit.satnav.Screen
import uk.co.findit.satnav.TrailsModel
import uk.co.findit.satnav.Words
import uk.co.findit.satnav.core.DistanceUnit
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.trails.ItemState
import uk.co.findit.satnav.trails.MyTrail
import uk.co.findit.satnav.trails.OffRoadView
import uk.co.findit.satnav.trails.ReceivedKind
import uk.co.findit.satnav.trails.ShareChoice
import uk.co.findit.satnav.trails.TourItem
import uk.co.findit.satnav.trails.TrailRecorder
import uk.co.findit.satnav.trails.TrailRef

/** The nearest four lanes, like the other rows of the panel: how far, how long, and what it is called. */
@Composable
fun TrailRows(model: FindItViewModel) {
    val palette = LocalPalette.current
    val density = LocalDensity.current
    val trails = model.trails
    val here = model.fix?.position
    val s = model.settings
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val rowPx = constraints.maxHeight / 4f
        val u = rowScale(rowPx, constraints.maxWidth.toFloat())
        fun dp(px: Float) = with(density) { px.toDp() }
        val none = when {
            here == null -> "Waiting for GPS"
            !s.ownTrails && !s.foundTrails -> "My trails and Found are both off"
            trails.rows.isEmpty() && !trails.searched -> "Searching…"
            trails.rows.isEmpty() && !trails.hasLanes && trails.mine.isEmpty() -> "No lanes on this device yet. Import them in Settings"
            trails.rows.isEmpty() -> if (model.onRoute) "None near the route" else if (model.aheadFilter && model.facing != null) "None ahead" else "None found"
            else -> null
        }
        if (none != null || here == null) {
            SizedText(none.orEmpty(), 36 * u, modifier = Modifier.align(Alignment.Center).padding(16.dp), maxLines = 5, align = TextAlign.Center)
            return@BoxWithConstraints
        }
        Column {
            for (i in 0 until 4) {
                val row = trails.rows.getOrNull(i)
                Column(Modifier.fillMaxWidth().height(dp(rowPx))) {
                    Box(Modifier.fillMaxWidth().weight(1f).then(if (row != null) Modifier.press { model.openLane(row) } else Modifier)) {
                        if (row != null) Row(Modifier.fillMaxSize().padding(end = dp(16 * u)), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(dp(92 * u)), contentAlignment = Alignment.Center) {
                                ArrowTo(model, Geo.bearingDegrees(here, row.at), Modifier.size(dp(72 * u)))
                            }
                            Column(Modifier.weight(1f)) {
                                SizedText(Units.formatDistance(Geo.distanceMetres(here, row.at), s.distanceUnit), 42 * u, weight = FontWeight.Black)
                                SizedText(row.name, 30 * u)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                SizedText(Units.formatDistance(row.lengthM, s.distanceUnit), 30 * u, weight = FontWeight.ExtraBold)
                                Row {
                                    if (row.closed) SizedText("Closed", 24 * u, palette.danger, FontWeight.Black)
                                    if (row.caution) SizedText("⚠ ", 26 * u, palette.ink, FontWeight.Black)
                                    if (row.mark.isNotEmpty()) SizedText(row.mark, 30 * u, palette.ink, FontWeight.Black)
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

/** Everything about one lane. The map beside it shows the whole of it. Stays until it is closed. */
@Composable
fun LaneDetails(model: FindItViewModel, page: LanePage) {
    val palette = LocalPalette.current
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val u = minOf(constraints.maxHeight / 496f, constraints.maxWidth / 410f).coerceAtLeast(constraints.maxWidth / 560f)
        fun dp(px: Float) = with(density) { px.toDp() }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(dp(16 * u)), verticalArrangement = Arrangement.spacedBy(dp(7 * u))) {
            page.warning?.let {
                Box(Modifier.fillMaxWidth().background(palette.warn).border(3.dp, palette.danger).padding(dp(10 * u))) { SizedText(it, 23 * u, weight = FontWeight.ExtraBold, maxLines = 8) }
            }
            SizedText(page.title, 36 * u, weight = FontWeight.Black, maxLines = 3)
            for (t in page.barred) SizedText(t, 25 * u, palette.danger, FontWeight.ExtraBold, maxLines = 8)
            for (t in page.warnings) SizedText(t, 23 * u, weight = FontWeight.ExtraBold, maxLines = 8)
            for (t in page.facts) SizedText(t, 22 * u, palette.soft, maxLines = 8)
            if (model.canChange) BigButton("Add to tour") { model.trails.addToTour(page.lane) }
        }
    }
}

private val SteerPath = "M50 4 L88 52 L63 45 V96 H37 V45 L12 52 Z"

/** In place of the turn box: which way to steer for the line, what is left, and how far off it the vehicle is. */
@Composable
fun OffRoadBox(view: OffRoadView, position: String?, unit: DistanceUnit, u: Float, upright: Boolean, modifier: Modifier) {
    val density = LocalDensity.current
    fun dp(px: Float) = with(density) { px.toDp() }
    val path = remember { androidx.compose.ui.graphics.vector.PathParser().parsePathString(SteerPath).toPath() }
    // The short way round, also from one side of straight back to the other.
    var target by remember { mutableStateOf(0f) }
    view.steerDeg?.let { target += Geo.relativeDegrees(it, target.toDouble()).toFloat() }
    val shown by animateFloatAsState(target, label = "steer")
    val arrow = @Composable { size: Float ->
        Canvas(Modifier.size(dp(size)).rotate(shown).alpha(if (view.steerDeg == null) 0.15f else if (view.dim) 0.6f else 1f).semantics { contentDescription = "Steer" }) {
            scale(this.size.minDimension / 100f, Offset.Zero) { drawPath(path, Color.White) }
        }
    }
    val words = @Composable {
        SizedText("${Units.formatDistance(view.leftM, unit)} left", 34 * u, Color.White, FontWeight.Black)
        view.offLineM?.let { SizedText("Off line ${Units.formatDistance(it, unit)}", 25 * u, Color(0xFFFFD21F), FontWeight.Black) }
        if (view.approximate) SizedText("Approximate line", 20 * u, Color.White)
        if (view.turnedBack) SizedText("Back to the start", 20 * u, Color.White)
        position?.let { SizedText(it, 20 * u, Color.White) }
    }
    val back = LocalPalette.current.sign
    if (upright) Row(modifier.fillMaxWidth().background(back).padding(dp(10 * u)), Arrangement.spacedBy(dp(20 * u)), Alignment.CenterVertically) {
        arrow(120 * u)
        Column { words() }
    } else Column(modifier.width(dp(196 * u)).clip(RoundedCornerShape(bottomStart = dp(16 * u))).background(back).padding(dp(10 * u)), horizontalAlignment = Alignment.CenterHorizontally) {
        arrow(150 * u)
        words()
    }
}

/** What can be pressed of the record button. Its face is smaller: [recordFace]. */
fun recordHigh(u: Float, pxPerMm: Float) = maxOf(recordFace(u, pxPerMm), 10 * pxPerMm)
private fun recordFace(u: Float, pxPerMm: Float) = maxOf(42 * u, 7.5f * pxPerMm)

/** A red dot; while recording, a black square in a red ring, with the distance beside it. One tap each way. */
@Composable
fun RecordButton(model: FindItViewModel, u: Float, pxPerMm: Float, modifier: Modifier) {
    val density = LocalDensity.current
    fun dp(px: Float) = with(density) { px.toDp() }
    val palette = LocalPalette.current
    val trails = model.trails
    val on = trails.recording != TrailRecorder.State.OFF
    val red = Color(0xFFD3121B)
    Row(modifier, Arrangement.spacedBy(dp(10 * u)), Alignment.CenterVertically) {
        Canvas(
            Modifier.size(dp(recordHigh(u, pxPerMm))).clip(CircleShape).press { if (on) trails.stopRecording() else model.record() }
                .semantics { contentDescription = if (on) "Stop recording" else "Record a trail" },
        ) {
            val r = recordFace(u, pxPerMm) / 2
            drawCircle(Color.White, r)
            if (on) {
                drawCircle(red, r * 0.9f, style = Stroke(r * 0.18f))
                drawRect(Color.Black, center - Offset(r * 0.38f, r * 0.38f), androidx.compose.ui.geometry.Size(r * 0.76f, r * 0.76f))
            } else {
                drawCircle(Color(0xFF0D1216), r * 0.97f, style = Stroke(r * 0.05f))
                drawCircle(red, r * 0.55f)
            }
        }
        val saved = trails.justSaved
        if (on) Box(Modifier.clip(RoundedCornerShape(8.dp)).background(palette.ui).padding(dp(8 * u))) { SizedText(Units.formatDistance(trails.recordedM, model.settings.distanceUnit), 28 * u, weight = FontWeight.Black) }
        else if (saved != null) Column(Modifier.clip(RoundedCornerShape(10.dp)).background(palette.ui).padding(dp(10 * u))) {
            SizedText("Saved: $saved", 24 * u, maxLines = 2)
            Box(Modifier.heightIn(min = dp(12 * pxPerMm)).press { trails.keepRecording() }, contentAlignment = Alignment.Center) { SizedText("Keep recording", 30 * u, palette.route, FontWeight.Black) }
        }
    }
}

/** On the map beside a lane's page. (Pinching zooms.) */
@Composable
fun WholeLaneButton(camera: MapCamera, u: Float, pxPerMm: Float, modifier: Modifier) {
    val palette = LocalPalette.current
    val high = with(LocalDensity.current) { maxOf(76 * u, 15 * pxPerMm).toDp() }
    Box(
        modifier.size(high * 2.2f, high).clip(RoundedCornerShape(10.dp)).background(palette.ui).border(2.dp, palette.line, RoundedCornerShape(10.dp)).press { camera.recentre() },
        contentAlignment = Alignment.Center,
    ) { SizedText("Whole lane", 26 * u, weight = FontWeight.Black) }
}

// ---- My trails and tours, when stopped ----

/** The shape of a trail, small. */
@Composable
private fun Shape(trail: MyTrail, modifier: Modifier) {
    val ink = LocalPalette.current.ink
    // A few dozen points say enough at this size.
    val lines = remember(trail) { trail.lines().map { l -> l.filterIndexed { i, _ -> i % (l.size / 60 + 1) == 0 || i == l.lastIndex } } }
    Canvas(modifier) {
        val all = lines.flatten()
        if (all.size < 2) return@Canvas
        val south = all.minOf { it.lat }
        val west = all.minOf { it.lon }
        val k = cos(Math.toRadians(south))
        val span = maxOf(all.maxOf { it.lat } - south, (all.maxOf { it.lon } - west) * k, 1e-6)
        val room = size.minDimension * 0.86f
        fun at(p: LatLon) = Offset(((p.lon - west) * k / span * room).toFloat() + size.width * 0.07f, size.height * 0.93f - ((p.lat - south) / span * room).toFloat())
        for (l in lines) {
            val path = Path()
            l.forEachIndexed { i, p -> at(p).let { if (i == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) } }
            drawPath(path, ink, style = Stroke(size.minDimension / 16, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
private fun Line() = Box(Modifier.fillMaxWidth().height(2.dp).background(LocalPalette.current.line))

/** A name being typed over the whole page. */
@Composable
private fun Naming(name: String, done: (String?) -> Unit) {
    var text by remember { mutableStateOf(name) }
    Column(Modifier.fillMaxSize().background(LocalPalette.current.ui)) {
        Header("Name: $text|", HeaderAction("Cancel") { done(null) }, listOf(HeaderAction("Save", HeaderStyle.GO) { done(text) }))
        Box(Modifier.weight(1f))
        Keyboard(text) { text = it }
    }
}

@Composable
fun MyTrailsPage(model: FindItViewModel) {
    val trails = model.trails
    val palette = LocalPalette.current
    val unit = model.settings.distanceUnit
    var open by remember { mutableStateOf<String?>(null) }
    var sure by remember { mutableStateOf<String?>(null) }
    var naming by remember { mutableStateOf<MyTrail?>(null) }
    trails.toSend?.let { return SendPage(model, it) }
    naming?.let { t ->
        return Naming(t.name) { new ->
            if (new != null) trails.rename(t.id, new)
            naming = null
        }
    }
    Page("My trails", HeaderAction("Back") { model.back() }, listOf(HeaderAction("Import") { model.openReceived(setOf(ReceivedKind.LANES)) })) {
        Column {
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                trails.imported?.let { (text, result) ->
                    item {
                        Column(Modifier.fillMaxWidth().background(palette.warn).padding(12.dp), Arrangement.spacedBy(8.dp)) {
                            Heading(text)
                            Choices {
                                BigButton("OK") { trails.imported = null }
                                if (result != null && result.trails.size + result.tours.size > 0) BigButton("Undo") { trails.undoImport() }
                            }
                            if (result != null) DeleteTaken(model, ReceivedKind.LANES)
                        }
                    }
                }
                items(trails.tours, key = { "tour-" + it.id }) { t ->
                    Row(
                        Modifier.fillMaxWidth().press { trails.show(t); model.open(Screen.TOUR) }.heightIn(min = 72.dp).padding(horizontal = 14.dp),
                        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
                    ) {
                        IconView(Icon.trails, Modifier.size(44.dp))
                        Column(Modifier.weight(1f)) {
                            Heading(t.name)
                            Note("Tour, ${t.items.count { it is TourItem.Lane }} lanes" + if (trails.tourProgress?.tourId == t.id && trails.tourProgress?.current != null) ", begun" else "")
                        }
                        Heading("Open ›")
                    }
                    Line()
                }
                if (trails.mine.isEmpty()) item {
                    Column(Modifier.padding(16.dp)) { Note("None yet. Press the red dot on the map to record one, press Import for a GPX or MaPi file, or tap such a file in WhatsApp.") }
                }
                items(trails.mine, key = { it.id }) { t ->
                    val ticked = t.id in trails.ticked
                    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.weight(1f).press { trails.ticked = if (ticked) trails.ticked - t.id else trails.ticked + t.id }.padding(horizontal = 14.dp, vertical = 6.dp),
                            Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier.size(38.dp).clip(RoundedCornerShape(8.dp)).background(if (ticked) palette.on else palette.ui).border(3.dp, if (ticked) palette.on else palette.soft, RoundedCornerShape(8.dp)),
                                contentAlignment = Alignment.Center,
                            ) { if (ticked) androidx.compose.material3.Text("✓", color = palette.onInk, fontWeight = FontWeight.Black) }
                            Shape(t, Modifier.size(56.dp))
                            Column(Modifier.weight(1f)) {
                                Heading(t.name + if (t.hidden) " (hidden)" else "")
                                Note("${Units.formatDistance(t.lengthM, unit)} · ${trails.day(t.createdMillis)}")
                            }
                        }
                        BigButton(if (open == t.id) "Close" else "Edit") {
                            open = if (open == t.id) null else t.id
                            sure = null
                        }
                    }
                    if (open == t.id) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp), Arrangement.spacedBy(8.dp)) {
                        Choices {
                            BigButton("Show it") { model.showLane(TourItem.Lane(TrailRef.Mine(t.id), false, t.name)) }
                            BigButton("Rename") { naming = t }
                            BigButton(if (t.hidden) "Unhide" else "Hide", note = "in the list of lanes and on the map") { trails.change(t.copy(hidden = !t.hidden)) }
                            if (t.matched != null) BigButton(if (t.useMatched) "Use the line as it came" else "Use the line fitted to the map") { trails.change(t.copy(useMatched = !t.useMatched)) }
                            trails.splits[t.id]?.let { BigButton("Split into ${it.size} lanes", note = "leaves the roads between them out") { trails.split(t) } }
                            BigButton(if (sure == t.id) "Press again to delete" else "Delete") {
                                if (sure == t.id) trails.delete(t.id) else sure = t.id
                            }
                        }
                        val used = trails.toursWith(t.id)
                        if (sure == t.id && used > 0) Note("It is in $used of your tours, which will leave it out.")
                    }
                    Line()
                }
            }
            Line()
            Box(Modifier.padding(8.dp)) {
                val some = trails.ticked.isNotEmpty()
                Choices {
                    BigButton(if (some) "Untick all" else "Tick all", enabled = trails.mine.isNotEmpty()) { trails.ticked = if (some) emptySet() else trails.mine.map { it.id }.toSet() }
                    BigButton("Make a tour", enabled = some) {
                        trails.newTour()
                        model.open(Screen.TOUR)
                    }
                    BigButton("Share", enabled = some, note = "to a nearby FindIt") { trails.askToSend(TrailsModel.SendAs.FINDIT) }
                    BigButton("Export MaPi", enabled = some) { trails.askToSend(TrailsModel.SendAs.MAPI) }
                    BigButton("Export GPX", enabled = some) { trails.askToSend(TrailsModel.SendAs.GPX) }
                }
            }
        }
    }
}

/** Before anything is sent: what goes along. Whatever could say where somebody lives stays out unless it is chosen. */
@Composable
private fun SendPage(model: FindItViewModel, s: TrailsModel.ToSend) {
    val trails = model.trails
    var choice by remember { mutableStateOf(ShareChoice()) }
    @Composable fun Ask(title: String, note: String, on: Boolean, set: (Boolean) -> Unit) = Column(Modifier.padding(12.dp), Arrangement.spacedBy(8.dp)) {
        Heading(title)
        Note(note)
        PickOne(listOf(false to "Leave out", true to "Send"), on, set)
    }
    Page("What goes along", HeaderAction("Cancel") { trails.answerToSend(null) }, listOf(HeaderAction("Go on", HeaderStyle.GO) { trails.answerToSend(choice) })) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(12.dp), Arrangement.spacedBy(8.dp)) {
                Heading(s.tour?.let { "The tour \"${it.name}\" and its lanes" } ?: if (s.trails.size == 1) s.trails[0].name else "${s.trails.size} trails")
                Note("Whoever gets the file sees the lines, the names and the notes. Your vehicle's details are never in it. It can't be taken back.")
            }
            Line()
            if (s.recorded.isNotEmpty()) {
                Ask("The first and last 200 m of your recordings", "They can show where you live, or where you left the vehicle. (${s.recorded.joinToString(", ") { it.name }})", choice.ends) { choice = choice.copy(ends = it) }
                Line()
                Ask("The names of your recordings", "FindIt names a recording after the road and place where it began. Left out, they are called \"Recorded trail 1\" and so on.", choice.names) { choice = choice.copy(names = it) }
                Line()
            }
            if (s.timed || s.recorded.isNotEmpty()) {
                Ask("Dates and times", "When you were there, point by point.", choice.times) { choice = choice.copy(times = it) }
                Line()
            }
            if (s.stops.isNotEmpty()) {
                Ask("The tour's stops: ${s.stops.joinToString(", ")}", "They come from your favourites and previous destinations.", choice.stops) { choice = choice.copy(stops = it) }
                Line()
            }
        }
    }
}

@Composable
fun TourPageView(model: FindItViewModel) {
    val trails = model.trails
    val palette = LocalPalette.current
    val page = trails.tour ?: return Page("Tour", HeaderAction("Back") { model.back() }) { Column(Modifier.padding(16.dp)) { Note("One moment…") } }
    val tour = page.tour
    val unit = model.settings.distanceUnit
    var naming by remember { mutableStateOf(false) }
    var stops by remember { mutableStateOf(false) }
    var sure by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<Int?>(null) }
    trails.toSend?.let { return SendPage(model, it) }
    if (naming) return Naming(tour.name) { new ->
        if (new != null) trails.renameTour(new)
        naming = false
    }
    if (stops) return Page("Add which stop?", HeaderAction("Back") { stops = false }) {
        LazyColumn {
            val places = model.planning.favourites.mapNotNull { f -> f.place?.let { f.name to it } } + model.trip.recents.map { it.name to it }
            if (places.isEmpty()) item { Column(Modifier.padding(16.dp)) { Note("Stops come from your favourites and previous destinations, and there are none yet.") } }
            items(places) { (name, place) ->
                Column(
                    Modifier.fillMaxWidth().press {
                        trails.edit { it + TourItem.Stop(name, place.at, place.detail) }
                        stops = false
                    }.heightIn(min = 64.dp).padding(14.dp),
                ) {
                    Heading(name)
                    place.detail?.let { Note(it) }
                }
                Line()
            }
        }
    }
    val begun = page.progress?.states?.let { s -> s.any { it != ItemState.TO_DO } && s.any { it == ItemState.TO_DO } } == true
    Page(
        tour.name, HeaderAction("Back") { model.back() },
        listOf(HeaderAction(if (begun) "Resume tour" else "Start tour", HeaderStyle.GO) { model.driveTour(tour, if (begun) TrailsModel.From.WHERE_LEFT else TrailsModel.From.FIRST) }),
    ) {
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Column(Modifier.padding(12.dp), Arrangement.spacedBy(8.dp)) {
                    Heading(page.summary)
                    trails.busy?.let { Note(it) }
                    Choices {
                        BigButton("Start at nearest") { model.driveTour(tour, TrailsModel.From.NEAREST) }
                        if (begun) BigButton("Start again") { model.driveTour(tour, TrailsModel.From.FIRST) }
                        BigButton("Add stop") { stops = true }
                        BigButton("Suggest order", enabled = trails.busy == null && tour.items.size > 1) { trails.suggestOrder() }
                        BigButton("Rename") { naming = true }
                        BigButton("Share", note = "with FindIt") { trails.askToSend(TrailsModel.SendAs.FINDIT, tour) }
                        BigButton("Export MaPi") { trails.askToSend(TrailsModel.SendAs.MAPI, tour) }
                        BigButton(if (sure) "Press again to delete" else "Delete tour") {
                            if (sure) {
                                trails.deleteTour(tour.id)
                                model.open(Screen.TRAILS)
                            } else sure = true
                        }
                    }
                }
                Line()
            }
            itemsIndexed(tour.items) { i, item ->
                val state = page.progress?.states?.getOrNull(i) ?: ItemState.TO_DO
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Heading("${i + 1}. ${item.name}" + if (item is TourItem.Lane && item.reverse) " (from the other end)" else "")
                            Note(
                                listOfNotNull(
                                    if (item is TourItem.Stop) "Stop" else page.lengths[i]?.let { Units.formatDistance(it, unit) },
                                    when (state) {
                                        ItemState.DRIVEN -> "driven"
                                        ItemState.SKIPPED -> "skipped"
                                        ItemState.LEFT -> "left partway"
                                        ItemState.BLOCKED -> "blocked"
                                        ItemState.TO_DO -> null
                                    },
                                ).joinToString(" · "),
                            )
                        }
                        BigButton(if (open == i) "Close" else "Edit") { open = if (open == i) null else i }
                    }
                    page.checks[i]?.problems?.forEach { androidx.compose.material3.Text(it, color = palette.danger, fontWeight = FontWeight.Bold) }
                    if (i in page.gaps) androidx.compose.material3.Text("There is no way here by road from the place before it", color = palette.danger, fontWeight = FontWeight.Bold)
                    if (open == i) Choices {
                        BigButton("Up", enabled = i > 0) { trails.edit { it.moved(i, i - 1) }; open = i - 1 }
                        BigButton("Down", enabled = i < tour.items.lastIndex) { trails.edit { it.moved(i, i + 1) }; open = i + 1 }
                        if (item is TourItem.Lane) BigButton("Swap ends") { trails.edit { l -> l.mapIndexed { k, x -> if (k == i) item.copy(reverse = !item.reverse) else x } } }
                        BigButton("Start here") { model.driveTour(tour, TrailsModel.From.FIRST, i) }
                        if (state != ItemState.TO_DO && begun) BigButton("Drive it after all") { trails.again(tour, i) }
                        if (item is TourItem.Lane) BigButton("Show it") { model.showLane(item) }
                        if (item is TourItem.Lane && state != ItemState.BLOCKED) BigButton("Blocked today") { trails.blocked(tour, i) }
                        BigButton("Take out") { trails.edit { l -> l.filterIndexed { k, _ -> k != i } }; open = null }
                    }
                }
                Line()
            }
        }
    }
}

private fun <T> List<T>.moved(from: Int, to: Int): List<T> = toMutableList().apply { add(to, removeAt(from)) }

/** Everything that comes from other devices or goes to them: each kind in the same way. */
@Composable
fun ShareRows(model: FindItViewModel) {
    val waiting by produceState(emptyList<String>(), model.importState) { value = model.waitingData() }
    ImportRows(model)
    DownloadRow(model)
    ShareRow("Share with nearby devices", if (model.nearbyGoing) "An import from another device is under way." else "Send or receive maps, lanes, keys and favourites, straight from one FindIt to another.", "Share") { model.openNearby() }
    AppRow(model)
    ShareRow(
        "Files on this device", if (waiting.isNotEmpty()) "New from the computer: ${waiting.joinToString(", ")}" else "From a computer, a USB stick, WhatsApp or another app.",
        "Show", urge = waiting.isNotEmpty(),
    ) { model.openReceived() }
    Line()
    InstalledRows(model)
}

/** The app itself: to send, and, when there is a newer one, to update. That is looked for each time this page is opened, and said nowhere else. */
@Composable
private fun AppRow(model: FindItViewModel) {
    val update = model.appUpdate
    LaunchedEffect(Unit) { update.look(SystemClock.elapsedRealtime()) }
    val new = update.newer
    val done = update.progress
    val note = when {
        new == null -> null
        done != null -> "Downloading FindIt ${new.version}: ${size(done)} of ${size(new.bytes)}"
        update.state != null -> update.state
        update.ready -> "FindIt ${new.version} is here, not installed yet. Your maps and settings stay."
        else -> "FindIt ${new.version} is available, this is ${BuildInfo.VERSION}. ${size(new.bytes)} to download" + if (model.online.metered() == true) ": this connection may charge for it." else ". FindIt closes when it is installed: open it again."
    }
    ShareRow(
        "Share FindIt app", "Use Android Quick Share to share the app" + note?.let { "\n$it" }.orEmpty(), "Send", enabled = TrailsModel.SHARE_APP,
        more = if (new == null) null else ({
            val wide = Modifier.width(150.dp)
            when {
                done != null -> BigButton("Stop", wide) { update.stop() }
                else -> BigButton("Update available", wide, selected = true) { update.update() }
            }
        }),
    ) { model.trails.shareApp() }
}

/** [more]: another button, to the right of the first. */
@Composable
private fun ShareRow(title: String, note: String, button: String, enabled: Boolean = true, urge: Boolean = false, more: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(12.dp)) {
        val words = @Composable { modifier: Modifier ->
            Column(modifier) {
                Heading(title)
                Note(note)
            }
        }
        val buttons = @Composable { modifier: Modifier ->
            Row(modifier, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                BigButton(button, Modifier.width(112.dp), selected = urge, enabled = enabled, onClick = onClick)
                more?.invoke()
            }
        }
        if (maxWidth > 520.dp) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            words(Modifier.weight(1f))
            buttons(Modifier)
        } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            words(Modifier)
            buttons(Modifier)
        }
    }
    Line()
}
