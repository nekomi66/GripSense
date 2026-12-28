package com.gripsense.caller.util

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator

/**
 * 差异化线性马达震动反馈：
 * - 接听：清脆短震（优先预置 EFFECT_CLICK）
 * - 挂断：微沉双震（两段由轻到沉的波形）
 * - 拖拽/手势切换：极轻 tick
 */
object HapticUtil {

    @Suppress("DEPRECATION")
    private fun vibrator(context: Context): Vibrator? {
        val v = context.getSystemService(Vibrator::class.java) ?: return null
        return if (v.hasVibrator()) v else null
    }

    private fun play(context: Context, effect: VibrationEffect) {
        try {
            vibrator(context)?.vibrate(effect)
        } catch (_: Throwable) {
            // 无马达或被系统限制震动时静默降级
        }
    }

    fun acceptCrisp(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            play(context, VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        } else {
            play(context, VibrationEffect.createOneShot(20L, 190))
        }
    }

    fun declineDouble(context: Context) {
        val timings = longArrayOf(0L, 30L, 55L, 46L)
        val amplitudes = intArrayOf(0, 150, 0, 215)
        play(context, VibrationEffect.createWaveform(timings, amplitudes, -1))
    }

    fun touchTick(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            play(context, VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        } else {
            play(context, VibrationEffect.createOneShot(10L, 90))
        }
    }
}
