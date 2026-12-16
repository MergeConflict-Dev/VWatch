package com.vwatch.audience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameRateGovernorTest {

    @Test
    fun startsIdleUntilAFaceIsSeen() {
        val g = FrameRateGovernor()
        g.onFrame(0, faces = 0)
        assertTrue(g.idle)
        assertEquals(Config.IDLE_FPS, g.targetFps)
        g.onFrame(250, faces = 1)
        assertFalse(g.idle)
        assertEquals(Config.TARGET_FPS, g.targetFps)
        assertEquals("full", g.mode)
    }

    @Test
    fun goesIdleOnlyAfterThreeSecondsWithoutFaces() {
        val g = FrameRateGovernor()
        g.onFrame(1000, faces = 2)
        g.onFrame(1000 + Config.IDLE_AFTER_MS, faces = 0)
        assertFalse("a short gap keeps the full rate", g.idle)
        g.onFrame(1001 + Config.IDLE_AFTER_MS, faces = 0)
        assertTrue(g.idle)
        assertEquals("idle", g.mode)
        assertEquals(1000L / Config.IDLE_FPS, g.intervalMs)
    }

    @Test
    fun heatStepsTheRateDown() {
        val g = FrameRateGovernor()
        g.onFrame(0, faces = 1)
        val expected = listOf(0 to Config.TARGET_FPS, 1 to Config.TARGET_FPS, 2 to Config.WARM_FPS,
            3 to Config.HOT_FPS, 4 to Config.CRITICAL_FPS, 6 to Config.CRITICAL_FPS)
        for ((status, fps) in expected) {
            g.onThermal(status, null)
            assertEquals("thermal status $status", fps, g.targetFps)
        }
        g.onThermal(-1, null) // unknown (old Android): no limit
        assertEquals(Config.TARGET_FPS, g.targetFps)
    }

    @Test
    fun forecastSlowsDownBeforeAndroidSaysWarm() {
        val g = FrameRateGovernor()
        g.onFrame(0, faces = 1)
        g.onThermal(1, 0.93f) // the emulator's skin sits here at rest: not a reason to slow down
        assertEquals(Config.TARGET_FPS, g.targetFps)
        g.onThermal(1, 0.96f)
        assertEquals(Config.WARM_FPS, g.targetFps)
        assertEquals("warm", g.mode)
    }

    @Test
    fun faceModelPausesWhenHot() {
        val g = FrameRateGovernor()
        g.onThermal(2, null)
        assertTrue("warm still runs it", g.faceModelAllowed)
        g.onThermal(3, null)
        assertFalse(g.faceModelAllowed)
        assertEquals("hot", g.mode)
        g.onThermal(0, 0.5f)
        assertTrue("back on once cool", g.faceModelAllowed)
    }

    @Test
    fun idleAndHeatTakeTheLowerRate() {
        val g = FrameRateGovernor()
        g.onFrame(0, faces = 0)
        g.onThermal(2, null)
        assertEquals(minOf(Config.IDLE_FPS, Config.WARM_FPS), g.targetFps)
        g.onThermal(4, null)
        assertEquals(minOf(Config.IDLE_FPS, Config.CRITICAL_FPS), g.targetFps)
    }

    @Test
    fun picksTheSlowestCameraRangeThatReachesTheTarget() {
        val nord = listOf(15 to 15, 7 to 30, 10 to 30, 15 to 30, 30 to 30, 20 to 20, 24 to 24)
        assertEquals(15 to 15, FrameRateGovernor.pickFpsRange(nord, 15))
        assertEquals(20 to 20, FrameRateGovernor.pickFpsRange(nord, 18))
        // A low bottom would let the camera slow down in dim light: keep it near the target.
        assertEquals(15 to 15, FrameRateGovernor.pickFpsRange(listOf(2 to 15, 15 to 15, 2 to 30, 30 to 30), 15))
        assertEquals(15 to 30, FrameRateGovernor.pickFpsRange(listOf(15 to 30, 7 to 30, 30 to 30), 15))
        assertEquals(20 to 20, FrameRateGovernor.pickFpsRange(listOf(20 to 20, 30 to 30), 15))
        assertNull(FrameRateGovernor.pickFpsRange(listOf(5 to 10), 15))
        assertNull(FrameRateGovernor.pickFpsRange(emptyList(), 15))
    }
}
