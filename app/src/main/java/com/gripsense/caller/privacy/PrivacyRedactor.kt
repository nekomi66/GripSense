package com.gripsense.caller.privacy

/**
 * 锁屏隐私脱敏器（纯函数，无副作用）：
 * - 中文姓名：保留首字 + "*"（如 "欧阳..." → "欧*"，"张工" → "张*"）
 * - 英文/拉丁姓名：保留首字母 + "*"
 * - 手机号/纯数字或号码形态：直接返回 "新来电"，绝不暴露任何号码数字
 */
object PrivacyRedactor {

    private val digitRegex = Regex(".*\\d{4,}.*")

    fun maskTitle(rawTitle: String): String {
        val t = rawTitle.trim()
        if (t.isEmpty()) return "新来电"
        if (digitRegex.matches(t)) return "新来电"
        if (t.length < 2) return "新来电"
        val first = t.first()
        return if (first.isLetter()) "$first*" else "新来电"
    }

    fun maskSubtitle(sourceLabel: String): String {
        val src = sourceLabel.trim().ifEmpty { "来电" }
        return "$src · 号码已隐藏"
    }
}
