package com.vwatch.audience

import kotlin.math.max
import kotlin.math.min

/** Read access to an 8-bit luma (Y) plane. */
interface LumaSource {
    val width: Int
    val height: Int
    fun at(x: Int, y: Int): Int
}

/** Read access to a YUV 4:2:0 camera frame (chroma at half resolution). */
interface YuvSource : LumaSource {
    /** Chroma U and V for the pixel at full-resolution [x], [y]. */
    fun u(x: Int, y: Int): Int
    fun v(x: Int, y: Int): Int
}

object ImageMath {

    /**
     * Cuts a square around a face out of the camera frame as an RGB image for the
     * gender model: [size] x [size], channel-first (all R, then G, then B), values 0..1.
     *
     * [cx], [cy], [side] are in the upright image (what ML Kit reports); the square
     * is sampled from the un-rotated buffer, so the result is upright. Pixels outside
     * the frame repeat the nearest edge. Luma is sampled bilinearly, chroma nearest.
     */
    fun cropRgb(
        src: YuvSource, cx: Float, cy: Float, side: Float, rotation: Int, size: Int,
        out: FloatArray = FloatArray(3 * size * size),
    ): FloatArray {
        require(out.size >= 3 * size * size)
        val rot = ((rotation % 360) + 360) % 360
        val bw = src.width
        val bh = src.height
        val plane = size * size
        val step = side / size
        val u0 = cx - side / 2f
        val v0 = cy - side / 2f
        for (j in 0 until size) {
            val v = v0 + (j + 0.5f) * step
            for (i in 0 until size) {
                val u = u0 + (i + 0.5f) * step
                // upright (u, v) -> buffer (x, y), continuous pixel coordinates
                val x: Float
                val y: Float
                when (rot) {
                    90 -> { x = v; y = bh - u }
                    180 -> { x = bw - u; y = bh - v }
                    270 -> { x = bw - v; y = u }
                    else -> { x = u; y = v }
                }
                val fx = (x - 0.5f).coerceIn(0f, (bw - 1).toFloat())
                val fy = (y - 0.5f).coerceIn(0f, (bh - 1).toFloat())
                val x0 = fx.toInt()
                val y0 = fy.toInt()
                val x1 = min(x0 + 1, bw - 1)
                val y1 = min(y0 + 1, bh - 1)
                val ax = fx - x0
                val ay = fy - y0
                val lum = (src.at(x0, y0) * (1 - ax) + src.at(x1, y0) * ax) * (1 - ay) +
                    (src.at(x0, y1) * (1 - ax) + src.at(x1, y1) * ax) * ay
                val xn = (fx + 0.5f).toInt().coerceAtMost(bw - 1)
                val yn = (fy + 0.5f).toInt().coerceAtMost(bh - 1)
                val cu = src.u(xn, yn) - 128f
                val cv = src.v(xn, yn) - 128f
                // BT.601 full range, as camera YUV_420_888 frames use
                val r = lum + 1.402f * cv
                val g = lum - 0.344136f * cu - 0.714136f * cv
                val b = lum + 1.772f * cu
                val k = j * size + i
                out[k] = (r / 255f).coerceIn(0f, 1f)
                out[plane + k] = (g / 255f).coerceIn(0f, 1f)
                out[2 * plane + k] = (b / 255f).coerceIn(0f, 1f)
            }
        }
        return out
    }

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
