package com.example.zlprtl.sdr

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class GeoPoint(val lat: Double, val lon: Double) {

    /** Great-circle distance to [other] in kilometres. */
    fun distanceKmTo(other: GeoPoint): Double {
        val dLat = Math.toRadians(other.lat - lat)
        val dLon = Math.toRadians(other.lon - lon)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat)) * cos(Math.toRadians(other.lat)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_KM * asin(sqrt(h.coerceAtMost(1.0)))
    }

    /** Initial compass bearing towards [other] in degrees, 0 = north. */
    fun bearingTo(other: GeoPoint): Double {
        val lat1 = Math.toRadians(lat)
        val lat2 = Math.toRadians(other.lat)
        val dLon = Math.toRadians(other.lon - lon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** The point [distanceKm] away in direction [bearingDeg]. */
    fun destination(distanceKm: Double, bearingDeg: Double): GeoPoint {
        val angular = distanceKm / EARTH_RADIUS_KM
        val bearing = Math.toRadians(bearingDeg)
        val lat1 = Math.toRadians(lat)
        val lat2 = asin(sin(lat1) * cos(angular) + cos(lat1) * sin(angular) * cos(bearing))
        val lon2 = Math.toRadians(lon) +
            atan2(sin(bearing) * sin(angular) * cos(lat1), cos(angular) - sin(lat1) * sin(lat2))
        return GeoPoint(Math.toDegrees(lat2), Math.toDegrees(lon2))
    }

    private companion object {
        const val EARTH_RADIUS_KM = 6371.0
    }
}

/** An airframe as described by the online service. Empty strings mean unknown. */
data class OnlineAirframe(
    val type: String,
    val typeCode: String,
    val manufacturer: String,
    val registration: String,
    val owner: String,
    val ownerCountry: String,
    val photoUrl: String?,
    val thumbnailUrl: String?,
)

data class Airport(
    val iata: String,
    val icao: String,
    val name: String,
    val city: String,
    val country: String,
) {
    /** The code travellers know, falling back to the four-letter one. */
    val code: String get() = iata.ifEmpty { icao }
}

/**
 * Where a flight goes. It is looked up by callsign in a table of scheduled routes, so it
 * is the usual route of that flight number, not something the aircraft transmitted.
 */
data class FlightRoute(
    /** The number printed on tickets, e.g. "NH106"; empty if unknown. */
    val flightNumber: String,
    val airline: String,
    val origin: Airport,
    val destination: Airport,
)

data class Aircraft(
    val icao: String,
    val callsign: String,
    val lat: Double?,
    val lon: Double?,
    val altitudeFt: Int?,
    val speedKt: Int?,
    override val headingDeg: Int?,
    val verticalRateFpm: Int?,
    override val ageMs: Long,
    override val messages: Int,
    val onGround: Boolean = false,
    /** Transponder code as four digits, e.g. "7700"; null until the aircraft has sent it. */
    val squawk: String? = null,
    /** ADS-B emergency state, 0 = none. */
    val emergency: Int = 0,
    /** True if [speedKt] and [headingDeg] are airspeed and heading rather than ground values. */
    val speedIsAirspeed: Boolean = false,
    override val distanceKm: Double? = null,
    override val bearingDeg: Int? = null,
    /** Registration, type and owner from the offline database; null if the airframe is unknown. */
    val info: AircraftInfo? = null,
    /** What the online service knows about the airframe; null if not looked up or unknown. */
    val airframe: OnlineAirframe? = null,
    /** The route usually flown under [callsign], from the online service; null if unknown. */
    val route: FlightRoute? = null,
) : Target {
    override val id: String get() = icao
    override val position: GeoPoint? get() = if (lat != null && lon != null) GeoPoint(lat, lon) else null

    /** Declared emergency, or one of the emergency transponder codes 7500 / 7600 / 7700. */
    val isEmergency: Boolean get() = emergency != 0 || squawk in EMERGENCY_SQUAWKS

    private companion object {
        val EMERGENCY_SQUAWKS = setOf("7500", "7600", "7700")
    }
}
