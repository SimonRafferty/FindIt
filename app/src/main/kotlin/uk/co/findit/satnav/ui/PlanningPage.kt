package uk.co.findit.satnav.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.PlaceState
import uk.co.findit.satnav.SavedFavourite
import uk.co.findit.satnav.core.Category
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.OpenState
import uk.co.findit.satnav.core.OpeningHours
import uk.co.findit.satnav.core.Place
import uk.co.findit.satnav.core.PoiRules
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.trails.TrailRow

/** Route planning (mock-up Search screen, layout A): each part has a colour of its own. Only shown when stopped. */
@Composable
fun PlanningPage(model: FindItViewModel) {
    val planning = model.planning
    Box(Modifier.fillMaxSize().background(LocalPalette.current.plan.page)) {
        if (planning.draft.searching) SearchPage(model) else Overview(model)
    }
}

@Composable
private fun Line(horizontal: Boolean = true) =
    Box((if (horizontal) Modifier.fillMaxWidth().height(2.dp) else Modifier.fillMaxHeight().width(2.dp)).background(LocalPalette.current.line))

@Composable
private fun Words(text: String, size: TextUnit, weight: FontWeight = FontWeight.Bold, colour: Color = LocalPalette.current.ink, modifier: Modifier = Modifier) =
    Text(text, modifier, colour, fontSize = size, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)

private val ROUND = RoundedCornerShape(14.dp)
private val GAP = 8.dp
/** Of the buttons and headings. */
private val ICON = 26.dp

private enum class Kind { PLAIN, MAIN, UPDATE, FRAMED }

/** One of the buttons at the top: a card with an icon and a word or two. */
@Composable
private fun TopButton(text: String, icon: List<Part>, modifier: Modifier = Modifier, kind: Kind = Kind.PLAIN, enabled: Boolean = true, onTap: () -> Unit) {
    val palette = LocalPalette.current
    val back = when (kind) {
        Kind.MAIN -> palette.plan.go
        Kind.UPDATE -> palette.sign
        else -> palette.ui
    }
    val ink = when {
        kind == Kind.MAIN -> palette.plan.goInk
        kind == Kind.UPDATE -> Color.White
        enabled -> palette.ink
        else -> palette.soft.copy(alpha = 0.55f)
    }
    Row(
        modifier.height(72.dp).clip(ROUND).background(back).then(if (kind == Kind.FRAMED) Modifier.border(3.dp, palette.plan.go, ROUND) else Modifier)
            .press(enabled = enabled, onTap = onTap).widthIn(min = 88.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
    ) {
        IconView(icon, Modifier.size(ICON), ink, back)
        Words(text, if (kind == Kind.MAIN) 23.sp else 21.sp, FontWeight.ExtraBold, ink)
    }
}

/** A part of the page with its own ground, and a heading with an icon. */
@Composable
private fun Section(title: String, icon: List<Part>, ground: Color, head: Color, modifier: Modifier, hint: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.clip(ROUND).background(ground)) {
        Row(
            Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            IconView(icon, Modifier.size(24.dp), head, ground)
            Words(title, 19.sp, FontWeight.ExtraBold, head)
            hint?.let { Text(it, Modifier.weight(1f), LocalPalette.current.plan.soft, fontSize = 15.sp, textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        content()
    }
}

/** Between two rows of a coloured part. */
@Composable
private fun Hair() = Box(Modifier.fillMaxWidth().height(1.dp).background(LocalPalette.current.ink.copy(alpha = 0.14f)))

/** "● You → Ⓐ Taunton → …": the first, how many more, and the last two when there isn't room. */
private fun chain(names: List<String>, room: Int): String {
    fun step(i: Int) = "→ ${CIRCLED[i % CIRCLED.length]} ${names[i]}"
    val all = "● You " + names.indices.joinToString(" ") { step(it) }
    val counted = if (names.size == 1) "1 waypoint" else "${names.size} waypoints"
    if (all.length <= room || names.size <= 3) return if (all.length <= room) all else counted
    val short = "● You ${step(0)} → … ${names.size - 3} more ${step(names.size - 2)} ${step(names.size - 1)}"
    return if (short.length <= room) short else counted
}

private const val CIRCLED = "ⒶⒷⒸⒹⒺⒻⒼⒽⒾⒿⓀⓁⓂⓃⓄⓅⓆⓇⓈⓉⓊⓋⓌⓍⓎⓏ"

@Composable
private fun Overview(model: FindItViewModel) {
    val planning = model.planning
    val draft = planning.draft
    BoxWithConstraints(Modifier.fillMaxSize().padding(GAP)) {
        val wide = maxWidth > maxHeight
        val roomy = maxWidth >= 900.dp
        // On a low screen some favourites must be scrolled to, so that the previous destinations stay in view.
        val favouritesHigh = minOf(maxHeight * 0.36f, 401.dp)
        val changed = planning.changed
        // Letters that fit, beside "Changed".
        val room = ((maxWidth.value - 28) / 10.5f).toInt() - if (changed) 9 else 0
        val close: @Composable () -> Unit = { TopButton("Close", Icon.close) { planning.back() } }
        val delete: @Composable () -> Unit = { if (planning.undoable != null) TopButton("Undo waypoint", Icon.undo) { planning.undoWaypoint() } }
        val update: @Composable (Modifier) -> Unit = { TopButton("Update route", Icon.tick, it, Kind.UPDATE, enabled = !justAppeared()) { planning.updateRoute() } }
        val search: @Composable (Modifier) -> Unit = { modifier ->
            TopButton(if (roomy) "Search: postcode, street, place" else "Search", Icon.find, modifier, if (changed) Kind.FRAMED else Kind.MAIN) { planning.startSearch() }
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(GAP)) {
            if (wide) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GAP)) {
                    close()
                    search(Modifier.weight(1f))
                    delete()
                    if (changed) update(Modifier)
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    close()
                    delete()
                }
                if (changed) update(Modifier.fillMaxWidth())
                search(Modifier.fillMaxWidth())
            }
            SavedNote(planning.saved)
            TripPart(model, room, changed)
            if (wide) {
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(GAP)) {
                    Favourites(model, Modifier.weight(1.15f).fillMaxHeight())
                    Recents(model, Modifier.weight(1f).fillMaxHeight(), narrow = !roomy)
                }
            } else {
                Favourites(model, Modifier.fillMaxWidth().height(favouritesHigh))
                Recents(model, Modifier.fillMaxWidth().weight(1f), narrow = true)
            }
        }
    }
}

