package com.gripsense.caller.overlay

import android.graphics.Color
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt

/**
 * 胶囊皮肤配色预设。
 */
enum class CapsuleSkinPreset(
    val prefValue: String,
    val label: String,
    val previewHex: Int
) {
    OBSIDIAN("OBSIDIAN", "暗夜曜石", 0xFF1F2430.toInt()),
    AURORA("AURORA", "极光琉璃", 0xFF0EA5E9.toInt()),
    SAKURA("SAKURA", "樱花蜜桃", 0xFFF472B6.toInt()),
    CYBER_NEON("CYBER_NEON", "赛博霓虹", 0xFF8B5CF6.toInt()),
    EMERALD("EMERALD", "翡翠森屿", 0xFF10B981.toInt()),
    AMBER_GOLD("AMBER_GOLD", "暖阳鎏金", 0xFFF59E0B.toInt()),
    GLACIER("GLACIER", "冰川银白", 0xFF60A5FA.toInt()),
    CUSTOM("CUSTOM", "自定义色", 0xFF38BDF8.toInt());

    companion object {
        fun fromPref(value: String?): CapsuleSkinPreset {
            if (value.isNullOrBlank()) return OBSIDIAN
            return entries.firstOrNull { it.prefValue == value } ?: OBSIDIAN
        }
    }
}

/**
 * 解析后的玻璃皮肤调色板（已针对浅色/深色主题与材质模式做好可读性平衡）。
 */
data class CapsuleSkinPalette(
    val baseColors: IntArray,
    val glowColor: Int,
    val outerStrokeColor: Int,
    val innerStrokeColor: Int,
    val shimmerTintColor: Int,
    val bubbleBgColor: Int,
    val bubbleStrokeColor: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapsuleSkinPalette) return false
        return baseColors.contentEquals(other.baseColors) &&
            glowColor == other.glowColor &&
            outerStrokeColor == other.outerStrokeColor &&
            innerStrokeColor == other.innerStrokeColor &&
            shimmerTintColor == other.shimmerTintColor &&
            bubbleBgColor == other.bubbleBgColor &&
            bubbleStrokeColor == other.bubbleStrokeColor
    }

    override fun hashCode(): Int {
        var result = baseColors.contentHashCode()
        result = 31 * result + glowColor
        result = 31 * result + outerStrokeColor
        result = 31 * result + innerStrokeColor
        result = 31 * result + shimmerTintColor
        result = 31 * result + bubbleBgColor
        result = 31 * result + bubbleStrokeColor
        return result
    }
}

/**
 * 胶囊完整视觉外观配置。
 */
data class CapsuleAppearance(
    val formStyle: CapsuleFormStyle = CapsuleFormStyle.CLASSIC_BUTTONS,
    val materialMode: CapsuleMaterialMode = CapsuleMaterialMode.SYSTEM_BLUR,
    val skinPreset: CapsuleSkinPreset = CapsuleSkinPreset.OBSIDIAN,
    val customTintColor: Int = CapsuleSkinPreset.CUSTOM.previewHex,
    val opacityPercent: Int = 100,
    val blurActive: Boolean = false
) {
    val clampedOpacityPercent: Int
        get() = opacityPercent.coerceIn(30, 100)

    val opacityScale: Float
        get() = clampedOpacityPercent / 100f

    fun resolvePalette(dark: Boolean): CapsuleSkinPalette =
        CapsuleSkinPaletteResolver.resolve(this, dark)
}

internal fun scaleColorAlpha(color: Int, scale: Float): Int {
    val origAlpha = Color.alpha(color)
    if (origAlpha == 0) return Color.TRANSPARENT
    val scaled = (origAlpha * scale).roundToInt().coerceIn(0, 255)
    return ColorUtils.setAlphaComponent(color, scaled)
}

private object CapsuleSkinPaletteResolver {

    private data class AccentSpec(
        val primary: Int,
        val secondary: Int,
        val darkBlend: Float,
        val lightBlend: Float
    )

