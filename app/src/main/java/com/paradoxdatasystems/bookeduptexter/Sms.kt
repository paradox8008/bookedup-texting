package com.paradoxdatasystems.bookeduptexter

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * SIM cards, for the "Send texts from" picker on dual-SIM phones. Uses only calls that need
 * no permission (so the app never asks for phone-state access): Android 10+ only.
 */
object Sims {
    data class Sim(val subId: Int, val label: String)

    /** Number of SIM slots that are switched on. */
    fun slotCount(context: Context): Int {
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return 0
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) tm.activeModemCount
        else @Suppress("DEPRECATION") tm.phoneCount
    }

    /** SIMs that are inserted and ready, by slot. Empty before Android 10 or on error. */
    fun active(context: Context): List<Sim> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return emptyList()
        val sm = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        val out = ArrayList<Sim>()
        try {
            for (slot in 0 until slotCount(context)) {
                if (tm.getSimState(slot) != TelephonyManager.SIM_STATE_READY) continue
                val subId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    SubscriptionManager.getSubscriptionId(slot)
                } else {
                    @Suppress("DEPRECATION")
                    sm.getSubscriptionIds(slot)?.firstOrNull() ?: SubscriptionManager.INVALID_SUBSCRIPTION_ID
                }
                if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) continue
                val carrier = tm.createForSubscriptionId(subId).simOperatorName?.takeIf { it.isNotBlank() }
                val name = context.getString(R.string.sim_slot, slot + 1)
                out += Sim(subId, if (carrier != null) "$name · $carrier" else name)
            }
        } catch (_: RuntimeException) { // SecurityException on odd OEM builds, etc.
            return emptyList()
        }
        return out
    }
}

/**
 * Sends one text with SmsManager and waits for Android's "sent" result for every part.
 * Results arrive at [SmsSentReceiver], which records them in [Store] (so they're kept even
 * if this process is restarted) and wakes the waiting coroutine.
 */
object SmsSender {
    const val ACTION_SENT = "com.paradoxdatasystems.bookeduptexter.SMS_SENT"
    const val EXTRA_ID = "id"
    const val EXTRA_PART = "part"
    private const val CONFIRM_TIMEOUT_MS = 3 * 60_000L

    private val waiters = ConcurrentHashMap<Long, CompletableDeferred<Completion>>()

    fun hasSmsPermission(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    /** Called by [SmsSentReceiver] when a text is fully settled. */
    fun completed(c: Completion) {
        waiters.remove(c.id)?.complete(c)
    }

    private fun smsManager(context: Context, store: Store): SmsManager {
        var subId = store.simSubId
        if (subId != -1) {
            // Fall back to the default if the chosen SIM was removed.
            val active = Sims.active(context)
            if (active.isNotEmpty() && active.none { it.subId == subId }) subId = -1
        }
        if (subId == -1) subId = SmsManager.getDefaultSmsSubscriptionId()
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            // "Ask every time" on a dual-SIM phone: use the first active SIM.
            subId = Sims.active(context).firstOrNull()?.subId ?: SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java)
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) base.createForSubscriptionId(subId) else base
        } else {
            @Suppress("DEPRECATION")
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) SmsManager.getSmsManagerForSubscriptionId(subId)
            else SmsManager.getDefault()
        }
    }

    /** Sends [msg] and suspends until it's confirmed, failed, or timed out. */
    suspend fun send(context: Context, store: Store, msg: Protocol.OutboxMessage): Completion {
        val now = System.currentTimeMillis()
        val last4 = History.last4(msg.phone)
        val preview = History.preview(msg.body)
        if (!hasSmsPermission(context)) {
            store.recordUnsent(msg.id, SmsErrors.NO_PERMISSION, now, last4, preview)
            return Completion(msg.id, false, SmsErrors.NO_PERMISSION, last4, preview, now)
        }
        val waiter = CompletableDeferred<Completion>()
        waiters[msg.id] = waiter
        try {
            val sms = smsManager(context, store)
            val parts = sms.divideMessage(msg.body)
            if (parts.isNullOrEmpty()) {
                waiters.remove(msg.id)
                store.recordUnsent(msg.id, SmsErrors.BAD_MESSAGE, now, last4, preview)
                return Completion(msg.id, false, SmsErrors.BAD_MESSAGE, last4, preview, now)
            }
            store.beginSend(msg.id, parts.size, now, last4, preview)
            val intents = ArrayList<PendingIntent>(parts.size)
            for (i in parts.indices) intents += sentIntent(context, msg.id, i)
            sms.sendMultipartTextMessage(msg.phone, null, parts, intents, null)
        } catch (_: Exception) {
            // SecurityException (permission pulled), IllegalArgumentException (bad number), etc.
            waiters.remove(msg.id)
            return store.failPending(msg.id, SmsErrors.COULD_NOT_START, System.currentTimeMillis())
                ?: run {
                    // Failed before it was handed to Android at all.
                    store.recordUnsent(msg.id, SmsErrors.COULD_NOT_START, now, last4, preview)
                    Completion(msg.id, false, SmsErrors.COULD_NOT_START, last4, preview, now)
                }
        }
        val result = withTimeoutOrNull(CONFIRM_TIMEOUT_MS) { waiter.await() }
        waiters.remove(msg.id)
        return result
            ?: store.failPending(msg.id, SmsErrors.NO_CONFIRMATION, System.currentTimeMillis())
            ?: Completion(msg.id, false, SmsErrors.NO_CONFIRMATION, last4, preview, now)
    }

    private fun sentIntent(context: Context, id: Long, part: Int): PendingIntent {
        val intent = Intent(context, SmsSentReceiver::class.java)
            .setAction(ACTION_SENT)
            // Unique data per part so each part gets its own PendingIntent.
            .setData("bookeduptexter-sent://text/$id/$part".toUri())
            .putExtra(EXTRA_ID, id)
            .putExtra(EXTRA_PART, part)
        return PendingIntent.getBroadcast(
            context, (id * 31 + part).toInt(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )
    }
}

/** Receives SmsManager "sent" results (one per part). Not exported. */
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SmsSender.ACTION_SENT) return
        val id = intent.getLongExtra(SmsSender.EXTRA_ID, Long.MIN_VALUE)
        val part = intent.getIntExtra(SmsSender.EXTRA_PART, -1)
        if (id == Long.MIN_VALUE || part < 0) return
        val done = Store.get(context).recordPart(id, part, resultCode, System.currentTimeMillis())
        if (done != null) SmsSender.completed(done)
    }
}
