package uk.co.findit.satnav.zones

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import uk.co.findit.satnav.core.BaseType
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Fuel
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Requests
import uk.co.findit.satnav.core.Vehicle
import uk.co.findit.satnav.core.ZoneGate
import uk.co.findit.satnav.core.ZoneKind
import uk.co.findit.satnav.core.ZoneMeeting
import uk.co.findit.satnav.core.ZoneRules

/**
 * The zone data for the route planner. Where something about the vehicle isn't known, every answer it could have is
 * tried: only when all give the same is that taken as certain.
 */
class ZoneAdvice(private val book: ZoneBook) : ZoneRules {
    override val message: String? = ZONES_UNKNOWN.takeIf { book.fault.isNotEmpty() }

    private val gates = HashMap<String, List<ZoneGate>>()

    override fun along(points: List<LatLon>, times: List<LocalDateTime>, stops: Set<Int>, vehicle: Vehicle): List<ZoneMeeting> {
        val route = points.zip(times) { p, t -> TimedPoint(p, t.atZone(LONDON).toInstant()) }
        val might = mightBe(vehicle)
        val each = book.alongAll(route, might, stops, times.first().toLocalDate()).map { it.visits }
        // The same visit in every answer; one that is missing had nothing to say about it.
        val visits = LinkedHashMap<Pair<String, Double>, ArrayList<ZoneVisit>>()
        for (v in each.flatten()) visits.getOrPut(v.scheme.id to v.alongM) { ArrayList() }.add(v)
        return visits.values.mapNotNull { v ->
            val answers = v.map { it.answer }
            val results = answers.map { it.result }.toSet() + if (v.size < might.size) setOf(ZoneResult.NONE) else emptySet()
            val s = v[0].scheme
            val worst = answers.maxWith(compareBy({ it.result.severity }, { it.pence ?: 0 }))
            val kind = when {
                results == setOf(ZoneResult.NONE) -> return@mapNotNull null
                ZoneResult.UNKNOWN in results -> ZoneKind.UNKNOWN
                results == setOf(ZoneResult.BAN) -> ZoneKind.BAN
                ZoneResult.BAN in results -> ZoneKind.MAY_BAN
                results == setOf(ZoneResult.CHARGE) -> ZoneKind.CHARGE
                might.size > 1 && results != setOf(ZoneResult.CHECK) -> ZoneKind.MAY_CHARGE
                else -> ZoneKind.CHECK
            }
            ZoneMeeting(s.id, s.name, s.spoken, s.areaId, kind, s.isToll, s.avoid == "always", v[0].alongM, words(s, kind, worst), worst.pence)
        }.sortedBy { it.alongM }
    }

    private fun words(s: ZoneScheme, kind: ZoneKind, a: ZoneAnswer): String {
        val what = when (kind) {
            ZoneKind.UNKNOWN -> return "${s.name}: $ZONES_UNKNOWN"
            ZoneKind.MAY_CHARGE -> "May charge: vehicle details not filled in. If it does: ${a.text}"
            ZoneKind.MAY_BAN -> "May be banned: vehicle details not filled in. If it is: ${a.text}"
            ZoneKind.CHECK -> "May charge, check first. ${a.text}"
            ZoneKind.CHARGE, ZoneKind.BAN -> a.text
        }
        return listOfNotNull("${s.name}: $what", s.hours, a.pay.ifEmpty { null }, s.read?.let { "Rules read on ${it.format(DAY)}" }).joinToString(". ") { it.trim().removeSuffix(".") } + "."
    }

    /** Everything this vehicle could be, going by what has been filled in. The worst comes first. */
    private fun mightBe(v: Vehicle): List<ZoneVehicle> {
        val z = v.zone
        val euros = if (v.euroStandard != null || v.fuel == Fuel.ELECTRIC) listOf(v.euroStandard) else listOf(null, 6)
        // Exemptions for old vehicles, as filled in; and, if this one could be that old, with what is missing as good as it can be.
        val filled = Triple(z.firstRegistered, z.historicTax == true, z.original == true)
        val ages = listOf(filled, Triple(z.firstRegistered ?: OLD, z.historicTax != false, z.original != false)).take(if ((v.euroStandard ?: 0) <= 2 && v.fuel != Fuel.ELECTRIC) 2 else 1).distinct()
        val homes = z.motorhome?.let { listOf(it) } ?: listOf(false, true)
        val bodies = if (v.baseType != BaseType.CAR) listOf(null) else z.vanBody?.let { listOf(it) } ?: listOf(false, true)
        return euros.flatMap { euro ->
            ages.flatMap { (registered, tax, original) ->
                homes.flatMap { home ->
                    bodies.map { ZoneVehicle(v.baseType, v.fuel, euro, v.grossWeightKg, v.isTowing, home, it, registered, tax, original) }
                }
            }
        }
    }

    override fun gate(areaId: String): List<ZoneGate> = gates.getOrPut(areaId) {
        val area = book.areas[areaId] ?: return emptyList()
        area.gate.map { g ->
            val line = g.line()
            val shut = Requests.Exclusion(g.at, when (g.dirs) { 1 -> g.headingDeg; 2 -> (g.headingDeg + 180) % 360; else -> null })
            // The way in begins at its first point, or its last; both ways, whichever is outside.
            val first = if (g.dirs == 3) !area.contains(line.first()) else (g.dirs == 1) == (Math.abs(turn(Flat.heading(line.first(), line.last()), g.headingDeg)) <= 90)
            val (out, next) = if (first) line.first() to line.last() else line.last() to line.first()
            // A little way back, so as to be on the road before it.
            ZoneGate(shut, line, if (Flat.metres(out, next) < 1) out else Flat.offset(out, Flat.heading(next, out).toDouble(), BACK_M))
        }
    }

    private fun turn(a: Int, b: Int): Int = ((a - b + 540) % 360) - 180

    override fun inside(areaId: String, p: LatLon): Boolean = book.areas[areaId]?.contains(p) == true

    /** One zone for the map: its outer rings, each followed by the holes in it. [matters]: this vehicle would pay, or be turned away, today or on a day like it. */
    class Tint(val polygons: List<List<List<LatLon>>>, val matters: Boolean)

    /** Every zone with an outline, for this vehicle at this moment. */
    fun tints(vehicle: Vehicle, now: LocalDateTime): List<Tint> {
        if (book.fault.isNotEmpty()) return emptyList()
        val might = mightBe(vehicle)
        return book.areas.values.filter { it.rings.isNotEmpty() }.map { area ->
            val schemes = book.schemes.values.filter { it.areaId == area.id }
            Tint(polygons(area.rings), schemes.any { s -> might.any { book.onDay(s, it, now.toLocalDate()).result != ZoneResult.NONE } })
        }
    }

    /** Rings inside an odd number of others are holes in the smallest one round them. */
    private fun polygons(rings: List<List<LatLon>>): List<List<List<LatLon>>> {
        fun holds(outer: List<LatLon>, p: LatLon) = ZoneArea("", listOf(outer), emptyList()).contains(p)
        val round = rings.map { r -> rings.filter { it !== r && holds(it, r[0]) } }
        val outers = rings.indices.filter { round[it].size % 2 == 0 }
        return outers.map { o ->
            listOf(rings[o]) + rings.indices.filter { h -> round[h].size == round[o].size + 1 && round[h].any { it === rings[o] } }.map { rings[it] }
        }
    }

    val attribution: List<String> get() = book.attribution

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK)
        val OLD: LocalDate = LocalDate.of(1960, 1, 1)
        const val BACK_M = 25.0
    }
}
