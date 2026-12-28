package com.gripsense.caller.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.gripsense.caller.MainActivity
import com.gripsense.caller.R
import com.gripsense.caller.debug.CallSimulator
import com.gripsense.caller.statemachine.CallRuntime
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.statemachine.SimScene

/**
 * 前台保活壳服务（specialUse 类型）：
 * 为侧边悬浮窗在国产 ROM 后台/桌面下提供稳定的进程优先级托底。
 * 所有窗口、状态机与传感器由主进程 CallRuntime 单例统一管理；服务销毁时清理窗口防止泄漏。
 */
class CallOverlayService : Service() {

    override fun onCreate() {
        super.onCreate()
        startForegroundWithNotification()
        CallRuntime.onOverlayServiceStarted(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW_SIMULATED_CALL -> {
                val scenes = SimScene.values()
                val scene = scenes.getOrElse(intent.getIntExtra(EXTRA_SCENE_ORDINAL, 0)) { SimScene.LONG_NAME }
                val sideOrdinal = intent.getIntExtra(EXTRA_SIDE_ORDINAL, -1)
                val side: HandSide? = if (sideOrdinal >= 0) {
                    HandSide.values().getOrElse(sideOrdinal) { HandSide.RIGHT }
                } else null
                CallRuntime.showSimulatedScene(scene, side)
            }

            ACTION_SWITCH_SIDE -> CallRuntime.manualSwitchHand()
            ACTION_DISMISS -> CallRuntime.manualDismissOverlay("已手动收起胶囊（后台来电监听仍工作）")
            ACTION_EDGE_INSET_CHANGED -> CallRuntime.refreshOverlayVisuals()
            else -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        CallRuntime.onOverlayServiceDestroyed(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun startForegroundWithNotification() {
        val channelId = CHANNEL_ID
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(channelId, getString(R.string.service_channel_name), NotificationManager.IMPORTANCE_MIN).apply {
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
        startForeground(NOTIFICATION_ID, notification)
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

        fun ensureRunning(context: Context) {
            val intent = Intent(context, CallOverlayService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, CallOverlayService::class.java))
            } catch (_: Throwable) {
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
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