    fun resolve(appearance: CapsuleAppearance, dark: Boolean): CapsuleSkinPalette {
        val neutralBase = neutralBaseColors(appearance.materialMode, appearance.blurActive, dark)
        val neutralBubbleBg = if (dark) Color.parseColor("#D9232733") else Color.parseColor("#E8F7FAFD")

        if (appearance.skinPreset == CapsuleSkinPreset.OBSIDIAN) {
            val glow = when (appearance.materialMode) {
                CapsuleMaterialMode.LIQUID -> if (dark) Color.argb(48, 56, 189, 248) else Color.argb(56, 125, 211, 252)
                CapsuleMaterialMode.FROSTED -> if (dark) Color.argb(24, 94, 234, 212) else Color.argb(28, 186, 230, 253)
                CapsuleMaterialMode.SYSTEM_BLUR -> Color.TRANSPARENT
            }
            return CapsuleSkinPalette(
                baseColors = neutralBase,
                glowColor = glow,
                outerStrokeColor = Color.WHITE,
                innerStrokeColor = if (dark) Color.argb(30, 255, 255, 255) else Color.argb(110, 255, 255, 255),
                shimmerTintColor = Color.rgb(224, 242, 254),
                bubbleBgColor = neutralBubbleBg,
                bubbleStrokeColor = if (dark) Color.argb(55, 255, 255, 255) else Color.WHITE
            )
        }

        val spec = accentSpecFor(appearance.skinPreset, appearance.customTintColor, dark)
        val ratio = if (dark) spec.darkBlend else spec.lightBlend
        val midAccent = ColorUtils.blendARGB(spec.primary, spec.secondary, 0.5f)

        val tintedBase = IntArray(neutralBase.size) { index ->
            val accent = when {
                neutralBase.size == 2 -> if (index == 0) spec.primary else spec.secondary
                index == 0 -> spec.primary
                index == 1 -> midAccent
                else -> spec.secondary
            }
            val stopRatio = if (neutralBase.size == 3 && index == 1) (ratio * 1.12f).coerceAtMost(0.36f) else ratio
            blendPreservingAlpha(neutralBase[index], accent, stopRatio)
        }

        val glowAlpha = when (appearance.materialMode) {
            CapsuleMaterialMode.LIQUID -> if (dark) 62 else 66
            CapsuleMaterialMode.FROSTED -> if (dark) 34 else 38
            CapsuleMaterialMode.SYSTEM_BLUR -> if (dark) 30 else 28
        }
        val glowColor = ColorUtils.setAlphaComponent(spec.primary, glowAlpha)

        val outerStrokeColor = ColorUtils.blendARGB(Color.WHITE, spec.primary, if (dark) 0.36f else 0.28f)
        val innerStrokeBase = ColorUtils.blendARGB(Color.WHITE, spec.secondary, 0.28f)
        val innerStrokeColor = ColorUtils.setAlphaComponent(innerStrokeBase, if (dark) 38 else 115)
        val shimmerTintColor = ColorUtils.blendARGB(Color.WHITE, spec.primary, 0.42f)

        val bubbleBgColor = blendPreservingAlpha(
            neutralBubbleBg,
            spec.primary,
            if (dark) (ratio * 0.92f) else (ratio * 0.85f)
        )
        val bubbleStrokeColor = ColorUtils.setAlphaComponent(outerStrokeColor, if (dark) 78 else 215)

        return CapsuleSkinPalette(
            baseColors = tintedBase,
            glowColor = glowColor,
            outerStrokeColor = outerStrokeColor,
            innerStrokeColor = innerStrokeColor,
            shimmerTintColor = shimmerTintColor,
            bubbleBgColor = bubbleBgColor,
            bubbleStrokeColor = bubbleStrokeColor
        )
    }

