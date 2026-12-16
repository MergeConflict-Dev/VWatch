package com.vwatch.audience

import kotlin.math.roundToLong

/**
 * One location reading of the bag, reduced to what the logs need. Plain Kotlin, no
 * Android classes, so it is unit-tested.
 *
 * [elapsedMs] is on the phone's since-boot clock (SystemClock.elapsedRealtime), which
 * keeps counting when the wall clock is changed.
 */
data class GeoFix(val lat: Double, val lon: Double, val accuracyM: Float, val elapsedMs: Long) {

    /** Latitude and longitude rounded to 4 decimals (about 11 m): finer would be false precision. */
    val roundedLat: Double get() = round4(lat)
    val roundedLon: Double get() = round4(lon)

    companion object {
        /**
         * The fix to attach to a record made now, or null when there is none worth using:
         * too old, too rough (an "approximate location" or a cell-tower-only guess), or
         * not a real position.
         */
        fun usable(
            fix: GeoFix?,
            nowElapsedMs: Long,
            maxAgeMs: Long = Config.LOCATION_MAX_AGE_MS,
            maxAccuracyM: Float = Config.LOCATION_MAX_ACCURACY_M,
        ): GeoFix? {
            fix ?: return null
            val age = nowElapsedMs - fix.elapsedMs
            if (age > maxAgeMs || age < -1000) return null
            if (!fix.accuracyM.isFinite() || fix.accuracyM <= 0f || fix.accuracyM > maxAccuracyM) return null
            if (!fix.lat.isFinite() || !fix.lon.isFinite()) return null
            if (fix.lat !in -90.0..90.0 || fix.lon !in -180.0..180.0) return null
            if (fix.lat == 0.0 && fix.lon == 0.0) return null // "no position" from some phones
            return fix
        }

        /** Android location source to use: the low-power ones first. Null = location is off. */
        fun pickProvider(hasFused: Boolean, networkOn: Boolean, gpsOn: Boolean): String? = when {
            hasFused -> "fused"
            networkOn -> "network"
            gpsOn -> "gps"
            else -> null
        }

        /**
         * Whether to take one GPS reading now: running for at least [afterMs], no usable
         * reading at the moment, and no GPS reading in the last [everyMs].
         */
        fun gpsFallbackDue(
            hasUsable: Boolean, sinceStartMs: Long, sinceLastGpsMs: Long?,
            afterMs: Long = Config.LOCATION_GPS_FALLBACK_AFTER_MS,
            everyMs: Long = Config.LOCATION_GPS_FALLBACK_EVERY_MS,
        ): Boolean = !hasUsable && sinceStartMs >= afterMs && (sinceLastGpsMs == null || sinceLastGpsMs >= everyMs)

        fun round4(v: Double): Double = (v * 10_000).roundToLong() / 10_000.0
    }
}
