package com.vwatch.audience

/**
 * Phase 0 thresholds. These are starting values; the point of Phase 0 is to
 * measure real conditions and tune them before Phase 1.
 */
object Config {
    /** Frames analysed per second. Lower = cooler phone. Extra frames are dropped. */
    const val TARGET_FPS = 15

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

    /** Longest gap between two sightings that still adds to facing time. */
    const val MAX_FRAME_GAP_MS = 500L

    /** A track must last this many frames to count as a person (filters one-frame false detections). */
    const val MIN_FRAMES_FOR_OTS = 3

    /** Smile probability that counts as a positive reaction while viewing. */
    const val SMILE_THRESHOLD = 0.6f

    /** How often device health (battery, heat, fps) is written during a session. */
    const val HEALTH_LOG_INTERVAL_MS = 10_000L

    const val DEFAULT_CALIBRATION_DISTANCE_M = 2.0f
}
