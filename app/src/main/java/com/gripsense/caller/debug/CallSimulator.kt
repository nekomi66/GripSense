package com.gripsense.caller.debug

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import androidx.core.content.ContextCompat
import com.gripsense.caller.MainActivity
import com.gripsense.caller.R
import com.gripsense.caller.statemachine.CapsuleSession
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.statemachine.SimScene

/**
 * 模拟数据工厂与真实 CATEGORY_CALL 测试通知发生器。
 *
 * 重要修正：
 * - 自家发出的测试通知通过 extras 专用标记 EXTRA_GRIP_TEST_CALL 标识，通知解析器专门放行该标记，
 *   不再被「排除自身包名」逻辑误杀；
 * - 通知的「接听 / 挂断」Action 使用指向 TestCallActionReceiver 的广播 PendingIntent：
 *   触发后由 Receiver 执行模拟接听/挂断并主动 cancel 撤销测试横幅（与真实系统电话接听/挂断后横幅消失一致），
 *   从而真实触发 NotificationListenerService.onNotificationRemoved 同步销毁侧边胶囊。
 */
object CallSimulator {

    const val TEST_NOTIFICATION_ID = 8899
    const val EXTRA_GRIP_TEST_CALL = "com.gripsense.caller.extra.IS_TEST_CALL"
    private const val TEST_CHANNEL_ID = "grip_simulator_test_channel"

    fun isTestCallNotification(notification: Notification?): Boolean {
        if (notification == null) return false
        return try {
            notification.extras.getBoolean(EXTRA_GRIP_TEST_CALL, false)
        } catch (_: Throwable) {
            false
        }
    }

    fun buildSession(scene: SimScene, side: HandSide): CapsuleSession {
        val id = "sim_${scene.name}_${System.currentTimeMillis()}"
        return when (scene) {
            SimScene.LONG_NAME -> CapsuleSession(
                sessionId = id, sourceLabel = "模拟", title = "欧阳晨曦·远程协作客户", titleSp = 12f,
                subtitle = "尾号8848", avatarLabel = "欧", avatarColor = Color.rgb(0, 122, 255), side = side, isSimulated = true
            )
            SimScene.STRANGER_NUMBER -> CapsuleSession(
                sessionId = id, sourceLabel = "手机", title = "138····8848", titleSp = 10.5f,
                subtitle = "上海·骚扰", avatarLabel = "", avatarColor = Color.rgb(142, 142, 147), side = side, isSimulated = true
            )
            SimScene.WECHAT_VIDEO -> CapsuleSession(
                sessionId = id, sourceLabel = "微信", title = "林晓雨", titleSp = 12f,
                subtitle = "微信视频来电", isVideo = true, avatarLabel = "林", avatarColor = Color.rgb(52, 199, 89), side = side, isSimulated = true
            )
            SimScene.WECHAT_CLONE -> CapsuleSession(
                sessionId = id, sourceLabel = "微信", title = "陈经理", titleSp = 12f,
                subtitle = "尾号6688", isClone = true, avatarLabel = "陈", avatarColor = Color.rgb(175, 82, 222), side = side, isSimulated = true
            )
            SimScene.EAR_PICKUP_PANEL -> CapsuleSession(
                sessionId = id, sourceLabel = "通话", title = "王先生",
                subtitle = "通话中 · 免提预览", isSecondaryInCall = true,
                avatarLabel = "王", avatarColor = Color.rgb(90, 200, 250), side = side, isSimulated = true
            )
        }
    }

    @Suppress("DEPRECATION")
    fun postRealTestCallNotification(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        nm.createNotificationChannel(
            NotificationChannel(TEST_CHANNEL_ID, "模拟来电测试通道", NotificationManager.IMPORTANCE_HIGH).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
        )

        val openPi = PendingIntent.getActivity(
            context, 101,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val answerPi = actionBroadcastPi(context, 201, TestCallActionReceiver.ACTION_ANSWER)
        val declinePi = actionBroadcastPi(context, 202, TestCallActionReceiver.ACTION_DECLINE)

        val builder = Notification.Builder(context, TEST_CHANNEL_ID)
            .addExtras(android.os.Bundle().apply { putBoolean(EXTRA_GRIP_TEST_CALL, true) })
            .setSmallIcon(R.drawable.ic_call_24)
            .setContentTitle("林晓雨")
            .setContentText("微信语音来电 · 尾号 5200")
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .addAction(0, "接听", answerPi)
            .addAction(0, "挂断", declinePi)

        return try {
            nm.notify(TEST_NOTIFICATION_ID, builder.build())
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun actionBroadcastPi(context: Context, requestCode: Int, action: String): PendingIntent {
        val intent = Intent(context, TestCallActionReceiver::class.java).apply {
            this.action = action
            `package` = context.packageName
        }
        return PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun cancelRealTestCallNotification(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(TEST_NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
    }
}
