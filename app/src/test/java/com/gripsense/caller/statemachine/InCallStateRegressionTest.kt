package com.gripsense.caller.statemachine

import com.gripsense.caller.extract.CallActionClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归测试：接听后切到免提/静音/挂断三键，约 1 秒后不得闪回「接听 + 挂断」胶囊。
 */
class InCallStateRegressionTest {

    @Test
    fun ringingReplayOneSecondAfterAnswer_doesNotDowngradeInCall() {
        // 用户点击接听，会话已切到三键；1 秒后 Telecom 刷新通知，通知栏里仍是旧响铃卡片（OFFHOOK 态）
        assertTrue(
            InCallStatePolicy.shouldSuppressRingingRegression(
                sameSessionAlreadyInCall = true,
                samePackageInCallActive = true,
                callState = InCallStatePolicy.CS_OFFHOOK,
                hasExplicitAcceptAction = true
            )
        )
        // 即使没有电话权限读不到 callState(-1) 或瞬时 IDLE(0)，只要没有明确 RINGING，也一律抑制回跳
        assertTrue(
            InCallStatePolicy.shouldSuppressRingingRegression(true, true, InCallStatePolicy.CS_UNKNOWN, true)
        )
        assertTrue(
            InCallStatePolicy.shouldSuppressRingingRegression(false, true, InCallStatePolicy.CS_IDLE, false)
        )
    }

    @Test
    fun genuineSecondIncomingCallDuringRinging_isAllowed() {
        assertFalse(
            InCallStatePolicy.shouldSuppressRingingRegression(
                sameSessionAlreadyInCall = false,
                samePackageInCallActive = true,
                callState = InCallStatePolicy.CS_RINGING,
                hasExplicitAcceptAction = true
            )
        )
        // RINGING 但通知没有明确接听按钮（仅靠位置猜的）仍不覆盖现有通话中面板
        assertTrue(
            InCallStatePolicy.shouldSuppressRingingRegression(
                sameSessionAlreadyInCall = false,
                samePackageInCallActive = true,
                callState = InCallStatePolicy.CS_RINGING,
                hasExplicitAcceptAction = false
            )
        )
        assertFalse(
            InCallStatePolicy.shouldSuppressRingingRegression(false, false, InCallStatePolicy.CS_OFFHOOK, true)
        )
    }

    @Test
    fun inCallSessionOnlyDropsOnStrongEndEvidence() {
        // 通话中（OFFHOOK）或响铃（RINGING）：通知暂时取不到也绝不删除三键会话
        assertFalse(InCallStatePolicy.shouldDropInCallSession(InCallStatePolicy.CS_OFFHOOK, false, false))
        assertFalse(InCallStatePolicy.shouldDropInCallSession(InCallStatePolicy.CS_RINGING, false, false))

        // 电话明确 IDLE 且没有通话中常驻通知：允许销毁（不被滞留响铃卡片拖成僵尸面板）
        assertTrue(InCallStatePolicy.shouldDropInCallSession(InCallStatePolicy.CS_IDLE, false, true))
        assertFalse(InCallStatePolicy.shouldDropInCallSession(InCallStatePolicy.CS_IDLE, true, false))

        // 状态读取失败/无权限（-1）：remove->post 重建窗口内（通知还在或暂时都空）不误删；
        // 通知已真正移除且无通话中通知时才销毁
        assertFalse(InCallStatePolicy.shouldDropInCallSession(InCallStatePolicy.CS_UNKNOWN, false, true))
        assertTrue(InCallStatePolicy.shouldDropInCallSession(InCallStatePolicy.CS_UNKNOWN, false, false))
    }

