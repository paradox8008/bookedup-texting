package com.paradoxdatasystems.bookeduptexter

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException

/**
 * The BookedUp server contract, as pure functions (no Android APIs) so it can be unit tested.
 *
 *  - POST {server}/api/texter/pair            {"code","device_name"} -> {"key","business","server","look"}
 *  - GET  {server}/api/shortcut/outbox?key=&device=android -> {"messages":[{id,phone,body}],"count","note","look"}
 *    "look" is the business's colours and heading font (null = keep the app's own pink).
 *  - POST {server}/api/shortcut/report?key=   {"results":[{id,ok,error?}]} -> {"ok":true}
 *  - POST {server}/api/texter/unpair?key=     -> {"ok":true} (403 if the key is already gone)
 *  - GET  {server}/texter/latest.json         {"versionCode","versionName","url","notes"}
 *  - link bookeduptexter://pair?server=&key=&business=
 */
object Protocol {

    data class OutboxMessage(val id: Long, val phone: String, val body: String)

    /** [messages] are sendable; [invalidIds] were handed to us but can't be sent (no number/text). */
    data class Outbox(
        val messages: List<OutboxMessage>,
        val invalidIds: List<Long>,
        val note: String?,
        /** True when the server sent "look" at all (it may be null: back to the app's own colours). */
        val hasLook: Boolean = false,
        val look: Look? = null,
    )

    data class Pairing(val key: String, val business: String, val server: String, val look: Look? = null)

    /** The business's look from BookedUp (Customize look), as #RRGGBB colours. */
    data class Look(
        val dark: Boolean,
        val accent: String, val onAccent: String, val accentText: String,
        val bg: String, val surface: String, val ink: String, val muted: String, val border: String,
        val tint: String, val tintInk: String,
        val font: String, val fontUpper: Boolean, val fontUrl: String,
    ) {
        fun toJson(): String = JSONObject()
            .put("mode", if (dark) "dark" else "light")
            .put("accent", accent).put("on_accent", onAccent).put("accent_text", accentText)
            .put("bg", bg).put("surface", surface).put("ink", ink).put("muted", muted).put("border", border)
            .put("tint", tint).put("tint_ink", tintInk)
            .put("font", font).put("font_upper", fontUpper).put("font_url", fontUrl)
            .toString()
    }

    data class Latest(val versionCode: Int, val versionName: String, val url: String, val notes: String)

    class BadResponse(message: String) : Exception(message)

    // ---------------------------------------------------------------- outbox

