package com.paradoxdatasystems.bookeduptexter

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder

/** Exercises the wire format of [Api] against a tiny local HTTP server that plays the contract. */
class ApiTest {
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val seen = mutableListOf<String>()     // "METHOD path?query"
    private val bodies = mutableListOf<String>()
    private var outboxStatus = 200
    private var lastReport: JSONObject? = null

    @Before fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex -> handle(ex) }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @After fun tearDown() {
        runCatching { server.stop(0) }
    }

    private fun query(ex: HttpExchange): Map<String, String> =
        (ex.requestURI.rawQuery ?: "").split('&').filter { it.contains('=') }.associate {
            val (k, v) = it.split('=', limit = 2)
            k to URLDecoder.decode(v, "UTF-8")
        }

    private fun handle(ex: HttpExchange) {
        val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
        seen += "${ex.requestMethod} ${ex.requestURI.path}"
        bodies += body
        val q = query(ex)
        val (code, resp) = when (ex.requestURI.path) {
            "/api/texter/pair" -> {
                val req = JSONObject(body)
                when (req.getString("code")) {
                    "123456" -> 200 to """{"key":"k+/=&?","business":"Sunset Hair","server":"https://app.paradoxdatasystems.com"}"""
                    "999999" -> 429 to """{"error":"Too many tries"}"""
                    else -> 400 to """{"error":"That code has expired"}"""
                }
            }
            "/api/shortcut/outbox" -> {
                if (q["key"] != "k+/=&?" || q["device"] != "android") 403 to """{"error":"bad key"}"""
                else outboxStatus to """{"messages":[{"id":123,"phone":"+19405550199","body":"See you at 2"}],"count":1}"""
            }
            "/api/shortcut/report" -> {
                if (q["key"] != "k+/=&?") 403 to "{}"
                else {
                    lastReport = JSONObject(body); 200 to """{"ok":true}"""
                }
            }
            "/api/texter/unpair" -> if (q["key"] == "k+/=&?") 200 to """{"ok":true}""" else 403 to """{"error":"gone"}"""
            "/texter/latest.json" -> 200 to """{"versionCode":2,"versionName":"1.1.0","url":"https://app.paradoxdatasystems.com/texter/BookedUp-Texter.apk","notes":"x"}"""
            else -> 404 to "{}"
        }
        val bytes = resp.toByteArray()
        if (code == 429) ex.responseHeaders.add("Retry-After", "120")
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    @Test fun pairByCode() {
        val r = Api.pair(base, "123456", "Pixel 9")
        assertTrue(r is Api.Result.Ok)
        val p = (r as Api.Result.Ok).value
        assertEquals("k+/=&?", p.key)
        assertEquals("Sunset Hair", p.business)
        assertEquals("https://app.paradoxdatasystems.com", p.server)
        val sent = JSONObject(bodies.last())
        assertEquals("Pixel 9", sent.getString("device_name"))
    }

    @Test fun pairErrors() {
        val bad = Api.pair(base, "000000", "x")
        assertEquals(Api.Result.Http(400, "That code has expired", null), bad)
        val many = Api.pair(base, "999999", "x")
        assertEquals(Api.Result.Http(429, "Too many tries", 120), many)
    }

    @Test fun outboxEncodesKeyAndParses() {
        val r = Api.outbox(base, "k+/=&?")
        assertTrue(r.toString(), r is Api.Result.Ok)
        assertEquals(123L, (r as Api.Result.Ok).value.messages.single().id)
    }

    @Test fun outboxRemovedKeyIs403() {
        val r = Api.outbox(base, "wrong")
        assertTrue(r is Api.Result.Http && r.code == 403)
    }

    @Test fun outboxRateLimited() {
        outboxStatus = 429
        val r = Api.outbox(base, "k+/=&?")
        assertTrue(r is Api.Result.Http && r.code == 429 && r.retryAfterSec == 120L)
    }

    @Test fun reportSendsResults() {
        val r = Api.report(base, "k+/=&?", listOf(ReportQueue.Item(123, true, null), ReportQueue.Item(124, false, "No cell service (code 4)")))
        assertTrue(r is Api.Result.Ok)
        val results = lastReport!!.getJSONArray("results")
        assertEquals(124L, results.getJSONObject(1).getLong("id"))
        assertEquals("No cell service (code 4)", results.getJSONObject(1).getString("error"))
    }

    @Test fun latest() {
        val r = Api.latest(base)
        assertEquals(2, (r as Api.Result.Ok).value.versionCode)
    }

    @Test fun unreachableServerIsNetworkError() {
        server.stop(0)
        assertEquals(Api.Result.Network, Api.outbox(base, "k"))
    }

    @Test fun unpair() {
        assertTrue(Api.unpair(base, "k+/=&?") is Api.Result.Ok)
        assertEquals("POST /api/texter/unpair", seen.last())
        val gone = Api.unpair(base, "old")
        assertTrue(gone is Api.Result.Http && gone.code == 403)
    }
}
