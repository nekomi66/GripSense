package com.gripsense.caller.action

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import com.gripsense.caller.audio.AudioRouteHelper
import com.gripsense.caller.shizuku.ShizukuManager
import com.gripsense.caller.statemachine.CapsuleSession
import com.gripsense.caller.util.HapticUtil

data class StepAttempt(
    val step: Int,
    val channelLabel: String,
    val dispatched: Boolean
)

/**
 * 接听 / 挂断分轨动作执行器（单轨发送器 + 系统静音/音频路由）。
 *
 * 注意：PendingIntent.send() 返回成功只代表指令已投递给系统，不代表电话已接通/挂断。
 * 是否真正生效由 CallRuntime 在延迟后读取 TelephonyManager.callState 与通知存活状态做真实状态核验，
 * 未通过则自动升级下一轨。本类保证每个通道真实调用、参数齐全、权限与 API 版本严格检查。
 */
@Suppress("DEPRECATION")
class CallActionExecutor(private val context: Context) {

    private val telecomManager: TelecomManager? =
        context.getSystemService(TelecomManager::class.java)
    private val audioManager: AudioManager? =
        context.getSystemService(AudioManager::class.java)
    private val notificationManager: NotificationManager? =
        context.getSystemService(NotificationManager::class.java)
    private val audioRouteHelper = AudioRouteHelper(context)

    @Volatile
    private var mutedRingByUs: Boolean = false

