package com.vwatch.audience

import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes one session's anonymous logs as CSV, and queues the same records in
 * [outbox] for upload when a server is set (null = save on the phone only):
 *  - tracks.csv  one row per person-track (numbers only), with the bag's rough location
 *  - health.csv  battery, heat, fps and counts every [Config.HEALTH_LOG_INTERVAL_MS]
 *  - summary.txt totals written when the session stops
 * Every row is flushed immediately so a crash or a dead battery loses at most one row.
 */
class SessionLogger(val dir: File, private val sessionId: String, private val outbox: Outbox? = null) {

    private val tracks: BufferedWriter
    private val health: BufferedWriter
    /** Records not queued for upload because the phone's clock was wrong. */
    var skippedBadClock = 0
        private set
    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)

    init {
        dir.mkdirs()
        tracks = File(dir, "tracks.csv").bufferedWriter()
        health = File(dir, "health.csv").bufferedWriter()
        tracks.write(
            "session_id,track_id,start_time,start_ms,end_ms,duration_ms,frames,facing_frames,facing_ms," +
                "is_viewer,positive_reaction,max_face_px,min_distance_m,max_distance_m,mean_abs_yaw,min_abs_yaw," +
                "max_smile_facing,mean_sharpness,max_sharpness,lens,gender,male_prob,gender_samples,age_band,age_conf," +
                Config.AGE_BANDS.joinToString(",") { "p_age_$it" } + ",lat,lon,location_accuracy_m\n"
        )
        health.write(
            "session_id,time,time_ms,battery_pct,charging,battery_temp_c,thermal_status,thermal_headroom," +
                "analysis_fps,avg_inference_ms,mean_luma,faces_now,ots_total,viewers_total,positive_total," +
                "lens,zoom_ratio,bag_mode,target_fps,rate_mode,lat,lon,location_accuracy_m\n"
        )
        tracks.flush()
        health.flush()
    }

    @Synchronized
    fun logTrack(t: AudienceTracker.TrackSummary, lens: String, at: GeoFix? = null) {
        tracks.write(
            listOf(
                sessionId, t.trackId, iso.format(Date(t.startMs)), t.startMs, t.endMs, t.durationMs,
                t.frames, t.facingFrames, t.facingMs, t.isViewer, t.positiveReaction,
                fmt(t.maxFacePx), t.minDistanceM?.let { fmt(it) } ?: "", t.maxDistanceM?.let { fmt(it) } ?: "",
                fmt(t.meanAbsYaw), fmt(t.minAbsYaw),
                fmt(t.maxSmileWhileFacing), fmt(t.meanSharpness), fmt(t.maxSharpness), lens,
                t.gender ?: "", t.maleProb?.let { fmt(it) } ?: "", t.genderSamples,
                t.ageBand ?: "", t.ageConfidence?.let { fmt(it) } ?: "",
                *Array(Config.AGE_BANDS.size) { k -> t.ageProbs?.let { fmt(it[k]) } ?: "" },
                *place(at),
            ).joinToString(",") + "\n"
        )
        tracks.flush()
        if (outbox != null) {
            val json = UploadFormat.track(sessionId, t, lens, System.currentTimeMillis(), at)
            if (json != null) outbox.addTrack(json) else skippedBadClock++
        }
    }

    @Synchronized
    fun logHealth(
        h: DeviceHealth.Snapshot, fps: Double, avgInferenceMs: Double, meanLuma: Double,
        facesNow: Int, ots: Int, viewers: Int, positive: Int, lens: String, zoom: Float, bagMode: Boolean,
        targetFps: Int, rateMode: String, at: GeoFix? = null,
    ) {
        health.write(
            listOf(
                sessionId, iso.format(Date(h.timeMs)), h.timeMs, h.batteryPct, h.charging, fmt(h.batteryTempC),
                DeviceHealth.thermalName(h.thermalStatus), h.thermalHeadroom?.let { fmt(it) } ?: "",
                fmt(fps), fmt(avgInferenceMs), fmt(meanLuma), facesNow, ots, viewers, positive,
                lens, fmt(zoom), bagMode, targetFps, rateMode, *place(at),
            ).joinToString(",") + "\n"
        )
        health.flush()
        if (outbox != null) {
            val json = UploadFormat.health(
                sessionId, h, DeviceHealth.thermalName(h.thermalStatus), fps, meanLuma, System.currentTimeMillis(), at,
            )
            if (json != null) outbox.addHealth(json) else skippedBadClock++
        }
    }

    @Synchronized
    fun finish(summary: String) {
        File(dir, "summary.txt").writeText(summary)
        tracks.close()
        health.close()
    }

    private fun place(at: GeoFix?): Array<Any> = if (at == null) arrayOf("", "", "") else arrayOf(
        String.format(Locale.US, "%.4f", at.roundedLat), String.format(Locale.US, "%.4f", at.roundedLon),
        String.format(Locale.US, "%.0f", at.accuracyM),
    )

    private fun fmt(v: Float) = String.format(Locale.US, "%.3f", v)
    private fun fmt(v: Double) = String.format(Locale.US, "%.3f", v)
}

