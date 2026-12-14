package com.vwatch.audience

import kotlin.math.abs

/**
 * Turns per-frame face detections into audience counts.
 *
 * - OTS (opportunity to see): a tracked face that lasts at least [minFramesForOts] frames.
 * - Viewer: an OTS whose cumulative facing time reaches [viewDwellMs].
 * - Positive reaction: a viewer whose smile score reached [smileThreshold] while facing.
 *
 * Holds only numbers per ML Kit tracking ID, never images. Not thread-safe:
 * call from one thread (the analysis thread).
 */
class AudienceTracker(
    private val yawLimit: Float = Config.YAW_LIMIT_DEG,
    private val pitchLimit: Float = Config.PITCH_LIMIT_DEG,
    private val viewDwellMs: Long = Config.VIEW_DWELL_MS,
    private val trackTimeoutMs: Long = Config.TRACK_TIMEOUT_MS,
    private val maxFrameGapMs: Long = Config.MAX_FRAME_GAP_MS,
    private val minFramesForOts: Int = Config.MIN_FRAMES_FOR_OTS,
    private val smileThreshold: Float = Config.SMILE_THRESHOLD,
    /** Face width fraction -> metres, or null when not calibrated. */
    private val distanceOf: (Float) -> Float? = { null },
) {
    private class Track(val id: Int, val firstSeenMs: Long) {
        var lastSeenMs = firstSeenMs
        var frames = 0
        var facingFrames = 0
        var facingMs = 0L
        var isViewer = false
        var positive = false
        var maxWidthFraction = 0f
        var minWidthFraction = Float.MAX_VALUE
        var maxWidthPx = 0f
        var sumAbsYaw = 0.0
        var minAbsYaw = Float.MAX_VALUE
        var maxSmile = 0f
        var sumSharpness = 0.0
        var maxSharpness = 0.0
    }

    /** One finished track, as written to tracks.csv. */
    data class TrackSummary(
        val trackId: Int,
        val startMs: Long,
        val endMs: Long,
        val frames: Int,
        val facingFrames: Int,
        val facingMs: Long,
        val isViewer: Boolean,
        val positiveReaction: Boolean,
        val maxFacePx: Float,
        /** Closest approach (largest face). */
        val minDistanceM: Float?,
        /** Farthest point seen (smallest face): the detection range. */
        val maxDistanceM: Float?,
        val meanAbsYaw: Float,
        val minAbsYaw: Float,
        val maxSmileWhileFacing: Float,
        val meanSharpness: Double,
        val maxSharpness: Double,
    ) {
        val durationMs: Long get() = endMs - startMs
    }

    private val active = HashMap<Int, Track>()

    var otsTotal = 0; private set
    var viewersTotal = 0; private set
    var positiveTotal = 0; private set
    /** Tracks too short to count: false detections or faces seen for a blink. */
    var flickerTotal = 0; private set
    /** Detections ML Kit returned without a tracking ID (not counted). */
    var untrackedDetections = 0L; private set
    var facesNow = 0; private set
    var facingNow = 0; private set

    fun isFacing(f: FaceObs): Boolean = abs(f.yaw) <= yawLimit && abs(f.pitch) <= pitchLimit

    /** IDs of tracks on screen now that already count as viewers. */
    fun activeViewerIds(): Set<Int> = active.values.filter { it.isViewer }.map { it.id }.toSet()

    /** Feed one frame. Returns tracks that ended (timed out) on this frame. */
    fun update(frame: FrameResult): List<TrackSummary> {
        val now = frame.timestampMs
        facesNow = frame.faces.size
        facingNow = 0
        for (f in frame.faces) {
            val id = f.trackingId
            if (id == null) {
                untrackedDetections++
                continue
            }
            val t = active.getOrPut(id) { Track(id, now) }
            val dt = if (t.frames == 0) 0L else (now - t.lastSeenMs).coerceIn(0L, maxFrameGapMs)
            t.frames++
            t.lastSeenMs = now

            val absYaw = abs(f.yaw)
            t.sumAbsYaw += absYaw
            if (absYaw < t.minAbsYaw) t.minAbsYaw = absYaw
            val wf = frame.widthFraction(f)
            if (wf > t.maxWidthFraction) t.maxWidthFraction = wf
            if (wf > 0f && wf < t.minWidthFraction) t.minWidthFraction = wf
            if (f.width > t.maxWidthPx) t.maxWidthPx = f.width
            t.sumSharpness += f.sharpness
            if (f.sharpness > t.maxSharpness) t.maxSharpness = f.sharpness

            if (isFacing(f)) {
                facingNow++
                t.facingFrames++
                t.facingMs += dt
                val s = f.smile
                if (s != null && s > t.maxSmile) t.maxSmile = s
            }

            if (t.frames == minFramesForOts) otsTotal++
            if (!t.isViewer && t.frames >= minFramesForOts && t.facingMs >= viewDwellMs) {
                t.isViewer = true
                viewersTotal++
            }
            if (t.isViewer && !t.positive && t.maxSmile >= smileThreshold) {
                t.positive = true
                positiveTotal++
            }
        }
        return expire(now)
    }

    /** Close tracks not seen for longer than the timeout. */
    fun expire(now: Long): List<TrackSummary> {
        val ended = active.values.filter { now - it.lastSeenMs > trackTimeoutMs }
        return ended.mapNotNull { active.remove(it.id); finalize(it) }
    }

    /** Close every open track (end of session). */
    fun finishAll(): List<TrackSummary> {
        val all = active.values.toList()
        active.clear()
        return all.mapNotNull { finalize(it) }
    }

    private fun finalize(t: Track): TrackSummary? {
        if (t.frames < minFramesForOts) {
            flickerTotal++
            return null
        }
        return TrackSummary(
            trackId = t.id,
            startMs = t.firstSeenMs,
            endMs = t.lastSeenMs,
            frames = t.frames,
            facingFrames = t.facingFrames,
            facingMs = t.facingMs,
            isViewer = t.isViewer,
            positiveReaction = t.positive,
            maxFacePx = t.maxWidthPx,
            minDistanceM = if (t.maxWidthFraction > 0f) distanceOf(t.maxWidthFraction) else null,
            maxDistanceM = if (t.minWidthFraction < Float.MAX_VALUE) distanceOf(t.minWidthFraction) else null,
            meanAbsYaw = (t.sumAbsYaw / t.frames).toFloat(),
            minAbsYaw = t.minAbsYaw,
            maxSmileWhileFacing = t.maxSmile,
            meanSharpness = t.sumSharpness / t.frames,
            maxSharpness = t.maxSharpness,
        )
    }
}
