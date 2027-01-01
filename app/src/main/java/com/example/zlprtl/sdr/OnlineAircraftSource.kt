package com.example.zlprtl.sdr

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * Looks up facts the aircraft do not transmit: airframe, photo and the route of a flight,
 * from the adsbdb API (https://www.adsbdb.com). Used for aircraft the antenna has heard,
 * while the tablet is on Wi-Fi.
 *
 * The service's route data may be displayed but not copied into other databases, so nothing
 * fetched here is written to storage. Photos come from airport-data.com.
 */
internal object OnlineAircraftSource {

    /** Outcome of a lookup: the service knows it, does not know it, or could not be asked. */
    sealed interface Lookup<out T> {
        data class Found<T>(val value: T) : Lookup<T>
        data object Unknown : Lookup<Nothing>
        data object Failed : Lookup<Nothing>
    }

    private const val TAG = "OnlineAircraftSource"
    private const val BASE_URL = "https://api.adsbdb.com/v0"
    private const val TIMEOUT_MS = 8000

    /** Looks up an airframe by its ICAO address in hex. Blocks; call it off the main thread. */
    fun fetchAirframe(icaoHex: String): Lookup<OnlineAirframe> {
        if (icaoHex.length != 6 || !icaoHex.all(::isUrlSafe)) return Lookup.Unknown
        return request("$BASE_URL/aircraft/$icaoHex") { parseAirframe(it) }
    }

    /** Looks up the route flown under a callsign. Blocks; call it off the main thread. */
    fun fetchRoute(callsign: String): Lookup<FlightRoute> {
        if (callsign.isEmpty() || !callsign.all(::isUrlSafe)) return Lookup.Unknown
        return request("$BASE_URL/callsign/$callsign") { parseRoute(it) }
    }

    private fun isUrlSafe(c: Char) = c in 'A'..'Z' || c in '0'..'9'

    private fun <T> request(url: String, parse: (String) -> T?): Lookup<T> {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "zlpRTL")
            }
            when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    parse(body)?.let { Lookup.Found(it) } ?: Lookup.Unknown
                }
                // The service answers 404 for what it does not know.
                HttpURLConnection.HTTP_NOT_FOUND -> Lookup.Unknown
                else -> {
                    Log.w(TAG, "HTTP $code")
                    Lookup.Failed
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "request failed: $e")
            Lookup.Failed
        } finally {
            connection?.disconnect()
        }
    }

    /** Parses `{"response": {"aircraft": {...}}}`; null if there is no aircraft in it. */
    fun parseAirframe(json: String): OnlineAirframe? {
        val o = JSONObject(json).optJSONObject("response")?.optJSONObject("aircraft") ?: return null
        return OnlineAirframe(
            type = o.text("type"),
            typeCode = o.text("icao_type"),
            manufacturer = o.text("manufacturer"),
            registration = o.text("registration"),
            owner = o.text("registered_owner"),
            ownerCountry = o.text("registered_owner_country_name"),
            photoUrl = o.text("url_photo").takeIf(::isHttps),
            thumbnailUrl = o.text("url_photo_thumbnail").takeIf(::isHttps),
        )
    }

    /** Parses `{"response": {"flightroute": {...}}}`; null if there is no complete route in it. */
    fun parseRoute(json: String): FlightRoute? {
        val o = JSONObject(json).optJSONObject("response")?.optJSONObject("flightroute")
            ?: return null
        val origin = o.optJSONObject("origin")?.let(::parseAirport) ?: return null
        val destination = o.optJSONObject("destination")?.let(::parseAirport) ?: return null
        return FlightRoute(
            flightNumber = o.text("callsign_iata"),
            airline = o.optJSONObject("airline")?.text("name").orEmpty(),
            origin = origin,
            destination = destination,
        )
    }

    private fun parseAirport(o: JSONObject) = Airport(
        iata = o.text("iata_code"),
        icao = o.text("icao_code"),
        name = o.text("name"),
        city = o.text("municipality"),
        country = o.text("country_name"),
    )

    private fun isHttps(url: String) = url.startsWith("https://")

    /** The string under [name]; empty if it is missing or JSON null. */
    private fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name)
}
