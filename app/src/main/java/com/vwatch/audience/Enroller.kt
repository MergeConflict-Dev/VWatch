package com.vwatch.audience

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Registers this phone with the server as a bag (POST /v1/enroll), using the
 * enrolment code built into the app, and returns the bag's key. The server gives
 * the same install ID the same bag every time, so a retry after a lost reply, or a
 * reinstall, never makes a second bag. Plain Kotlin and JDK HTTP, so it is unit-tested.
 */
class Enroller(private val baseUrl: String, private val code: String) {

    sealed interface Result {
        data class Registered(val key: String) : Result
        /** The server said no and will keep saying no until something changes on the server. */
        data class Refused(val reason: String) : Result
        /** No network, or a server error: try again later. */
        data class Failed(val reason: String) : Result
    }

    fun enroll(installId: String, model: String): Result {
        val conn = try {
            URL(baseUrl.trimEnd('/') + "/v1/enroll").openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return Result.Refused("bad server address")
        }
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $code")
            conn.setRequestProperty("Content-Type", "application/json")
            val bytes = body(installId, model).toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText().take(2000) } ?: ""
            when {
                code in 200..299 -> apiKey(text)?.let { Result.Registered(it) } ?: Result.Failed("no key in reply")
                code == 401 -> Result.Refused("enrolment code not accepted")
                code == 403 -> Result.Refused("this phone's bag is disabled on the server")
                code == 404 -> Result.Refused("server does not allow self-registration")
                code == 429 -> Result.Refused("server bag limit reached")
                else -> Result.Failed("HTTP $code")
            }
        } catch (e: IOException) {
            Result.Failed(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private val KEY = Regex("\"api_key\"\\s*:\\s*\"([a-z0-9][a-z0-9-]{1,62}\\.[A-Za-z0-9_-]{16,})\"")

        fun body(installId: String, model: String): String =
            "{\"install_id\":${UploadFormat.quote(installId)},\"model\":${UploadFormat.quote(model.take(64))}}"

        /** The bag key from the server's reply, or null if it has none. */
        fun apiKey(json: String): String? = KEY.find(json)?.groupValues?.get(1)

        /**
         * The ID the server knows this phone by: a SHA-256 of Android's per-app phone ID,
         * so the raw ID never leaves the phone. Android keeps that ID across reinstalls of
         * the same app (same signing key) until a factory reset.
         */
        fun installId(phoneId: String): String =
            MessageDigest.getInstance("SHA-256").digest("vwatch:$phoneId".toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
