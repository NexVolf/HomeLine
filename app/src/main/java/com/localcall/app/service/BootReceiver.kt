package com.localcall.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.localcall.app.LocalCallApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val appCtx = context.applicationContext
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = appCtx as? LocalCallApp ?: return@launch
                val settings = app.container.settingsRepository.currentSettings()
                if (settings.onboardingCompleted) {
                    CallService.start(appCtx)
                    WatchdogWorker.schedule(appCtx)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
