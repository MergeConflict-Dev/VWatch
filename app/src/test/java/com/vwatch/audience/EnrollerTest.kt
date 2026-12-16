package com.vwatch.audience

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.Collections

class EnrollerTest {

    private lateinit var server: HttpServer
    private val requests = Collections.synchronizedList(ArrayList<Pair<String?, String>>())
    @Volatile private var code = 200
    @Volatile private var reply = "{\"device_id\":\"bag-02\",\"name\":\"OnePlus AC2001 (auto)\",\"api_key\":\"bag-02.abcdefghijklmnop_-QRST\"}"

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/enroll") { ex ->
            requests += ex.requestHeaders.getFirst("Authorization") to ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val out = reply.toByteArray()
            ex.sendResponseHeaders(code, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
    }

    @After
    fun stopServer() = server.stop(0)

    private val base get() = "http://127.0.0.1:${server.address.port}"
    private val id = Enroller.installId("abc123")

    @Test
    fun registersAndReturnsTheKey() {
        val r = Enroller("$base/", "enroll-code-0123456789").enroll(id, "OnePlus AC2001")
        assertEquals(Enroller.Result.Registered("bag-02.abcdefghijklmnop_-QRST"), r)
        val (auth, body) = requests.single()
        assertEquals("Bearer enroll-code-0123456789", auth)
        assertEquals("{\"install_id\":\"$id\",\"model\":\"OnePlus AC2001\"}", body)
    }

    @Test
    fun refusalsAreFinalAndOtherErrorsRetry() {
        for ((status, final) in listOf(401 to true, 403 to true, 404 to true, 429 to true, 500 to false, 502 to false)) {
            code = status
            reply = "{\"detail\":\"no\"}"
            val r = Enroller(base, "x".repeat(20)).enroll(id, "m")
            assertTrue("$status -> $r", if (final) r is Enroller.Result.Refused else r is Enroller.Result.Failed)
        }
    }

    @Test
    fun noServerMeansRetryLater() {
        server.stop(0)
        assertTrue(Enroller(base, "x".repeat(20)).enroll(id, "m") is Enroller.Result.Failed)
    }

    @Test
    fun replyWithoutKeyIsNotAccepted() {
        reply = "{\"device_id\":\"bag-02\"}"
        assertTrue(Enroller(base, "x".repeat(20)).enroll(id, "m") is Enroller.Result.Failed)
        assertNull(Enroller.apiKey("{\"api_key\":\"no-dot\"}"))
    }

    @Test
    fun installIdIsAStableHashTheServerAccepts() {
        assertEquals(id, Enroller.installId("abc123"))
        assertNotEquals(id, Enroller.installId("abc124"))
        assertTrue(id, Regex("^[0-9a-f]{64}$").matches(id))
        assertTrue(!id.contains("abc123"))
    }
}
