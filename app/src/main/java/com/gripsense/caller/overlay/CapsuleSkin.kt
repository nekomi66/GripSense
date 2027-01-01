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
    GRAPHITE("GRAPHITE", "石墨灰调", 0xFF71717A.toInt()),
    OCEAN("OCEAN", "深海蓝调", 0xFF2563EB.toInt()),
    SUNSET("SUNSET", "落日余晖", 0xFFFB7185.toInt()),
    LIME("LIME", "青柠汽水", 0xFFA3E635.toInt()),
    ROSE("ROSE", "玫瑰暗夜", 0xFFBE123C.toInt()),
    MIDNIGHT("MIDNIGHT", "午夜星空", 0xFF4F46E5.toInt()),
    MINT("MINT", "薄荷清风", 0xFF2DD4BF.toInt()),
    PEACH("PEACH", "蜜桃气泡", 0xFFFDA4AF.toInt()),
    LAVENDER("LAVENDER", "薰衣草", 0xFFA78BFA.toInt()),
    MOCHA("MOCHA", "摩卡拿铁", 0xFFA16207.toInt()),
    CRIMSON("CRIMSON", "赤焰", 0xFFEF4444.toInt()),
    FOREST("FOREST", "深林", 0xFF16A34A.toInt()),
    TWILIGHT("TWILIGHT", "暮光渐变", 0xFFF97316.toInt()),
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
/** 胶囊按键填充方式：实心（原版）/ 描边 / 柔和。描边与柔和统一压深色衬底，任意皮肤上图标 ≥3:1。 */
enum class CapsuleButtonStyle(val prefValue: String, val label: String) {
    FILL("FILL", "实心"),
    OUTLINE("OUTLINE", "描边"),
    SOFT("SOFT", "柔和");

    companion object {
        fun fromPref(value: String?): CapsuleButtonStyle =
            entries.firstOrNull { it.prefValue == value } ?: FILL
    }
}

