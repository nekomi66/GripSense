package com.gripsense.caller.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import com.gripsense.caller.App
import com.gripsense.caller.permission.PermissionHealthChecker

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            if (Settings.canDrawOverlays(context)) {
                val started = CallOverlayService.ensureRunning(context)
                if (!started) {
                    Log.w(App.TAG, "BootReceiver: CallOverlayService start was blocked")
                }
            } else {
                Log.d(App.TAG, "BootReceiver: skipped CallOverlayService start (overlay permission not granted)")
            }
            if (PermissionHealthChecker.isNotificationListenerEnabled(context)) {
                IncomingNotificationListenerService.kick(context)
            }
        }
    }
}
