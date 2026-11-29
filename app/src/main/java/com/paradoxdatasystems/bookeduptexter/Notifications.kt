package com.paradoxdatasystems.bookeduptexter

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri

object Notifications {
    private const val CH_RUNNING = "running"
    private const val CH_ALERTS = "alerts"
    const val ID_RUNNING = 1
    private const val ID_DISCONNECTED = 2

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CH_RUNNING, context.getString(R.string.channel_running), NotificationManager.IMPORTANCE_LOW)
                .apply {
                    description = context.getString(R.string.channel_running_desc)
                    setShowBadge(false)
                }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERTS, context.getString(R.string.channel_alerts), NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = context.getString(R.string.channel_alerts_desc) }
        )
    }

    /** Opens the status screen (or the setup screen when not connected). */
    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(Intent.ACTION_VIEW, MainActivity.STATUS_URI.toUri(), context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The quiet, persistent notification shown while the service runs. */
    fun running(context: Context): Notification {
        val business = Store.get(context).business
        return NotificationCompat.Builder(context, CH_RUNNING)
            .setSmallIcon(R.drawable.ic_stat_texter)
            .setContentTitle(context.getString(R.string.notif_running_title))
            .setContentText(business.ifEmpty { null })
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setColor(brandColor(context))
            .build()
    }

    fun showDisconnected(context: Context) {
        if (!canPost(context)) return
        val n = NotificationCompat.Builder(context, CH_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_texter)
            .setContentTitle(context.getString(R.string.notif_disconnected_title))
            .setContentText(context.getString(R.string.notif_disconnected_text))
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .setColor(brandColor(context))
            .build()
        try {
            NotificationManagerCompat.from(context).notify(ID_DISCONNECTED, n)
        } catch (_: SecurityException) {
        }
    }

    fun clearDisconnected(context: Context) {
        NotificationManagerCompat.from(context).cancel(ID_DISCONNECTED)
    }

    fun canPost(context: Context): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

    /** The business's main colour when BookedUp sent one, else the app's own. */
    private fun brandColor(context: Context): Int =
        Store.get(context).look?.let { android.graphics.Color.parseColor(it.accent) }
            ?: ContextCompat.getColor(context, R.color.brand)
}
