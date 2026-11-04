package com.paradoxdatasystems.bookeduptexter

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/*
 * Small pieces of persistent state, kept free of Android APIs (apart from org.json)
 * so they can be unit tested. Each one serializes to a JSON string stored in Store.
 */

private fun parseArray(json: String?): JSONArray? {
    if (json.isNullOrBlank()) return null
    return try {
        JSONArray(json)
    } catch (_: JSONException) {
        null
    }
}

/**
 * Remembers which outbox ids this phone already started sending, for [ttlMs] (2 days),
 * so the same id is never texted twice even if the server hands it out again.
 */
class SentIdGuard(private val ttlMs: Long = TWO_DAYS_MS, private val maxSize: Int = 5000) {
    private val seen = LinkedHashMap<Long, Long>() // id -> time first sent, oldest first

    fun contains(id: Long, now: Long): Boolean {
        prune(now)
        return seen.containsKey(id)
    }

    fun add(id: Long, now: Long) {
        prune(now)
        if (!seen.containsKey(id)) seen[id] = now
        while (seen.size > maxSize) seen.remove(seen.keys.first())
    }

    fun prune(now: Long) {
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            // Also drop entries from the "future" (clock moved backwards a lot).
            if (now - e.value > ttlMs || e.value - now > ttlMs) it.remove()
        }
    }

    val size: Int get() = seen.size

    fun toJson(): String {
        val arr = JSONArray()
        for ((id, t) in seen) arr.put(JSONArray().put(id).put(t))
        return arr.toString()
    }

    companion object {
        const val TWO_DAYS_MS = 2L * 24 * 60 * 60 * 1000

        fun fromJson(json: String?, ttlMs: Long = TWO_DAYS_MS): SentIdGuard {
            val g = SentIdGuard(ttlMs)
            val arr = parseArray(json) ?: return g
            for (i in 0 until arr.length()) {
                val pair = arr.optJSONArray(i) ?: continue
                if (pair.length() < 2) continue
                g.seen[pair.optLong(0)] = pair.optLong(1)
            }
            return g
        }
    }
}

/**
 * Results waiting to be reported to the server. Survives restarts and being offline.
 * A later result for the same id replaces the earlier one.
 */
class ReportQueue(private val maxSize: Int = 2000) {
    data class Item(val id: Long, val ok: Boolean, val error: String?)

    private val items = LinkedHashMap<Long, Item>()

    fun add(item: Item) {
        items.remove(item.id)
        items[item.id] = item
        while (items.size > maxSize) items.remove(items.keys.first())
    }

    /** Oldest-first batch to send. */
    fun peek(max: Int = 100): List<Item> = items.values.take(max)

    /** Removes items the server confirmed. Only removes exactly what was sent (same result). */
    fun remove(sent: List<Item>) {
        for (s in sent) if (items[s.id] == s) items.remove(s.id)
    }

    val size: Int get() = items.size
    fun isEmpty() = items.isEmpty()

    fun toJson(): String {
        val arr = JSONArray()
        for (it in items.values) {
            val o = JSONObject().put("id", it.id).put("ok", it.ok)
            if (it.error != null) o.put("error", it.error)
            arr.put(o)
        }
        return arr.toString()
    }

    companion object {
        fun fromJson(json: String?): ReportQueue {
            val q = ReportQueue()
            val arr = parseArray(json) ?: return q
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (!o.has("id")) continue
                val err = if (o.has("error") && !o.isNull("error")) o.optString("error") else null
                q.add(Item(o.optLong("id"), o.optBoolean("ok"), err))
            }
            return q
        }
    }
}

/** One finished text: what goes into the history list and the report queue. */
data class Completion(
    val id: Long,
    val ok: Boolean,
    val error: String?,
    val last4: String,
    val preview: String,
    val at: Long,
)

/**
 * Texts handed to Android but not yet confirmed. A long text is split into parts;
 * it counts as sent only when every part comes back OK.
 */
class PendingSends {
    data class Entry(
        val id: Long,
        val parts: Int,
        val startedAt: Long,
        val last4: String,
        val preview: String,
        val results: MutableMap<Int, Int> = HashMap(), // part index -> SmsManager result code
    )

    private val entries = LinkedHashMap<Long, Entry>()

    fun start(id: Long, parts: Int, now: Long, last4: String, preview: String) {
        entries[id] = Entry(id, parts.coerceAtLeast(1), now, last4, preview)
    }

    fun contains(id: Long) = entries.containsKey(id)
    val size: Int get() = entries.size

