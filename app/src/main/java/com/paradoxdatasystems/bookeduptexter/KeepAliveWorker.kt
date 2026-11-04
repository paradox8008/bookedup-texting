package com.paradoxdatasystems.bookeduptexter

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Every 15 minutes: make sure the service is running. If Android won't let us start it from
 * the background, do one check right here instead so texts still go out.
 */
class KeepAliveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val store = Store.get(ctx)
        if (!store.isConnected) return Result.success()
        if (TexterService.running) return Result.success()
        if (TexterService.start(ctx)) return Result.success()
        // Fallback: one cycle inline (WorkManager gives us up to 10 minutes).
        withTimeoutOrNull(8 * 60_000L) { Engine.runCycle(ctx) }
        return Result.success()
    }

    companion object {
        private const val PERIODIC = "keep-alive"
        private const val ONE_TIME = "keep-alive-now"

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<KeepAliveWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun runOnceNow(context: Context) {
            val req = OneTimeWorkRequestBuilder<KeepAliveWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork(ONE_TIME, ExistingWorkPolicy.KEEP, req)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
            WorkManager.getInstance(context).cancelUniqueWork(ONE_TIME)
        }
    }
}