    private fun accentSpecFor(preset: CapsuleSkinPreset, customTintColor: Int, dark: Boolean): AccentSpec {
        return when (preset) {
            CapsuleSkinPreset.AURORA -> AccentSpec(
                primary = 0xFF0EA5E9.toInt(),
                secondary = 0xFF6366F1.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.16f
            )

            CapsuleSkinPreset.SAKURA -> AccentSpec(
                primary = 0xFFF472B6.toInt(),
                secondary = 0xFFFB923C.toInt(),
                darkBlend = 0.22f,
                lightBlend = 0.17f
            )

            CapsuleSkinPreset.CYBER_NEON -> AccentSpec(
                primary = 0xFF8B5CF6.toInt(),
                secondary = 0xFF06B6D4.toInt(),
                darkBlend = 0.26f,
                lightBlend = 0.16f
            )

            CapsuleSkinPreset.EMERALD -> AccentSpec(
                primary = 0xFF10B981.toInt(),
                secondary = 0xFF14B8A6.toInt(),
                darkBlend = 0.22f,
                lightBlend = 0.15f
            )

            CapsuleSkinPreset.AMBER_GOLD -> AccentSpec(
                primary = 0xFFF59E0B.toInt(),
                secondary = 0xFFF97316.toInt(),
                darkBlend = 0.22f,
                lightBlend = 0.16f
            )

            CapsuleSkinPreset.GLACIER -> AccentSpec(
                primary = 0xFF60A5FA.toInt(),
                secondary = 0xFFCBD5E1.toInt(),
                darkBlend = 0.20f,
                lightBlend = 0.15f
            )

            CapsuleSkinPreset.CUSTOM -> {
                val primary = ColorUtils.setAlphaComponent(customTintColor, 255)
                val secondary = ColorUtils.blendARGB(
                    primary,
                    if (dark) Color.rgb(15, 23, 42) else Color.rgb(241, 245, 249),
                    0.24f
                )
                AccentSpec(
                    primary = primary,
                    secondary = secondary,
                    darkBlend = 0.24f,
                    lightBlend = 0.16f
                )
            }

            CapsuleSkinPreset.OBSIDIAN -> AccentSpec(
                primary = 0xFF1F2430.toInt(),
                secondary = 0xFF1F2430.toInt(),
                darkBlend = 0f,
                lightBlend = 0f
            )
        }
    }

    private fun neutralBaseColors(
        mode: CapsuleMaterialMode,
        blurActive: Boolean,
        dark: Boolean
    ): IntArray {
        return when (mode) {
            CapsuleMaterialMode.SYSTEM_BLUR -> {
                if (blurActive) {
                    if (dark) intArrayOf(Color.parseColor("#A81B1E26"), Color.parseColor("#9E242833"))
                    else intArrayOf(Color.parseColor("#B8F5F8FD"), Color.parseColor("#A8ECF2FA"))
                } else {
                    if (dark) intArrayOf(Color.parseColor("#D61A1D24"), Color.parseColor("#C52A303C"), Color.parseColor("#D11D2028"))
                    else intArrayOf(Color.parseColor("#E5F9FBFE"), Color.parseColor("#D4EEF4FB"), Color.parseColor("#E0F6F9FD"))
                }
            }

            CapsuleMaterialMode.FROSTED -> {
                if (dark) {
                    intArrayOf(Color.parseColor("#E21D212B"), Color.parseColor("#CF2C3342"), Color.parseColor("#DE1B1F28"))
                } else {
                    intArrayOf(Color.parseColor("#ECFFFFFF"), Color.parseColor("#DEEAF2F9"), Color.parseColor("#E8F5F9FD"))
                }
            }

            CapsuleMaterialMode.LIQUID -> {
                if (dark) {
                    intArrayOf(Color.parseColor("#A61C1C1E"), Color.parseColor("#7A2C2C2E"), Color.parseColor("#A61C1C1E"))
                } else {
                    intArrayOf(Color.parseColor("#B8FFFFFF"), Color.parseColor("#9ADFF1FF"), Color.parseColor("#B3EEF7FF"))
                }
            }
        }
    }

    private fun blendPreservingAlpha(baseArgb: Int, tintRgb: Int, ratio: Float): Int {
        val alpha = Color.alpha(baseArgb)
        val opaqueBase = ColorUtils.setAlphaComponent(baseArgb, 255)
        val opaqueTint = ColorUtils.setAlphaComponent(tintRgb, 255)
        val blended = ColorUtils.blendARGB(opaqueBase, opaqueTint, ratio.coerceIn(0f, 1f))
        return ColorUtils.setAlphaComponent(blended, alpha)
    }
}
