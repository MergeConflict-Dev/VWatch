package com.vwatch.audience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudienceTrackerTest {

    private fun face(id: Int?, yaw: Float = 0f, pitch: Float = 0f, smile: Float? = 0.1f, width: Float = 64f) =
        FaceObs(id, 100f, 100f, 100f + width, 100f + width, yaw, pitch, 0f, smile, 50.0)

    private fun frame(t: Long, vararg faces: FaceObs) =
        FrameResult(t, 480, 640, 90, faces.toList(), 20, 120.0)

    /** Feeds one face every [stepMs] from [from] until [to] inclusive. */
    private fun AudienceTracker.feed(from: Long, to: Long, stepMs: Long = 66, make: (Long) -> FaceObs) {
        var t = from
        while (t <= to) {
            update(frame(t, make(t)))
            t += stepMs
        }
    }

    @Test
    fun facingForOneSecondCountsAsViewer() {
        val tr = AudienceTracker()
        tr.feed(0, 1100) { face(1) }
        assertEquals(1, tr.otsTotal)
        assertEquals(1, tr.viewersTotal)
    }

    @Test
    fun facingForHalfSecondIsOtsButNotViewer() {
        val tr = AudienceTracker()
        tr.feed(0, 500) { face(1) }
        assertEquals(1, tr.otsTotal)
        assertEquals(0, tr.viewersTotal)
    }

    @Test
    fun sideOnFaceIsNeverAViewer() {
        val tr = AudienceTracker()
        tr.feed(0, 3000) { face(1, yaw = 45f) }
        assertEquals(1, tr.otsTotal)
        assertEquals(0, tr.viewersTotal)
    }

    @Test
    fun lookingDownIsNotFacing() {
        val tr = AudienceTracker()
        tr.feed(0, 3000) { face(1, pitch = -35f) }
        assertEquals(0, tr.viewersTotal)
    }

    @Test
    fun facingTimeAccumulatesAcrossGlances() {
        val tr = AudienceTracker()
        // Facing 0-600 ms, side-on 600-1200, facing again 1200-1800: 1.2 s facing in total.
        tr.feed(0, 1800) { t -> face(1, yaw = if (t in 600..1199) 40f else 0f) }
        assertEquals(1, tr.viewersTotal)
    }

    @Test
    fun longGapDoesNotAddFacingTime() {
        val tr = AudienceTracker(trackTimeoutMs = 10_000)
        tr.update(frame(0, face(1)))
        tr.update(frame(66, face(1)))
        tr.update(frame(132, face(1)))
        tr.update(frame(5000, face(1))) // a 5 s gap is capped at MAX_FRAME_GAP_MS
        assertEquals(0, tr.viewersTotal)
    }

    @Test
    fun shortFlickerIsIgnored() {
        val tr = AudienceTracker()
        tr.update(frame(0, face(7)))
        tr.update(frame(66, face(7)))
        tr.update(frame(5000)) // track expires after 2 frames
        assertEquals(0, tr.otsTotal)
        assertEquals(1, tr.flickerTotal)
    }

    @Test
    fun trackExpiresAndIsSummarised() {
        val tr = AudienceTracker()
        tr.feed(0, 1200) { face(3, smile = 0.9f) }
        val ended = tr.update(frame(1200 + Config.TRACK_TIMEOUT_MS + 100))
        assertEquals(1, ended.size)
        val s = ended[0]
        assertEquals(3, s.trackId)
        assertTrue(s.isViewer)
        assertTrue(s.positiveReaction)
        assertTrue(s.facingMs >= 1000)
        assertEquals(1, tr.positiveTotal)
    }

    @Test
    fun smileWithoutViewingIsNotPositive() {
        val tr = AudienceTracker()
        tr.feed(0, 400) { face(1, smile = 0.95f) }
        val ended = tr.finishAll()
        assertFalse(ended.single().positiveReaction)
        assertEquals(0, tr.positiveTotal)
    }

    @Test
    fun twoPeopleCountedSeparately() {
        val tr = AudienceTracker()
        var t = 0L
        while (t <= 1500) {
            tr.update(frame(t, face(1), face(2, yaw = 60f)))
            t += 66
        }
        assertEquals(2, tr.otsTotal)
        assertEquals(1, tr.viewersTotal)
        assertEquals(setOf(1), tr.activeViewerIds())
    }

    @Test
    fun untrackedFacesAreNotCounted() {
        val tr = AudienceTracker()
        tr.feed(0, 1500) { face(null) }
        assertEquals(0, tr.otsTotal)
        assertTrue(tr.untrackedDetections > 0)
    }

    @Test
    fun distanceUsesLargestFace() {
        val tr = AudienceTracker(distanceOf = { frac -> 0.2f / frac })
        tr.feed(0, 600) { t -> face(1, width = if (t < 300) 32f else 128f) }
        val s = tr.finishAll().single()
        // Largest face 128 px of a 640 px long side = 0.2 -> 1.0 m
        assertEquals(1.0f, s.minDistanceM!!, 0.001f)
        // Smallest face 32 px of 640 = 0.05 -> 4.0 m
        assertEquals(4.0f, s.maxDistanceM!!, 0.001f)
    }
}
