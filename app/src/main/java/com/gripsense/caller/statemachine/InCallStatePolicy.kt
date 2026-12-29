package com.gripsense.caller.statemachine

/**
 * 通话中三键态（免提/静音/挂断）的防回跳纯策略内核。
 *
 * 设计原则：
 * - 一旦某会话进入通话中（isSecondaryInCall = true），绝不被迟到/陈旧的响铃通知重放降级回响铃双键；
 * - 只有 TelephonyManager 明确报告 RINGING 且通知带「明确接听动作」（非位置猜测）时，
 *   才允许作为呼叫等待/第二通真实新来电展示；
 * - 通话中会话只允许在强证据下销毁（电话状态非 OFFHOOK/RINGING 且对应通话通知已消失），
 *   通知 remove->repost 重建或 key 切换不得误杀。
 */
object InCallStatePolicy {
    const val CS_UNKNOWN = -1
    const val CS_IDLE = 0
    const val CS_RINGING = 1
    const val CS_OFFHOOK = 2

    /**
     * 是否应忽略这条「响铃形态」的通知/会话展示，保留现有通话中三键面板。
     */
    fun shouldSuppressRingingRegression(
        sameSessionAlreadyInCall: Boolean,
        samePackageInCallActive: Boolean,
        callState: Int,
        hasExplicitAcceptAction: Boolean
    ): Boolean {
        if (!sameSessionAlreadyInCall && !samePackageInCallActive) return false
        val isGenuineNewRinging = callState == CS_RINGING && hasExplicitAcceptAction
        return !isGenuineNewRinging
    }

    /**
     * 是否允许销毁通话中三键会话。
     *
     * @param callState TelephonyManager.callState（无权限或读取失败为 -1）
     * @param hasOngoingCallNotification 当前 activeNotifications 中该通话对应包的通话中常驻通知仍存在
     * @param hasRingingNotificationForKey 当前 activeNotifications 中该 key 的响铃通知仍存在
     */
    fun shouldDropInCallSession(
        callState: Int,
        hasOngoingCallNotification: Boolean,
        hasRingingNotificationForKey: Boolean
    ): Boolean {
        // 电话仍处于通话中或响铃中：绝不销毁
        if (callState == CS_OFFHOOK || callState == CS_RINGING) return false
        // 电话状态明确 IDLE（已挂断/通话结束）：只要没有同包通话中常驻通知即可销毁，
        // 不等滞留在通知栏里的陈旧响铃卡片，避免僵尸三键面板。
        if (callState == CS_IDLE) return !hasOngoingCallNotification
        // 无 READ_PHONE_STATE 权限或状态读取失败：必须连通知证据也消失才销毁，防 remove->post 重建误杀
        return !hasOngoingCallNotification && !hasRingingNotificationForKey
    }
}
