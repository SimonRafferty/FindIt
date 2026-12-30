package uk.co.findit.satnav.core

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** A length as typed: metres in [metres], or [feet] and [inches], depending on the chosen unit. */
data class LengthText(val metres: String = "", val feet: String = "", val inches: String = "") {
    fun toMetres(unit: LengthUnit): Double? = when (unit) {
        LengthUnit.METRES -> number(metres)
        LengthUnit.FEET_INCHES -> {
            val ft = if (feet.isBlank()) 0.0 else number(feet)
            val inch = if (inches.isBlank()) 0.0 else number(inches)
            if ((feet.isBlank() && inches.isBlank()) || ft == null || inch == null) null
            else Units.feetInchesToMetres(0, ft * 12 + inch)
        }
    }

    companion object {
        fun of(value: Double?): LengthText {
            if (value == null) return LengthText()
            val (ft, inch) = Units.metresToFeetInches(value)
            return LengthText(trimmed(value), ft.toString(), inch.toString())
        }
    }
}

private fun number(text: String): Double? = text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }

private fun trimmed(value: Double): String =
    String.format(java.util.Locale.UK, "%.4f", value).trimEnd('0').trimEnd('.')

fun weightText(kg: Double?, unit: WeightUnit): String = when {
    kg == null -> ""
    unit == WeightUnit.KILOGRAMS -> trimmed(kg)
    else -> trimmed(Units.kgToTonnes(kg))
}

fun parseWeightKg(text: String, unit: WeightUnit): Double? =
    number(text)?.let { if (unit == WeightUnit.TONNES) Units.tonnesToKg(it) else it }

private fun shownMph(mph: Double): String = Math.round(mph).toString()

/** An answer on the vehicle form, and which of its pages it is on. */
enum class DraftField(val page: Int) {
    TYPE(1), HEIGHT(2), WIDTH(2), LENGTH(2), GROSS(2), TRAILER_HEIGHT(2), TRAILER_WIDTH(2), TRAILER_LENGTH(2), TRAIN(2), CRUISE(2),
    FUEL(3), CONNECTORS(3), CHARGER(3), REGISTERED(3)
}

/** What is missing or can't be right: "Vehicle type missing". */
data class DraftProblem(val field: DraftField, val text: String)

