package com.vwatch.audience

import kotlin.math.min

/**
 * Decides how hard the phone works, to keep it cool in a closed bag.
 *
 * - **Idle:** no face for [idleAfterMs] -> analyse only [idleFps] frames a second; the
 *   first face seen brings back the full rate on the next frame.
 * - **Heat:** Android's thermal status (and its 10-second forecast, the headroom) steps
 *   the rate down: warm -> [warmFps], hot -> [hotFps], critical -> [criticalFps]. From
 *   hot upwards the male/female and age model is paused too; counting carries on.
 *
 * Thermal readings arrive on the main thread and frames on the analysis thread, so
 * the state is volatile; each field is written by one thread only.
 */
class FrameRateGovernor(
    private val activeFps: Int = Config.TARGET_FPS,
    private val idleFps: Int = Config.IDLE_FPS,
    private val idleAfterMs: Long = Config.IDLE_AFTER_MS,
    private val warmFps: Int = Config.WARM_FPS,
    private val hotFps: Int = Config.HOT_FPS,
    private val criticalFps: Int = Config.CRITICAL_FPS,
    private val headroomSlowdown: Float = Config.HEADROOM_SLOWDOWN,
) {
    enum class Heat { NORMAL, WARM, HOT, CRITICAL }

    @Volatile private var lastFaceMs: Long? = null
    @Volatile var idle = false; private set
    @Volatile var heat = Heat.NORMAL; private set

    /** Thermal status (PowerManager.THERMAL_STATUS_*, -1 = unknown) and forecast headroom (1.0 = throttling). */
    fun onThermal(status: Int, headroom: Float?) {
        heat = when {
            status >= STATUS_CRITICAL -> Heat.CRITICAL
            status >= STATUS_SEVERE -> Heat.HOT
            status >= STATUS_MODERATE || (headroom != null && headroom >= headroomSlowdown) -> Heat.WARM
            else -> Heat.NORMAL
        }
    }

    /** Call for every analysed frame with the number of real (non-phantom) faces in it. */
    fun onFrame(timestampMs: Long, faces: Int) {
        if (faces > 0) lastFaceMs = timestampMs
        val last = lastFaceMs
        idle = last == null || timestampMs - last > idleAfterMs
    }

    val targetFps: Int
        get() {
            val cap = when (heat) {
                Heat.NORMAL -> activeFps
                Heat.WARM -> warmFps
                Heat.HOT -> hotFps
                Heat.CRITICAL -> criticalFps
            }
            return min(if (idle) idleFps else activeFps, cap).coerceAtLeast(1)
        }

    /** Minimum time between analysed frames. */
    val intervalMs: Long get() = 1000L / targetFps

    /** The male/female and age model runs only while the phone is not hot. */
    val faceModelAllowed: Boolean get() = heat < Heat.HOT

    /** For logs and the diagnostics panel. */
    val mode: String
        get() = when {
            heat != Heat.NORMAL -> heat.name.lowercase()
            idle -> "idle"
            else -> "full"
        }

    companion object {
        // PowerManager.THERMAL_STATUS_* values, so this class needs no Android imports.
        const val STATUS_MODERATE = 2
        const val STATUS_SEVERE = 3
        const val STATUS_CRITICAL = 4

        /**
         * The camera frame-rate range to ask for: the lowest top speed that still reaches
         * [target], so the camera does not make frames that would only be thrown away.
         * Among those, the bottom closest to [target] without passing it: a low bottom
         * (say 2 fps) would let the camera slow right down in dim light, and tracking
         * needs steady frames more than it needs bright ones. Null when no range reaches
         * [target]: then the camera's default is kept.
         */
        fun pickFpsRange(ranges: List<Pair<Int, Int>>, target: Int): Pair<Int, Int>? {
            val top = ranges.filter { it.second >= target }.minOfOrNull { it.second } ?: return null
            val sameTop = ranges.filter { it.second == top }
            return sameTop.filter { it.first <= target }.maxByOrNull { it.first } ?: sameTop.minBy { it.first }
        }
    }
}
