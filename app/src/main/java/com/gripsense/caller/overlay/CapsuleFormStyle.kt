package com.gripsense.caller.overlay

/**
 * 侧边来电胶囊形态选择：
 * 1. CLASSIC_BUTTONS：74dp 经典半胶囊（头像姓名 + 接听/挂断双圆键）
 * 2. SWIPE_VERTICAL：74dp 纵向滑轨胶囊（单拇指上滑接听、下滑拒接）
 * 3. BUBBLE_SLIM：64dp 极窄胶囊 + 内侧毛玻璃信息气泡（2.5 秒自动收起）
 * 4. HORIZONTAL_BAR：横向贴边灵动药丸条（信息与按钮横向并排，纵向占用最小）
 * 5. MINI_FLOATING：54dp 超窄纯图标微胶囊（极致隐形，不遮挡屏幕内容）
 * 6. TRIO：74dp 三键纵排（接听 / 免提 / 挂断）
 * 7. PUCK：134dp 贴边半圆盘
 * 8. RIBBON：30dp 双段侧条（系统绿接听 / 系统红拒接）
 * 9. CARD：236dp 来电名片（药丸动作键）
 * 10. WAVE：92dp 声波律动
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
    ),
    TRIO(
        prefValue = "TRIO",
        label = "三键纵排",
        description = "74dp 窄身三键纵排：头像与姓名之下依次显示接听、免提、挂断，来电时就能看到通话中的操作面板。"
    ),
    PUCK(
        prefValue = "PUCK",
        label = "贴边圆盘",
        description = "134dp 贴边半圆盘：整块圆盘从屏幕边缘探出，姓名下方是放大的接听键与一枚挂断键，拇指一按就到。"
    ),
    RIBBON(
        prefValue = "RIBBON",
        label = "双段侧条",
        description = "30dp 双段侧条：上半段系统绿接听、下半段系统红拒接，白字竖排；只响应尺寸、圆角、高光与投影，接通后回落为经典三键。"
    ),
    CARD(
        prefValue = "CARD",
        label = "来电名片",
        description = "236dp 来电名片：头像、姓名、副标与号码纵向排开，底部两枚药丸动作键（图标 + 接听 / 挂断）。"
    ),
    WAVE(
        prefValue = "WAVE",
        label = "声波律动",
        description = "92dp 声波律动：头像与姓名下方是 7 根错相律动的声波竖条，紧凑双键横排，适合音频与通话场景。"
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
