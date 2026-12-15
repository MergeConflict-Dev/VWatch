package com.vwatch.audience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudienceTrackerTest {

    private fun face(id: Int?, yaw: Float = 0f, pitch: Float = 0f, smile: Float? = 0.1f, width: Float = 64f) =
        FaceObs(id, 100f, 100f, 100f + width, 100f + width, yaw, pitch, 0f, smile, 50.0)

    /** A face whose top-left corner is at [x], [y] (image 480 x 640). */
    private fun faceAt(
        id: Int, x: Float, y: Float = 100f, width: Float = 64f, yaw: Float = 0f, sharp: Double = 50.0,
        male: Float? = null, age: FloatArray? = null,
    ) = FaceObs(id, x, y, x + width, y + width, yaw, 0f, 0f, 0.1f, sharp, male, age)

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
        assertEquals(1, s.trackId) // person number, not the ML Kit ID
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
        assertEquals(
            mapOf(1 to AudienceTracker.Label(1, true), 2 to AudienceTracker.Label(2, false)),
            tr.labels(),
        )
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

    // ---- ML Kit ID changes for the same person ----

    @Test
    fun newIdForSamePersonMidLookIsOnePerson() {
        val tr = AudienceTracker()
        tr.feed(0, 600) { faceAt(1, 100f) }
        tr.feed(666, 3000) { faceAt(2, 104f) }
        tr.feed(3066, 5000) { faceAt(3, 98f) }
        assertEquals(1, tr.otsTotal)
        assertEquals(1, tr.viewersTotal)
        assertEquals(2, tr.reidMerges)
        val s = tr.finishAll().single()
        assertEquals(1, s.trackId)
        assertTrue("facing time carries over", s.facingMs >= 4900)
    }

    @Test
    fun newIdAfterShortDropoutStillJoins() {
        val tr = AudienceTracker()
        tr.feed(0, 600) { faceAt(1, 100f) }
        // Not detected for about 1 s, then back with a new ID a little to the side.
        tr.update(frame(1000))
        tr.feed(1600, 2400) { faceAt(2, 140f) }
        assertEquals(1, tr.otsTotal)
        assertEquals(1, tr.reidMerges)
    }

    @Test
    fun newIdFarAwayIsANewPerson() {
        val tr = AudienceTracker()
        tr.feed(0, 600) { faceAt(1, 50f) }
        tr.feed(666, 1300) { faceAt(2, 350f) }
        assertEquals(2, tr.otsTotal)
        assertEquals(0, tr.reidMerges)
    }

    @Test
    fun muchBiggerFaceInSamePlaceIsANewPerson() {
        val tr = AudienceTracker()
        tr.feed(0, 600) { faceAt(1, 100f, width = 64f) }
        tr.feed(666, 1300) { faceAt(2, 70f, width = 128f) }
        assertEquals(2, tr.otsTotal)
    }

    @Test
    fun newIdAfterTrackTimedOutIsANewPerson() {
        val tr = AudienceTracker()
        tr.feed(0, 600) { faceAt(1, 100f) }
        tr.update(frame(600 + Config.TRACK_TIMEOUT_MS + 100))
        tr.feed(2400, 3000) { faceAt(2, 100f) }
        assertEquals(2, tr.otsTotal)
        assertEquals(0, tr.reidMerges)
    }

    @Test
    fun twoPeopleSideBySideAreNeverMerged() {
        val tr = AudienceTracker()
        var t = 0L
        while (t <= 1500) {
            tr.update(frame(t, faceAt(1, 100f), faceAt(2, 170f)))
            t += 66
        }
        assertEquals(2, tr.otsTotal)
        assertEquals(0, tr.reidMerges)
    }

    @Test
    fun lostFaceJoinsOnlyTheClosestOfTwoNewOnes() {
        val tr = AudienceTracker()
        tr.feed(0, 600) { faceAt(1, 100f) }
        var t = 666L
        while (t <= 1300) {
            tr.update(frame(t, faceAt(5, 180f), faceAt(6, 110f)))
            t += 66
        }
        assertEquals(2, tr.otsTotal)
        assertEquals(1, tr.reidMerges)
        assertEquals(1, tr.labels()[6]?.person)
        assertEquals(2, tr.labels()[5]?.person)
    }

    @Test
    fun phantomFacesThatFlashOnceEachAreNotCounted() {
        // Dark, blank scene: a "face" with a fresh ID in one frame out of every six.
        val tr = AudienceTracker()
        var t = 0L
        var id = 100
        for (i in 0 until 90) {
            if (i % 6 == 0) tr.update(frame(t, faceAt(id++, 100f, width = 300f)))
            else tr.update(frame(t))
            t += 66
        }
        assertEquals(0, tr.otsTotal)
        assertEquals(0, tr.viewersTotal)
        assertTrue(tr.finishAll().isEmpty())
    }

    @Test
    fun faceDetectedEveryOtherFrameStillCounts() {
        // A distant face the detector finds only half the time.
        val tr = AudienceTracker()
        var t = 0L
        for (i in 0 until 40) {
            if (i % 2 == 0) tr.update(frame(t, faceAt(1, 100f, width = 30f)))
            else tr.update(frame(t))
            t += 66
        }
        assertEquals(1, tr.otsTotal)
        assertEquals(1, tr.viewersTotal)
    }

    @Test
    fun blankBoxesAreIgnored() {
        // What the phone saw facing a dark surface: steady "faces" with no detail in them.
        val tr = AudienceTracker()
        var t = 0L
        while (t <= 3000) {
            tr.update(frame(t, faceAt(1, 100f, width = 330f, sharp = 1.5), faceAt(2, 0f, width = 310f, sharp = 2.0)))
            t += 66
        }
        assertEquals(0, tr.otsTotal)
        assertEquals(0, tr.facesNow)
        assertTrue(tr.blankRejected > 0)
    }

    // ---- male / female ----

    @Test
    fun confidentReadingsGiveAGender() {
        val tr = AudienceTracker()
        tr.feed(0, 1500) { faceAt(1, 100f, male = 0.9f) }
        val s = tr.finishAll().single()
        assertEquals("male", s.gender)
        assertEquals(Config.FACE_MODEL_SAMPLES_PER_TRACK, s.genderSamples)
        assertEquals(1, tr.maleOts)
        assertEquals(1, tr.maleViewers)
        assertEquals(0, tr.femaleOts)
    }

    @Test
    fun femaleReadings() {
        val tr = AudienceTracker()
        tr.feed(0, 600) { faceAt(1, 100f, male = 0.1f) }
        assertEquals("female", tr.finishAll().single().gender)
        assertEquals(1, tr.femaleOts)
        assertEquals(0, tr.femaleViewers) // 0.6 s: OTS but not a viewer
    }

    @Test
    fun unsureOrTooFewReadingsStayUnknown() {
        val unsure = AudienceTracker()
        unsure.feed(0, 1500) { faceAt(1, 100f, male = 0.5f) }
        assertNull(unsure.finishAll().single().gender)

        val one = AudienceTracker()
        one.feed(0, 1500) { t -> faceAt(1, 100f, male = if (t == 0L) 0.95f else null) }
        val s = one.finishAll().single()
        assertNull("one reading is not enough", s.gender)
        assertEquals(1, s.genderSamples)
        assertEquals(0, one.maleOts + one.femaleOts)
    }

    @Test
    fun stopsAskingForReadingsOnceItHasEnough() {
        val tr = AudienceTracker()
        assertTrue("unknown face", tr.wantsReading(1))
        var t = 0L
        repeat(Config.FACE_MODEL_SAMPLES_PER_TRACK) {
            tr.update(frame(t, faceAt(1, 100f, male = 0.8f)))
            t += 66
        }
        assertFalse(tr.wantsReading(1))
        tr.update(frame(t, faceAt(1, 100f, male = 0.1f))) // extra readings are ignored
        assertEquals("male", tr.finishAll().single().gender)
    }

    @Test
    fun readingsCarryOverWhenTheIdChanges() {
        val tr = AudienceTracker()
        tr.feed(0, 200) { faceAt(1, 100f, male = 0.2f) }
        tr.feed(266, 600) { faceAt(2, 102f, male = 0.2f) }
        val s = tr.finishAll().single()
        assertEquals("female", s.gender)
        assertTrue(s.genderSamples >= 4)
    }

    @Test
    fun flickerTracksAreNotGendered() {
        val tr = AudienceTracker()
        tr.update(frame(0, faceAt(1, 100f, male = 0.9f)))
        tr.finishAll()
        assertEquals(0, tr.maleOts)
    }

    // ---- age bands ----

    private fun ages(vararg p: Float) = p

    @Test
    fun ageMixAddsUpEachPersonsProbabilities() {
        val tr = AudienceTracker()
        tr.feed(0, 1500) { faceAt(1, 100f, age = ages(0.05f, 0.7f, 0.2f, 0.03f, 0.02f)) }
        val first = tr.finishAll()
        tr.feed(5000, 5600) { faceAt(2, 400f, age = ages(0f, 0.4f, 0.6f, 0f, 0f)) }
        val people = first + tr.finishAll()
        assertEquals(listOf("20_29", "30_39"), people.map { it.ageBand })
        assertEquals(0.7f, people[0].ageConfidence!!, 1e-4f)
        assertEquals(1.1, tr.otsByAge[1], 1e-4)       // 0.7 + 0.4
        assertEquals(0.8, tr.otsByAge[2], 1e-4)       // 0.2 + 0.6
        assertEquals(2.0, tr.otsByAge.sum(), 1e-4)    // one whole person each
        assertEquals(0.7, tr.viewersByAge[1], 1e-4)   // only person 1 watched for 1 s
        assertEquals(2, tr.ageEstimatedOts)
        assertEquals(1, tr.ageEstimatedViewers)
    }

    @Test
    fun ageIsAveragedOverReadings() {
        val tr = AudienceTracker()
        var k = 0
        tr.feed(0, 1500) {
            k++
            if (k <= 2) faceAt(1, 100f, age = ages(0f, 0.05f, 0.9f, 0.05f, 0f))
            else faceAt(1, 100f, age = ages(0f, 0.1f, 0.27f, 0.63f, 0f))
        }
        val s = tr.finishAll().single()
        assertEquals(5, Config.FACE_MODEL_SAMPLES_PER_TRACK)
        assertEquals("30_39", s.ageBand) // 0.52 on average against 0.40 for the 40s
        assertEquals(0.522f, s.ageProbs!![2], 1e-3f)
    }

    @Test
    fun oneAgeReadingIsNotEnough() {
        val tr = AudienceTracker()
        tr.feed(0, 1500) { t -> faceAt(1, 100f, age = if (t == 0L) ages(1f, 0f, 0f, 0f, 0f) else null) }
        val s = tr.finishAll().single()
        assertNull(s.ageBand)
        assertNull(s.ageProbs)
        assertEquals(0.0, tr.otsByAge.sum(), 0.0)
        assertEquals(0, tr.ageEstimatedOts)
    }

    @Test
    fun ageIsUploadedWithItsProbabilities() {
        val tr = AudienceTracker()
        val t0 = System.currentTimeMillis() - 60_000 // the upload format refuses clocks that were never set
        tr.feed(t0, t0 + 1500) { faceAt(1, 100f, age = ages(0f, 0f, 0f, 0.1f, 0.9f)) }
        val s = tr.finishAll().single()
        val json = UploadFormat.track("s1", s, "main", s.endMs)!!
        assertTrue(json, json.contains("\"age_band\":\"50_plus\",\"age_probs\":[0.000,0.000,0.000,0.100,0.900]"))
    }
}
