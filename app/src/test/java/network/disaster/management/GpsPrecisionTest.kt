package network.disaster.management

import network.disaster.management.system.GpsBeaconHelper
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsPrecisionTest {
    @Test
    fun testBeaconUsesApproximateNotMeterLevelPrecision() {
        val coords = GpsBeaconHelper.GeoCoordinates(
            latitude = 34.070012345,
            longitude = -118.260012345,
            altitude = 100.0,
            accuracy = 5.0f,
            timestamp = System.currentTimeMillis()
        )
        val beacon = coords.toBeaconString()
        assertTrue("Beacon must not expose ~1 m precision: $beacon", beacon.contains("LOC:34.070,"))
        assertTrue("Beacon must not expose ~1 m precision: $beacon", beacon.contains("-118.260|"))
    }
}
