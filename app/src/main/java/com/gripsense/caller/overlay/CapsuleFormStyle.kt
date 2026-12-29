package com.gripsense.caller.overlay

/**
 * 侧边来电胶囊形态选择：
 * 1. CLASSIC_BUTTONS：74dp 经典半胶囊（头像姓名 + 接听/挂断双圆键）
 * 2. SWIPE_VERTICAL：74dp 纵向滑轨胶囊（单拇指上滑接听、下滑拒接）
 * 3. BUBBLE_SLIM：64dp 极窄胶囊 + 内侧毛玻璃信息气泡（2.5 秒自动收起）
 * 4. HORIZONTAL_BAR：横向贴边灵动药丸条（信息与按钮横向并排，纵向占用最小）
 * 5. MINI_FLOATING：54dp 超窄纯图标微胶囊（极致隐形，不遮挡屏幕内容）
 */
enum class CapsuleFormStyle(
    val prefValue: String,
    val label: String,
    val description: String
) {
    CLASSIC_BUTTONS(
        prefValue = "CLASSIC_BUTTONS",
        label = "经典双键",
        description = "74dp 经典半胶囊：顶部头像与来电信息，下方独立接听/挂断大圆键；通话中自动切换为免提、静音、挂断三键。"
    ),
    SWIPE_VERTICAL(
        prefValue = "SWIPE_VERTICAL",
        label = "上下滑动",
        description = "单拇指纵向滑轨：按住滑块上滑接听、下滑拒接，有效防误触；接通后自动切换为免提、静音、挂断三键。"
    ),
    BUBBLE_SLIM(
        prefValue = "BUBBLE_SLIM",
        label = "极窄气泡",
        description = "64dp 极窄贴边胶囊 + 向内侧伸出横向毛玻璃信息气泡（2.5 秒自动收起）；通话中自动切换为三键控制。"
    ),
    HORIZONTAL_BAR(
        prefValue = "HORIZONTAL_BAR",
        label = "横向药丸",
        description = "横向贴边灵动条：来电信息与操作键水平并排，纵向占用极低，适合刷视频、看文档时来电不挡视野。"
    ),
    MINI_FLOATING(
        prefValue = "MINI_FLOATING",
        label = "极简微丸",
        description = "54dp 超窄纯图标微胶囊：隐藏大段文字，仅保留顶部小头像与紧凑按键，极致轻巧隐形。"
    );

    companion object {
        fun fromPref(value: String?, legacyLayoutModeB: Boolean = false): CapsuleFormStyle {
            if (!value.isNullOrBlank()) {
                entries.firstOrNull { it.prefValue == value }?.let { return it }
            }
            return if (legacyLayoutModeB) BUBBLE_SLIM else CLASSIC_BUTTONS
        }
    }
}
