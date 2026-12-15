package com.vwatch.audience

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Turns per-frame face detections into audience counts.
 *
 * - OTS (opportunity to see): a tracked face seen in at least [minFramesForOts] frames,
 *   and in at least [minHitRatio] of the frames since it first appeared. The ratio
 *   rejects phantom faces the detector sees for one frame at a time (common on dark
 *   or blank scenes), which would otherwise build up frames through re-identification.
 * - Viewer: an OTS whose cumulative facing time reaches [viewDwellMs].
 * - Positive reaction: a viewer whose smile score reached [smileThreshold] while facing.
 *
 * ML Kit sometimes gives the same face a new tracking ID mid-look (after a
 * missed frame or a fast head turn). Counting by ML Kit ID alone would count one
 * person several times, so each track is a "person" with its own number, and a new
 * ML Kit ID that appears where a recently lost face was, at a similar size, is
 * joined to that person instead of starting a new one ([reidMerges] counts these).
 *
 * Gender: each person collects up to [genderSamples] readings of P(perceived male)
 * from the on-phone model; when the track ends, the average decides male (at or
 * above [maleAt]), female (at or below [femaleAt]) or unknown (too few readings,
 * or the model was unsure). Totals count only people who counted as OTS.
 *
 * Age: the same readings carry P(each age band), averaged per person. The crowd's
 * age mix adds up those averaged probabilities ([otsByAge], [viewersByAge]): on
 * FairFace this tracks the true mix within about 3 points, while counting only
 * confident answers loses most people in their 30s and 40s. The likeliest band is
 * kept per person for the logs.
 *
 * Holds only numbers per track, never images. Not thread-safe:
 * call from one thread (the analysis thread).
 */
