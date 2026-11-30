package com.example.geohide

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = context.getSharedPreferences(
            MockLocationService.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        if (!prefs.getBoolean(MockLocationService.KEY_RUNNING, false)) return

        val serviceIntent = Intent(context, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_START
        }
        try {
            context.startForegroundService(serviceIntent)
        } catch (_: Throwable) {
        }
    }
}
