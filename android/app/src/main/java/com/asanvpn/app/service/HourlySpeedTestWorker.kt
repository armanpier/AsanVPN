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
import com.asanvpn.app.data.PreferencesManager
import java.util.concurrent.TimeUnit

/**
 * Periodic 1-hour background worker that runs in Auto-Select mode:
 * ensures latency metrics exist for active-tier nodes and executes a 1 MB download test
 * across the top 10 lowest-latency links.
 */
class HourlySpeedTestWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val prefs = PreferencesManager(applicationContext)
        if (!prefs.isAutoServerMode || prefs.isEconomyMode) {
            return Result.success()
        }
        return try {
            val testedCount = PingTester.runHourlyAutoSpeedTestCycle(applicationContext)
            Log.i(TAG, "HourlySpeedTestWorker completed: $testedCount low-latency links tested (1MB)")
            Result.success()
        } catch (e: Exception) {
            Log.w(TAG, "HourlySpeedTestWorker error: ${e.message}")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "HourlySpeedTestWorker"
        private const val UNIQUE_WORK_NAME = "asanvpn_hourly_1mb_speed_test"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<HourlySpeedTestWorker>(1, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }
}
