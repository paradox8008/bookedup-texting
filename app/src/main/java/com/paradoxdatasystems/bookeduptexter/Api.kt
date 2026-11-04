package com.paradoxdatasystems.bookeduptexter

import android.os.Build
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Talks to the BookedUp server. Blocking; call from a background thread.
 *
 * The pairing key travels in the query string (per the contract). It is never logged, and
 * exception messages (which can contain the URL) are never surfaced: failures become
 * [Result.Network] with no detail.
 */
object Api {

    sealed class Result<out T> {
        data class Ok<T>(val value: T) : Result<T>()
        /** Server answered with a non-2xx status. [error] is the server's {"error"} text, if any. */
        data class Http(val code: Int, val error: String?, val retryAfterSec: Long?) : Result<Nothing>()
        /** Couldn't reach the server (offline, DNS, TLS, timeout). */
        data object Network : Result<Nothing>()
        /** Server answered 2xx but with something we couldn't read. */
        data object Bad : Result<Nothing>()
    }

    private const val MAX_BODY = 1 shl 20 // 1 MB is plenty for any response here

    fun pair(server: String, code: String, deviceName: String): Result<Protocol.Pairing> =
        call("POST", "$server/api/texter/pair", Protocol.buildPairRequest(code, deviceName)) {
            Protocol.parsePairing(it, server)
        }

    fun outbox(server: String, key: String): Result<Protocol.Outbox> =
        call("GET", "$server/api/shortcut/outbox?key=${enc(key)}&device=android", null) {
            Protocol.parseOutbox(it)
        }

    fun report(server: String, key: String, items: List<ReportQueue.Item>): Result<Unit> =
        call("POST", "$server/api/shortcut/report?key=${enc(key)}", Protocol.buildReport(items)) { }

    /** Tells the server this phone is done with [key]. 200 and 403 (already gone) both mean done. */
    fun unpair(server: String, key: String): Result<Unit> =
        call("POST", "$server/api/texter/unpair?key=${enc(key)}", "{}") { }

    fun latest(server: String): Result<Protocol.Latest> =
        call("GET", "$server/texter/latest.json", null) { Protocol.parseLatest(it) }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private val userAgent =
        "BookedUpTexting/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE}; SDK ${Build.VERSION.SDK_INT})"

    private inline fun <T> call(method: String, url: String, jsonBody: String?, parse: (String) -> T): Result<T> {
        val conn = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (_: Exception) {
            return Result.Network
        }
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.useCaches = false
            conn.instanceFollowRedirects = false // a redirect could drop us onto plain http
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", userAgent)
            if (jsonBody != null) {
                val bytes = jsonBody.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.let { readCapped(it) }
            if (code !in 200..299) {
                val retry = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                return Result.Http(code, Protocol.parseError(text), retry)
            }
            return try {
                Result.Ok(parse(text ?: ""))
            } catch (_: Protocol.BadResponse) {
                Result.Bad
            }
        } catch (_: IOException) {
            return Result.Network
        } catch (_: SecurityException) {
            return Result.Network
        } finally {
            conn.disconnect()
        }
    }

    private fun readCapped(input: InputStream): String = input.use {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = it.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_BODY) throw IOException("response too large")
        }
        out.toString("UTF-8")
    }
}
