package com.paradoxdatasystems.bookeduptexter

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One "check BookedUp" cycle: report finished texts, fetch the outbox, send, report again.
 *
 * Cycles are serialized by [mutex], so the outbox is never fetched twice at the same time
 * (the server marks messages "handed to the phone" when it returns them).
 */
object Engine {
    const val POLL_INTERVAL_MS = 60_000L
    private const val PAUSE_BETWEEN_TEXTS_MS = 2_000L
    private const val PENDING_TIMEOUT_MS = 10 * 60_000L
    private const val UPDATE_CHECK_EVERY_MS = 6 * 60 * 60_000L
    private const val MIN_GAP_MS = 15_000L

    private val mutex = Mutex()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var manualRequested = false
    @Volatile private var lastCycleAt = 0L

    /** Ask the running loop to check now (network back, alarm, "Check now"). */
    fun wake(manual: Boolean = false) {
        if (manual) manualRequested = true
        wakeups.trySend(Unit)
    }

    /** Waits until [wake] is called or [timeoutMs] passes. */
    suspend fun awaitWake(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { wakeups.receive() }
    }

    /** How long the loop should wait before the next cycle. */
    fun nextDelay(store: Store): Long {
        val now = System.currentTimeMillis()
        return maxOf(POLL_INTERVAL_MS, store.backoffUntil - now)
    }

    suspend fun runCycle(context: Context) {
        val app = context.applicationContext
        val pm = app.getSystemService(PowerManager::class.java)
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BookedUpTexter:cycle")
        wl?.setReferenceCounted(false)
        wl?.acquire(15 * 60_000L) // hard cap; released as soon as the cycle ends
        try {
            mutex.withLock { cycleLocked(app) }
        } finally {
            if (wl?.isHeld == true) wl.release()
        }
    }

    private suspend fun cycleLocked(context: Context) {
        val store = Store.get(context)
        if (!store.isConnected) return
        val manual = manualRequested
        manualRequested = false
        val now = System.currentTimeMillis()
        // Coalesce bursts of wakeups (alarm + timer + network callback at once).
        if (!manual && now - lastCycleAt < MIN_GAP_MS) return
        lastCycleAt = now

        store.expirePending(now, PENDING_TIMEOUT_MS)
        if (!flushReports(context, store)) return

        maybeCheckForUpdate(store, force = false)

        if (store.paused) return
        if (!SmsSender.hasSmsPermission(context)) return
        if (!manual && store.backoffUntil > now) return

        val key = store.key ?: return
        when (val r = Api.outbox(store.server, key)) {
            is Api.Result.Ok -> {
                store.markOk(System.currentTimeMillis(), r.value.note)
                if (r.value.hasLook) {
                    store.setLook(r.value.look)
                    r.value.look?.let { Fonts.ensure(context, it, store.server) }
                }
                for (id in r.value.invalidIds) {
                    if (!store.alreadySent(id, System.currentTimeMillis())) {
                        store.recordUnsent(id, SmsErrors.BAD_MESSAGE, System.currentTimeMillis())
                    }
                }
                sendAll(context, store, r.value.messages)
                flushReports(context, store)
            }
            is Api.Result.Http -> when (r.code) {
                403 -> onKeyRemoved(context, store)
                429 -> store.markRateLimited(System.currentTimeMillis(), r.retryAfterSec)
                else -> store.markUnreachable()
            }
            Api.Result.Network, Api.Result.Bad -> store.markUnreachable()
        }
    }

    private suspend fun sendAll(context: Context, store: Store, messages: List<Protocol.OutboxMessage>) {
        var first = true
        for (m in messages) {
            val now = System.currentTimeMillis()
            if (store.alreadySent(m.id, now)) continue // duplicate guard: never text an id twice
            if (store.paused || !store.isConnected) {
                // Owner hit "Pause" mid-batch: don't send, tell BookedUp it wasn't sent.
                if (store.isConnected) {
                    store.recordUnsent(m.id, SmsErrors.PAUSED, now, History.last4(m.phone), History.preview(m.body))
                }
                continue
            }
            if (!first) delay(PAUSE_BETWEEN_TEXTS_MS)
            first = false
            SmsSender.send(context, store, m)
        }
    }

    /** Sends queued results. Returns false if the key was removed (403). */
    private fun flushReports(context: Context, store: Store): Boolean {
        repeat(20) { // at most 2,000 results per cycle
            val batch = store.reportBatch()
            if (batch.isEmpty()) return true
            val key = store.key ?: return false
            when (val r = Api.report(store.server, key, batch)) {
                is Api.Result.Ok -> store.reportsDelivered(batch)
                is Api.Result.Http -> {
                    if (r.code == 403) {
                        onKeyRemoved(context, store); return false
                    }
                    return true // keep them; try again next cycle
                }
                else -> return true
            }
        }
        return true
    }

    /**
     * "Turn off texting" on the phone: forget the key right away (works offline), then, in the
     * background, report any finished texts and tell the server via /api/texter/unpair.
     */
    fun disconnectFromPhone(context: Context) {
        val app = context.applicationContext
        val store = Store.get(app)
        val key = store.key ?: return
        val server = store.server
        val unreported = store.reportBatch(100)
        store.disconnect(byServer = false)
        KeepAliveWorker.cancel(app)
        TexterService.stop(app)
        App.scope.launch {
            if (unreported.isNotEmpty()) Api.report(server, key, unreported)
            Api.unpair(server, key) // 200 or 403: done; offline: the key is already forgotten here
        }
    }

    private fun onKeyRemoved(context: Context, store: Store) {
        store.disconnect(byServer = true)
        Notifications.showDisconnected(context)
        KeepAliveWorker.cancel(context)
        TexterService.stop(context)
    }

    /** Checks {server}/texter/latest.json at most every 6 hours unless [force]d. */
    fun maybeCheckForUpdate(store: Store, force: Boolean) {
        val now = System.currentTimeMillis()
        val minGap = if (force) 10 * 60_000L else UPDATE_CHECK_EVERY_MS
        if (now - store.updateCheckedAt < minGap) return
        when (val r = Api.latest(store.server)) {
            is Api.Result.Ok -> store.saveLatest(r.value, now)
            is Api.Result.Http -> store.saveLatest(null, now)
            else -> Unit // offline: try again next time
        }
    }
}
