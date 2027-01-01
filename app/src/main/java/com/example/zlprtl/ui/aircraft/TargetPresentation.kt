package com.example.zlprtl.ui.aircraft

import android.content.Context
import androidx.annotation.StringRes
import com.example.zlprtl.R
import com.example.zlprtl.sdr.Aircraft
import com.example.zlprtl.sdr.Airport
import com.example.zlprtl.sdr.AprsStation
import com.example.zlprtl.sdr.Target
import com.example.zlprtl.sdr.Vessel

// How aircraft, vessels and APRS stations are worded in the list and in the details panel.

/** The name shown first: what the target calls itself, falling back to its address. */
fun Target.title(): String = when (this) {
    is Aircraft -> callsign.ifEmpty { registration }.ifEmpty { icao }
    is Vessel -> name.ifEmpty { mmsi }
    is AprsStation -> name
}

/** The address shown next to the title in the list; empty if the title already is one. */
fun Target.code(): String = when (this) {
    is Aircraft -> icao
    is Vessel -> mmsi
    is AprsStation -> ""
}

/** One line of the most useful live values for the list. */
fun Target.summary(context: Context): String = when (this) {
    is Aircraft -> listOfNotNull(
        (context.getString(R.string.aircraft_emergency) + " " + squawk.orEmpty())
            .trim().takeIf { isEmergency },
        typeCode.takeIf { it.isNotEmpty() },
        route?.let {
            context.getString(R.string.aircraft_route_short, it.origin.code, it.destination.code)
        },
        if (onGround) {
            context.getString(R.string.aircraft_on_ground)
        } else {
            altitudeFt?.let { context.getString(R.string.aircraft_altitude, it) }
        },
        distanceKm?.let { context.getString(R.string.aircraft_distance, it) },
        speedKt?.let { context.getString(R.string.aircraft_speed, it) },
        headingDeg?.let { context.getString(R.string.aircraft_heading, it) },
        noPosition(context),
    )
    is Vessel -> listOfNotNull(
        typeName(context),
        distanceKm?.let { context.getString(R.string.aircraft_distance, it) },
        speedKt?.let { context.getString(R.string.vessel_speed, it) },
        courseDeg?.let { context.getString(R.string.vessel_course, it) },
        destination.takeIf { it.isNotEmpty() },
        noPosition(context),
    )
    is AprsStation -> listOfNotNull(
        symbolName(context),
        distanceKm?.let { context.getString(R.string.aircraft_distance, it) },
        speedKt?.takeIf { it > 0 }?.let { context.getString(R.string.vessel_speed, it) },
        comment.take(SUMMARY_COMMENT_CHARS).takeIf { it.isNotEmpty() },
        noPosition(context),
    )
}.joinToString(" · ")

/** The line under the title of the details panel. */
fun Target.detailSubtitle(context: Context): String = when (this) {
    is Aircraft -> typeDescription.ifEmpty { typeCode }
        .ifEmpty { context.getString(R.string.aircraft_not_in_database) }
    is Vessel -> typeName(context).orEmpty()
    is AprsStation -> symbolName(context).orEmpty()
}

/** Label and value of every known fact, static ones first, then live data. */
fun Target.detailRows(context: Context): List<Pair<Int, String>> {
    val rows: List<Pair<Int, String?>> = when (this) {
        is Aircraft -> aircraftRows(context)
        is Vessel -> vesselRows(context)
        is AprsStation -> stationRows(context)
    } + commonRows(context)
    return rows.mapNotNull { (label, value) ->
        if (value.isNullOrEmpty()) null else label to value
    }
}

private fun Target.noPosition(context: Context): String? =
    context.getString(R.string.aircraft_no_position).takeIf { position == null }

private fun Target.commonRows(context: Context): List<Pair<Int, String?>> = listOf(
    R.string.detail_distance to distanceKm?.let {
        context.getString(R.string.aircraft_distance_bearing, it, bearingDeg ?: 0)
    },
    R.string.detail_position to (
        position?.let { context.getString(R.string.aircraft_position, it.lat, it.lon) }
            ?: context.getString(R.string.aircraft_no_position)
        ),
    R.string.detail_messages to messages.toString(),
    R.string.detail_seen to context.getString(R.string.aircraft_seen, ageMs / 1000),
)

// Static facts come from the offline database first; what it lacks is filled in from the
// online lookup.

private val Aircraft.registration: String
    get() = info?.registration.orEmpty().ifEmpty { airframe?.registration.orEmpty() }

private val Aircraft.typeCode: String
    get() = info?.typeCode.orEmpty().ifEmpty { airframe?.typeCode.orEmpty() }

private val Aircraft.typeDescription: String
    get() = info?.typeDescription.orEmpty().ifEmpty {
        airframe?.let { "${it.manufacturer} ${it.type}".trim() }.orEmpty()
    }

private fun Airport.describe(context: Context): String {
    val place = listOf(city, name).filter { it.isNotEmpty() }.distinct().joinToString(" ")
    return context.getString(R.string.aircraft_airport, code, place, country).trim()
}

