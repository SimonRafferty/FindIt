package uk.co.findit.satnav.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uk.co.findit.satnav.FindItViewModel
import uk.co.findit.satnav.core.BaseType
import uk.co.findit.satnav.core.Connector
import uk.co.findit.satnav.core.DraftField
import uk.co.findit.satnav.core.Fuel
import uk.co.findit.satnav.core.LengthText
import uk.co.findit.satnav.core.LengthUnit
import uk.co.findit.satnav.core.Units
import uk.co.findit.satnav.core.Vehicle
import uk.co.findit.satnav.core.VehicleDraft
import java.time.format.DateTimeFormatter
import java.util.Locale
import uk.co.findit.satnav.core.VehicleRanges
import uk.co.findit.satnav.core.WeightUnit
import uk.co.findit.satnav.core.parseWeightKg

/** The vehicle pages (mock-up 04). Nothing is pre-filled: a guessed height would be worse than none. */
@Composable
fun VehicleForm(model: FindItViewModel) {
    val draft = model.draft
    val existing = model.vehicles.firstOrNull { it.id == draft.id }
    val step = model.formStep
    // The page on which something was missing when Next or Save was pressed, and how often that has been: each time it scrolls there.
    var asked by rememberSaveable(draft.id) { mutableStateOf(0) }
    var tries by remember(draft.id) { mutableStateOf(0) }
    val problems = if (asked == step) draft.problems().filter { it.field.page == step } else emptyList()
    var askHgv by remember { mutableStateOf<Vehicle?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    BackHandler(enabled = step > 1) { model.formStep-- }

    /** Stays on, or goes to, the page with something missing. */
    fun ask(page: Int) {
        asked = page
        model.formStep = page
        tries++
    }

    fun save() {
        val (vehicle, missing) = draft.build()
        missing.firstOrNull()?.let { ask(it.field.page) }
        if (vehicle != null) {
            if (VehicleRanges.suggestsHgv(vehicle.baseType, vehicle.grossWeightKg)) askHgv = vehicle
            else model.saveVehicle(vehicle)
        }
    }

    val back = HeaderAction("Back") { if (step > 1) model.formStep-- else model.back() }
    val next = if (step < 3 && !draft.unpowered) {
        HeaderAction("Next", HeaderStyle.GO) { if (draft.problems().any { it.field.page == step }) ask(step) else model.formStep++ }
    } else {
        HeaderAction("Save", HeaderStyle.GO) { save() }
    }
    val title = when (step) {
        1 -> (if (existing == null) "Your vehicle" else "Edit vehicle") + if (draft.unpowered) "" else " · 1 of 3"
        2 -> "Size and weight · 2 of 3"
        else -> "Fuel and emissions · 3 of 3"
    }
    Page(title, back, listOf(next)) {
        problems.firstOrNull()?.let {
            Text(
                "⚠ ${it.text}", Modifier.fillMaxWidth().background(Missing).padding(horizontal = 14.dp, vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold,
            )
        }
        val wrong = Wrong(problems.map { it.field }, tries)
        when (step) {
            1 -> TypeStep(model, draft, wrong, onDelete = if (existing != null && existing != Vehicle.ORDINARY) ({ confirmDelete = true }) else null)
            2 -> SizeStep(model, draft, wrong)
            else -> FuelStep(model, draft, wrong)
        }
    }

    askHgv?.let { vehicle ->
        AlertDialog(
            onDismissRequest = { askHgv = null },
            title = { Text("Over 3.5 t: is this an HGV?") },
            text = { Text("A goods vehicle over 3.5 t is normally an HGV, and HGV bans then apply to it.") },
            confirmButton = {
                PressText("Yes, HGV") {
                    askHgv = null
                    // Built again, so that a default name says HGV too.
                    draft.copy(baseType = BaseType.HGV).build().first?.let { model.saveVehicle(it) }
                }
            },
            dismissButton = { PressText("No, keep Commercial") { askHgv = null; model.saveVehicle(vehicle) } },
        )
    }
    if (confirmDelete && existing != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${existing.name}?") },
            confirmButton = { PressText("Delete") { confirmDelete = false; model.delete(existing.id) } },
            dismissButton = { PressText("Keep") { confirmDelete = false } },
        )
    }
}

internal val QUIET_OR_DIRECT = listOf(true to "Quiet routes", false to "Direct routes")

private val Missing = Color(0xFFD3121B)

/** What is still missing on this page. [tries]: goes up each time that is pointed out. */
private class Wrong(val fields: List<DraftField>, val tries: Int)

/** A question of the form, in a red frame while its answer is missing. The first of them is scrolled to. */
@Composable
private fun Question(field: DraftField, wrong: Wrong, content: @Composable () -> Unit) {
    val view = remember { BringIntoViewRequester() }
    if (field == wrong.fields.firstOrNull()) LaunchedEffect(wrong.tries) { view.bringIntoView() }
    val frame = if (field in wrong.fields) Modifier.border(3.dp, Missing, RoundedCornerShape(10.dp)).padding(10.dp) else Modifier
    Column(Modifier.bringIntoViewRequester(view).fillMaxWidth().then(frame), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
}

@Composable
private fun StepColumn(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) { content() }
}

@Composable
private fun TypeStep(model: FindItViewModel, draft: VehicleDraft, wrong: Wrong, onDelete: (() -> Unit)?) {
    StepColumn {
        Heading("Name (optional)")
        OutlinedTextField(
            draft.name, { model.draft = draft.copy(name = it) }, Modifier.fillMaxWidth(), singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
        )

        Question(DraftField.TYPE, wrong) {
            Heading("Vehicle type")
            Choices {
                val choice = if (draft.towing) null else draft.baseType
                BigButton("Car", selected = choice == BaseType.CAR) {
                    model.draft = draft.copy(towing = false).typed(BaseType.CAR)
                }
                BigButton("Commercial", selected = choice == BaseType.COMMERCIAL, note = "goods up to 3.5 t") {
                    model.draft = draft.copy(towing = false).typed(BaseType.COMMERCIAL)
                }
                BigButton("HGV", selected = choice == BaseType.HGV, note = "over 3.5 t") {
                    model.draft = draft.copy(towing = false).typed(BaseType.HGV)
                }
                BigButton("Towing a trailer", selected = draft.towing) { model.draft = (if (draft.unpowered) draft.typed(BaseType.CAR) else draft).copy(towing = true) }
                BigButton("Bicycle", selected = choice == BaseType.BICYCLE) { model.draft = draft.typed(BaseType.BICYCLE) }
                BigButton("Walking", selected = choice == BaseType.WALKING) { model.draft = draft.typed(BaseType.WALKING) }
            }
            if (draft.towing) {
                Heading("What is towing it?")
                PickOne(
                    listOf(BaseType.CAR to "Car", BaseType.COMMERCIAL to "Commercial", BaseType.HGV to "HGV"),
                    draft.baseType,
                ) { model.draft = draft.copy(baseType = it) }
            }
        }
        if (draft.unpowered) {
            val cycling = draft.baseType == BaseType.BICYCLE
            if (cycling) {
                Heading("Routes")
                PickOne(QUIET_OR_DIRECT, draft.quiet) { model.draft = draft.copy(quiet = it) }
            }
            Heading("Usual speed (for arrival times)")
            PickOne((if (cycling) 8..20 step 2 else 2..4).map { it.toString() to "$it mph" }, draft.cruiseMph) { model.draft = draft.copy(cruiseMph = it) }
            Note("Closures, limits, charging zones and traffic aren't looked at ${if (cycling) "for a bicycle" else "on foot"}.")
        }
        if (onDelete != null) {
            Box(Modifier.padding(top = 16.dp)) { BigButton("Delete this vehicle", onClick = onDelete) }
        }
    }
}

/** One line of the size page: a length or a weight typed with the keypad. */
private class Entry(
    val field: DraftField,
    val label: String,
    val length: LengthText? = null,
    val weight: String? = null,
    val setLength: (LengthText) -> VehicleDraft = { error("not a length") },
    /** Takes the typed text of anything that isn't a length. */
    val setWeight: (String) -> VehicleDraft = { error("not a weight") },
    /** Set when it is neither a length nor a weight. */
    val unit: String? = null,
)

private fun entries(d: VehicleDraft): List<Entry> = buildList {
    add(Entry(DraftField.HEIGHT, "Height (with roof load)", length = d.height, setLength = { d.copy(height = it) }))
    add(Entry(DraftField.WIDTH, "Width, body without mirrors", length = d.width, setLength = { d.copy(width = it) }))
    add(Entry(DraftField.LENGTH, "Length", length = d.length, setLength = { d.copy(length = it) }))
    add(Entry(DraftField.GROSS, "Gross weight (plated maximum)", weight = d.grossWeight, setWeight = { d.copy(grossWeight = it) }))
    if (d.towing) {
        add(Entry(DraftField.TRAILER_HEIGHT, "Trailer height", length = d.trailerHeight, setLength = { d.copy(trailerHeight = it) }))
        add(Entry(DraftField.TRAILER_WIDTH, "Trailer width", length = d.trailerWidth, setLength = { d.copy(trailerWidth = it) }))
        add(Entry(DraftField.TRAILER_LENGTH, "Trailer length", length = d.trailerLength, setLength = { d.copy(trailerLength = it) }))
        add(Entry(DraftField.TRAIN, "Train weight (vehicle + trailer)", weight = d.trainWeight, setWeight = { d.copy(trainWeight = it) }))
    }
    add(Entry(DraftField.CRUISE, "Cruising speed (for arrival times only)", weight = d.cruiseMph, setWeight = { d.copy(cruiseMph = it) }, unit = "mph"))
}

/**
 * The list of figures with a keypad beside it (below it in portrait). In ft/in the keypad types into
 * whichever of the feet and inches boxes is chosen.
 */
@Composable
private fun SizeStep(model: FindItViewModel, draft: VehicleDraft, wrong: Wrong) {
    var selected by rememberSaveable(draft.id) { mutableStateOf(0) }
    var inches by rememberSaveable(draft.id) { mutableStateOf(false) }
    val list = entries(draft)
    val index = selected.coerceIn(list.indices)
    val scroll = rememberLazyListState()
    LaunchedEffect(wrong.tries) {
        val first = list.indexOfFirst { it.field == wrong.fields.firstOrNull() }
        if (first >= 0) {
            // Ready to be typed.
            selected = first
            inches = false
            scroll.animateScrollToItem(first)
        }
    }
    val entry = list[index]
    val feetMode = draft.lengthUnit == LengthUnit.FEET_INCHES

    // Reads the draft as it is now, not as last drawn, so quick taps on a slow device aren't lost.
    fun type(key: String) {
        val current = model.draft
        val target = entries(current)[index]
        fun edit(text: String) = when (key) {
            "⌫" -> text.dropLast(1)
            "." -> if ('.' in text) text else text.ifEmpty { "0" } + "."
            else -> if (text.length < 7) text + key else text
        }
        val length = target.length
        model.draft = when {
            length == null -> target.setWeight(edit(target.weight.orEmpty()))
            current.lengthUnit == LengthUnit.METRES -> target.setLength(LengthText(metres = edit(length.metres)))
            inches -> target.setLength(length.copy(inches = edit(length.inches)))
            else -> target.setLength(length.copy(feet = edit(length.feet)))
        }
    }

    val rows: @Composable (Modifier) -> Unit = { modifier ->
        LazyColumn(modifier, scroll) {
            items(list.indices.toList()) { i ->
                EntryRow(list[i], draft, i == index, inches, list[i].field in wrong.fields, onSelect = { inBox -> selected = i; inches = inBox })
            }
        }
    }
    val pad: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val half = Modifier.weight(1f)
                BigButton("m", half, !feetMode) { model.draft = draft.withUnits(LengthUnit.METRES, draft.weightUnit) }
                BigButton("ft in", half, feetMode) { model.draft = draft.withUnits(LengthUnit.FEET_INCHES, draft.weightUnit) }
                BigButton("t", half, draft.weightUnit == WeightUnit.TONNES) {
                    model.draft = draft.withUnits(draft.lengthUnit, WeightUnit.TONNES)
                }
                BigButton("kg", half, draft.weightUnit == WeightUnit.KILOGRAMS) {
                    model.draft = draft.withUnits(draft.lengthUnit, WeightUnit.KILOGRAMS)
                }
            }
            for (keys in listOf("789", "456", "123", ".0⌫")) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (key in keys) Key(key.toString(), Modifier.weight(1f).fillMaxHeight()) { type(key.toString()) }
                }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight) {
            Row {
                rows(Modifier.weight(0.6f).fillMaxHeight())
                pad(Modifier.weight(0.4f).fillMaxHeight())
            }
        } else {
            Column {
                rows(Modifier.weight(0.55f).fillMaxWidth())
                pad(Modifier.weight(0.45f).fillMaxWidth())
            }
        }
    }
}

