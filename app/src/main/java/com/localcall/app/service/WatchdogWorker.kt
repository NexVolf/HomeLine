package com.localcall.app.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.localcall.app.LocalCallApp
import java.util.concurrent.TimeUnit

class WatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? LocalCallApp ?: return Result.success()
        val settings = app.container.settingsRepository.currentSettings()
        if (settings.onboardingCompleted && !CallService.isRunning) {
            try {
                CallService.start(applicationContext)
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    return Result.success()
                }
            }
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "HomeLineServiceWatchdog"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<WatchdogWorker>(
                15,
                TimeUnit.MINUTES
            ).build()

            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork("LocalCallServiceWatchdog")
            wm.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
