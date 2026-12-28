package com.gripsense.caller.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.gripsense.caller.statemachine.CallRuntime

/**
 * 测试来电横幅自带「接听 / 挂断」按钮的广播接收器。
 * 模拟真实系统电话应用的行为：收到接听/挂断指令后撤销顶部来电横幅（触发 NLS onNotificationRemoved 同步销毁），
 * 并将动作结果回传给主进程状态机。
 */
class TestCallActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_ANSWER -> {
                CallSimulator.cancelRealTestCallNotification(context)
                CallRuntime.onTestBannerNativeAction(isAnswer = true)
            }

            ACTION_DECLINE -> {
                CallSimulator.cancelRealTestCallNotification(context)
                CallRuntime.onTestBannerNativeAction(isAnswer = false)
            }
        }
    }

    companion object {
        const val ACTION_ANSWER = "com.gripsense.caller.debug.TEST_BANNER_ANSWER"
        const val ACTION_DECLINE = "com.gripsense.caller.debug.TEST_BANNER_DECLINE"
    }
}
