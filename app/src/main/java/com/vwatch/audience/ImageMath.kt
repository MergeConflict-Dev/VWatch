package com.vwatch.audience

import kotlin.math.max
import kotlin.math.min

/** Read access to an 8-bit luma (Y) plane. */
interface LumaSource {
    val width: Int
    val height: Int
    fun at(x: Int, y: Int): Int
}

object ImageMath {

    /**
     * Maps a rectangle from the upright image (what ML Kit reports) back to the
     * camera buffer, which is [bufW] x [bufH] before rotation. [rotation] is the
     * clockwise rotation that makes the buffer upright (0, 90, 180, 270).
     * Returns [left, top, right, bottom] in buffer pixels, clamped to the buffer.
     */
    fun uprightRectToBuffer(
        l: Int, t: Int, r: Int, b: Int,
        rotation: Int, bufW: Int, bufH: Int,
    ): IntArray {
        fun map(u: Int, v: Int): Pair<Int, Int> = when (((rotation % 360) + 360) % 360) {
            90 -> v to (bufH - u)
            180 -> (bufW - u) to (bufH - v)
            270 -> (bufW - v) to u
            else -> u to v
        }
        val (x1, y1) = map(l, t)
        val (x2, y2) = map(r, b)
        return intArrayOf(
            min(x1, x2).coerceIn(0, bufW), min(y1, y2).coerceIn(0, bufH),
            max(x1, x2).coerceIn(0, bufW), max(y1, y2).coerceIn(0, bufH),
        )
    }

    /**
     * Variance of the 4-neighbour Laplacian inside a buffer rectangle, sampled on a
     * sparse grid (at most [maxSamples] x [maxSamples] points) so cost stays flat
     * regardless of face size. Neighbours are always 1 pixel away, so the measure
     * reflects fine detail: motion blur pushes it towards 0.
     */
    fun laplacianVariance(src: LumaSource, l: Int, t: Int, r: Int, b: Int, maxSamples: Int = 48): Double {
        val x0 = max(l, 1)
        val y0 = max(t, 1)
        val x1 = min(r, src.width - 1) - 1
        val y1 = min(b, src.height - 1) - 1
        if (x1 < x0 || y1 < y0) return 0.0
        val stepX = max(1, (x1 - x0 + 1) / maxSamples)
        val stepY = max(1, (y1 - y0 + 1) / maxSamples)
        var n = 0
        var sum = 0.0
        var sumSq = 0.0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val lap = 4 * src.at(x, y) - src.at(x - 1, y) - src.at(x + 1, y) -
                    src.at(x, y - 1) - src.at(x, y + 1)
                sum += lap
                sumSq += lap.toDouble() * lap
                n++
                x += stepX
            }
            y += stepY
        }
        if (n == 0) return 0.0
        val mean = sum / n
        return sumSq / n - mean * mean
    }

    /** Mean luma over a sparse grid of the whole plane. */
    fun meanLuma(src: LumaSource, step: Int = 16): Double {
        var n = 0
        var sum = 0L
        var y = 0
        while (y < src.height) {
            var x = 0
            while (x < src.width) {
                sum += src.at(x, y)
                n++
                x += step
            }
            y += step
        }
        return if (n == 0) 0.0 else sum.toDouble() / n
    }
}
