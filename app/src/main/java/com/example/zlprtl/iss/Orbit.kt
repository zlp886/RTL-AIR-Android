package com.example.zlprtl.iss

import com.example.zlprtl.sdr.GeoPoint
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Where a satellite is above the Earth. */
data class SubPoint(val position: GeoPoint, val altitudeKm: Double)

/** A satellite as seen from a place on the ground. */
data class Look(
    /** Compass direction in degrees, 0 = north, 90 = east. */
    val azimuthDeg: Double,
    /** Angle above the horizon in degrees; negative when the satellite is below it. */
    val elevationDeg: Double,
    val rangeKm: Double,
    /** How fast the distance changes; negative while the satellite approaches. */
    val rangeRateKmPerS: Double,
) {
    /** How far a signal sent on [hz] is shifted when received, in Hz. */
    fun dopplerHz(hz: Double): Double = -rangeRateKmPerS / LIGHT_KM_PER_S * hz

    private companion object {
        const val LIGHT_KM_PER_S = 299_792.458
    }
}

/** One pass of a satellite over a place: from rising above the horizon to setting. */
data class Pass(
    val startMs: Long,
    val maxMs: Long,
    val endMs: Long,
    val maxElevationDeg: Double,
    val startAzimuthDeg: Double,
    val maxAzimuthDeg: Double,
    val endAzimuthDeg: Double,
)

/**
 * A satellite's orbit, from the two-line element set (TLE) that tracking networks publish.
 *
 * Positions are computed from the mean orbit with the steady drift the Earth's flattening
 * causes and the decay from air drag. The small wobbles a full SGP4 model adds are left
 * out, which puts a low satellite a few kilometres off: pass times are right to within a
 * few seconds as long as the elements are no more than a few days old.
 */
