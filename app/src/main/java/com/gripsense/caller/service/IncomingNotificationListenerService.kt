package com.gripsense.caller.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.gripsense.caller.statemachine.CallRuntime

/**
 * 旁路来电通知监听服务（绝不使用 AccessibilityService，不替换系统界面）。
 *
 * - onNotificationPosted：匹配来电特征后提取姓名/号码/头像/分身/视频标识进入 CallRuntime；
 * - onNotificationRemoved：一旦顶部原横幅被点击、对方挂断或被接听导致通知消失，
 *   立即通知 CallRuntime 同步销毁对应的侧边悬浮面板。
 */
class IncomingNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        com.gripsense.caller.statemachine.IncomingNotificationListenerHolder.activeInstance = this
        CallRuntime.onNotificationListenerConnected(this)
    }

    override fun onListenerDisconnected() {
        com.gripsense.caller.statemachine.IncomingNotificationListenerHolder.activeInstance = null
        CallRuntime.onNotificationListenerDisconnected()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn != null) {
            CallRuntime.onNotificationPosted(sbn)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (sbn != null) {
            CallRuntime.onNotificationRemoved(sbn.key)
        }
    }

    override fun onDestroy() {
        com.gripsense.caller.statemachine.IncomingNotificationListenerHolder.activeInstance = null
        CallRuntime.onNotificationListenerDestroyed(this)
        super.onDestroy()
    }
}
