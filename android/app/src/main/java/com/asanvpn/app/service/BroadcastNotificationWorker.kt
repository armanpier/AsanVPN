package com.asanvpn.app.service

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.asanvpn.app.util.BroadcastNotificationManager
import java.util.concurrent.TimeUnit

/**
 * Mobile-only periodic worker (15 min) that polls broadcast notifications published from
 * the Arvan admin dashboard and displays them as Android system notifications.
 * Strictly disabled and never scheduled on Android TV.
 */
class BroadcastNotificationWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        if (!BroadcastNotificationManager.isMobileEligible(applicationContext)) {
            return Result.success()
        }
        return try {
            val count = BroadcastNotificationManager.checkAndShowNotifications(
                context = applicationContext,
                minIntervalMs = 5L * 60_000L
            )
            if (count > 0) {
                Log.i(TAG, "Displayed $count broadcast notification(s)")
            }
            Result.success()
        } catch (e: Exception) {
            Log.w(TAG, "BroadcastNotificationWorker error: ${e.message}")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "BroadcastNotifWorker"
        private const val UNIQUE_WORK_NAME = "asanvpn_mobile_broadcast_notifications"

        fun schedule(context: Context) {
            val appCtx = context.applicationContext ?: context
            if (!BroadcastNotificationManager.isMobileEligible(appCtx)) {
                cancel(appCtx)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<BroadcastNotificationWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancel(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext ?: context)
                    .cancelUniqueWork(UNIQUE_WORK_NAME)
            }
        }
    }
}
