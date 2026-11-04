package com.paradoxdatasystems.bookeduptexter

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that checks BookedUp every minute while connected.
 *
 * Type "specialUse" (Android 14+): no daily time limit (unlike dataSync's 6 hours on Android 15+)
 * and allowed to start from BOOT_COMPLETED. The reason is declared in the manifest property.
 *
 * Belt and braces against being killed or the phone dozing:
 *  - an inexact allow-while-idle alarm ~1 minute after each cycle ([CheckAlarmReceiver]),
 *  - a 15-minute WorkManager job ([KeepAliveWorker]),
 *  - BOOT_COMPLETED / MY_PACKAGE_REPLACED ([BootReceiver]).
 */
class TexterService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        goForeground()
        registerNetworkCallback()
        scope.launch { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground() // required after every startForegroundService()
        if (!Store.get(this).isConnected) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CHECK_NOW) Engine.wake(manual = true) else Engine.wake()
        return START_STICKY
    }

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, Notifications.ID_RUNNING, Notifications.running(this), type)
    }

    private suspend fun loop() {
        val store = Store.get(this)
        while (scope.isActive) {
            if (!store.isConnected) {
                stopSelf()
                return
            }
            try {
                Engine.runCycle(this)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never let one bad cycle kill the service; try again next time.
            }
            if (!store.isConnected) {
                stopSelf()
                return
            }
            val wait = Engine.nextDelay(store)
            scheduleAlarm(this, wait)
            Engine.awaitWake(wait)
        }
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Network came back: check right away if the last try failed.
                if (Store.get(this@TexterService).status == Store.Status.UNREACHABLE) Engine.wake(manual = true)
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (_: RuntimeException) {
        }
    }

    override fun onDestroy() {
        running = false
        netCallback?.let { cb ->
            try {
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
            } catch (_: RuntimeException) {
            }
        }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_CHECK_NOW = "com.paradoxdatasystems.bookeduptexter.CHECK_NOW"

        @Volatile
        var running = false
            private set

        /**
         * Starts (or pokes) the service. Returns false if Android refused, e.g. a background
         * start without the battery-optimization exemption on Android 12+.
         */
        fun start(context: Context, checkNow: Boolean = false): Boolean {
            if (!Store.get(context).isConnected) return false
            val intent = Intent(context, TexterService::class.java)
            if (checkNow) intent.action = ACTION_CHECK_NOW
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (_: IllegalStateException) {
                false // includes ForegroundServiceStartNotAllowedException
            } catch (_: SecurityException) {
                false
            }
        }

        fun stop(context: Context) {
            cancelAlarm(context)
            context.stopService(Intent(context, TexterService::class.java))
        }

        private fun alarmIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 0, Intent(context, CheckAlarmReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** Inexact, allowed while idle: in deep Doze Android stretches this to every ~10 min. */
        fun scheduleAlarm(context: Context, delayMs: Long) {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                alarmIntent(context),
            )
        }

        fun cancelAlarm(context: Context) {
            context.getSystemService(AlarmManager::class.java)?.cancel(alarmIntent(context))
        }
    }
}

/** Fires about a minute after each cycle; wakes the loop, or restarts the service if it died. */
class CheckAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Store.get(context).isConnected) return
        if (TexterService.running) {
            Engine.wake()
        } else if (!TexterService.start(context)) {
            KeepAliveWorker.runOnceNow(context)
        }
    }
}

/** Restarts after a reboot or an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (!Store.get(context).isConnected) return
                KeepAliveWorker.schedule(context)
                if (!TexterService.start(context)) KeepAliveWorker.runOnceNow(context)
            }
        }
    }
}