/** The trip so far, and what there is to know about its route. Nothing without either. */
@Composable
private fun TripPart(model: FindItViewModel, room: Int, changed: Boolean) {
    val palette = LocalPalette.current
    val draft = model.planning.draft
    val route = model.trip.active
    val goal = draft.destination?.takeIf { route != null }?.let { " → ${it.name}" }.orEmpty()
    val title = when {
        draft.waypoints.isNotEmpty() -> chain(draft.waypoints.map { it.name }, room - goal.length) + goal
        goal.isNotEmpty() -> "● You$goal"
        else -> null
    }
    val stopsShort = route?.stopsShort.orEmpty()
    val listed = listOfNotNull(route?.trafficText()) + route?.listed.orEmpty()
    if (title == null && stopsShort.isEmpty() && listed.isEmpty()) return
    Column(Modifier.fillMaxWidth().clip(ROUND).background(palette.plan.way).padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        title?.let {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Words(it, 19.sp, FontWeight.Bold, modifier = Modifier.weight(1f))
                if (changed) Words("Changed", 17.sp, FontWeight.ExtraBold, palette.plan.wayHead)
            }
        }
        for (text in stopsShort) Text(text, color = palette.plan.wayHead, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        val trip = model.trip
        // Not while the stops are being changed: the button is about the route that is being followed.
        val offer = remember(route, trip.progress?.nextStop, trip.working, changed) { if (changed) null else trip.shortOffer() }
        val chosen = trip.shortStop.takeIf { !changed && trip.working == null }
        if (listed.isNotEmpty() || offer != null || chosen != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            // For whoever looks: never more than a few lines high.
            Column(Modifier.weight(1f).heightIn(max = 84.dp).verticalScroll(rememberScrollState())) {
                if (chosen != null) Text("Stops as close as possible to ${chosen.wanted.name}, before the width limit", color = palette.plan.wayHead, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                if (listed.isNotEmpty()) Text("On this route:", color = palette.plan.wayHead, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                for (text in listed) Text(text, color = palette.ink, fontSize = 16.sp)
            }
            // The vehicle may use a street that is too narrow for it, to get to a stop on it. The driver may rather not.
            when {
                offer != null -> TopButton(if (offer.stop === route?.stops?.last()) "As close as possible" else "Close to ${offer.stop.wanted.name.take(14)}", Icon.target) { model.planning.finish(); trip.stopShort() }
                chosen != null -> TopButton("All the way", Icon.target) { model.planning.finish(); trip.goAllTheWay() }
            }
        }
    }
}

@Composable
private fun Favourites(model: FindItViewModel, modifier: Modifier) {
    val planning = model.planning
    val palette = LocalPalette.current
    Section("Favourites", Icon.star, palette.plan.fav, palette.plan.favHead, modifier) {
        // The rows share the height; on a low screen (a phone on its side) they scroll instead.
        BoxWithConstraints(Modifier.weight(1f)) {
            val row = maxOf(maxHeight / planning.favourites.size, 72.dp)
            Column(Modifier.verticalScroll(rememberScrollState())) {
                planning.favourites.forEachIndexed { slot, f ->
                    Column(Modifier.fillMaxWidth().height(row).background(favouriteColour(planning.saved, slot))) {
                        Hair()
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            Column(
                                Modifier.weight(1f).fillMaxHeight()
                                    .pressOrHold(onHold = { planning.askDeleteFavourite(slot) }) { planning.tapFavourite(slot) }
                                    .padding(horizontal = 14.dp),
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Words(f.name, 21.sp, FontWeight.ExtraBold, if (f.place == null) palette.plan.soft else palette.ink)
                                Words(f.place?.name ?: "Empty: tap to set", 16.sp, FontWeight.Normal, palette.plan.soft)
                            }
                            Row(
                                Modifier.fillMaxHeight().width(84.dp).press { planning.askRename(slot) }.semantics { contentDescription = "Rename ${f.name}" },
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                            ) {
                                IconView(Icon.pen, Modifier.size(24.dp), palette.plan.soft, palette.plan.fav)
                                Words("Name", 15.sp, FontWeight.Bold, palette.plan.soft)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The favourite that has just been saved stands out for a moment. */
@Composable
private fun favouriteColour(saved: SavedFavourite?, slot: Int): Color =
    if (saved?.slot == slot) (if (saved.failed) LocalPalette.current.warn else LocalPalette.current.on.copy(alpha = 0.35f)) else Color.Transparent

/** "Saved to Home": goes by itself. */
@Composable
private fun SavedNote(saved: SavedFavourite?) {
    val palette = LocalPalette.current
    saved?.let {
        Text(
            it.text, Modifier.fillMaxWidth().background(if (it.failed) palette.warn else palette.on).padding(horizontal = 14.dp, vertical = 10.dp),
            if (it.failed) palette.ink else palette.onInk, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold,
        )
    }
}

/** From Settings: to see, set, change, rename and clear the favourites. Closing it goes back there. */
@Composable
fun FavouritesPage(model: FindItViewModel) {
    val planning = model.planning
    if (planning.seeking) {
        Box(Modifier.fillMaxSize().background(LocalPalette.current.plan.page)) { SearchPage(model) }
        return
    }
    Page("Favourites", back = HeaderAction("Back") { model.back() }) {
        SavedNote(planning.saved)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            planning.favourites.forEachIndexed { slot, f ->
                Column(Modifier.fillMaxWidth().background(favouriteColour(planning.saved, slot)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Heading(f.name)
                    Note(f.place?.let { listOfNotNull(it.name, it.detail).joinToString(", ") } ?: "Empty")
                    Choices {
                        BigButton(if (f.place == null) "Set" else "Change") { planning.seekFavourite(slot) }
                        BigButton("Rename") { planning.askRename(slot) }
                        if (f.place != null) BigButton("Clear") { planning.askDeleteFavourite(slot) }
                    }
                }
                Line()
            }
        }
    }
}

private fun distance(model: FindItViewModel, here: LatLon?, place: LatLon): String =
    here?.let { Units.formatDistance(Geo.distanceMetres(it, place), model.settings.distanceUnit) }.orEmpty()

/** A place in a list, with how far it is. */
@Composable
private fun PlaceRow(
    name: String, detail: String?, far: String, modifier: Modifier, warning: String? = null, open: Boolean = false,
    /** Under the distance: what kind it is, and its price, height limit or power. */
    more: (@Composable () -> Unit)? = null,
) {
    val palette = LocalPalette.current
    Hair()
    Row(
        modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 14.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Words(name, 21.sp, FontWeight.ExtraBold)
            detail?.takeIf { it.isNotEmpty() }?.let { Words(it, 16.sp, FontWeight.Normal, palette.plan.soft) }
            warning?.let { Words(it, 16.sp, FontWeight.Bold, palette.danger) }
        }
        Column(horizontalAlignment = Alignment.End) {
            if (far.isNotEmpty()) Words(far, 19.sp, colour = if (open) palette.open else palette.ink)
            more?.invoke()
        }
    }
}

@Composable
private fun Recents(model: FindItViewModel, modifier: Modifier, narrow: Boolean) {
    val palette = LocalPalette.current
    val here = model.fix?.position
    Section(if (narrow) "Previous" else "Previous destinations", Icon.recent, palette.plan.old, palette.plan.oldHead, modifier, hint = "hold to delete") {
        if (model.trip.recents.isEmpty()) Box(Modifier.padding(14.dp)) { Words("None yet", 20.sp, FontWeight.Normal, palette.plan.soft) }
        LazyColumn {
            itemsIndexed(model.trip.recents) { _, place ->
                Column {
                    PlaceRow(
                        place.name, place.detail, distance(model, here, place.at),
                        Modifier.pressOrHold(onHold = { model.planning.askDeleteRecent(place) }) { model.planning.choose(place) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchPage(model: FindItViewModel) {
    val planning = model.planning
    val palette = LocalPalette.current
    val draft = planning.draft
    val field: @Composable (Modifier) -> Unit = { modifier ->
        Row(
            modifier.height(72.dp).clip(ROUND).background(palette.ui).border(3.dp, palette.plan.go, ROUND)
                .press { planning.keysShown = true }.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            IconView(Icon.find, Modifier.size(ICON))
            // The end of a long text is what is being typed.
            Text(
                draft.typed.ifEmpty { planning.seekName?.let { "Where is $it?" } ?: "Postcode, place, \"Bath parking\"" } + if (draft.typed.isEmpty()) "" else "|",
                color = if (draft.typed.isEmpty()) palette.soft else palette.ink, fontSize = 23.sp,
                fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = if (draft.typed.isEmpty()) TextOverflow.Ellipsis else TextOverflow.StartEllipsis,
            )
        }
    }
    val back: @Composable () -> Unit = { TopButton("Back", Icon.back) { planning.back() } }
    val keys: @Composable () -> Unit = { TopButton(if (planning.keysShown) "Hide keys" else "Keys", Icon.keys) { planning.keysShown = !planning.keysShown } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > maxHeight
        // A phone on its side: under the keys there is no room for results, so they go beside them.
        val beside = wide && maxHeight < 480.dp && planning.keysShown
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).padding(GAP), verticalArrangement = Arrangement.spacedBy(GAP)) {
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
                        back()
                        field(Modifier.weight(1f))
                        keys()
                    }
                } else {
                    // A phone held upright has no room for it beside the buttons.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        back()
                        keys()
                    }
                    field(Modifier.fillMaxWidth())
                }
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(GAP)) {
                    Results(model, if (beside) Modifier.width(266.dp).fillMaxHeight() else Modifier.fillMaxSize())
                    if (beside) Keyboard(draft.typed, fill = true) { planning.type(it) }
                }
            }
            if (planning.keysShown && !beside) Keyboard(draft.typed) { planning.type(it) }
        }
    }
}

@Composable
private fun Results(model: FindItViewModel, modifier: Modifier) {
    val planning = model.planning
    val palette = LocalPalette.current
    val draft = planning.draft
    val here = model.fix?.position
    Section("Results", Icon.find, palette.plan.old, palette.plan.oldHead, modifier) {
        val list = rememberLazyListState(draft.firstRow)
        LaunchedEffect(list) { snapshotFlow { list.isScrollInProgress }.collect { if (!it) planning.scrolledTo(list.firstVisibleItemIndex) } }
        LaunchedEffect(planning.results) { if (draft.firstRow == 0) list.scrollToItem(0) }
        val note = planning.searchNote ?: "Searching…".takeIf { planning.searching && planning.results.isEmpty() }
        note?.let { Text(it, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), palette.plan.soft, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list) {
            itemsIndexed(planning.results) { _, r ->
                val state = r.id?.let { planning.known[it] }
                val now = model.trustedNow()
                val near = r.near?.let { "${Units.formatDistance(it.metres, model.settings.distanceUnit)} from ${it.place}" }
                Column {
                    PlaceRow(
                        r.title, listOfNotNull(r.type, near, r.context.takeIf { it != r.near?.place }).joinToString(" · "), distance(model, here, r.at), Modifier.press { planning.choose(r) },
                        r.note?.replaceFirstChar { c -> c.uppercase() } ?: state?.let { warningOf(model, it) },
                        open = state != null && !state.shut && now != null && OpeningHours.stateAt(state.row.found.poi.openingHours, now) == OpenState.OPEN,
                        more = state?.let { { Known(model, it) } } ?: planning.lanes[r]?.let { { LaneFigures(model, it) } },
                    )
                }
            }
        }
    }
}

/** As in the list of lanes on the main screen: how long, and its marks. */
@Composable
private fun LaneFigures(model: FindItViewModel, lane: TrailRow) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Words("${Units.formatDistance(lane.lengthM, model.settings.distanceUnit)} long" + (if (lane.caution) " ⚠" else "") + (if (lane.mark.isNotEmpty()) " ${lane.mark}" else ""), 16.sp)
        IconView(Icon.trails, Modifier.size(26.dp))
    }
}

/** As in the list on the main screen: a picture of the kind, and the figure that matters. */
@Composable
private fun Known(model: FindItViewModel, state: PlaceState) {
    val palette = LocalPalette.current
    val poi = state.row.found.poi
    val figure = when (state.row.kind) {
        Category.FUEL -> state.price?.pence
        Category.PARKING -> poi.maxHeightM?.let { Units.formatLimit(it, model.settings.lengthUnit) }
            ?: "?".takeIf { !poi.roadside && model.vehicle?.let(PoiRules::needsKnownHeight) == true }
        Category.CHARGING -> poi.maxKw?.let { "${it.toInt()} kW" }
        else -> null
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        figure?.let { Words(it, 19.sp, FontWeight.ExtraBold, if (state.price?.old == true) palette.soft else palette.ink) }
        IconView(iconFor(state.row.kind, poi), Modifier.size(26.dp))
    }
}

/** Why going there may be no use. The main screen's list leaves such places out; someone who searched by name should be told. */
internal fun warningOf(model: FindItViewModel, state: PlaceState): String? {
    val poi = state.row.found.poi
    val now = model.trustedNow()
    val metres = model.fix?.position?.let { Geo.distanceMetres(it, poi.position) }
    return when {
        state.shut -> "Closed, says Fuel Finder"
        now != null && OpeningHours.stateAt(poi.openingHours, now) == OpenState.CLOSED -> "Closed now"
        PoiRules.isRestricted(poi) -> "Not open to everyone"
        model.vehicle?.let { !PoiRules.suits(poi, state.row.kind, it, null) } == true -> when {
            state.row.kind == Category.FUEL -> "Doesn't sell this vehicle's fuel"
            state.row.kind == Category.CHARGING -> "Doesn't suit this vehicle"
            poi.parkingType == "layby" -> "A lay-by"
            poi.maxHeightM != null && !poi.heightUnknown -> "Too low for this vehicle"
            else -> "May be too low for this vehicle"
        }
        now != null && metres != null -> shutting(poi, now, null, metres)
        else -> null
    }
}

private val KEYS = listOf("1234567890", "QWERTYUIOP", "ASDFGHJKL'", "ZXCVBNM,-")

/** What has been typed so far, also between two drawings of the screen. */
private class Typed(var text: String)

/** Our own keyboard: big keys, always the same, and head units often have a poor one. [fill]: four rows that share the height there is. */
@Composable
fun Keyboard(text: String, fill: Boolean = false, onType: (String) -> Unit) {
    // Two keys can be pressed before the screen has been drawn again: the second goes on from the first.
    val now = remember { Typed(text) }
    now.text = text
    fun change(how: (String) -> String) {
        now.text = how(now.text)
        onType(now.text)
    }
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth().background(palette.line)) {
        BoxWithConstraints {
            // Four rows, and one more for space and delete in portrait.
            val portrait = maxWidth < 600.dp && !fill
            val high = if (portrait) 54.dp else if (fill) minOf(56.dp, maxHeight / 4 - 3.dp) else 56.dp
            Column(verticalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.padding(top = 3.dp)) {
                KEYS.forEachIndexed { i, keys ->
                    Row(Modifier.height(high), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (k in keys) Key(k.toString(), Modifier.weight(1f)) { change { typed(it, k) } }
                        if (i == KEYS.lastIndex) {
                            if (!portrait) Key("space", Modifier.weight(2f)) { change { "$it " } }
                            Key("⌫", Modifier.weight(if (portrait) 1.4f else 1.6f), hold = { change { "" } }) { change { it.dropLast(1) } }
                        }
                    }
                }
                if (portrait) Row(Modifier.height(high)) { Key("space", Modifier.weight(1f)) { change { "$it " } } }
            }
        }
    }
}

/** Capitals at the start of a word, small letters after, as names are written. */
private fun typed(text: String, key: Char): String {
    val inWord = text.isNotEmpty() && (text.last().isLetter() || text.last() == '\'')
    // Postcodes stay in capitals: letters that follow a digit.
    val afterDigit = text.takeLastWhile { it.isLetterOrDigit() }.any { it.isDigit() }
    return text + if (inWord && !afterDigit) key.lowercaseChar() else key
}

@Composable
private fun Key(label: String, modifier: Modifier, hold: (() -> Unit)? = null, onTap: () -> Unit) =
    PressKey(label, if (label.length > 1) 20.sp else 25.sp, modifier.fillMaxHeight(), hold, onTap)
