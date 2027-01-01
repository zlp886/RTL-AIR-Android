package com.example.zlprtl.iss

import com.example.zlprtl.sdr.GeoPoint
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitTest {

    private fun distance(a: DoubleArray, x: Double, y: Double, z: Double) =
        sqrt((a[0] - x) * (a[0] - x) + (a[1] - y) * (a[1] - y) + (a[2] - z) * (a[2] - z))

    /**
     * The first satellite of the standard SGP4 verification set, with the positions the
     * reference implementation gives. This model leaves out SGP4's short-period terms, so
     * it is only expected to come close: for this unusually eccentric orbit, within a few
     * tens of kilometres of a point 7000 to 9000 km from the Earth's centre.
     */
    @Test
    fun matchesSgp4Reference() {
        val orbit = Orbit.parse(
            "1 00005U 58002B   00179.78495062  .00000023  00000-0  28098-4 0  4753\n" +
                "2 00005  34.2682 348.7242 1859667 331.7664  19.3264 10.82419157413667"
        )
        assertNotNull(orbit)
        orbit!!
        val atEpoch = orbit.positionInertial(orbit.epochMs)
        val error0 = distance(atEpoch, 7022.46529266, -1400.08296755, 0.03995155)
        val later = orbit.positionInertial(orbit.epochMs + 360 * 60_000)
        val error360 = distance(later, -7154.03120202, -3783.17682504, -3536.19412294)
        println("error at epoch %.1f km, after 360 min %.1f km".format(error0, error360))
        assertTrue("at epoch: $error0 km", error0 < 40)
        assertTrue("after 360 minutes: $error360 km", error360 < 60)
    }

    // An element set of the International Space Station.
    private val iss = Orbit.parse(
        "ISS (ZARYA)\n" +
            "1 25544U 98067A   24001.50000000  .00016717  00000-0  10270-3 0  9005\n" +
            "2 25544  51.6400 100.0000 0005000  90.0000 270.0000 15.50000000430000"
    )!!

    @Test
    fun spaceStationOrbitLooksRight() {
        assertEquals("ISS (ZARYA)", iss.name)
        assertEquals(92.9, iss.periodMinutes, 0.2)
        var north = 0.0
        var south = 0.0
        for (minute in 0 until 200) {
            val point = iss.subPoint(iss.epochMs + minute * 60_000L)
            assertTrue("altitude ${point.altitudeKm}", point.altitudeKm in 380.0..450.0)
            north = maxOf(north, point.position.lat)
            south = minOf(south, point.position.lat)
        }
        // It reaches as far north and south as its orbit is tilted.
        assertEquals(51.7, north, 0.6)
        assertEquals(-51.7, south, 0.6)
    }

    @Test
    fun passesOverTokyo() {
        val tokyo = GeoPoint(35.68, 139.76)
        val from = iss.epochMs
        val passes = iss.passes(tokyo, from, from + 3 * 86_400_000L)
        println("${passes.size} passes, best ${passes.maxOf { it.maxElevationDeg }.toInt()} degrees")
        // The station comes over a place at this latitude several times a day.
        assertTrue("${passes.size} passes", passes.size in 9..24)
        for (pass in passes) {
            assertTrue(pass.startMs < pass.maxMs && pass.maxMs < pass.endMs)
            assertTrue("lasts ${(pass.endMs - pass.startMs) / 1000} s", pass.endMs - pass.startMs < 12 * 60_000)
            assertTrue(pass.maxElevationDeg > 0 && pass.maxElevationDeg <= 90)
            // On the horizon at both ends, highest in between.
            assertEquals(0.0, iss.look(tokyo, pass.startMs).elevationDeg, 0.2)
            assertEquals(0.0, iss.look(tokyo, pass.endMs).elevationDeg, 0.2)
            assertEquals(pass.maxElevationDeg, iss.look(tokyo, pass.maxMs).elevationDeg, 1e-9)
            // Approaching until the highest point, receding after it.
            assertTrue(iss.look(tokyo, pass.startMs + 5000).rangeRateKmPerS < 0)
            assertTrue(iss.look(tokyo, pass.endMs - 5000).rangeRateKmPerS > 0)
            assertTrue(abs(iss.look(tokyo, pass.maxMs).rangeRateKmPerS) < 0.2)
        }
        // On 437.55 MHz the signal starts up to 10 kHz high.
        val high = passes.maxBy { it.maxElevationDeg }
        val doppler = iss.look(tokyo, high.startMs + 5000).dopplerHz(437_550_000.0)
        assertTrue("Doppler $doppler Hz", doppler in 7000.0..11000.0)
    }

    @Test
    fun rejectsTextThatIsNotAnElementSet() {
        assertNull(Orbit.parse(""))
        assertNull(Orbit.parse("<html>not found</html>"))
        assertNull(Orbit.parse("1 25544U 98067A\n2 25544"))
    }
}
