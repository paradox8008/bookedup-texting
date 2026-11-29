package com.paradoxdatasystems.bookeduptexter

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Everything the app remembers, in one private SharedPreferences file (excluded from backups).
 * The pairing key lives here and is never logged or shown.
 *
 * Read-modify-write of the JSON blobs happens under [lock] because the send-result receiver
 * (main thread) and the polling loop (background thread) both touch them.
 */
class Store private constructor(context: Context) {

    val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    enum class Status { NEW, OK, UNREACHABLE, RATE_LIMITED }

    // ------------------------------------------------------------ connection

    val server: String get() = prefs.getString(K_SERVER, null) ?: Protocol.DEFAULT_SERVER
    val key: String? get() = prefs.getString(K_KEY, null)
    val business: String get() = prefs.getString(K_BUSINESS, null) ?: ""
    val isConnected: Boolean get() = !key.isNullOrEmpty()
    val disconnectedByServer: Boolean get() = prefs.getBoolean(K_DISCONNECTED, false)

    fun connect(p: Protocol.Pairing) = synchronized(lock) {
        prefs.edit(commit = true) {
            putString(K_SERVER, p.server)
            putString(K_KEY, p.key)
            putString(K_BUSINESS, p.business)
            putString(K_LOOK, p.look?.toJson())   // a link pairing has none yet: the first check brings it
            putBoolean(K_DISCONNECTED, false)
            putString(K_STATUS, Status.NEW.name)
            putString(K_NOTE, null)
            putLong(K_LAST_OK, 0)
            putLong(K_BACKOFF_UNTIL, 0)
            putInt(K_BACKOFF_STEP, 0)
            // Results meant for an earlier connection can't be reported with the new key.
            putString(K_QUEUE, null)
        }
    }

    /** The business's look (null = the app's own colours). Saved as JSON; see [Protocol.Look]. */
    val look: Protocol.Look? get() = Protocol.parseLookJson(prefs.getString(K_LOOK, null))

    fun setLook(look: Protocol.Look?) {
        val json = look?.toJson()
        if (json != prefs.getString(K_LOOK, null)) prefs.edit { putString(K_LOOK, json) }
    }

    /** Same key re-sent by BookedUp: keep everything, just refresh the business name. */
    fun updateBusiness(business: String) = prefs.edit { putString(K_BUSINESS, business) }

    /** [byServer] = the server said the key was removed (403). */
    fun disconnect(byServer: Boolean) = synchronized(lock) {
        prefs.edit(commit = true) {
            remove(K_KEY)
            putBoolean(K_DISCONNECTED, byServer)
            putString(K_QUEUE, null)
            putString(K_STATUS, Status.NEW.name)
            putString(K_NOTE, null)
            putBoolean(K_PAUSED, false)
        }
    }

    // ------------------------------------------------------------ settings

    var paused: Boolean
        get() = prefs.getBoolean(K_PAUSED, false)
        set(v) = prefs.edit { putBoolean(K_PAUSED, v) }

    /** Chosen SIM subscription id, or -1 for the phone's default texting SIM. */
    var simSubId: Int
        get() = prefs.getInt(K_SIM, -1)
        set(v) = prefs.edit { putInt(K_SIM, v) }

    // ------------------------------------------------------------ status

    val status: Status
        get() = runCatching { Status.valueOf(prefs.getString(K_STATUS, null) ?: "") }.getOrDefault(Status.NEW)
    val lastOkAt: Long get() = prefs.getLong(K_LAST_OK, 0)
    val note: String? get() = prefs.getString(K_NOTE, null)

    fun markOk(now: Long, note: String?) = prefs.edit {
        putString(K_STATUS, Status.OK.name)
        putLong(K_LAST_OK, now)
        putString(K_NOTE, note)
        putLong(K_BACKOFF_UNTIL, 0)
        putInt(K_BACKOFF_STEP, 0)
    }

    fun markUnreachable() = prefs.edit { putString(K_STATUS, Status.UNREACHABLE.name) }

    val backoffUntil: Long get() = prefs.getLong(K_BACKOFF_UNTIL, 0)

    /** 429: wait 2, 4, 8, then 15 minutes (or what Retry-After asks, up to 30 min). */
    fun markRateLimited(now: Long, retryAfterSec: Long?) {
        val step = prefs.getInt(K_BACKOFF_STEP, 0)
        val waitMs = retryAfterSec?.takeIf { it > 0 }?.let { minOf(it, 1800) * 1000 }
            ?: (minOf(2L shl step, 15L) * 60_000)
        prefs.edit {
            putString(K_STATUS, Status.RATE_LIMITED.name)
            putLong(K_BACKOFF_UNTIL, now + waitMs)
            putInt(K_BACKOFF_STEP, minOf(step + 1, 4))
        }
    }

    // ------------------------------------------------------------ sending state

    fun alreadySent(id: Long, now: Long): Boolean = synchronized(lock) {
        SentIdGuard.fromJson(prefs.getString(K_SENT_IDS, null)).contains(id, now)
    }

    /**
     * Called right before a text is handed to Android: remembers the id (duplicate guard)
     * and that we're waiting for its parts. Written synchronously so a crash can't cause a resend.
     */
    fun beginSend(id: Long, parts: Int, now: Long, last4: String, preview: String) = synchronized(lock) {
        val guard = SentIdGuard.fromJson(prefs.getString(K_SENT_IDS, null))
        guard.add(id, now)
        val pending = PendingSends.fromJson(prefs.getString(K_PENDING, null))
        pending.start(id, parts, now, last4, preview)
        prefs.edit(commit = true) {
            putString(K_SENT_IDS, guard.toJson())
            putString(K_PENDING, pending.toJson())
        }
    }

