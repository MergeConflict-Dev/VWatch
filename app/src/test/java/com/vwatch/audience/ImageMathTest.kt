package com.vwatch.audience

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageMathTest {

    // Buffer is 640 x 480 (landscape sensor). Upright image is 480 x 640 at 90/270.

    @Test
    fun rotation0IsIdentity() {
        val r = ImageMath.uprightRectToBuffer(10, 20, 110, 220, 0, 640, 480)
        assertArrayEquals(intArrayOf(10, 20, 110, 220), r)
    }

    @Test
    fun rotation90MapsTopLeftOfUprightToBottomLeftOfBuffer() {
        // Upright top-left corner (0,0) came from buffer bottom-left (0, 480).
        val r = ImageMath.uprightRectToBuffer(0, 0, 100, 50, 90, 640, 480)
        // u in 0..100 -> y = 480-u in 380..480 ; v in 0..50 -> x in 0..50
        assertArrayEquals(intArrayOf(0, 380, 50, 480), r)
    }

    @Test
    fun rotation270MapsTopLeftOfUprightToTopRightOfBuffer() {
        val r = ImageMath.uprightRectToBuffer(0, 0, 100, 50, 270, 640, 480)
        // x = 640 - v in 590..640 ; y = u in 0..100
        assertArrayEquals(intArrayOf(590, 0, 640, 100), r)
    }

    @Test
    fun rotation180FlipsBothAxes() {
        val r = ImageMath.uprightRectToBuffer(0, 0, 100, 50, 180, 640, 480)
        assertArrayEquals(intArrayOf(540, 430, 640, 480), r)
    }

    @Test
    fun mappedRectIsClampedToBuffer() {
        val r = ImageMath.uprightRectToBuffer(-20, -20, 700, 700, 0, 640, 480)
        assertArrayEquals(intArrayOf(0, 0, 640, 480), r)
    }

    private class Grid(override val width: Int, override val height: Int, val f: (Int, Int) -> Int) : LumaSource {
        override fun at(x: Int, y: Int) = f(x, y)
    }

    @Test
    fun flatImageHasZeroSharpness() {
        val flat = Grid(100, 100) { _, _ -> 128 }
        assertEquals(0.0, ImageMath.laplacianVariance(flat, 0, 0, 100, 100), 1e-9)
    }

    /** Deterministic pseudo-random texture, 0..255. */
    private fun noise(x: Int, y: Int): Int {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        return (h xor (h ushr 16)) and 0xFF
    }

    @Test
    fun smoothGradientHasNoSharpness() {
        val gradient = Grid(100, 100) { x, _ -> x * 2 }
        assertEquals(0.0, ImageMath.laplacianVariance(gradient, 0, 0, 100, 100), 1e-9)
    }

    @Test
    fun motionBlurLowersSharpness() {
        val sharp = Grid(200, 200) { x, y -> noise(x, y) }
        // Horizontal motion blur: average of 9 neighbouring pixels along x.
        val blurred = Grid(200, 200) { x, y ->
            (-4..4).sumOf { d -> noise((x + d).coerceIn(0, 199), y) } / 9
        }
        val s = ImageMath.laplacianVariance(sharp, 10, 10, 190, 190)
        val b = ImageMath.laplacianVariance(blurred, 10, 10, 190, 190)
        assertTrue("sharp=$s blurred=$b", s > 5 * b && b > 0)
    }

    @Test
    fun emptyRectGivesZero() {
        val g = Grid(10, 10) { x, _ -> x }
        assertEquals(0.0, ImageMath.laplacianVariance(g, 5, 5, 5, 5), 0.0)
    }

    @Test
    fun meanLumaOfConstantImage() {
        val g = Grid(64, 48) { _, _ -> 77 }
        assertEquals(77.0, ImageMath.meanLuma(g), 1e-9)
    }

    // ---- face crop for the gender model ----

    /** Luma = x (a left-to-right ramp); chroma neutral unless given. */
    private class Yuv(
        override val width: Int, override val height: Int,
        val y: (Int, Int) -> Int, val cu: Int = 128, val cv: Int = 128,
    ) : YuvSource {
        override fun at(x: Int, y: Int) = this.y(x, y)
        override fun u(x: Int, y: Int) = cu
        override fun v(x: Int, y: Int) = cv
    }

    @Test
    fun grayFrameGivesEqualChannels() {
        val src = Yuv(64, 48, { _, _ -> 128 })
        val out = ImageMath.cropRgb(src, 32f, 24f, 20f, 0, 8)
        for (k in 0 until 64) {
            assertEquals(128f / 255f, out[k], 1e-3f)
            assertEquals(out[k], out[64 + k], 1e-3f)
            assertEquals(out[k], out[128 + k], 1e-3f)
        }
    }

    @Test
    fun redChromaMakesRedPixels() {
        val src = Yuv(64, 48, { _, _ -> 100 }, cu = 128, cv = 200)
        val out = ImageMath.cropRgb(src, 32f, 24f, 20f, 0, 4)
        assertTrue(out[0] > out[16] && out[0] > out[32]) // R > G and R > B
    }

    @Test
    fun cropFollowsRotation() {
        // Buffer 640x480 with luma rising along buffer x. Rotated 90 for upright,
        // upright y runs along buffer x, so the crop must brighten top to bottom.
        val src = Yuv(640, 480, { x, _ -> x * 255 / 639 })
        val size = 8
        val out = ImageMath.cropRgb(src, 240f, 320f, 200f, 90, size)
        val top = out[0]
        val bottom = out[(size - 1) * size]
        val left = out[size / 2 * size]
        val right = out[size / 2 * size + size - 1]
        assertTrue("top $top < bottom $bottom", top < bottom - 0.2f)
        assertEquals("no change left to right", left, right, 0.02f)
    }

    @Test
    fun cropOutsideFrameRepeatsEdge() {
        val src = Yuv(64, 48, { x, _ -> if (x < 32) 0 else 255 })
        val out = ImageMath.cropRgb(src, 0f, 24f, 40f, 0, 4)
        assertEquals(0f, out[0], 1e-3f) // left half of the crop is off-frame: repeats the dark edge
    }
}
