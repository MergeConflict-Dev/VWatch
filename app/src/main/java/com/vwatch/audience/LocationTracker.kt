package com.vwatch.audience

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import java.util.Locale

/**
 * Where the bag is, for the dashboard map. Runs only during a session, and asks Android
 * for one reading a minute at "balanced power" accuracy: that mostly uses nearby Wi-Fi and
 * mobile towers rather than keeping GPS on, so it adds very little heat or battery drain,
 * and it works indoors in malls where GPS does not.
 *
 * If that gives nothing usable for a while, [tick] takes a single GPS reading as a safety net
 * (see [Config.LOCATION_GPS_FALLBACK_AFTER_MS]).
 *
 * Start and stop from the main thread; [current] can be read from any thread.
 */
class LocationTracker(private val context: Context) {

    private val lm: LocationManager? = context.getSystemService(LocationManager::class.java)
    private val listener = LocationListenerCompat { onLocation(it, provider) }

    @Volatile private var fix: GeoFix? = null
    @Volatile var running = false
        private set
    /** The Android source in use ("fused", "network" or "gps"), for diagnostics. */
    @Volatile var provider: String? = null
        private set

    // GPS safety net, main thread only.
    private var startedMs = 0L
    private var lastGpsMs: Long? = null
    private var gpsCancel: CancellationSignal? = null
    /** Where the latest reading came from, for diagnostics. */
    @Volatile private var fixSource: String? = null

    fun hasPermission(): Boolean =
        granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    /** True when only "approximate location" is allowed: readings are then too rough to use. */
    fun approximateOnly(): Boolean =
        !granted(Manifest.permission.ACCESS_FINE_LOCATION) && granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    /** Starts readings if allowed and location is on. Safe to call again; returns whether it is running. */
    @SuppressLint("MissingPermission") // checked by hasPermission()
    fun start(): Boolean {
        if (running) return true
        val lm = lm ?: return false
        if (!hasPermission() || !LocationManagerCompat.isLocationEnabled(lm)) return false
        val p = GeoFix.pickProvider(
            hasFused = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                LocationManagerCompat.hasProvider(lm, LocationManager.FUSED_PROVIDER),
            networkOn = enabled(lm, LocationManager.NETWORK_PROVIDER),
            gpsOn = enabled(lm, LocationManager.GPS_PROVIDER),
        ) ?: return false
        val request = LocationRequestCompat.Builder(Config.LOCATION_INTERVAL_MS)
            .setQuality(LocationRequestCompat.QUALITY_BALANCED_POWER_ACCURACY)
            .setMinUpdateIntervalMillis(Config.LOCATION_MIN_INTERVAL_MS)
            .build()
        return try {
            // A recent reading another app already made costs nothing; usable() drops it if stale.
            lm.getLastKnownLocation(p)?.let { onLocation(it, p) }
            LocationManagerCompat.requestLocationUpdates(lm, p, request, ContextCompat.getMainExecutor(context), listener)
            provider = p
            startedMs = SystemClock.elapsedRealtime()
            lastGpsMs = null
            running = true
            true
        } catch (e: RuntimeException) { // SecurityException if permission was just revoked; unknown provider
            Log.w(TAG, "Location not started", e)
            false
        }
    }

    fun stop() {
        if (!running) return
        lm?.let { LocationManagerCompat.removeUpdates(it, listener) }
        gpsCancel?.cancel()
        gpsCancel = null
        running = false
    }

    /** Call about once a second while running: takes a single GPS reading when the safety net is due. */
    @SuppressLint("MissingPermission") // fine location checked below
    fun tick() {
        val lm = lm ?: return
        if (!running || gpsCancel != null) return
        val now = SystemClock.elapsedRealtime()
        // A reading counts as usable for 5 minutes, so "none usable now" already means a gap of minutes.
        if (!GeoFix.gpsFallbackDue(current() != null, now - startedMs, lastGpsMs?.let { now - it })) return
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION) || !enabled(lm, LocationManager.GPS_PROVIDER)) return
        lastGpsMs = now
        val cancel = CancellationSignal()
        gpsCancel = cancel
        try {
            // Android stops trying after about 30 seconds and hands back null.
            LocationManagerCompat.getCurrentLocation(lm, LocationManager.GPS_PROVIDER, cancel,
                ContextCompat.getMainExecutor(context)) { l ->
                if (gpsCancel === cancel) gpsCancel = null
                if (l != null) onLocation(l, "gps")
            }
        } catch (e: RuntimeException) {
            gpsCancel = null
            Log.w(TAG, "GPS reading not started", e)
        }
    }

    /** The reading to attach to a record made now, or null. */
    fun current(): GeoFix? = GeoFix.usable(fix, SystemClock.elapsedRealtime())

    /** One line for the diagnostics panel. */
    fun statusText(sessionActive: Boolean): String {
        if (!hasPermission()) return "no location permission"
        if (!running) return if (sessionActive) "location off in phone settings" else "location during sessions"
        val f = fix ?: return "location: waiting"
        val ageS = (SystemClock.elapsedRealtime() - f.elapsedMs) / 1000
        val rough = f.accuracyM > Config.LOCATION_MAX_ACCURACY_M
        val what = when {
            rough && approximateOnly() -> "location approximate only"
            rough -> String.format(Locale.US, "location too rough (±%.0f m)", f.accuracyM)
            else -> String.format(Locale.US, "location ±%.0f m", f.accuracyM)
        }
        val age = if (ageS < 60) "$ageS s" else "${ageS / 60} min"
        return "$what · $age ago · ${fixSource ?: provider}" + if (gpsCancel != null) " · GPS check" else ""
    }

    private fun onLocation(l: Location, source: String?) {
        fixSource = source
        fix = GeoFix(
            lat = l.latitude,
            lon = l.longitude,
            accuracyM = if (l.hasAccuracy()) l.accuracy else Float.NaN,
            elapsedMs = l.elapsedRealtimeNanos / 1_000_000,
        )
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun enabled(lm: LocationManager, provider: String) =
        runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)

    private companion object {
        const val TAG = "VWatch"
    }
}