    /** One part's result from Android. Returns the completion when the whole text is settled. */
    fun recordPart(id: Long, part: Int, resultCode: Int, now: Long): Completion? = synchronized(lock) {
        val pending = PendingSends.fromJson(prefs.getString(K_PENDING, null))
        val done = pending.record(id, part, resultCode, now)
        if (done == null) {
            prefs.edit { putString(K_PENDING, pending.toJson()) }
        } else {
            finishLocked(pending, listOf(done))
        }
        done
    }

    fun failPending(id: Long, error: String, now: Long): Completion? = synchronized(lock) {
        val pending = PendingSends.fromJson(prefs.getString(K_PENDING, null))
        val done = pending.fail(id, error, now) ?: return@synchronized null
        finishLocked(pending, listOf(done))
        done
    }

    fun expirePending(now: Long, timeoutMs: Long): List<Completion> = synchronized(lock) {
        val pending = PendingSends.fromJson(prefs.getString(K_PENDING, null))
        val done = pending.expire(now, timeoutMs)
        if (done.isNotEmpty()) finishLocked(pending, done)
        done
    }

    fun isPending(id: Long): Boolean = synchronized(lock) {
        PendingSends.fromJson(prefs.getString(K_PENDING, null)).contains(id)
    }

    /** Records a text we never handed to Android (bad data, paused, no permission). */
    fun recordUnsent(id: Long, error: String, now: Long, last4: String = "", preview: String = "") =
        synchronized(lock) {
            val guard = SentIdGuard.fromJson(prefs.getString(K_SENT_IDS, null))
            guard.add(id, now)
            prefs.edit(commit = true) { putString(K_SENT_IDS, guard.toJson()) }
            val pending = PendingSends.fromJson(prefs.getString(K_PENDING, null))
            finishLocked(pending, listOf(Completion(id, false, error, last4, preview, now)))
        }

    private fun finishLocked(pending: PendingSends, done: List<Completion>) {
        val queue = ReportQueue.fromJson(prefs.getString(K_QUEUE, null))
        val history = History.fromJson(prefs.getString(K_HISTORY, null))
        val today = dayKey(System.currentTimeMillis())
        for (c in done) {
            queue.add(ReportQueue.Item(c.id, c.ok, c.error))
            history.add(c, today)
        }
        prefs.edit {
            putString(K_PENDING, pending.toJson())
            putString(K_QUEUE, if (isConnected) queue.toJson() else null)
            putString(K_HISTORY, history.toJson())
        }
    }

    // ------------------------------------------------------------ reports

    fun reportBatch(max: Int = 100): List<ReportQueue.Item> = synchronized(lock) {
        ReportQueue.fromJson(prefs.getString(K_QUEUE, null)).peek(max)
    }

    fun reportsDelivered(items: List<ReportQueue.Item>) = synchronized(lock) {
        val q = ReportQueue.fromJson(prefs.getString(K_QUEUE, null))
        q.remove(items)
        prefs.edit { putString(K_QUEUE, q.toJson()) }
    }

    // ------------------------------------------------------------ history

    fun history(): History = synchronized(lock) { History.fromJson(prefs.getString(K_HISTORY, null)) }

    // ------------------------------------------------------------ updates

    val updateCheckedAt: Long get() = prefs.getLong(K_UPD_CHECKED, 0)

    fun saveLatest(l: Protocol.Latest?, now: Long) = prefs.edit {
        putLong(K_UPD_CHECKED, now)
        if (l != null) {
            putInt(K_UPD_CODE, l.versionCode)
            putString(K_UPD_NAME, l.versionName)
            putString(K_UPD_URL, l.url)
        }
    }

    /** The newer version on offer, if any. */
    fun availableUpdate(): Pair<String, String>? {
        val code = prefs.getInt(K_UPD_CODE, 0)
        if (code <= BuildConfig.VERSION_CODE) return null
        val url = prefs.getString(K_UPD_URL, null) ?: return null
        return (prefs.getString(K_UPD_NAME, null) ?: code.toString()) to url
    }

    companion object {
        private const val FILE = "texter"
        private val lock = Any()

        const val K_SERVER = "server"
        const val K_KEY = "key"
        const val K_BUSINESS = "business"
        const val K_LOOK = "look"
        const val K_DISCONNECTED = "disconnected_by_server"
        const val K_PAUSED = "paused"
        const val K_SIM = "sim_sub_id"
        const val K_STATUS = "status"
        const val K_LAST_OK = "last_ok_at"
        const val K_NOTE = "note"
        const val K_BACKOFF_UNTIL = "backoff_until"
        const val K_BACKOFF_STEP = "backoff_step"
        const val K_SENT_IDS = "sent_ids"
        const val K_PENDING = "pending"
        const val K_QUEUE = "report_queue"
        const val K_HISTORY = "history"
        const val K_UPD_CHECKED = "update_checked_at"
        const val K_UPD_CODE = "update_code"
        const val K_UPD_NAME = "update_name"
        const val K_UPD_URL = "update_url"

        @SuppressLint("StaticFieldLeak") // holds the application context only
        @Volatile
        private var instance: Store? = null

        fun get(context: Context): Store =
            instance ?: synchronized(this) { instance ?: Store(context).also { instance = it } }

        fun dayKey(time: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(time))
    }
}