    /** Records one part's result; returns the completion once every part has reported. */
    fun record(id: Long, part: Int, resultCode: Int, now: Long): Completion? {
        val e = entries[id] ?: return null
        if (part < 0 || part >= e.parts) return null
        e.results[part] = resultCode
        // A failed part settles the outcome right away; no need to wait for the rest.
        val failed = e.results.values.firstOrNull { it != SmsErrors.RESULT_OK }
        if (failed == null && e.results.size < e.parts) return null
        entries.remove(id)
        return if (failed == null) {
            Completion(id, true, null, e.last4, e.preview, now)
        } else {
            Completion(id, false, SmsErrors.describe(failed), e.last4, e.preview, now)
        }
    }

    /** Fails [id] right now with [error] (e.g. sending threw an exception). */
    fun fail(id: Long, error: String, now: Long): Completion? {
        val e = entries.remove(id) ?: return null
        return Completion(id, false, error, e.last4, e.preview, now)
    }

    /** Gives up on texts with no answer from Android after [timeoutMs]. */
    fun expire(now: Long, timeoutMs: Long): List<Completion> {
        val out = ArrayList<Completion>()
        val it = entries.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.startedAt >= timeoutMs || e.startedAt - now > timeoutMs) {
                it.remove()
                out += Completion(e.id, false, SmsErrors.NO_CONFIRMATION, e.last4, e.preview, now)
            }
        }
        return out
    }

    fun toJson(): String {
        val arr = JSONArray()
        for (e in entries.values) {
            val res = JSONObject()
            for ((k, v) in e.results) res.put(k.toString(), v)
            arr.put(
                JSONObject().put("id", e.id).put("parts", e.parts).put("startedAt", e.startedAt)
                    .put("last4", e.last4).put("preview", e.preview).put("results", res)
            )
        }
        return arr.toString()
    }

    companion object {
        fun fromJson(json: String?): PendingSends {
            val p = PendingSends()
            val arr = parseArray(json) ?: return p
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val e = Entry(
                    o.optLong("id"), o.optInt("parts", 1), o.optLong("startedAt"),
                    o.optString("last4"), o.optString("preview"),
                )
                o.optJSONObject("results")?.let { r ->
                    for (k in r.keys()) k.toIntOrNull()?.let { e.results[it] = r.optInt(k) }
                }
                p.entries[e.id] = e
            }
            return p
        }
    }
}

/** The "recent texts" list (newest first, last 20) plus the "sent today" counter. */
class History(private val maxEntries: Int = 20) {
    data class Entry(val at: Long, val last4: String, val preview: String, val ok: Boolean, val error: String?)

    private val list = ArrayList<Entry>()
    private var day: String = ""
    private var sentOnDay: Int = 0

    val entries: List<Entry> get() = list

    fun add(c: Completion, today: String) {
        list.add(0, Entry(c.at, c.last4, c.preview, c.ok, c.error))
        while (list.size > maxEntries) list.removeAt(list.size - 1)
        if (c.ok) {
            if (day != today) {
                day = today; sentOnDay = 0
            }
            sentOnDay++
        }
    }

    fun sentToday(today: String): Int = if (day == today) sentOnDay else 0

    fun toJson(): String {
        val arr = JSONArray()
        for (e in list) {
            val o = JSONObject().put("at", e.at).put("last4", e.last4).put("preview", e.preview).put("ok", e.ok)
            if (e.error != null) o.put("error", e.error)
            arr.put(o)
        }
        return JSONObject().put("entries", arr).put("day", day).put("sent", sentOnDay).toString()
    }

    companion object {
        fun fromJson(json: String?): History {
            val h = History()
            if (json.isNullOrBlank()) return h
            val o = try {
                JSONObject(json)
            } catch (_: JSONException) {
                return h
            }
            h.day = o.optString("day")
            h.sentOnDay = o.optInt("sent")
            val arr = o.optJSONArray("entries") ?: JSONArray()
            for (i in 0 until minOf(arr.length(), h.maxEntries)) {
                val e = arr.optJSONObject(i) ?: continue
                val err = if (e.has("error") && !e.isNull("error")) e.optString("error") else null
                h.list += Entry(e.optLong("at"), e.optString("last4"), e.optString("preview"), e.optBoolean("ok"), err)
            }
            return h
        }

        /** Last 4 digits only; the full number is never stored. */
        fun last4(phone: String): String = phone.filter { it in '0'..'9' }.takeLast(4)

        /** First ~40 characters on one line. */
        fun preview(body: String, max: Int = 40): String {
            val one = body.replace(Regex("\\s+"), " ").trim()
            return if (one.length <= max) one else one.take(max).trimEnd() + "…"
        }
    }
}