/** Running totals for summary.txt. Use from the analysis thread only. */
class SessionStats(private val startMs: Long, private val startHealth: DeviceHealth.Snapshot) {
    private var frames = 0L
    private var inferenceSumMs = 0L
    private var lumaSum = 0.0
    private var maxTempC = startHealth.batteryTempC
    private var worstThermal = startHealth.thermalStatus
    private var peakHeadroom: Float? = startHealth.thermalHeadroom

    fun onFrame(f: FrameResult) {
        frames++
        inferenceSumMs += f.inferenceMs
        lumaSum += f.meanLuma
    }

    fun onHealth(h: DeviceHealth.Snapshot) {
        if (!h.batteryTempC.isNaN() && (maxTempC.isNaN() || h.batteryTempC > maxTempC)) maxTempC = h.batteryTempC
        if (h.thermalStatus > worstThermal) worstThermal = h.thermalStatus
        val hr = h.thermalHeadroom
        if (hr != null && (peakHeadroom == null || hr > peakHeadroom!!)) peakHeadroom = hr
    }

    fun summary(endMs: Long, endHealth: DeviceHealth.Snapshot, t: AudienceTracker, sessionId: String): String {
        onHealth(endHealth)
        val hours = (endMs - startMs) / 3_600_000.0
        val seconds = (endMs - startMs) / 1000.0
        val drop = startHealth.batteryPct - endHealth.batteryPct
        val viewRate = if (t.otsTotal > 0) 100.0 * t.viewersTotal / t.otsTotal else 0.0
        fun f(v: Double) = String.format(Locale.US, "%.2f", v)
        return buildString {
            appendLine("session_id=$sessionId")
            appendLine("start=${Date(startMs)}")
            appendLine("end=${Date(endMs)}")
            appendLine("duration_min=${f(seconds / 60)}")
            appendLine()
            appendLine("ots_total=${t.otsTotal}")
            appendLine("viewers_total=${t.viewersTotal}")
            appendLine("view_rate_pct=${f(viewRate)}")
            appendLine("positive_reactions=${t.positiveTotal}")
            appendLine("male_ots=${t.maleOts}")
            appendLine("female_ots=${t.femaleOts}")
            appendLine("male_viewers=${t.maleViewers}")
            appendLine("female_viewers=${t.femaleViewers}")
            // Age mix: sums of each person's band probabilities, so not whole numbers.
            appendLine("age_estimated_ots=${t.ageEstimatedOts}")
            appendLine("age_estimated_viewers=${t.ageEstimatedViewers}")
            Config.AGE_BANDS.forEachIndexed { i, band ->
                appendLine("age_${band}_ots=${f(t.otsByAge[i])}")
                appendLine("age_${band}_viewers=${f(t.viewersByAge[i])}")
            }
            appendLine("flicker_tracks_ignored=${t.flickerTotal}")
            appendLine("untracked_detections=${t.untrackedDetections}")
            appendLine("id_changes_merged=${t.reidMerges}")
            appendLine("blank_detections_ignored=${t.blankRejected}")
            appendLine()
            appendLine("frames_analysed=$frames")
            appendLine("avg_fps=${f(if (seconds > 0) frames / seconds else 0.0)}")
            appendLine("avg_inference_ms=${f(if (frames > 0) inferenceSumMs.toDouble() / frames else 0.0)}")
            appendLine("avg_luma=${f(if (frames > 0) lumaSum / frames else 0.0)}")
            appendLine()
            appendLine("battery_start_pct=${startHealth.batteryPct}")
            appendLine("battery_end_pct=${endHealth.batteryPct}")
            appendLine("charging_at_end=${endHealth.charging}")
            appendLine("battery_drop_pct_per_hour=${f(if (hours > 0) drop / hours else 0.0)}")
            appendLine("max_battery_temp_c=$maxTempC")
            appendLine("worst_thermal_status=${DeviceHealth.thermalName(worstThermal)}")
            appendLine("peak_thermal_headroom=${peakHeadroom ?: "n/a"}")
        }
    }
}