private fun Aircraft.aircraftRows(context: Context): List<Pair<Int, String?>> {
    val info = info
    val type = when {
        typeCode.isEmpty() -> typeDescription
        typeDescription.isEmpty() -> typeCode
        else -> context.getString(R.string.aircraft_type, typeCode, typeDescription)
    }
    val owner = info?.owner.orEmpty().ifEmpty { airframe?.owner.orEmpty() }
    return listOf(
        R.string.detail_icao to icao,
        R.string.detail_callsign to callsign,
        R.string.detail_flight_number to route?.flightNumber,
        R.string.detail_airline to route?.airline,
        R.string.detail_origin to route?.origin?.describe(context),
        R.string.detail_route_destination to route?.destination?.describe(context),
        R.string.detail_registration to registration,
        R.string.detail_type to type,
        R.string.detail_owner to owner,
        R.string.detail_owner_country to airframe?.ownerCountry,
        R.string.detail_year to info?.year,
        R.string.detail_category to
            context.getString(R.string.aircraft_military).takeIf { info?.military == true },
        R.string.detail_squawk to squawk,
        R.string.detail_emergency to context.resources.getStringArray(R.array.emergency_states)
            .getOrNull(emergency).takeIf { emergency != 0 },
        R.string.detail_state to context.getString(R.string.aircraft_on_ground).takeIf { onGround },
        R.string.detail_altitude to
            altitudeFt?.takeIf { !onGround }?.let { context.getString(R.string.aircraft_altitude, it) },
        (if (speedIsAirspeed) R.string.detail_airspeed else R.string.detail_speed) to
            speedKt?.let { context.getString(R.string.aircraft_speed, it) },
        R.string.detail_heading to headingDeg?.let { context.getString(R.string.aircraft_heading, it) },
        R.string.detail_vertical_rate to
            verticalRateFpm?.let { context.getString(R.string.aircraft_vertical_rate, it) },
    )
}

private fun Vessel.vesselRows(context: Context): List<Pair<Int, String?>> = listOf(
    R.string.detail_mmsi to mmsi,
    R.string.detail_callsign to callsign,
    R.string.detail_imo to imo?.toString(),
    R.string.detail_category to context.getString(
        when (kind) {
            'B' -> R.string.vessel_kind_class_b
            'S' -> R.string.vessel_kind_base_station
            'N' -> R.string.vessel_kind_aid_to_navigation
            else -> R.string.vessel_kind_class_a
        }
    ),
    R.string.detail_ship_type to typeName(context),
    R.string.detail_size to if (lengthM != null && beamM != null) {
        context.getString(R.string.vessel_size, lengthM, beamM)
    } else {
        null
    },
    R.string.detail_draught to draughtM?.let { context.getString(R.string.vessel_draught, it) },
    R.string.detail_destination to destination,
    R.string.detail_nav_status to
        navStatus?.let { context.resources.getStringArray(R.array.nav_statuses).getOrNull(it) },
    R.string.detail_speed to speedKt?.let { context.getString(R.string.vessel_speed, it) },
    R.string.detail_course to courseDeg?.let { context.getString(R.string.vessel_course, it) },
    R.string.detail_true_heading to
        trueHeadingDeg?.let { context.getString(R.string.aircraft_heading, it) },
)

private fun AprsStation.stationRows(context: Context): List<Pair<Int, String?>> = listOf(
    R.string.detail_callsign to name,
    R.string.detail_station_type to symbolName(context),
    R.string.detail_comment to comment,
    R.string.detail_altitude to altitudeFt?.let { context.getString(R.string.aircraft_altitude, it) },
    R.string.detail_station_speed to speedKt?.let { context.getString(R.string.vessel_speed, it) },
    R.string.detail_heading to courseDeg?.let { context.getString(R.string.aircraft_heading, it) },
    R.string.detail_path to path,
    R.string.detail_software to destination,
)

/** Category of the AIS ship and cargo type code; null if the ship has not sent one. */
private fun Vessel.typeName(context: Context): String? {
    @StringRes val res = when (shipType) {
        null -> return null
        in 20..29 -> R.string.ship_type_wing_in_ground
        30 -> R.string.ship_type_fishing
        31, 32 -> R.string.ship_type_towing
        33 -> R.string.ship_type_dredging
        34 -> R.string.ship_type_diving
        35 -> R.string.ship_type_military
        36 -> R.string.ship_type_sailing
        37 -> R.string.ship_type_pleasure
        in 40..49 -> R.string.ship_type_high_speed
        50 -> R.string.ship_type_pilot
        51 -> R.string.ship_type_search_rescue
        52 -> R.string.ship_type_tug
        53 -> R.string.ship_type_port_tender
        55 -> R.string.ship_type_law_enforcement
        58 -> R.string.ship_type_medical
        in 60..69 -> R.string.ship_type_passenger
        in 70..79 -> R.string.ship_type_cargo
        in 80..89 -> R.string.ship_type_tanker
        else -> R.string.ship_type_other
    }
    return context.getString(res)
}

/** What the APRS symbol stands for, for the common symbols of the primary table. */
private fun AprsStation.symbolName(context: Context): String? {
    if (symbolTable != '/') return null
    @StringRes val res = when (symbolCode) {
        '>' -> R.string.aprs_symbol_car
        '-' -> R.string.aprs_symbol_house
        '_' -> R.string.aprs_symbol_weather
        '#' -> R.string.aprs_symbol_digipeater
        '[' -> R.string.aprs_symbol_person
        'b' -> R.string.aprs_symbol_bicycle
        'k', 'u' -> R.string.aprs_symbol_truck
        's', 'Y' -> R.string.aprs_symbol_boat
        '\'', '^' -> R.string.aprs_symbol_aircraft
        'O' -> R.string.aprs_symbol_balloon
        '&' -> R.string.aprs_symbol_gateway
        else -> return null
    }
    return context.getString(res)
}

private const val SUMMARY_COMMENT_CHARS = 40
