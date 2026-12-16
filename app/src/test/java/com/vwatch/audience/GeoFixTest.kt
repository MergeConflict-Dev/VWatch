package com.vwatch.audience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoFixTest {

    private val now = 5_000_000L
    private fun fix(lat: Double = 12.99753, lon: Double = 77.69591, acc: Float = 45f, at: Long = now - 20_000) =
        GeoFix(lat, lon, acc, at)

    @Test
    fun recentGoodFixIsUsed() {
        val f = fix()
        assertSame(f, GeoFix.usable(f, now))
    }

    @Test
    fun staleFixIsDropped() {
        assertTrue(GeoFix.usable(fix(at = now - Config.LOCATION_MAX_AGE_MS), now) != null)
        assertNull(GeoFix.usable(fix(at = now - Config.LOCATION_MAX_AGE_MS - 1), now))
        assertNull(GeoFix.usable(fix(at = now + 60_000), now)) // from the future: clock confusion
        assertNull(GeoFix.usable(null, now))
    }

    @Test
    fun roughOrUnknownAccuracyIsDropped() {
        assertNull(GeoFix.usable(fix(acc = 2000f), now)) // "approximate location"
        assertNull(GeoFix.usable(fix(acc = Float.NaN), now)) // phone gave no accuracy
        assertNull(GeoFix.usable(fix(acc = 0f), now))
        assertTrue(GeoFix.usable(fix(acc = Config.LOCATION_MAX_ACCURACY_M), now) != null)
    }

    @Test
    fun impossiblePositionsAreDropped() {
        assertNull(GeoFix.usable(fix(lat = 0.0, lon = 0.0), now))
        assertNull(GeoFix.usable(fix(lat = 91.0), now))
        assertNull(GeoFix.usable(fix(lon = -181.0), now))
        assertNull(GeoFix.usable(fix(lat = Double.NaN), now))
    }

    @Test
    fun coordinatesAreRoundedToAbout11m() {
        val f = fix(lat = 12.99756, lon = -77.69544)
        assertEquals(12.9976, f.roundedLat, 0.0)
        assertEquals(-77.6954, f.roundedLon, 0.0)
    }

    @Test
    fun gpsSafetyNetOnlyWhenNothingUsableForAWhile() {
        val after = Config.LOCATION_GPS_FALLBACK_AFTER_MS
        val every = Config.LOCATION_GPS_FALLBACK_EVERY_MS
        assertFalse(GeoFix.gpsFallbackDue(hasUsable = true, sinceStartMs = after * 10, sinceLastGpsMs = null))
        assertFalse(GeoFix.gpsFallbackDue(hasUsable = false, sinceStartMs = after - 1, sinceLastGpsMs = null))
        assertTrue(GeoFix.gpsFallbackDue(hasUsable = false, sinceStartMs = after, sinceLastGpsMs = null))
        assertFalse(GeoFix.gpsFallbackDue(hasUsable = false, sinceStartMs = after * 10, sinceLastGpsMs = every - 1))
        assertTrue(GeoFix.gpsFallbackDue(hasUsable = false, sinceStartMs = after * 10, sinceLastGpsMs = every))
    }

    @Test
    fun lowPowerSourceIsPreferred() {
        assertEquals("fused", GeoFix.pickProvider(hasFused = true, networkOn = true, gpsOn = true))
        assertEquals("network", GeoFix.pickProvider(hasFused = false, networkOn = true, gpsOn = true))
        assertEquals("gps", GeoFix.pickProvider(hasFused = false, networkOn = false, gpsOn = true))
        assertNull(GeoFix.pickProvider(hasFused = false, networkOn = false, gpsOn = false))
    }
}