class Orbit private constructor(
    val name: String,
    /** When the elements were measured, in milliseconds since 1970 UTC. */
    val epochMs: Long,
    private val inclination: Double,
    private val raan0: Double,
    private val eccentricity: Double,
    private val argPerigee0: Double,
    private val meanAnomaly0: Double,
    /** Mean motion in radians per second. */
    private val meanMotion0: Double,
    /** Half the rate of change of the mean motion, in revolutions per day squared. */
    private val decay: Double,
) {
    private val semiMajorAxis0 = cbrt(MU / (meanMotion0 * meanMotion0))

    // How fast the flattened Earth turns the orbit, in radians per second.
    private val raanRate: Double
    private val argPerigeeRate: Double
    private val meanAnomalyRate: Double

    init {
        val p = semiMajorAxis0 * (1 - eccentricity * eccentricity)
        val factor = J2 * (EARTH_RADIUS_KM / p).pow(2) * meanMotion0
        val cosI = cos(inclination)
        raanRate = -1.5 * factor * cosI
        argPerigeeRate = 0.75 * factor * (5 * cosI * cosI - 1)
        meanAnomalyRate = meanMotion0 +
            0.75 * factor * sqrt(1 - eccentricity * eccentricity) * (3 * cosI * cosI - 1)
    }

    /** Minutes the satellite takes to go around the Earth once. */
    val periodMinutes: Double get() = 2 * PI / meanMotion0 / 60

    /** Position in kilometres in the frame that does not turn with the Earth. */
    internal fun positionInertial(timeMs: Long): DoubleArray {
        val seconds = (timeMs - epochMs) / 1000.0
        val days = seconds / 86400
        // Drag makes the satellite sink and speed up.
        val meanMotion = meanMotion0 + 2 * decay * days * REV_PER_DAY
        val a = semiMajorAxis0 * (meanMotion0 / meanMotion).pow(2.0 / 3)
        val raan = raan0 + raanRate * seconds
        val argPerigee = argPerigee0 + argPerigeeRate * seconds
        val meanAnomaly = meanAnomaly0 + meanAnomalyRate * seconds + 2 * PI * decay * days * days

        // Kepler's equation, by Newton's method.
        var eccentricAnomaly = meanAnomaly
        repeat(12) {
            eccentricAnomaly -= (eccentricAnomaly - eccentricity * sin(eccentricAnomaly) - meanAnomaly) /
                (1 - eccentricity * cos(eccentricAnomaly))
        }
        val trueAnomaly = atan2(
            sqrt(1 - eccentricity * eccentricity) * sin(eccentricAnomaly),
            cos(eccentricAnomaly) - eccentricity
        )
        val radius = a * (1 - eccentricity * cos(eccentricAnomaly))
        val u = argPerigee + trueAnomaly
        val cosI = cos(inclination)
        return doubleArrayOf(
            radius * (cos(raan) * cos(u) - sin(raan) * sin(u) * cosI),
            radius * (sin(raan) * cos(u) + cos(raan) * sin(u) * cosI),
            radius * sin(u) * sin(inclination),
        )
    }

    /** Position in kilometres in the frame fixed to the Earth. */
    private fun positionEarthFixed(timeMs: Long): DoubleArray {
        val p = positionInertial(timeMs)
        val turn = earthRotation(timeMs)
        return doubleArrayOf(
            p[0] * cos(turn) + p[1] * sin(turn),
            -p[0] * sin(turn) + p[1] * cos(turn),
            p[2],
        )
    }

    /** The point on the ground straight below the satellite, and its height above it. */
    fun subPoint(timeMs: Long): SubPoint {
        val p = positionEarthFixed(timeMs)
        val lon = atan2(p[1], p[0])
        val fromAxis = sqrt(p[0] * p[0] + p[1] * p[1])
        // Latitude on the flattened Earth, by iteration.
        val e2 = FLATTENING * (2 - FLATTENING)
        var lat = atan2(p[2], fromAxis)
        var curvature = WGS84_RADIUS_KM
        repeat(5) {
            curvature = WGS84_RADIUS_KM / sqrt(1 - e2 * sin(lat) * sin(lat))
            lat = atan2(p[2] + curvature * e2 * sin(lat), fromAxis)
        }
        val altitude = fromAxis / cos(lat) - curvature
        return SubPoint(GeoPoint(Math.toDegrees(lat), Math.toDegrees(lon)), altitude)
    }

    /** The satellite as seen from [observer], who is taken to stand at sea level. */
    fun look(observer: GeoPoint, timeMs: Long): Look {
        val range = rangeVector(observer, timeMs)
        val distance = length(range)
        val before = length(rangeVector(observer, timeMs - 500))
        val after = length(rangeVector(observer, timeMs + 500))

        val lat = Math.toRadians(observer.lat)
        val lon = Math.toRadians(observer.lon)
        val east = -sin(lon) * range[0] + cos(lon) * range[1]
        val north = -sin(lat) * cos(lon) * range[0] - sin(lat) * sin(lon) * range[1] +
            cos(lat) * range[2]
        val up = cos(lat) * cos(lon) * range[0] + cos(lat) * sin(lon) * range[1] +
            sin(lat) * range[2]
        return Look(
            azimuthDeg = (Math.toDegrees(atan2(east, north)) + 360) % 360,
            elevationDeg = Math.toDegrees(asin(up / distance)),
            rangeKm = distance,
            rangeRateKmPerS = after - before,
        )
    }

    private fun rangeVector(observer: GeoPoint, timeMs: Long): DoubleArray {
        val satellite = positionEarthFixed(timeMs)
        val lat = Math.toRadians(observer.lat)
        val lon = Math.toRadians(observer.lon)
        val e2 = FLATTENING * (2 - FLATTENING)
        val curvature = WGS84_RADIUS_KM / sqrt(1 - e2 * sin(lat) * sin(lat))
        return doubleArrayOf(
            satellite[0] - curvature * cos(lat) * cos(lon),
            satellite[1] - curvature * cos(lat) * sin(lon),
            satellite[2] - curvature * (1 - e2) * sin(lat),
        )
    }

    /**
     * The passes over [observer] that end after [fromMs] and start before [untilMs], in
     * order. A pass already under way at [fromMs] is included with its true start.
     */
    fun passes(observer: GeoPoint, fromMs: Long, untilMs: Long): List<Pass> {
        val elevation = { t: Long -> look(observer, t).elevationDeg }
        // When the elevation crosses the horizon between two times, to the second.
        fun crossing(below: Long, above: Long): Long {
            var low = below
            var high = above
            while (abs(high - low) > 1000) {
                val mid = (low + high) / 2
                if (elevation(mid) > 0) high = mid else low = mid
            }
            return high
        }

        val passes = ArrayList<Pass>()
        // Start a little early so that a pass under way is seen from its beginning.
        var time = fromMs - 20 * 60_000
        var previous = elevation(time)
        var riseMs: Long? = if (previous > 0) time else null
        while (time < untilMs + 20 * 60_000) {
            val next = time + PASS_STEP_MS
            val current = elevation(next)
            if (previous <= 0 && current > 0) {
                riseMs = crossing(time, next)
            } else if (previous > 0 && current <= 0) {
                val start = riseMs
                val end = crossing(next, time)
                if (start != null && end > fromMs && start < untilMs) {
                    // The highest point, to the second.
                    var best: Long = start
                    var bestElevation = -90.0
                    var t = start
                    while (t <= end) {
                        val e = elevation(t)
                        if (e > bestElevation) {
                            bestElevation = e
                            best = t
                        }
                        t += 1000
                    }
                    passes += Pass(
                        startMs = start,
                        maxMs = best,
                        endMs = end,
                        maxElevationDeg = bestElevation,
                        startAzimuthDeg = look(observer, start).azimuthDeg,
                        maxAzimuthDeg = look(observer, best).azimuthDeg,
                        endAzimuthDeg = look(observer, end).azimuthDeg,
                    )
                }
                riseMs = null
            }
            previous = current
            time = next
        }
        return passes
    }

    companion object {
        // Earth as the element sets assume it (WGS 72).
        private const val MU = 398_600.8             // km^3 / s^2
        private const val EARTH_RADIUS_KM = 6378.135
        private const val J2 = 1.082616e-3
        // Earth as maps use it (WGS 84).
        private const val WGS84_RADIUS_KM = 6378.137
        private const val FLATTENING = 1 / 298.257223563

        // One revolution per day, in radians per second.
        private const val REV_PER_DAY = 2 * PI / 86400
        // A low satellite stays above the horizon for minutes, so no pass slips through.
        private const val PASS_STEP_MS = 30_000L

        /**
         * Reads a two-line element set, with or without the name line in front. Returns
         * null if the text is not one.
         */
        fun parse(text: String): Orbit? {
            val lines = text.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
            val first = lines.indexOfFirst { it.startsWith("1 ") }
            if (first < 0 || first + 1 >= lines.size) return null
            val line1 = lines[first]
            val line2 = lines[first + 1]
            if (!line2.startsWith("2 ") || line1.length < 63 || line2.length < 63) return null
            return try {
                val year = line1.substring(18, 20).trim().toInt().let {
                    if (it < 57) 2000 + it else 1900 + it
                }
                val dayOfYear = line1.substring(20, 32).trim().toDouble()
                val newYear = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                    clear()
                    set(year, Calendar.JANUARY, 1)
                }.timeInMillis
                val meanMotion = line2.substring(52, 63).trim().toDouble() * REV_PER_DAY
                val eccentricity = ("0." + line2.substring(26, 33).trim()).toDouble()
                val inclination = Math.toRadians(line2.substring(8, 16).trim().toDouble())
                Orbit(
                    name = if (first > 0) lines[first - 1].trim() else "",
                    epochMs = newYear + ((dayOfYear - 1) * 86_400_000).toLong(),
                    inclination = inclination,
                    raan0 = Math.toRadians(line2.substring(17, 25).trim().toDouble()),
                    eccentricity = eccentricity,
                    argPerigee0 = Math.toRadians(line2.substring(34, 42).trim().toDouble()),
                    meanAnomaly0 = Math.toRadians(line2.substring(43, 51).trim().toDouble()),
                    meanMotion0 = brouwerMeanMotion(meanMotion, eccentricity, inclination),
                    decay = line1.substring(33, 43).trim().toDouble(),
                )
            } catch (e: NumberFormatException) {
                null
            }
        }

        /**
         * Element sets give the mean motion in a convention (Kozai's) that has part of the
         * flattening effect folded in; this takes it out again.
         */
        private fun brouwerMeanMotion(kozai: Double, eccentricity: Double, inclination: Double): Double {
            val cosI = cos(inclination)
            val shape = 0.75 * J2 * (3 * cosI * cosI - 1) / (1 - eccentricity * eccentricity).pow(1.5)
            val a1 = cbrt(MU / (kozai * kozai))
            val d1 = shape * (EARTH_RADIUS_KM / a1).pow(2)
            val a0 = a1 * (1 - d1 / 3 - d1 * d1 - 134.0 / 81 * d1 * d1 * d1)
            val d0 = shape * (EARTH_RADIUS_KM / a0).pow(2)
            return kozai / (1 + d0)
        }

        /** Angle the Earth has turned (Greenwich mean sidereal time), in radians. */
        private fun earthRotation(timeMs: Long): Double {
            val daysSince2000 = timeMs / 86_400_000.0 - 10957.5   // since 2000-01-01 12:00 UTC
            val centuries = daysSince2000 / 36525
            val degrees = 280.46061837 + 360.98564736629 * daysSince2000 +
                0.000387933 * centuries * centuries
            return Math.toRadians(((degrees % 360) + 360) % 360)
        }

        private fun length(v: DoubleArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
    }
}
