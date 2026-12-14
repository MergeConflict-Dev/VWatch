package com.vwatch.audience

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sends the [Outbox] to the backend's POST /v1/ingest. Call [runOnce] from one
 * background thread. The server skips records it already has, so resending a
 * batch after a dropped connection is safe. Plain Kotlin and JDK HTTP, so it is
 * unit-tested against a local server.
 */
class Uploader(
    private val outbox: Outbox,
    private val target: () -> Target?,
    private val maxPerRequest: Int = Config.UPLOAD_MAX_PER_REQUEST,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Where to send: the server's base address and this bag's key. */
    data class Target(val baseUrl: String, val key: String) {
        /** The bag's name on the server: the part of the key before the dot. */
        val deviceId: String get() = key.substringBefore('.')
    }

    enum class State {
        /** No server set: sessions are only saved on the phone. */
        OFF,
        /** Waiting for the first attempt. */
        IDLE,
        OK,
        /** No network, or the server did not answer: will retry. */
        OFFLINE,
        /** The server answered with an error: will retry. */
        SERVER_ERROR,
        /** The bag key is wrong or the bag is disabled on the server: will not retry until it changes. */
        KEY_REJECTED,
    }

    data class Status(val state: State, val detail: String = "", val lastOkMs: Long? = null)

    data class Response(val code: Int, val body: String)

    @Volatile
    var status = Status(State.IDLE)
        private set

    private var lastOkMs: Long? = null
    private var rejectedTarget: Target? = null

    /** Sends every waiting batch, oldest first, stopping at the first failure. */
    @Synchronized
    fun runOnce(): Status {
        val t = target() ?: return set(State.OFF)
        if (t == rejectedTarget) return status // same wrong key: don't hammer the server
        rejectedTarget = null
        for (batch in outbox.seal(clock())) {
            val (tracks, health) = outbox.read(batch)
            var malformed = false
            for ((tc, hc) in chunks(tracks, health)) {
                val r = post(t, UploadFormat.body(tc, hc))
                when {
                    r.code in 200..299 -> continue
                    r.code == 401 || r.code == 403 -> {
                        rejectedTarget = t
                        return set(State.KEY_REJECTED, if (r.code == 403) "bag disabled on server" else "bag key not accepted")
                    }
                    r.code == 400 || r.code == 413 || r.code == 422 -> { malformed = true; break }
                    r.code < 0 -> return set(State.OFFLINE, r.body)
                    else -> return set(State.SERVER_ERROR, "HTTP ${r.code}")
                }
            }
            if (malformed) outbox.reject(batch) else outbox.done(batch)
        }
        lastOkMs = clock()
        return set(State.OK)
    }

    /** Checks the address and key by sending an empty batch. */
    fun test(t: Target): Response = post(t, UploadFormat.body(emptyList(), emptyList()))

    private fun set(state: State, detail: String = ""): Status =
        Status(state, detail, lastOkMs).also { status = it }

    private fun chunks(tracks: List<String>, health: List<String>): List<Pair<List<String>, List<String>>> {
        val tc = tracks.chunked(maxPerRequest)
        val hc = health.chunked(maxPerRequest)
        val n = maxOf(tc.size, hc.size)
        return (0 until n).map { i -> tc.getOrElse(i) { emptyList() } to hc.getOrElse(i) { emptyList() } }
    }

    private fun post(t: Target, body: String): Response {
        val conn = try {
            URL(t.baseUrl.trimEnd('/') + "/v1/ingest").openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return Response(-1, "bad server address")
        }
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer ${t.key}")
            conn.setRequestProperty("Content-Type", "application/json")
            val bytes = body.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            Response(code, stream?.bufferedReader()?.use { it.readText().take(500) } ?: "")
        } catch (e: IOException) {
            Response(-1, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } finally {
            conn.disconnect()
        }
    }
}