    @Throws(BadResponse::class)
    fun parseOutbox(json: String): Outbox {
        val root = obj(json)
        val arr = root.optJSONArray("messages") ?: JSONArray()
        val messages = ArrayList<OutboxMessage>(arr.length())
        val invalid = ArrayList<Long>()
        val seen = HashSet<Long>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val id = readId(m) ?: continue          // no usable id: nothing we can report back
            if (!seen.add(id)) continue             // same id twice in one batch: send once
            val phone = cleanPhone(m.optStringOrNull("phone"))
            val body = m.optStringOrNull("body")?.takeIf { it.isNotBlank() }
            if (phone == null || body == null) invalid += id
            else messages += OutboxMessage(id, phone, body)
        }
        val note = root.optStringOrNull("note")?.trim()?.takeIf { it.isNotEmpty() }
        return Outbox(messages, invalid, note, hasLook = root.has("look"), look = parseLook(root.optJSONObject("look")))
    }

    // ---------------------------------------------------------------- look

    private val HEX = Regex("#[0-9A-Fa-f]{6}")
    private val FONT_KEY = Regex("[a-z]{1,20}")

    /** A look from the server, or null if it's missing or anything in it is malformed. */
    fun parseLook(o: JSONObject?): Look? {
        if (o == null) return null
        fun hex(name: String): String? = o.optStringOrNull(name)?.trim()?.takeIf { HEX.matches(it) }?.uppercase()
        val font = o.optStringOrNull("font")?.trim()?.takeIf { FONT_KEY.matches(it) } ?: ""
        val url = o.optStringOrNull("font_url")?.trim()?.takeIf { isHttpsUrl(it) } ?: ""
        return Look(
            dark = o.optStringOrNull("mode") == "dark",
            accent = hex("accent") ?: return null, onAccent = hex("on_accent") ?: return null,
            accentText = hex("accent_text") ?: return null,
            bg = hex("bg") ?: return null, surface = hex("surface") ?: return null, ink = hex("ink") ?: return null,
            muted = hex("muted") ?: return null, border = hex("border") ?: return null,
            tint = hex("tint") ?: return null, tintInk = hex("tint_ink") ?: return null,
            font = font, fontUpper = o.optBoolean("font_upper", false), fontUrl = if (font.isEmpty()) "" else url,
        )
    }

    fun parseLookJson(json: String?): Look? = try {
        if (json.isNullOrBlank()) null else parseLook(JSONObject(json))
    } catch (_: JSONException) {
        null
    }

    /** Accepts a JSON number or a numeric string. */
    private fun readId(m: JSONObject): Long? {
        val raw = m.opt("id") ?: return null
        return when (raw) {
            is Int -> raw.toLong()
            is Long -> raw
            is Number -> raw.toDouble().takeIf { it % 1.0 == 0.0 }?.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
    }

    /** Keeps a leading + and digits; drops spaces, dashes, dots and parentheses. */
    fun cleanPhone(raw: String?): String? {
        if (raw == null) return null
        val t = raw.trim()
        val sb = StringBuilder()
        t.forEachIndexed { i, c ->
            when {
                c in '0'..'9' -> sb.append(c)
                c == '+' && i == 0 -> sb.append(c)
                c == ' ' || c == '-' || c == '.' || c == '(' || c == ')' -> Unit
                else -> return null
            }
        }
        val digits = sb.count { it in '0'..'9' }
        return if (digits in 3..15) sb.toString() else null
    }

    // ---------------------------------------------------------------- report

    fun buildReport(items: List<ReportQueue.Item>): String {
        val arr = JSONArray()
        for (it in items) {
            val o = JSONObject()
            o.put("id", it.id)
            o.put("ok", it.ok)
            if (!it.ok) o.put("error", it.error ?: "Not sent")
            arr.put(o)
        }
        return JSONObject().put("results", arr).toString()
    }

    // ---------------------------------------------------------------- pairing

    fun buildPairRequest(code: String, deviceName: String): String =
        JSONObject().put("code", code).put("device_name", deviceName).toString()

    /** [requestedServer] is used when the response leaves "server" out or gives a bad one. */
    @Throws(BadResponse::class)
    fun parsePairing(json: String, requestedServer: String): Pairing {
        val o = obj(json)
        val key = o.optStringOrNull("key")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadResponse("no key")
        val business = o.optStringOrNull("business")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "your business"
        val server = normalizeServer(o.optStringOrNull("server")) ?: requestedServer
        return Pairing(key, business, server, parseLook(o.optJSONObject("look")))
    }

    const val DEFAULT_SERVER = "https://app.paradoxdatasystems.com"

    /**
     * The pairing from a bookeduptexter://pair link's (already URL-decoded) query values.
     * A missing server means [DEFAULT_SERVER]; a non-https or malformed server, or no key,
     * makes the link unusable (null). [fallbackBusiness] is used when the name is missing.
     */
    fun pairFromLink(server: String?, key: String?, business: String?, fallbackBusiness: String): Pairing? {
        val k = key?.trim()?.takeIf { it.isNotEmpty() && it.length <= 512 } ?: return null
        val s = if (server.isNullOrBlank()) DEFAULT_SERVER else normalizeServer(server) ?: return null
        // Some encoders turn spaces into '+'; a business name with a real '+' is rare.
        val b = business?.replace('+', ' ')?.replace(Regex("\\s+"), " ")?.trim()?.take(80)
            ?.takeIf { it.isNotEmpty() } ?: fallbackBusiness
        return Pairing(k, b, s)
    }

    /** True if [server] is BookedUp's own server (links to other servers need a tap to confirm). */
    fun isDefaultServer(server: String): Boolean =
        normalizeServer(server) == DEFAULT_SERVER

    /** Six digits, ignoring spaces/dashes the owner might type. Null if not a 6-digit code. */
    fun cleanPairCode(raw: String): String? {
        val d = raw.filter { it != ' ' && it != '-' }
        return if (d.length == 6 && d.all { it in '0'..'9' }) d else null
    }

    /** Server's {"error": "..."} message, if any, for showing to the owner. */
    fun parseError(json: String?): String? {
        if (json.isNullOrBlank()) return null
        return try {
            JSONObject(json).optStringOrNull("error")?.trim()?.takeIf { it.isNotEmpty() }?.take(200)
        } catch (_: JSONException) {
            null
        }
    }

    // ---------------------------------------------------------------- update

    @Throws(BadResponse::class)
    fun parseLatest(json: String): Latest {
        val o = obj(json)
        val code = o.optInt("versionCode", -1).takeIf { it > 0 } ?: throw BadResponse("no versionCode")
        val url = o.optStringOrNull("url")?.trim()
        if (url == null || !isHttpsUrl(url)) throw BadResponse("bad url")
        return Latest(
            versionCode = code,
            versionName = o.optStringOrNull("versionName")?.trim().orEmpty().ifEmpty { code.toString() },
            url = url,
            notes = o.optStringOrNull("notes")?.trim().orEmpty(),
        )
    }

    // ---------------------------------------------------------------- server URLs

    /**
     * Normalizes a server base URL: https only, no query/fragment, no trailing slash.
     * "app.example.com" -> "https://app.example.com". Returns null if unusable.
     */
    fun normalizeServer(raw: String?): String? {
        val t = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val withScheme = if (t.contains("://")) t else "https://$t"
        val u = try {
            URI(withScheme)
        } catch (_: URISyntaxException) {
            return null
        }
        if (!"https".equals(u.scheme, ignoreCase = true)) return null
        val host = u.host?.takeIf { it.isNotEmpty() } ?: return null
        if (u.rawUserInfo != null) return null
        val port = if (u.port == -1 || u.port == 443) "" else ":${u.port}"
        val path = (u.rawPath ?: "").trimEnd('/')
        return "https://${host.lowercase()}$port$path"
    }

    fun hostOf(server: String): String = try {
        URI(server).host ?: server
    } catch (_: URISyntaxException) {
        server
    }

    private fun isHttpsUrl(s: String): Boolean = try {
        val u = URI(s)
        "https".equals(u.scheme, ignoreCase = true) && !u.host.isNullOrEmpty()
    } catch (_: URISyntaxException) {
        false
    }

    // ---------------------------------------------------------------- helpers

    private fun obj(json: String): JSONObject = try {
        JSONObject(json)
    } catch (_: JSONException) {
        throw BadResponse("not JSON")
    }

    private fun JSONObject.optStringOrNull(name: String): String? {
        if (!has(name) || isNull(name)) return null
        val v = opt(name)
        return v as? String ?: v?.toString()
    }
}
