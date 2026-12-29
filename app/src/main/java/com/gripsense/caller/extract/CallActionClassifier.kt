package com.gripsense.caller.extract

/**
 * 通话通知按钮文案纯判定（零 Android 依赖，可直接 JVM 单测）。
 *
 * 背景：部分 ROM/运营商的通话中常驻通知标题仍是联系人/号码、正文是 00:05 时长，
 * 动作按钮为「免提 / 静音 / 挂断」（或纯图标）。旧版按位置猜测「最后一个/第一个按钮 = 接听」，
 * 会把免提或挂断当成接听，进而把通话中通知误判为响铃来电，导致三键胶囊回跳接听/挂断。
 */
object CallActionClassifier {
    private val acceptKeywords = listOf("接听", "接受", "应答", "accept", "answer")

    // 这些词只可能出现在通话接通后的控制条上，绝不会出现在「接听」按钮上
    private val inCallAudioControlKeywords = listOf(
        "免提", "扬声器", "静音", "麦克风", "speaker", "mute", "loudspeaker"
    )

    private val hangUpKeywords = listOf(
        "挂断", "挂机", "结束通话", "结束", "hang up", "hangup", "end call", "end_call"
    )

    private val ringingHintKeywords = listOf(
        "来电", "邀请", "响铃", "呼叫你", "incoming", "ringing"
    )

    // 通话时长，例如 00:05、1:23、12:34（排除普通长号码）
    private val durationRegex = Regex("(^|[^0-9])([0-5]?[0-9]:[0-5][0-9])([^0-9]|$)")

    fun hasAcceptKeyword(title: CharSequence?): Boolean {
        val t = title?.toString()?.trim()?.lowercase().orEmpty()
        if (t.isEmpty()) return false
        if (t.contains("不接") || t.contains("拒") || t.contains("decline")) return false
        return acceptKeywords.any { t.contains(it) }
    }

    fun hasHangUpKeyword(title: CharSequence?): Boolean {
        val t = title?.toString()?.trim()?.lowercase().orEmpty()
        if (t.isEmpty()) return false
        return hangUpKeywords.any { t.contains(it) }
    }

    fun hasAudioControlKeyword(title: CharSequence?): Boolean {
        val t = title?.toString()?.trim()?.lowercase().orEmpty()
        if (t.isEmpty()) return false
        return inCallAudioControlKeywords.any { t.contains(it) }
    }

    fun looksLikeCallDuration(hintText: String): Boolean = durationRegex.containsMatchIn(hintText)

    /**
     * 在「没有明确接听文字/EXTRA_ANSWER_INTENT」的前提下，是否禁止按位置猜测接听按钮。
     */
    fun shouldSuppressFallbackAccept(
        actionTitles: List<String>,
        hintText: String,
        hasExplicitAccept: Boolean,
        isOngoingEvent: Boolean,
        hasFullScreenIntent: Boolean
    ): Boolean {
        if (hasExplicitAccept) return false

        // 1) 动作标题里出现免提/静音/扬声器/麦克风：这是通话中控制条，不是来电接听条
        if (actionTitles.any { hasAudioControlKeyword(it) }) return true

        // 2) ongoing 通知正文/标题带通话计时（如 00:05）：典型的通话中常驻通知
        if (isOngoingEvent && looksLikeCallDuration(hintText)) return true

        // 3) ongoing 通知带明确「挂断」按钮且没有任何响铃提示：如 [挂断] / [免提, 挂断]
        val lowerHint = hintText.lowercase()
        val hasHangUpTitle = actionTitles.any { hasHangUpKeyword(it) }
        val hasRingHint = ringingHintKeywords.any { lowerHint.contains(it) } ||
            actionTitles.any { title -> ringingHintKeywords.any { title.lowercase().contains(it) } }
        if (isOngoingEvent && hasHangUpTitle && !hasRingHint) return true

        // 4) ongoing 且非全屏横幅，同时动作里只有「拒接/结束」类而没有接听字样：
        // 排除带明确「拒接+接听」但接听文案异常的极少数情况（无 FSI 时不按位置猜挂断旁边的按钮）。
        if (isOngoingEvent && !hasFullScreenIntent && actionTitles.isNotEmpty()) {
            val onlyDeclineLike = actionTitles.any {
                val lt = it.lowercase()
                (lt.contains("拒") || lt.contains("decline") || lt.contains("reject")) &&
                    !hasAcceptKeyword(it)
            }
            if (onlyDeclineLike && !hasRingHint) return true
        }

        return false
    }
}