@Composable
private fun Key(label: String, modifier: Modifier, onTap: () -> Unit) =
    PressKey(label, 30.sp, modifier.clip(RoundedCornerShape(8.dp)).border(2.dp, LocalPalette.current.line, RoundedCornerShape(8.dp)), onTap = onTap)

@Composable
private fun EntryRow(entry: Entry, draft: VehicleDraft, selected: Boolean, inches: Boolean, wrong: Boolean, onSelect: (Boolean) -> Unit) {
    val palette = LocalPalette.current
    val ink = if (selected) palette.onInk else palette.ink
    Column(Modifier.background(if (selected) palette.on else palette.ui).press { onSelect(false) }.then(if (wrong) Modifier.border(4.dp, Missing) else Modifier)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(entry.label, Modifier.weight(1f), color = ink, fontSize = 17.sp)
            val length = entry.length
            // Typed figure(s), then echoed in both units so a typo is obvious.
            val echo = if (length != null) {
                length.toMetres(draft.lengthUnit)?.let { Units.echoLength(it) }
            } else if (entry.unit != null) null else {
                parseWeightKg(entry.weight.orEmpty(), draft.weightUnit)?.let { Units.echoWeight(it) }
            }
            if (length != null && draft.lengthUnit == LengthUnit.FEET_INCHES) {
                Column(horizontalAlignment = Alignment.End) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(length.feet, "ft", selected && !inches) { onSelect(false) }
                        Box(length.inches, "in", selected && inches) { onSelect(true) }
                    }
                    if (echo != null) Text(echo, color = ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                Column(horizontalAlignment = Alignment.End) {
                    val typed = if (length != null) length.metres else entry.weight.orEmpty()
                    val unit = entry.unit ?: if (length != null) "m" else if (draft.weightUnit == WeightUnit.TONNES) "t" else "kg"
                    Text(
                        "${typed.ifEmpty { "–" }} $unit", color = ink, fontSize = 22.sp,
                        fontWeight = FontWeight.Black, textAlign = TextAlign.End,
                    )
                    if (echo != null) Text(echo, color = ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(palette.line))
    }
}

/** A feet or inches entry box. */
@Composable
private fun Box(value: String, unit: String, active: Boolean, onTap: () -> Unit) {
    val palette = LocalPalette.current
    Box(
        Modifier.width(84.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).background(palette.ui)
            .border(if (active) 4.dp else 2.dp, if (active) palette.ink else palette.line, RoundedCornerShape(8.dp))
            .press(onTap = onTap),
        contentAlignment = Alignment.Center,
    ) { Text("${value.ifEmpty { "–" }} $unit", color = palette.ink, fontSize = 22.sp, fontWeight = FontWeight.Black) }
}

private val LONG_DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK)

@Composable
private fun FuelStep(model: FindItViewModel, draft: VehicleDraft, wrong: Wrong) {
    StepColumn {
        Question(DraftField.FUEL, wrong) {
            Heading("Fuel")
            Choices {
                BigButton("Petrol", selected = draft.fuel == Fuel.PETROL, note = "E10") { model.draft = draft.copy(fuel = Fuel.PETROL) }
                BigButton("Diesel", selected = draft.fuel == Fuel.DIESEL, note = "B7") { model.draft = draft.copy(fuel = Fuel.DIESEL) }
                BigButton("Electric", selected = draft.fuel == Fuel.ELECTRIC) { model.draft = draft.copy(fuel = Fuel.ELECTRIC) }
            }
        }
        if (draft.fuel == Fuel.ELECTRIC) {
        Question(DraftField.CONNECTORS, wrong) {
                Heading("Connectors")
                Choices {
                    for (c in Connector.entries) {
                        BigButton(c.label, selected = c in draft.connectors) {
                            model.draft = draft.copy(connectors = if (c in draft.connectors) draft.connectors - c else draft.connectors + c)
                        }
                    }
                }
        }
            Heading("Minimum charger power")
            PickOne(
                listOf(0, 7, 22, 50, 100, 150).map { it.toString() to if (it == 0) "Any" else "$it kW" },
                draft.minChargerKw,
            ) { model.draft = draft.copy(minChargerKw = it) }
        }

        Heading("Euro emission standard (for clean air zones)")
        PickOne((1..6).map { it to "Euro $it" } + (0 to "Don't know"), draft.euroStandard ?: 0) {
            model.draft = draft.copy(euroStandard = it.takeIf { n -> n > 0 })
        }

        val unsure = listOf<Pair<Boolean?, String>>(true to "Yes", false to "No", null to "Not known")
        Heading("For clean air zones, from the V5C (logbook)")
        Note(
            "Each can stay \"Not known\": a route is then never stopped, but says \"May charge\". The V5C gives the fuel at P.3, the maximum weight at F.1 " +
                "(it belongs on the page before this one), the vehicle category at J and the emissions at V.9, on some as \"Euro 5\".",
        )
        Heading("Is it a motorhome?")
        Note("V5C at D.5, Body type: \"Motor caravan\", \"Motorhome\" or similar.")
        PickOne(unsure, draft.motorhome) { model.draft = draft.copy(motorhome = it) }
        if (draft.baseType == BaseType.CAR) {
            Heading("Is it a pick-up or van-bodied?")
            Note("V5C at D.5, for example \"Pick-up\" or \"Light 4x4 utility\", or N1 at J. A hard-top without rear side windows and seats is one too.")
            PickOne(unsure, draft.vanBody) { model.draft = draft.copy(vanBody = it) }
        }
        Question(DraftField.REGISTERED, wrong) {
            Heading("First registered: day, month, year")
            Note("V5C at B, Date of first registration. Leave it empty if not known.")
            OutlinedTextField(
                draft.firstRegistered, { typed -> model.draft = draft.copy(firstRegistered = typed.filter { it.isDigit() }.take(8)) }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("DDMMYYYY") }, supportingText = { VehicleDraft.date(draft.firstRegistered)?.let { Text(it.format(LONG_DATE)) } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            )
        }
        Heading("Is it taxed as a historic vehicle?")
        Note("V5C, Taxation class: \"Historic vehicle\".")
        PickOne(unsure, draft.historicTax) { model.draft = draft.copy(historicTax = it) }
        Heading("Is it over 30 years old and still as it was built?")
        Note("Not on the V5C: \"Yes\" only if the main parts, such as the engine, haven't been changed.")
        PickOne(unsure, draft.original) { model.draft = draft.copy(original = it) }

        if (model.settings.greenLanes) {
            Heading("Green lanes")
            PickOne(listOf(true to "Show", false to "Hide"), draft.trailsShown) { model.draft = draft.copy(showTrails = it) }
        }
    }
}