/** The vehicle form's contents while it is being edited. */
data class VehicleDraft(
    val id: String,
    val name: String = "",
    val baseType: BaseType? = null,
    val towing: Boolean = false,
    val height: LengthText = LengthText(),
    val width: LengthText = LengthText(),
    val length: LengthText = LengthText(),
    val grossWeight: String = "",
    val trailerHeight: LengthText = LengthText(),
    val trailerWidth: LengthText = LengthText(),
    val trailerLength: LengthText = LengthText(),
    val trainWeight: String = "",
    val euroStandard: Int? = null,
    val fuel: Fuel? = null,
    val connectors: Set<Connector> = emptySet(),
    val minChargerKw: String = "0",
    /** Null until the user chooses: then it follows the vehicle-type rule. */
    val showTrails: Boolean? = null,
    val lengthUnit: LengthUnit = LengthUnit.FEET_INCHES,
    val weightUnit: WeightUnit = WeightUnit.KILOGRAMS,
    /** Whole miles an hour. */
    val cruiseMph: String = shownMph(Vehicle.DEFAULT_CRUISE_MPH),
    val motorhome: Boolean? = null,
    val vanBody: Boolean? = null,
    /** As typed: only the figures, day, month and year ("01032004"). */
    val firstRegistered: String = "",
    val historicTax: Boolean? = null,
    val original: Boolean? = null,
    val quiet: Boolean = true,
) {
    /** On a bicycle or on foot: nothing more is asked than the first page. */
    val unpowered: Boolean get() = baseType?.motor == false

    /** Another type, with the speed that is usual for it when the last one's wouldn't do. */
    fun typed(type: BaseType) = copy(
        baseType = type, towing = towing && type.motor,
        cruiseMph = if (type == baseType || type.motor && baseType?.motor != false) cruiseMph else shownMph(type.usualMph),
    )

    val trailsShown: Boolean get() = showTrails ?: (baseType == BaseType.CAR && !towing)

    /** Changing units converts what has already been typed (unreadable entries are left alone). */
    fun withUnits(newLength: LengthUnit, newWeight: WeightUnit): VehicleDraft {
        fun len(t: LengthText) =
            if (newLength == lengthUnit) t else t.toMetres(lengthUnit)?.let { LengthText.of(it) } ?: t
        fun wt(t: String) =
            if (newWeight == weightUnit) t else parseWeightKg(t, weightUnit)?.let { weightText(it, newWeight) } ?: t
        return copy(
            height = len(height), width = len(width), length = len(length),
            trailerHeight = len(trailerHeight), trailerWidth = len(trailerWidth), trailerLength = len(trailerLength),
            grossWeight = wt(grossWeight), trainWeight = wt(trainWeight),
            lengthUnit = newLength, weightUnit = newWeight,
        )
    }

    /** What still has to be put right, in the order of the pages. "Not known" is an answer, and is never listed. */
    fun problems(): List<DraftProblem> = buildList {
        fun metres(field: DraftField, label: String, text: LengthText, range: ClosedFloatingPointRange<Double>) {
            val value = text.toMetres(lengthUnit)
            if (value == null) add(DraftProblem(field, "$label missing"))
            else if (value !in range) add(DraftProblem(field, "$label must be between ${range.start} m and ${range.endInclusive} m"))
        }
        fun kilograms(field: DraftField, label: String, text: String) {
            val value = parseWeightKg(text, weightUnit)
            if (value == null) add(DraftProblem(field, "$label missing"))
            else if (value !in VehicleRanges.weightKg) add(DraftProblem(field, "$label must be between 0.5 t and 60 t"))
        }

        if (unpowered) return@buildList
        if (baseType == null) add(DraftProblem(DraftField.TYPE, if (towing) "Towing vehicle missing" else "Vehicle type missing"))
        metres(DraftField.HEIGHT, "Vehicle height", height, VehicleRanges.heightWidthM)
        metres(DraftField.WIDTH, "Vehicle width", width, VehicleRanges.heightWidthM)
        metres(DraftField.LENGTH, "Vehicle length", length, VehicleRanges.vehicleLengthM)
        kilograms(DraftField.GROSS, "Gross weight", grossWeight)
        if (towing) {
            metres(DraftField.TRAILER_HEIGHT, "Trailer height", trailerHeight, VehicleRanges.heightWidthM)
            metres(DraftField.TRAILER_WIDTH, "Trailer width", trailerWidth, VehicleRanges.heightWidthM)
            metres(DraftField.TRAILER_LENGTH, "Trailer length", trailerLength, VehicleRanges.trailerLengthM)
            kilograms(DraftField.TRAIN, "Train weight", trainWeight)
            val train = parseWeightKg(trainWeight, weightUnit)
            val gross = parseWeightKg(grossWeight, weightUnit)
            if (train != null && gross != null && train > 0 && train < gross) {
                add(DraftProblem(DraftField.TRAIN, "Train weight includes the vehicle, so it can't be less than the gross weight"))
            }
        }
        if (cruiseMph.isBlank()) add(DraftProblem(DraftField.CRUISE, "Cruising speed missing"))
        else if (cruiseMph.trim().toIntOrNull().let { it == null || it !in VehicleRanges.cruiseMph }) {
            add(DraftProblem(DraftField.CRUISE, "Cruising speed must be between ${VehicleRanges.cruiseMph.first} and ${VehicleRanges.cruiseMph.last} mph"))
        }
        if (fuel == null) add(DraftProblem(DraftField.FUEL, "Fuel missing"))
        if (fuel == Fuel.ELECTRIC) {
            if (connectors.isEmpty()) add(DraftProblem(DraftField.CONNECTORS, "Connector missing"))
            if (minChargerKw.isNotBlank() && minChargerKw.trim().toIntOrNull().let { it == null || it !in 0..1000 }) {
                add(DraftProblem(DraftField.CHARGER, "Minimum charger power must be 0 to 1000 kW"))
            }
        }
        if (firstRegistered.isNotEmpty() && date(firstRegistered) == null) {
            add(DraftProblem(DraftField.REGISTERED, "First registration must be day, month and year, for example 01 03 2004, or empty"))
        }
    }

    /** The vehicle, or what still has to be put right. */
    fun build(): Pair<Vehicle?, List<DraftProblem>> {
        val problems = problems()
        if (baseType != null && !baseType.motor) {
            val mph = cruiseMph.trim().toDoubleOrNull()?.takeIf { it in 1.0..30.0 } ?: baseType.usualMph
            val shown = name.trim().ifEmpty { baseType.name.lowercase().replaceFirstChar { it.uppercase() } }
            return Vehicle.unpowered(id, shown, baseType, mph, quiet, fuel ?: Fuel.PETROL) to emptyList()
        }
        val chosenFuel = fuel
        if (problems.isNotEmpty() || baseType == null || chosenFuel == null) return null to problems
        fun metres(text: LengthText) = text.toMetres(lengthUnit)!!
        fun kilograms(text: String) = parseWeightKg(text, weightUnit)!!
        val trailer = if (towing) Trailer(metres(trailerHeight), metres(trailerWidth), metres(trailerLength), kilograms(trainWeight)) else null
        val cruise = cruiseMph.trim().toInt()

        val shownName = name.trim().ifEmpty {
            baseType.name.lowercase().replaceFirstChar { it.uppercase() }.replace("Hgv", "HGV") +
                if (towing) " + trailer" else ""
        }
        return Vehicle(
            id, shownName, baseType, metres(height), metres(width), metres(length), kilograms(grossWeight), trailer, euroStandard, chosenFuel,
            connectors = connectors, minChargerKw = minChargerKw.trim().toIntOrNull() ?: 0, showTrails = trailsShown,
            // The default is shown rounded: left alone, it stays exact.
            cruiseMph = if (cruiseMph.trim() == shownMph(Vehicle.DEFAULT_CRUISE_MPH)) Vehicle.DEFAULT_CRUISE_MPH else cruise.toDouble(),
            zone = ZoneDetails(motorhome, vanBody.takeIf { baseType == BaseType.CAR }, date(firstRegistered), historicTax, original),
        ) to emptyList()
    }

    /** As a flat list of strings, for Android's saved state. */
    fun toSaved(): List<String> {
        fun length(t: LengthText) = listOf(t.metres, t.feet, t.inches)
        return listOf(
            id, name, baseType?.name.orEmpty(), towing.toString(), grossWeight, trainWeight,
            euroStandard?.toString().orEmpty(), fuel?.name.orEmpty(), connectors.joinToString(",") { it.name },
            minChargerKw, showTrails?.toString().orEmpty(), lengthUnit.name, weightUnit.name,
        ) + length(height) + length(width) + length(this.length) +
            length(trailerHeight) + length(trailerWidth) + length(trailerLength) + cruiseMph +
            listOf(motorhome?.toString().orEmpty(), vanBody?.toString().orEmpty(), firstRegistered, historicTax?.toString().orEmpty(), original?.toString().orEmpty(), quiet.toString())
    }

    companion object {
        /** Null if [saved] isn't something [toSaved] wrote. */
        fun fromSaved(saved: List<String>): VehicleDraft? = runCatching {
            fun length(n: Int) = (13 + n * 3).let { LengthText(saved[it], saved[it + 1], saved[it + 2]) }
            VehicleDraft(
                id = saved[0], name = saved[1],
                baseType = saved[2].takeIf { it.isNotEmpty() }?.let { BaseType.valueOf(it) },
                towing = saved[3].toBoolean(), grossWeight = saved[4], trainWeight = saved[5],
                euroStandard = saved[6].toIntOrNull(),
                fuel = saved[7].takeIf { it.isNotEmpty() }?.let { Fuel.valueOf(it) },
                connectors = saved[8].split(',').filter { it.isNotEmpty() }.map { Connector.valueOf(it) }.toSet(),
                minChargerKw = saved[9], showTrails = saved[10].takeIf { it.isNotEmpty() }?.toBoolean(),
                lengthUnit = LengthUnit.valueOf(saved[11]), weightUnit = WeightUnit.valueOf(saved[12]),
                height = length(0), width = length(1), length = length(2),
                trailerHeight = length(3), trailerWidth = length(4), trailerLength = length(5),
                cruiseMph = saved[31],
                motorhome = saved.getOrNull(32)?.toBooleanStrictOrNull(), vanBody = saved.getOrNull(33)?.toBooleanStrictOrNull(),
                firstRegistered = saved.getOrNull(34).orEmpty(), historicTax = saved.getOrNull(35)?.toBooleanStrictOrNull(), original = saved.getOrNull(36)?.toBooleanStrictOrNull(),
                quiet = saved.getOrNull(37)?.toBooleanStrictOrNull() ?: true,
            )
        }.getOrNull()

        fun of(v: Vehicle, lengthUnit: LengthUnit, weightUnit: WeightUnit) = VehicleDraft(
            id = v.id, name = v.name, baseType = v.baseType, towing = v.isTowing,
            height = LengthText.of(v.heightM), width = LengthText.of(v.widthM), length = LengthText.of(v.lengthM),
            grossWeight = weightText(v.grossWeightKg, weightUnit),
            trailerHeight = LengthText.of(v.trailer?.heightM), trailerWidth = LengthText.of(v.trailer?.widthM),
            trailerLength = LengthText.of(v.trailer?.lengthM),
            trainWeight = weightText(v.trailer?.trainWeightKg, weightUnit),
            euroStandard = v.euroStandard, fuel = v.fuel, connectors = v.connectors,
            minChargerKw = v.minChargerKw.toString(), showTrails = v.showTrails,
            lengthUnit = lengthUnit, weightUnit = weightUnit, cruiseMph = shownMph(v.cruiseMph),
            motorhome = v.zone.motorhome, vanBody = v.zone.vanBody, firstRegistered = v.zone.firstRegistered?.let { TYPED.format(it) }.orEmpty(),
            historicTax = v.zone.historicTax, original = v.zone.original, quiet = v.quiet,
        ).let {
            // Nobody has given these: should it become a motor vehicle, they are asked for.
            if (v.baseType.motor) it else it.copy(height = LengthText(), width = LengthText(), length = LengthText(), grossWeight = "", showTrails = null)
        }

        private val TYPED = DateTimeFormatter.ofPattern("ddMMuuuu").withResolverStyle(ResolverStyle.STRICT)

        /** Null when it isn't a date a vehicle on the road can have. */
        fun date(typed: String): LocalDate? = runCatching { LocalDate.parse(typed, TYPED) }.getOrNull()?.takeIf { it.year in 1885..2100 }
    }
}
