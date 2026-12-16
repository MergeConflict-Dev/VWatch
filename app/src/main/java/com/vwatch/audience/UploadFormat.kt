package com.vwatch.audience

import java.util.Locale

/**
 * Builds the JSON that the backend's POST /v1/ingest accepts (backend/app/schemas.py).
 * Values the server would reject are fixed or left out here, so one bad number
 * cannot block a whole batch. Plain Kotlin, no Android classes, so it is unit-tested.
 */
object UploadFormat {
    /** The server rejects times before 2024-01-01 (a phone with an unset clock). */
    const val EARLIEST_MS = 1_704_067_200_000L
    private const val FUTURE_SLACK_MS = 24 * 3600 * 1000L
    private const val MAX_DISTANCE_M = 100f

    fun timeOk(ms: Long, now: Long): Boolean = ms in EARLIEST_MS..(now + FUTURE_SLACK_MS)

    /** One finished track, or null when the phone's clock makes its times unusable. */
    fun track(sessionId: String, t: AudienceTracker.TrackSummary, lens: String, now: Long, at: GeoFix? = null): String? {
        if (!timeOk(t.startMs, now) || !timeOk(t.endMs, now) || t.endMs < t.startMs) return null
        return obj(at,
            "session_id" to sessionId.take(64),
            "track_id" to t.trackId.coerceAtLeast(0),
            "start_ms" to t.startMs,
            "end_ms" to t.endMs,
            "facing_ms" to t.facingMs.coerceIn(0L, t.durationMs + 1000),
            "is_viewer" to t.isViewer,
            "positive_reaction" to t.positiveReaction,
            "min_distance_m" to distance(t.minDistanceM),
            "max_distance_m" to distance(t.maxDistanceM),
            "mean_abs_yaw" to t.meanAbsYaw.coerceIn(0f, 180f),
            "mean_sharpness" to t.meanSharpness.coerceAtLeast(0.0),
            "lens" to lens.take(16),
            "gender" to t.gender?.takeIf { it == "male" || it == "female" },
            "age_band" to t.ageBand?.takeIf { it in Config.AGE_BANDS },
            // A non-finite value would make the server refuse the whole batch, so drop the list instead.
            "age_probs" to t.ageProbs?.takeIf { p -> p.size == Config.AGE_BANDS.size && p.all { it.isFinite() } }
                ?.map { it.coerceIn(0f, 1f) },
        )
    }

    /** One health sample, or null when the phone's clock is unusable. */
    fun health(
        sessionId: String, h: DeviceHealth.Snapshot, thermalName: String, fps: Double, meanLuma: Double, now: Long,
        at: GeoFix? = null,
    ): String? {
        if (!timeOk(h.timeMs, now)) return null
        return obj(at,
            "session_id" to sessionId.take(64),
            "time_ms" to h.timeMs,
            "battery_pct" to h.batteryPct.takeIf { it in 0..100 },
            "charging" to h.charging,
            "battery_temp_c" to h.batteryTempC.takeIf { it in -40f..120f },
            "thermal_status" to thermalName.take(16),
            "thermal_headroom" to h.thermalHeadroom?.takeIf { it in 0f..10f },
            "fps" to fps.takeIf { it in 0.0..240.0 },
            "mean_luma" to meanLuma.takeIf { it in 0.0..255.0 },
        )
    }

    /** The request body for a batch of already-encoded records. */
    fun body(tracks: List<String>, health: List<String>): String =
        "{\"tracks\":[" + tracks.joinToString(",") + "],\"health\":[" + health.joinToString(",") + "]}"

    private fun distance(m: Float?): Float? = m?.takeIf { it in 0f..MAX_DISTANCE_M }

    /** A JSON object; "lat" and "lon" are added only when there is a location, so older servers see no change. */
    private fun obj(at: GeoFix?, vararg fields: Pair<String, Any?>): String {
        val all = if (at == null) fields.toList() else fields.toList() + listOf(
            "lat" to Coordinate(at.roundedLat.coerceIn(-90.0, 90.0)),
            "lon" to Coordinate(at.roundedLon.coerceIn(-180.0, 180.0)),
        )
        return all.joinToString(",", "{", "}") { (k, v) -> quote(k) + ":" + value(v) }
    }

    /** Latitude or longitude: written with 4 decimals, not the 3 used for other numbers. */
    private class Coordinate(val v: Double)

    private fun value(v: Any?): String = when (v) {
        null -> "null"
        is Boolean, is Int, is Long -> v.toString()
        is Float -> if (v.isFinite()) String.format(Locale.US, "%.3f", v) else "null"
        is Double -> if (v.isFinite()) String.format(Locale.US, "%.3f", v) else "null"
        is String -> quote(v)
        is List<*> -> v.joinToString(",", "[", "]") { value(it) }
        is Coordinate -> String.format(Locale.US, "%.4f", v.v)
        else -> error("unsupported JSON value: ${v::class}")
    }

    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append(String.format(Locale.US, "\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }
}
