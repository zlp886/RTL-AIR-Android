package com.example.zlprtl.sdr

import kotlin.math.roundToInt

/** Something the receiver has heard and can show in the list and on the map. */
sealed interface Target {
    /** Stable identity within its receive mode. */
    val id: String
    val position: GeoPoint?

    /** Direction the map marker points in; null if unknown. */
    val headingDeg: Int?
    val ageMs: Long
    val messages: Int

    /** Distance and bearing from the receiver; null without a position or receiver location. */
    val distanceKm: Double?
    val bearingDeg: Int?
}

/** A ship, base station or aid to navigation heard on AIS. */
data class Vessel(
    /** Nine-digit Maritime Mobile Service Identity. */
    val mmsi: String,
    /** 'A' / 'B' = class A / B ship, 'S' = base station, 'N' = aid to navigation. */
    val kind: Char,
    val name: String,
    val callsign: String,
    val lat: Double?,
    val lon: Double?,
    val speedKt: Double?,
    /** Course over ground. */
    val courseDeg: Double?,
    /** Where the bow points, from the ship's compass. */
    val trueHeadingDeg: Int?,
    /** AIS navigational status 0..15. */
    val navStatus: Int?,
    /** AIS ship and cargo type code. */
    val shipType: Int?,
    val imo: Long?,
    val destination: String,
    val lengthM: Int?,
    val beamM: Int?,
    val draughtM: Double?,
    override val ageMs: Long,
    override val messages: Int,
    override val distanceKm: Double? = null,
    override val bearingDeg: Int? = null,
) : Target {
    override val id: String get() = mmsi
    override val position: GeoPoint? get() = if (lat != null && lon != null) GeoPoint(lat, lon) else null
    override val headingDeg: Int? get() = trueHeadingDeg ?: courseDeg?.roundToInt()
}

/** An amateur radio station, or an object or item one of them announced, heard on APRS. */
data class AprsStation(
    /** Callsign with SSID, or the name of the object or item. */
    val name: String,
    val lat: Double?,
    val lon: Double?,
    /** APRS symbol: table ('/' primary, '\' alternate, or an overlay character) and code. */
    val symbolTable: Char?,
    val symbolCode: Char?,
    val courseDeg: Int?,
    val speedKt: Double?,
    val altitudeFt: Int?,
    /** AX.25 destination address, which usually names the sending software. */
    val destination: String,
    /** Digipeater path; '*' marks the digipeaters that repeated the packet. */
    val path: String,
    val comment: String,
    override val ageMs: Long,
    override val messages: Int,
    override val distanceKm: Double? = null,
    override val bearingDeg: Int? = null,
) : Target {
    override val id: String get() = name
    override val position: GeoPoint? get() = if (lat != null && lon != null) GeoPoint(lat, lon) else null
    override val headingDeg: Int? get() = courseDeg
}
