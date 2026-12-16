package com.vwatch.audience

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.util.Collections

class UploadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val now = 1_797_000_000_000L // Dec 2026

    private fun summary(
        start: Long = now - 5000, end: Long = now - 1000, facing: Long = 3000,
        minDist: Float? = 1.5f, maxDist: Float? = 3.2f,
    ) = AudienceTracker.TrackSummary(
        trackId = 7, startMs = start, endMs = end, frames = 40, facingFrames = 30, facingMs = facing,
        isViewer = true, positiveReaction = false, maxFacePx = 80f, minDistanceM = minDist, maxDistanceM = maxDist,
        meanAbsYaw = 8.25f, minAbsYaw = 1f, maxSmileWhileFacing = 0.2f, meanSharpness = 42.0, maxSharpness = 60.0,
    )

    private fun snapshot(time: Long = now, headroom: Float? = 0.4f, temp: Float = 36.5f, pct: Int = 80) =
        DeviceHealth.Snapshot(time, pct, false, temp, 0, headroom)

    // ------------------------------------------------------------ format

    @Test
    fun trackJsonHasTheServerFields() {
        val json = UploadFormat.track("20261214_101500", summary(), "main", now)!!
        assertEquals(
            "{\"session_id\":\"20261214_101500\",\"track_id\":7,\"start_ms\":${now - 5000},\"end_ms\":${now - 1000}," +
                "\"facing_ms\":3000,\"is_viewer\":true,\"positive_reaction\":false,\"min_distance_m\":1.500," +
                "\"max_distance_m\":3.200,\"mean_abs_yaw\":8.250,\"mean_sharpness\":42.000,\"lens\":\"main\",\"gender\":null,\"age_band\":null,\"age_probs\":null}",
            json,
        )
    }

    @Test
    fun wrongPhoneClockIsNotQueued() {
        assertNull(UploadFormat.track("s", summary(start = 1_000_000, end = 2_000_000), "main", now))
        assertNull(UploadFormat.health("s", snapshot(time = 0), "none", 12.0, 90.0, now))
    }

    @Test
    fun valuesTheServerWouldRefuseAreDropped() {
        // Uncalibrated distance far out of range, unknown temperature, headroom past the limit.
        val t = UploadFormat.track("s", summary(minDist = 0.5f, maxDist = 250f), "main", now)!!
        assertTrue(t.contains("\"max_distance_m\":null"))
        assertTrue(t.contains("\"min_distance_m\":0.500"))
        val h = UploadFormat.health("s", snapshot(headroom = 12f, temp = Float.NaN, pct = -1), "n/a", Double.NaN, 90.0, now)!!
        assertTrue(h, h.contains("\"thermal_headroom\":null"))
        assertTrue(h, h.contains("\"battery_temp_c\":null"))
        assertTrue(h, h.contains("\"battery_pct\":null"))
        assertTrue(h, h.contains("\"fps\":null"))
    }

    @Test
    fun locationIsAddedOnlyWhenKnown() {
        val at = GeoFix(12.99753, 77.69591, 40f, 0)
        val t = UploadFormat.track("s", summary(), "main", now, at)!!
        assertTrue(t, t.endsWith(",\"lat\":12.9975,\"lon\":77.6959}"))
        val h = UploadFormat.health("s", snapshot(), "none", 12.0, 90.0, now, at)!!
        assertTrue(h, h.endsWith(",\"lat\":12.9975,\"lon\":77.6959}"))
        assertFalse(UploadFormat.track("s", summary(), "main", now)!!.contains("lat"))
        assertFalse(UploadFormat.health("s", snapshot(), "none", 12.0, 90.0, now)!!.contains("lat"))
    }

    @Test
    fun stringsAreEscaped() {
        assertEquals("\"a\\\"b\\\\c\\nd\\u0001\"", UploadFormat.quote("a\"b\\c\nd\u0001"))
    }

    @Test
    fun bodyWrapsBothLists() {
        assertEquals("{\"tracks\":[{\"a\":1}],\"health\":[]}", UploadFormat.body(listOf("{\"a\":1}"), emptyList()))
    }

    // ------------------------------------------------------------ outbox

    @Test
    fun outboxSealsBatchesAndCountsPending() {
        val box = Outbox(tmp.newFolder("outbox"))
        box.addTrack("{\"t\":1}")
        box.addHealth("{\"h\":1}")
        assertEquals(2, box.pendingRecords)
        val first = box.seal(now)
        assertEquals(1, first.size)
        box.addTrack("{\"t\":2}")
        val both = box.seal(now + 1)
        assertEquals(2, both.size)
        assertEquals(listOf("{\"t\":1}") to listOf("{\"h\":1}"), box.read(both[0]))
        box.done(both[0])
        assertEquals(1, box.pendingRecords)
        box.reject(both[1])
        assertEquals(0, box.pendingRecords)
        assertEquals(1, box.rejectedBatches())
    }

    @Test
    fun outboxSurvivesARestart() {
        val dir = tmp.newFolder("outbox")
        Outbox(dir).apply { addTrack("{}"); addTrack("{}"); seal(now); addHealth("{}") }
        assertEquals(3, Outbox(dir).pendingRecords)
    }

    // ------------------------------------------------------------ uploader

    private lateinit var server: HttpServer
    private val requests = Collections.synchronizedList(ArrayList<Pair<String?, String>>())
    @Volatile private var reply = 200

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/ingest") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            requests += ex.requestHeaders.getFirst("Authorization") to body
            val out = "{\"accepted_tracks\":0,\"duplicate_tracks\":0,\"accepted_health\":0}".toByteArray()
            ex.sendResponseHeaders(reply, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
    }

    @After
    fun stopServer() = server.stop(0)

    private val base get() = "http://127.0.0.1:${server.address.port}"
    private val key = "bag-01.abcdefghijklmnopqrstuvwxyz"

    private fun filledOutbox(tracks: Int = 3, health: Int = 2) = Outbox(tmp.newFolder()).apply {
        repeat(tracks) { addTrack("{\"track\":$it}") }
        repeat(health) { addHealth("{\"health\":$it}") }
    }

    @Test
    fun sendsAndClearsTheQueue() {
        val box = filledOutbox()
        val up = Uploader(box, { Uploader.Target("$base/", key) }, clock = { now })
        val s = up.runOnce()
        assertEquals(Uploader.State.OK, s.state)
        assertEquals(now, s.lastOkMs)
        assertEquals(0, box.pendingRecords)
        assertEquals(1, requests.size)
        assertEquals("Bearer $key", requests[0].first)
        assertEquals(
            "{\"tracks\":[{\"track\":0},{\"track\":1},{\"track\":2}],\"health\":[{\"health\":0},{\"health\":1}]}",
            requests[0].second,
        )
    }

    @Test
    fun largeBatchesAreSplitIntoRequests() {
        val box = filledOutbox(tracks = 5, health = 1)
        Uploader(box, { Uploader.Target(base, key) }, maxPerRequest = 2).runOnce()
        assertEquals(3, requests.size)
        assertEquals(0, box.pendingRecords)
    }

    @Test
    fun wrongKeyKeepsDataAndStopsRetrying() {
        reply = 401
        val box = filledOutbox()
        val up = Uploader(box, { Uploader.Target(base, key) })
        assertEquals(Uploader.State.KEY_REJECTED, up.runOnce().state)
        up.runOnce()
        assertEquals("no retry with the same key", 1, requests.size)
        assertEquals(5, box.pendingRecords)
    }

    @Test
    fun serverErrorKeepsDataForRetry() {
        reply = 503
        val box = filledOutbox()
        val up = Uploader(box, { Uploader.Target(base, key) })
        assertEquals(Uploader.State.SERVER_ERROR, up.runOnce().state)
        assertEquals(5, box.pendingRecords)
        reply = 200
        assertEquals(Uploader.State.OK, up.runOnce().state)
        assertEquals(0, box.pendingRecords)
    }

    @Test
    fun malformedBatchIsSetAsideAndTheRestStillGoes() {
        val box = filledOutbox()
        box.seal(now)
        box.addTrack("{\"track\":9}")
        reply = 422
        val up = Uploader(box, { Uploader.Target(base, key) }, clock = { now + 1 })
        // Both batches refused as malformed: neither blocks the queue.
        assertEquals(Uploader.State.OK, up.runOnce().state)
        assertEquals(0, box.pendingRecords)
        assertEquals(2, box.rejectedBatches())
    }

    @Test
    fun unreachableServerIsOffline() {
        val box = filledOutbox()
        server.stop(0)
        val s = Uploader(box, { Uploader.Target(base, key) }).runOnce()
        assertEquals(Uploader.State.OFFLINE, s.state)
        assertEquals(5, box.pendingRecords)
    }

    @Test
    fun noServerSetMeansOff() {
        val box = filledOutbox()
        assertEquals(Uploader.State.OFF, Uploader(box, { null }).runOnce().state)
        assertTrue(requests.isEmpty())
        assertFalse(box.pendingRecords == 0)
    }

    @Test
    fun testSendsAnEmptyBatch() {
        val r = Uploader(Outbox(tmp.newFolder()), { null }).test(Uploader.Target(base, key))
        assertEquals(200, r.code)
        assertEquals("{\"tracks\":[],\"health\":[]}", requests.single().second)
    }

    @Test
    fun deviceIdComesFromTheKey() {
        assertEquals("bag-01", Uploader.Target(base, key).deviceId)
    }
}