    @Test
    fun fallbackAcceptIsNotGuessedOnInCallControlRows() {
        // 华为/运营商常见：标题是号码、正文是 00:05 计时，按钮是 [免提, 挂断]
        assertTrue(
            CallActionClassifier.shouldSuppressFallbackAccept(
                actionTitles = listOf("免提", "挂断"),
                hintText = "13800138000 00:05",
                hasExplicitAccept = false,
                isOngoingEvent = true,
                hasFullScreenIntent = false
            )
        )
        // [静音, 挂断] 或 [扬声器, 结束通话]
        assertTrue(
            CallActionClassifier.shouldSuppressFallbackAccept(
                actionTitles = listOf("静音", "挂断"),
                hintText = "张三 正在通话",
                hasExplicitAccept = false,
                isOngoingEvent = true,
                hasFullScreenIntent = false
            )
        )
        // 纯图标但带通话时长
        assertTrue(
            CallActionClassifier.shouldSuppressFallbackAccept(
                actionTitles = emptyList(),
                hintText = "13800138000 00:12",
                hasExplicitAccept = false,
                isOngoingEvent = true,
                hasFullScreenIntent = false
            )
        )
        // 通话中明确 [挂断] + ongoing 且无来电/邀请提示
        assertTrue(
            CallActionClassifier.shouldSuppressFallbackAccept(
                actionTitles = listOf("挂断"),
                hintText = "中国移动 移动网络通话",
                hasExplicitAccept = false,
                isOngoingEvent = true,
                hasFullScreenIntent = false
            )
        )
    }

    @Test
    fun fallbackAcceptStillWorksOnRealIncomingCalls() {
        // 明确有「接听」按钮时永不抑制
        assertFalse(
            CallActionClassifier.shouldSuppressFallbackAccept(
                actionTitles = listOf("拒接", "接听"),
                hintText = "林晓雨 来电",
                hasExplicitAccept = true,
                isOngoingEvent = true,
                hasFullScreenIntent = true
            )
        )
        // 纯图标全屏来电（无计时、无免提词、无挂断词）仍可兜底
        assertFalse(
            CallActionClassifier.shouldSuppressFallbackAccept(
                actionTitles = emptyList(),
                hintText = "13800138000 来电",
                hasExplicitAccept = false,
                isOngoingEvent = true,
                hasFullScreenIntent = true
            )
        )
        assertTrue(CallActionClassifier.hasAcceptKeyword("接听"))
        assertFalse(CallActionClassifier.hasAcceptKeyword("拒接"))
        assertFalse(CallActionClassifier.hasAcceptKeyword("不接听"))
        assertTrue(CallActionClassifier.hasHangUpKeyword("挂断"))
        assertTrue(CallActionClassifier.hasHangUpKeyword("结束通话"))
    }

    @Test
    fun activeCallStackKeepsSingleStableInCallEntry() {
        val stack = ActiveCallStack()
        val key = "0|com.android.incallui|100|null|1000"
        val ringing = CapsuleSession(
            sessionId = "call_$key",
            notificationKey = key,
            packageName = "com.android.incallui",
            title = "张三",
            subtitle = "手机来电",
            isCarrierCall = true,
            isSecondaryInCall = false
        )
        stack.upsert(ringing)
        assertEquals(1, stack.size())
        assertNotNull(stack.nextDisplaySession())

        val inCall = ringing.copy(isSecondaryInCall = true, acceptActionIntent = null, subtitle = "通话中")
        stack.upsert(inCall)

        assertEquals(1, stack.size())
        assertNull(stack.nextDisplaySession())
        assertEquals(1, stack.activeInCallSessions().size)
        assertTrue(stack.findByNotificationKey(key)?.isSecondaryInCall == true)
        assertEquals("call_$key", stack.findBySessionId("call_$key")?.sessionId)

        // Telecom 用新 key 投递通话中常驻通知时，能按包找到原三键会话，不会产生双份会话
        val foundByPkg = stack.findInCallByKeyOrPackage("0|com.android.incallui|101|null|1000", "com.android.incallui")
        assertEquals("call_$key", foundByPkg?.sessionId)
    }
}