data class CapsuleAppearance(
    val formStyle: CapsuleFormStyle = CapsuleFormStyle.CLASSIC_BUTTONS,
    val materialMode: CapsuleMaterialMode = CapsuleMaterialMode.SYSTEM_BLUR,
    val skinPreset: CapsuleSkinPreset = CapsuleSkinPreset.OBSIDIAN,
    val customTintColor: Int = CapsuleSkinPreset.CUSTOM.previewHex,
    val opacityPercent: Int = 100,
    val blurActive: Boolean = false,
    val buttonStyle: CapsuleButtonStyle = CapsuleButtonStyle.FILL,
    val showHead: Boolean = true,
    val sizePreset: CapsuleSizePreset = CapsuleSizePreset.MEDIUM,
    val cornerStyle: CapsuleCornerStyle = CapsuleCornerStyle.EDGE,
    val edgeStyle: CapsuleEdgeStyle = CapsuleEdgeStyle.STD,
    val shadowStyle: CapsuleShadowStyle = CapsuleShadowStyle.STD,
    val animStyle: CapsuleAnimStyle = CapsuleAnimStyle.SLIDE,
    val positionPreset: CapsulePositionPreset = CapsulePositionPreset.MID,
    val blurRadiusDp: Int = 24,
    val customColorA: Int = customTintColor,
    val customColorB: Int = 0xFF0369A1.toInt(),
    val customGlow: Int = 0xFFBAE6FD.toInt()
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
                CapsuleMaterialMode.SOLID -> Color.TRANSPARENT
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

        val spec = accentSpecFor(appearance, dark)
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
            CapsuleMaterialMode.SOLID -> 0
        }
        val glowColor = if (appearance.skinPreset == CapsuleSkinPreset.CUSTOM) {
            val customGlowAlpha = when (appearance.materialMode) {
                CapsuleMaterialMode.LIQUID -> if (dark) 96 else 104
                CapsuleMaterialMode.FROSTED -> if (dark) 52 else 58
                CapsuleMaterialMode.SYSTEM_BLUR -> if (dark) 44 else 42
                CapsuleMaterialMode.SOLID -> 0
            }
            ColorUtils.setAlphaComponent(appearance.customGlow, customGlowAlpha)
        } else {
            ColorUtils.setAlphaComponent(spec.primary, glowAlpha)
        }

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

    private fun accentSpecFor(appearance: CapsuleAppearance, dark: Boolean): AccentSpec {
        val preset = appearance.skinPreset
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
                secondary = 0xFF64748B.toInt(),
                darkBlend = 0.20f,
                lightBlend = 0.15f
            )

            CapsuleSkinPreset.GRAPHITE -> AccentSpec(
                primary = 0xFF71717A.toInt(),
                secondary = 0xFF27272A.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.16f
            )

            CapsuleSkinPreset.OCEAN -> AccentSpec(
                primary = 0xFF2563EB.toInt(),
                secondary = 0xFF1E3A8A.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.16f
            )

            CapsuleSkinPreset.SUNSET -> AccentSpec(
                primary = 0xFFFB7185.toInt(),
                secondary = 0xFF9A3412.toInt(),
                darkBlend = 0.22f,
                lightBlend = 0.16f
            )

            CapsuleSkinPreset.LIME -> AccentSpec(
                primary = 0xFF84CC16.toInt(),
                secondary = 0xFF14532D.toInt(),
                darkBlend = 0.20f,
                lightBlend = 0.14f
            )

            CapsuleSkinPreset.ROSE -> AccentSpec(
                primary = 0xFFBE123C.toInt(),
                secondary = 0xFF4C0519.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.16f
            )

            CapsuleSkinPreset.MIDNIGHT -> AccentSpec(
                primary = 0xFF4F46E5.toInt(),
                secondary = 0xFF0F172A.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.17f
            )

            CapsuleSkinPreset.MINT -> AccentSpec(
                primary = 0xFF2DD4BF.toInt(),
                secondary = 0xFF0F766E.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.17f
            )

            CapsuleSkinPreset.PEACH -> AccentSpec(
                primary = 0xFFFDA4AF.toInt(),
                secondary = 0xFFEA580C.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.17f
            )

            CapsuleSkinPreset.LAVENDER -> AccentSpec(
                primary = 0xFFA78BFA.toInt(),
                secondary = 0xFF6D28D9.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.17f
            )

            CapsuleSkinPreset.MOCHA -> AccentSpec(
                primary = 0xFFA16207.toInt(),
                secondary = 0xFF451A03.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.17f
            )

            CapsuleSkinPreset.CRIMSON -> AccentSpec(
                primary = 0xFFEF4444.toInt(),
                secondary = 0xFF7F1D1D.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.17f
            )

            CapsuleSkinPreset.FOREST -> AccentSpec(
                primary = 0xFF16A34A.toInt(),
                secondary = 0xFF052E16.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.17f
            )

            CapsuleSkinPreset.TWILIGHT -> AccentSpec(
                primary = 0xFFF97316.toInt(),
                secondary = 0xFF7C3AED.toInt(),
                darkBlend = 0.24f,
                lightBlend = 0.17f
            )

            CapsuleSkinPreset.CUSTOM -> {
                // 自定义三色：主色 A + 辅色 B 线性渐变，glow 独立用于内发光
                val primary = ColorUtils.setAlphaComponent(appearance.customColorA, 255)
                val secondary = ColorUtils.setAlphaComponent(appearance.customColorB, 255)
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

            // 纯色：不依赖系统模糊，不透明渐变，低端机 / 关闭模糊时与预览一致
            CapsuleMaterialMode.SOLID -> {
                if (dark) {
                    intArrayOf(Color.parseColor("#FF1B1E26"), Color.parseColor("#FF262B36"), Color.parseColor("#FF1B1E26"))
                } else {
                    intArrayOf(Color.parseColor("#FFFFFFFF"), Color.parseColor("#FFEEF2F8"), Color.parseColor("#FFF7F9FC"))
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
