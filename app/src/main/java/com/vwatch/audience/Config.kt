package com.vwatch.audience

/**
 * Phase 0 thresholds. These are starting values; the point of Phase 0 is to
 * measure real conditions and tune them before Phase 1.
 */
object Config {
    /** Frames analysed per second while faces are around. The camera is also asked to run at this rate. */
    const val TARGET_FPS = 15

    // ---- Heat and power (FrameRateGovernor) ----

    /** With no face for [IDLE_AFTER_MS], analyse only this many frames a second. */
    const val IDLE_FPS = 4
    const val IDLE_AFTER_MS = 3000L

    /** Frame rate caps as the phone heats up (Android thermal status moderate / severe / critical). */
    const val WARM_FPS = 10
    const val HOT_FPS = 6
    const val CRITICAL_FPS = 3

    /**
     * Slow down early (as if warm) when Android's 10-second heat forecast reaches this.
     * On that scale 1.0 = severe throttling; light is about 0.93 and moderate about 0.97.
     */
    const val HEADROOM_SLOWDOWN = 0.95f

    /** Requested analysis resolution (4:3). CameraX picks the closest supported size. */
    const val ANALYSIS_WIDTH = 640
    const val ANALYSIS_HEIGHT = 480

    /** Smallest face ML Kit looks for, as a fraction of image width. Smaller = longer range, slower. */
    const val MIN_FACE_SIZE = 0.05f

    /** A face counts as "facing the screen" inside these head angles. */
    const val YAW_LIMIT_DEG = 20f
    const val PITCH_LIMIT_DEG = 20f

    /** Facing time needed before a person counts as a viewer (an impression). */
    const val VIEW_DWELL_MS = 1000L

    /** A track that is unseen this long is closed and written to the log. */
    const val TRACK_TIMEOUT_MS = 1500L

    /**
     * A face with a new ML Kit ID is the same person as a face lost within
     * [TRACK_TIMEOUT_MS] if its centre moved at most this many face widths...
     */
    const val REID_MAX_SHIFT_FACES = 1.5f

    /** ...and its width changed by at most this factor. */
    const val REID_MAX_SIZE_RATIO = 1.5f

    /** Longest gap between two sightings that still adds to facing time. */
    const val MAX_FRAME_GAP_MS = 500L

    /** A track must be seen in this many frames to count as a person (filters one-frame false detections)... */
    const val MIN_FRAMES_FOR_OTS = 3

    /** ...and be detected in at least this share of the frames since it first appeared. */
    const val MIN_HIT_RATIO = 0.4f

    /**
     * Least detail (Laplacian variance of the face box) for a detection to count.
     * Phantom faces on dark or blank scenes measure 1-2; check real faces' values
     * (mean_sharpness in tracks.csv) in the field test before raising this.
     */
    const val MIN_FACE_SHARPNESS = 4.0

    /** Smile probability that counts as a positive reaction while viewing. */
    const val SMILE_THRESHOLD = 0.6f

    /** How often device health (battery, heat, fps) is written during a session. */
    const val HEALTH_LOG_INTERVAL_MS = 10_000L

    const val DEFAULT_CALIBRATION_DISTANCE_M = 2.0f

    // ---- Male/female and age estimate (FaceAttributes) ----

    /** Faces narrower than this (pixels, in the analysis frame) are too small to classify. */
    const val FACE_MODEL_MIN_FACE_PX = 40f

    /** Faces turned or tilted more than this are not classified. */
    const val FACE_MODEL_MAX_ANGLE_DEG = 25f

    /** Faces blurrier than this (Laplacian variance) are not classified. */
    const val FACE_MODEL_MIN_SHARPNESS = 8.0

    /** Readings collected per person; their average decides. */
    const val FACE_MODEL_SAMPLES_PER_TRACK = 5

    /** At least this many readings before a person gets a male/female label. */
    const val FACE_MODEL_MIN_SAMPLES = 2

    /** Model runs per frame, to bound the cost on busy frames. */
    const val FACE_MODEL_MAX_PER_FRAME = 2

    /** Average P(male) at or above this = male; at or below [GENDER_FEMALE_AT] = female; between = unknown. */
    const val GENDER_MALE_AT = 0.70f
    const val GENDER_FEMALE_AT = 0.30f

    /** Age bands, in the model's output order; also the names uploaded to the server. */
    val AGE_BANDS = listOf("under_20", "20_29", "30_39", "40_49", "50_plus")

    /** Short labels for the screen, same order as [AGE_BANDS]. */
    val AGE_LABELS = listOf("<20", "20s", "30s", "40s", "50+")

    // ---- Location (LocationTracker), only during a session ----

    /** One location reading a minute, at "balanced power" accuracy (Wi-Fi and towers, not GPS). */
    const val LOCATION_INTERVAL_MS = 60_000L

    /** Readings other apps trigger are taken too, but not more often than this. */
    const val LOCATION_MIN_INTERVAL_MS = 30_000L

    /** A reading older than this is not attached to records... */
    const val LOCATION_MAX_AGE_MS = 5 * 60_000L

    /** ...nor one rougher than this (an "approximate location" is about 2 km). */
    const val LOCATION_MAX_ACCURACY_M = 500f

    /**
     * Safety net when Wi-Fi and towers give nothing usable (Wi-Fi scanning off, rough cell-only
     * readings): after this long without a usable reading, take one GPS reading (Android gives up
     * after 30 s)...
     */
    const val LOCATION_GPS_FALLBACK_AFTER_MS = 2 * 60_000L

    /** ...and at most this often, so GPS runs at most about a tenth of the time. */
    const val LOCATION_GPS_FALLBACK_EVERY_MS = 5 * 60_000L

    /** How often waiting records are sent to the server (also sent when a session stops). */
    const val UPLOAD_INTERVAL_S = 60L

    /** Most tracks (and health samples) per upload request. The server takes up to 5000 / 2000. */
    const val UPLOAD_MAX_PER_REQUEST = 500
}
