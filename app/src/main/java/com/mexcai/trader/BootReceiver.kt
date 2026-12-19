package com.mexcai.trader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        try {
            AppRuntime.ensureInit(context)
            val settings = AppRuntime.prefs.load()
            if (settings.autoRestartOnBoot && AppRuntime.prefs.wasScannerRunning()) {
                val svc = Intent(context, MonitorService::class.java).apply {
                    this.action = MonitorService.ACTION_START
                }
                ContextCompat.startForegroundService(context, svc)
            }
        } catch (_: Exception) {
        }
    }
}
