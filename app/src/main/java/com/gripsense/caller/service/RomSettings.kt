package com.gripsense.caller.service

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

object RomSettings {
    fun openAll(activity: android.app.Activity) {
        if (!Settings.canDrawOverlays(activity)) {
            try {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + activity.packageName)
                    )
                )
                return
            } catch (_: Throwable) {
            }
        }
        val pm = activity.getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isIgnoringBatteryOptimizations(activity.packageName)) {
            try {
                @SuppressLint("BatteryLife")
                val i = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + activity.packageName)
                )
                activity.startActivity(i)
                return
            } catch (_: Throwable) {
                try {
                    activity.startActivity(
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    )
                    return
                } catch (_: Throwable) {
                }
            }
        }
        if (Build.MANUFACTURER.equals("HUAWEI", true)) {
            val targets = listOf(
                "com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity",
                "com.huawei.systemmanager/.appcontrol.activity.StartupAppControlActivity",
                "com.huawei.systemmanager/.optimize.process.ProtectActivity"
            )
            for (target in targets) {
                try {
                    activity.startActivity(
                        Intent().setComponent(ComponentName.unflattenFromString(target)!!)
                    )
                    return
                } catch (_: Throwable) {
                }
            }
        }
        try {
            activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            return
        } catch (_: Throwable) {
        }
    }
}