class AudienceTracker(
    private val yawLimit: Float = Config.YAW_LIMIT_DEG,
    private val pitchLimit: Float = Config.PITCH_LIMIT_DEG,
    private val viewDwellMs: Long = Config.VIEW_DWELL_MS,
    private val trackTimeoutMs: Long = Config.TRACK_TIMEOUT_MS,
    private val maxFrameGapMs: Long = Config.MAX_FRAME_GAP_MS,
    private val minFramesForOts: Int = Config.MIN_FRAMES_FOR_OTS,
    private val minHitRatio: Float = Config.MIN_HIT_RATIO,
    /** Faces with less detail than this (Laplacian variance) are phantoms on blank or dark scenes. */
    private val minSharpness: Double = Config.MIN_FACE_SHARPNESS,
    private val genderSamples: Int = Config.FACE_MODEL_SAMPLES_PER_TRACK,
    private val genderMinSamples: Int = Config.FACE_MODEL_MIN_SAMPLES,
    private val maleAt: Float = Config.GENDER_MALE_AT,
    private val femaleAt: Float = Config.GENDER_FEMALE_AT,
    private val smileThreshold: Float = Config.SMILE_THRESHOLD,
    /** How far a lost face may move before reappearing, in face widths. */
    private val reidMaxShift: Float = Config.REID_MAX_SHIFT_FACES,
    /** Largest size change (bigger / smaller face width) for a reappearing face. */
    private val reidMaxSizeRatio: Float = Config.REID_MAX_SIZE_RATIO,
    /** Face width fraction -> metres, or null when not calibrated. */
    private val distanceOf: (Float) -> Float? = { null },
) {
    private class Track(val id: Int, var mlKitId: Int, val firstSeenMs: Long, val firstFrame: Long) {
        var isOts = false
        var maleProbSum = 0.0
        var genderN = 0
        val ageProbSum = DoubleArray(Config.AGE_BANDS.size)
        var ageN = 0
        var lastSeenMs = firstSeenMs
        /** Last box, as fractions of the image's longer side. */
        var cx = 0f
        var cy = 0f
        var w = 0f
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
        /** "male", "female", or null when unknown. */
        val gender: String? = null,
        /** Average P(perceived male) over the readings, or null with none. */
        val maleProb: Float? = null,
        val genderSamples: Int = 0,
        /** Likeliest of [Config.AGE_BANDS], or null with too few readings. */
        val ageBand: String? = null,
        /** Averaged probability of the likeliest band, or null with too few readings. */
        val ageConfidence: Float? = null,
        /** Averaged P(each band), in [Config.AGE_BANDS] order, or null with too few readings. */
        val ageProbs: FloatArray? = null,
    ) {
        val durationMs: Long get() = endMs - startMs
    }

    /** Open tracks by person number. */
    private val active = HashMap<Int, Track>()
    /** Open tracks by the ML Kit ID they currently carry. */
    private val byMlKitId = HashMap<Int, Track>()
    private var nextPersonId = 1
    /** Frames fed so far, including frames with no faces. */
    private var frameNo = 0L

    /** What the overlay shows for a face on screen now. */
    data class Label(val person: Int, val viewer: Boolean)

    var otsTotal = 0; private set
    var viewersTotal = 0; private set
    var positiveTotal = 0; private set
    /** Tracks too short to count: false detections or faces seen for a blink. */
    var flickerTotal = 0; private set
    /** Detections ML Kit returned without a tracking ID (not counted). */
    var untrackedDetections = 0L; private set
    var facesNow = 0; private set
    var facingNow = 0; private set
    var maleOts = 0; private set
    var femaleOts = 0; private set
    var maleViewers = 0; private set
    var femaleViewers = 0; private set
    /** Estimated OTS and viewers per age band (sums of probabilities), in [Config.AGE_BANDS] order. */
    val otsByAge = DoubleArray(Config.AGE_BANDS.size)
    val viewersByAge = DoubleArray(Config.AGE_BANDS.size)
    /** People with an age estimate (enough readings), all and viewers only. */
    var ageEstimatedOts = 0; private set
    var ageEstimatedViewers = 0; private set

    /** Detections ignored because the box held almost no detail (phantoms on blank scenes). */
    var blankRejected = 0L; private set
    /** Times a new ML Kit ID was recognised as a person already being tracked. */
    var reidMerges = 0; private set

    fun isFacing(f: FaceObs): Boolean = abs(f.yaw) <= yawLimit && abs(f.pitch) <= pitchLimit

    /**
     * Whether the face with this ML Kit ID should be classified this frame: a face
     * not yet tracked (it may be new), or a person with fewer than [genderSamples] readings.
     */
    fun wantsReading(mlKitId: Int): Boolean {
        val t = byMlKitId[mlKitId] ?: return true
        return t.genderN < genderSamples
    }

    /** Person number and viewer state of each open track, keyed by its current ML Kit ID. */
    fun labels(): Map<Int, Label> = byMlKitId.mapValues { (_, t) -> Label(t.id, t.isViewer) }

    /** Feed one frame. Returns tracks that ended (timed out) on this frame. */
    fun update(frame: FrameResult): List<TrackSummary> {
        val now = frame.timestampMs
        frameNo++
        val faces = frame.faces.filter { it.sharpness >= minSharpness }
        blankRejected += frame.faces.size - faces.size
        facesNow = faces.size
        facingNow = 0
        val longSide = maxOf(frame.imageWidth, frame.imageHeight).toFloat()
        reidentify(faces, longSide, now)
        for (f in faces) {
            val id = f.trackingId
            if (id == null) {
                untrackedDetections++
                continue
            }
            val t = byMlKitId[id] ?: Track(nextPersonId++, id, now, frameNo).also {
                active[it.id] = it
                byMlKitId[id] = it
            }
            f.maleProb?.let { p ->
                if (t.genderN < genderSamples && p in 0f..1f) {
                    t.maleProbSum += p
                    t.genderN++
                }
            }
            f.ageProbs?.let { a ->
                if (t.ageN < genderSamples && a.size == t.ageProbSum.size) {
                    for (k in a.indices) t.ageProbSum[k] += a[k]
                    t.ageN++
                }
            }
            t.cx = (f.left + f.right) / 2f / longSide
            t.cy = (f.top + f.bottom) / 2f / longSide
            t.w = f.width / longSide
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

            if (!t.isOts && t.frames >= minFramesForOts &&
                t.frames >= minHitRatio * (frameNo - t.firstFrame + 1)
            ) {
                t.isOts = true
                otsTotal++
            }
            if (!t.isViewer && t.isOts && t.facingMs >= viewDwellMs) {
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

    /**
     * Joins faces with a new ML Kit ID to open tracks that lost theirs: a track
     * whose ID is missing from this frame, last seen close by at a similar size.
     * Closest pairs are joined first, each track and face at most once; faces
     * left over become new people.
     */
    private fun reidentify(faces: List<FaceObs>, longSide: Float, now: Long) {
        val idsNow = faces.mapNotNullTo(HashSet()) { it.trackingId }
        val newFaces = faces.filter { it.trackingId != null && it.trackingId !in byMlKitId && it.width > 0f }
        if (newFaces.isEmpty()) return
        val lost = active.values.filter {
            it.mlKitId !in idsNow && it.w > 0f && it.lastSeenMs < now && now - it.lastSeenMs <= trackTimeoutMs
        }
        if (lost.isEmpty()) return

        class Pair(val face: FaceObs, val track: Track, val dist: Float)
        val pairs = ArrayList<Pair>()
        for (f in newFaces) {
            val cx = (f.left + f.right) / 2f / longSide
            val cy = (f.top + f.bottom) / 2f / longSide
            val w = f.width / longSide
            for (t in lost) {
                val bigger = maxOf(w, t.w)
                if (bigger / minOf(w, t.w) > reidMaxSizeRatio) continue
                val dist = hypot(cx - t.cx, cy - t.cy)
                if (dist <= reidMaxShift * bigger) pairs += Pair(f, t, dist)
            }
        }
        pairs.sortBy { it.dist }
        val usedFaces = HashSet<Int>()
        val usedTracks = HashSet<Track>()
        for (p in pairs) {
            val id = p.face.trackingId!!
            if (id in usedFaces || p.track in usedTracks) continue
            usedFaces += id
            usedTracks += p.track
            byMlKitId.remove(p.track.mlKitId)
            p.track.mlKitId = id
            byMlKitId[id] = p.track
            reidMerges++
        }
    }

    /** Close tracks not seen for longer than the timeout. */
    fun expire(now: Long): List<TrackSummary> {
        val ended = active.values.filter { now - it.lastSeenMs > trackTimeoutMs }
        return ended.mapNotNull { close(it); finalize(it) }
    }

    /** Close every open track (end of session). */
    fun finishAll(): List<TrackSummary> {
        val all = active.values.toList()
        all.forEach(::close)
        return all.mapNotNull { finalize(it) }
    }

    private fun close(t: Track) {
        active.remove(t.id)
        if (byMlKitId[t.mlKitId] === t) byMlKitId.remove(t.mlKitId)
    }

    private fun finalize(t: Track): TrackSummary? {
        if (!t.isOts) {
            flickerTotal++
            return null
        }
        val maleProb = if (t.genderN > 0) (t.maleProbSum / t.genderN).toFloat() else null
        val gender = when {
            maleProb == null || t.genderN < genderMinSamples -> null
            maleProb >= maleAt -> "male"
            maleProb <= femaleAt -> "female"
            else -> null
        }
        when (gender) {
            "male" -> { maleOts++; if (t.isViewer) maleViewers++ }
            "female" -> { femaleOts++; if (t.isViewer) femaleViewers++ }
        }
        var ageProbs: FloatArray? = null
        var ageIdx = -1
        if (t.ageN >= genderMinSamples) {
            val probs = FloatArray(t.ageProbSum.size) { (t.ageProbSum[it] / t.ageN).toFloat() }
            ageProbs = probs
            ageIdx = probs.indices.maxBy { probs[it] }
            ageEstimatedOts++
            if (t.isViewer) ageEstimatedViewers++
            for (k in probs.indices) {
                otsByAge[k] += probs[k].toDouble()
                if (t.isViewer) viewersByAge[k] += probs[k].toDouble()
            }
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
            gender = gender,
            maleProb = maleProb,
            genderSamples = t.genderN,
            ageBand = Config.AGE_BANDS.getOrNull(ageIdx),
            ageConfidence = ageProbs?.get(ageIdx),
            ageProbs = ageProbs,
        )
    }
}