    private fun hasPermission(perm: String): Boolean {
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun executeStep(session: CapsuleSession, isAnswer: Boolean, step: Int): StepAttempt {
        if (isAnswer) {
            if (session.isCarrierCall) {
                return when (step) {
                    0 -> {
                        val ok = sendPendingIntentWithOptions(session.acceptActionIntent)
                        StepAttempt(step, "通知「接听」Action（系统电话身份执行）", ok)
                    }
                    1 -> {
                        val ok = callTelecomAccept()
                        StepAttempt(step, "TelecomManager.acceptRingingCall()", ok)
                    }
                    2 -> {
                        val ok = ShizukuManager.isReady() && ShizukuManager.telecomAction(1)
                        StepAttempt(step, "Shizuku 调用 Telecom 服务接口", ok)
                    }
                    else -> {
                        val ok = ShizukuManager.isReady() && ShizukuManager.sendKeyEvent(KEYCODE_HEADSETHOOK)
                        StepAttempt(step, "Shizuku 注入耳机接听键(HEADSETHOOK=79)", ok)
                    }
                }
            } else {
                // VoIP 接听：优先通知原生「接听」Action -> 开启无障碍辅助时唤起目标应用并识别屏幕接听键自动点按
                return when (step) {
                    0 -> {
                        val ok = sendPendingIntentWithOptions(session.acceptActionIntent)
                        StepAttempt(step, "${session.sourceLabel}「接听」Action", ok)
                    }
                    1 -> {
                        val a11yReady = com.gripsense.caller.data.PrefsRepository(context).voipAccessibilityAssistEnabled &&
                            com.gripsense.caller.service.VoipCallAccessibilityService.isConnected()
                        if (a11yReady) {
                            val armed = com.gripsense.caller.service.VoipCallAccessibilityService.armAction(
                                targetPackage = session.packageName,
                                isAnswer = true,
                                timeoutMs = 4500L
                            ) { clicked ->
                                onVoipAccessibilityResult?.invoke(session.sessionId, true, clicked)
                            }
                            launchVoipAppUi(session)
                            StepAttempt(step, "唤起 ${session.sourceLabel} 并无障碍识别接听键", armed)
                        } else {
                            StepAttempt(step, "未开启无障碍辅助接听（${session.sourceLabel} 无原生接听接口）", false)
                        }
                    }
                    else -> {
                        // 安全红线：不对 VoIP 注入耳机键，避免通话接通后被二次耳机键信号挂断
                        StepAttempt(step, "未暴露接听 Action（需手动接听）", false)
                    }
                }
            }
        } else {
            if (session.isCarrierCall) {
                if (session.isSecondaryInCall) {
                    val hasOngoingPi = session.declineActionIntent != null
                    return when (step) {
                        0 -> if (hasOngoingPi) {
                            val ok = sendPendingIntentWithOptions(session.declineActionIntent)
                            StepAttempt(step, "通话通知「挂断」Action", ok)
                        } else {
                            val ok = callTelecomEnd()
                            StepAttempt(step, "TelecomManager.endCall()", ok)
                        }
                        1 -> if (hasOngoingPi) {
                            val ok = callTelecomEnd()
                            StepAttempt(step, "TelecomManager.endCall()", ok)
                        } else {
                            val ok = ShizukuManager.isReady() && ShizukuManager.telecomAction(2)
                            StepAttempt(step, "Shizuku 调用 Telecom 挂断接口", ok)
                        }
                        2 -> {
                            val ok = ShizukuManager.isReady() && ShizukuManager.telecomAction(2)
                            StepAttempt(step, "Shizuku 调用 Telecom 挂断接口", ok)
                        }
                        else -> {
                            val ok = ShizukuManager.isReady() && ShizukuManager.sendKeyEvent(KEYCODE_ENDCALL)
                            StepAttempt(step, "Shizuku 注入挂断键(KEYCODE_ENDCALL=6)", ok)
                        }
                    }
                }
                return when (step) {
                    0 -> {
                        val ok = callTelecomEnd()
                        StepAttempt(step, "TelecomManager.endCall()", ok)
                    }
                    1 -> {
                        val ok = sendPendingIntentWithOptions(session.declineActionIntent)
                        StepAttempt(step, "通知「挂断/拒接」Action", ok)
                    }
                    2 -> {
                        val ok = ShizukuManager.isReady() && ShizukuManager.telecomAction(2)
                        StepAttempt(step, "Shizuku 调用 Telecom 挂断接口", ok)
                    }
                    else -> {
                        val ok = ShizukuManager.isReady() && ShizukuManager.sendKeyEvent(KEYCODE_ENDCALL)
                        StepAttempt(step, "Shizuku 注入挂断键(KEYCODE_ENDCALL=6)", ok)
                    }
                }
            } else {
                return when (step) {
                    0 -> {
                        val ok = sendPendingIntentWithOptions(session.declineActionIntent)
                        StepAttempt(step, "${session.sourceLabel}「挂断/拒绝」Action", ok)
                    }
                    1 -> {
                        val a11yReady = com.gripsense.caller.data.PrefsRepository(context).voipAccessibilityAssistEnabled &&
                            com.gripsense.caller.service.VoipCallAccessibilityService.isConnected()
                        if (a11yReady) {
                            val armed = com.gripsense.caller.service.VoipCallAccessibilityService.armAction(
                                targetPackage = session.packageName,
                                isAnswer = false,
                                timeoutMs = 4500L
                            ) { clicked ->
                                onVoipAccessibilityResult?.invoke(session.sessionId, false, clicked)
                            }
                            launchVoipAppUi(session)
                            StepAttempt(step, "唤起 ${session.sourceLabel} 并无障碍识别挂断键", armed)
                        } else {
                            val ok = ShizukuManager.isReady() && ShizukuManager.sendKeyEvent(KEYCODE_ENDCALL)
                            StepAttempt(step, "Shizuku 注入结束通话键(6)", ok)
                        }
                    }
                    else -> {
                        val ok = ShizukuManager.isReady() && ShizukuManager.sendKeyEvent(KEYCODE_ENDCALL)
                        StepAttempt(step, "Shizuku 注入结束通话键(6)", ok)
                    }
                }
            }
        }
    }

    @Volatile
    var onVoipAccessibilityResult: ((sessionId: String, isAnswer: Boolean, clicked: Boolean) -> Unit)? = null

    fun launchVoipAppUi(session: CapsuleSession): Boolean {
        if (sendPendingIntentWithOptions(session.contentIntent)) return true
        // 分身应用不能通过主空间包名拉起，避免误打开主微信
        if (session.isClone) return false
        val pkg = session.packageName
        if (pkg.isBlank()) return false
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            intent.addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
            val opts = buildStartOptionsBundle()
            if (opts != null) {
                context.startActivity(intent, opts)
            } else {
                context.startActivity(intent)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun maxSteps(session: CapsuleSession, isAnswer: Boolean): Int {
        if (isAnswer) return if (session.isCarrierCall) 4 else 2
        return if (session.isCarrierCall) 4 else 3
    }

    @SuppressLint("MissingPermission")
    private fun callTelecomAccept(): Boolean {
        if (!hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) return false
        val tm = telecomManager ?: return false
        return try {
            tm.acceptRingingCall()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun callTelecomEnd(): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        if (!hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) return false
        return try {
            telecomManager?.endCall() ?: false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 使用 7 参数 send 并附带后台启动允许的 options Bundle（Android 10–13 兼容与 Android 14+ PendingIntent BAL 优化）。
     * 若非 CanceledException 异常则降级到无参 pi.send()。
     */
    private fun sendPendingIntentWithOptions(pi: PendingIntent?): Boolean {
        if (pi == null) return false
        return try {
            val options: Bundle? = buildStartOptionsBundle()
            pi.send(context, 0, null, null, null, null, options)
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        } catch (_: Throwable) {
            try {
                pi.send()
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun buildStartOptionsBundle(): Bundle? {
        return try {
            val options = ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= 34) {
                // MODE_BACKGROUND_ACTIVITY_START_ALLOWED = 1（通过反射调用避免低版本编译期 lint 限制）
                try {
                    val m = options.javaClass.getMethod(
                        "setPendingIntentBackgroundActivityStartMode",
                        Int::class.javaPrimitiveType
                    )
                    m.invoke(options, 1)
                } catch (_: Throwable) {
                }
            }
            options.toBundle()
        } catch (_: Throwable) {
            null
        }
    }

    fun executeOutsideSwipeSilence(session: CapsuleSession): String {
        HapticUtil.touchTick(context)
        if (session.isSimulated) {
            return "已外滑静音收起「${session.title}」（模拟模式不改动系统音量；未挂断）"
        }
        val policyGranted = notificationManager?.isNotificationPolicyAccessGranted == true
        if (!policyGranted) {
            return "已收起侧边胶囊（未挂断，顶部原通知保留）；开启勿扰访问后外滑可直接静音本次铃声"
        }
        return try {
            val am = audioManager
            val wasAudible = am != null &&
                am.ringerMode == AudioManager.RINGER_MODE_NORMAL &&
                am.getStreamVolume(AudioManager.STREAM_RING) > 0
            if (wasAudible) {
                am?.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0)
                mutedRingByUs = true
                "已静音本次来电铃声并收起侧边胶囊（不挂断；通话结束后自动恢复铃声）"
            } else {
                "已收起侧边胶囊（当前手机已处于静音/震动，未改动音量）"
            }
        } catch (_: SecurityException) {
            "已收起侧边胶囊（系统拒绝静音操作，顶部通知保留）"
        }
    }

    fun restoreMutedRingIfNeeded() {
        if (!mutedRingByUs) return
        try {
            audioManager?.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_UNMUTE, 0)
        } catch (_: Throwable) {
        } finally {
            mutedRingByUs = false
        }
    }

    fun executeSpeakerToggle(session: CapsuleSession, desiredOn: Boolean): Boolean {
        HapticUtil.touchTick(context)
        if (session.speakerActionIntent != null && sendPendingIntentWithOptions(session.speakerActionIntent)) {
            return true
        }
        if (audioRouteHelper.setSpeakerOn(desiredOn)) {
            return true
        }
        return ShizukuManager.isReady() && ShizukuManager.setSpeakerphoneOn(desiredOn)
    }

    fun executeMuteToggle(session: CapsuleSession, desiredMuted: Boolean): Pair<Boolean, Boolean> {
        HapticUtil.touchTick(context)
        if (session.muteActionIntent != null && sendPendingIntentWithOptions(session.muteActionIntent)) {
            return Pair(true, desiredMuted)
        }
        val local = audioRouteHelper.setMicrophoneMute(desiredMuted)
        if (local.first) {
            return local
        }
        if (ShizukuManager.isReady() && ShizukuManager.setMicrophoneMute(desiredMuted)) {
            return Pair(true, desiredMuted)
        }
        return Pair(false, audioRouteHelper.isMicrophoneMuted())
    }

    fun setSpeakerOn(on: Boolean): Boolean {
        HapticUtil.touchTick(context)
        return audioRouteHelper.setSpeakerOn(on)
    }

    fun toggleMicrophoneMute(): Pair<Boolean, Boolean> {
        HapticUtil.touchTick(context)
        return audioRouteHelper.toggleMicrophoneMute()
    }

    companion object {
        private const val KEYCODE_ENDCALL = android.view.KeyEvent.KEYCODE_ENDCALL
        private const val KEYCODE_HEADSETHOOK = android.view.KeyEvent.KEYCODE_HEADSETHOOK
    }
}
