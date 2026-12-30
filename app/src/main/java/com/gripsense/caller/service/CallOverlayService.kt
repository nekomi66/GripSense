package com.gripsense.caller.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.gripsense.caller.App
import com.gripsense.caller.MainActivity
import com.gripsense.caller.R
import com.gripsense.caller.permission.PermissionHealthChecker
import com.gripsense.caller.statemachine.CallRuntime
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.statemachine.SimScene

/**
 * 前台保活壳服务（specialUse 类型）：
 * 为侧边悬浮窗在国产 ROM 后台/桌面下提供稳定的进程优先级托底。
 * 所有窗口、状态机与传感器由主进程 CallRuntime 单例统一管理；服务销毁时清理窗口防止泄漏。
 */
class CallOverlayService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var bgUpdateCheckInFlight = false
    private val watchdog = object : Runnable {
        override fun run() {
            if (PermissionHealthChecker.isNotificationListenerEnabled(this@CallOverlayService)) {
                IncomingNotificationListenerService.kick(this@CallOverlayService)
            }
            com.gripsense.caller.shizuku.ShizukuManager.protectVoipAccessibilityIfNeeded(this@CallOverlayService)
            maybeBackgroundAutoUpdateCheck()
            handler.postDelayed(this, 30_000L)
        }
    }

    /**
     * 后台持续运行时的低频自动检查更新：每 10 小时最多检查一次（若用户设定的间隔大于 10 小时，则以用户间隔为准）。
     */
    private fun maybeBackgroundAutoUpdateCheck() {
        if (bgUpdateCheckInFlight) return
        val prefs = com.gripsense.caller.data.PrefsRepository(this)
        if (!prefs.autoUpdateCheckEnabled) return
        val userIntervalMs = prefs.autoUpdateIntervalMinutes.coerceAtLeast(
            com.gripsense.caller.data.PrefsRepository.MIN_AUTO_UPDATE_INTERVAL_MINUTES
        ) * 60_000L
        val bgIntervalMs = maxOf(userIntervalMs, BG_UPDATE_INTERVAL_MS)
        val now = System.currentTimeMillis()
        if (now - prefs.lastUpdateCheckAt < bgIntervalMs) return
        bgUpdateCheckInFlight = true
        val (vc, vn) = try {
            val pi = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            code to (pi.versionName ?: "0.0.0")
        } catch (_: Throwable) {
            0L to "0.0.0"
        }
        com.gripsense.caller.cloud.CloudCenter.checkUpdate(vc, vn) { result ->
            bgUpdateCheckInFlight = false
            if (result is com.gripsense.caller.cloud.CloudResult.Success) {
                prefs.lastUpdateCheckAt = System.currentTimeMillis()
                prefs.cachedUpdateJson = result.value?.toJson()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!ensureForegroundNotification()) {
            return
        }
        isServiceRunning = true
        CallRuntime.onOverlayServiceStarted(this)
        handler.post(watchdog)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (PermissionHealthChecker.isNotificationListenerEnabled(this)) {
            IncomingNotificationListenerService.kick(this)
        }
        ensureRunning(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ensureForegroundNotification()) {
            return START_NOT_STICKY
        }
        dispatch(intent)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isServiceRunning = false
        handler.removeCallbacksAndMessages(null)
        CallRuntime.onOverlayServiceDestroyed(this)
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            Log.w(App.TAG, "CallOverlayService stopForeground failed", t)
        }
        super.onDestroy()
    }

    private fun ensureForegroundNotification(): Boolean {
        return try {
            val channelId = CHANNEL_ID
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(channelId, getString(R.string.service_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                    enableVibration(false)
                }
            )
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(this, channelId)
                .setSmallIcon(R.drawable.ic_call_24)
                .setContentTitle(getString(R.string.service_running_title))
                .setContentText(getString(R.string.service_running_text))
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build()
            val foregroundServiceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundServiceType)
            true
        } catch (t: Throwable) {
            Log.e(App.TAG, "CallOverlayService startForeground failed, stopping self", t)
            stopSelf()
            false
        }
    }

    companion object {
        const val ACTION_SHOW_SIMULATED_CALL = "com.gripsense.caller.action.SHOW_SIMULATED_CALL"
        const val ACTION_SWITCH_SIDE = "com.gripsense.caller.action.SWITCH_SIDE"
        const val ACTION_DISMISS = "com.gripsense.caller.action.DISMISS"
        const val ACTION_EDGE_INSET_CHANGED = "com.gripsense.caller.action.EDGE_INSET_CHANGED"
        const val EXTRA_SCENE_ORDINAL = "com.gripsense.caller.extra.SCENE_ORDINAL"
        const val EXTRA_SIDE_ORDINAL = "com.gripsense.caller.extra.SIDE_ORDINAL"

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "grip_overlay_service_channel"

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        private val mainHandler = Handler(Looper.getMainLooper())

        fun ensureRunning(context: Context): Boolean {
            if (isServiceRunning) return true
            return try {
                val appCtx = context.applicationContext
                ContextCompat.startForegroundService(
                    appCtx, Intent(appCtx, CallOverlayService::class.java)
                )
                true
            } catch (t: Throwable) {
                // 后台启动被系统拒绝时不崩溃；由系统绑定回调/开机/sticky 再恢复
                Log.w(App.TAG, "CallOverlayService.ensureRunning failed: ${t.javaClass.simpleName}: ${t.message}")
                false
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, CallOverlayService::class.java))
            } catch (t: Throwable) {
                Log.w(App.TAG, "CallOverlayService.stop failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        fun sendAction(
            context: Context,
            action: String,
            scene: SimScene? = null,
            side: HandSide? = null
        ) {
            val intent = Intent(context, CallOverlayService::class.java).apply {
                this.action = action
                if (scene != null) putExtra(EXTRA_SCENE_ORDINAL, scene.ordinal)
                putExtra(EXTRA_SIDE_ORDINAL, side?.ordinal ?: -1)
            }
            try {
                context.startService(intent)
            } catch (t: Throwable) {
                Log.w(App.TAG, "CallOverlayService.sendAction startService failed, dispatching on main thread", t)
                mainHandler.post { dispatch(intent) }
                ensureRunning(context)
            }
        }

        private fun dispatch(intent: Intent?) {
            when (intent?.action) {
                ACTION_SHOW_SIMULATED_CALL -> {
                    val scene = SimScene.values().getOrElse(
                        intent.getIntExtra(EXTRA_SCENE_ORDINAL, 0)
                    ) { SimScene.LONG_NAME }
                    val n = intent.getIntExtra(EXTRA_SIDE_ORDINAL, -1)
                    val side = if (n >= 0) HandSide.values().getOrElse(n) { HandSide.RIGHT } else null
                    CallRuntime.showSimulatedScene(scene, side)
                }
                ACTION_SWITCH_SIDE -> CallRuntime.manualSwitchHand()
                ACTION_DISMISS -> CallRuntime.manualDismissOverlay(
                    "已手动收起胶囊（后台来电监听仍工作）"
                )
                ACTION_EDGE_INSET_CHANGED -> CallRuntime.refreshOverlayVisuals()
                else -> Unit
            }
        }

        private const val BG_UPDATE_INTERVAL_MS = 10L * 60L * 60L * 1000L
    }
}
