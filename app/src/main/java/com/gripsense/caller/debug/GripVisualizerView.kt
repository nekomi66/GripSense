package com.gripsense.caller.debug

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.statemachine.LiveGripUiState
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 支持双页面风格（新风格 / 原风格）的实时智感握姿可视化卡片组件：
 * - 左侧绘制极简手机轮廓，实时高亮当前握持手侧边（左手蓝 / 右手绿），并用动态发光胶囊标注“手握到的垂直高度”；
 * - 右侧呈现大号握持手徽章、握持位置区间（高位/中位/低位 + 精确百分比 + 证据来源）、滚转角/换手次数与 S 平衡进度条。
 */
class GripVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var state: LiveGripUiState = LiveGripUiState()
    private var animS: Float = 0f
    private var animY: Float = 0.62f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val phoneRect = RectF()
    private val pillRect = RectF()
    private val trackRect = RectF()

    private val boldTypeface: Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    private val normalTypeface: Typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)

    private var cachedGradient: LinearGradient? = null
    private var cachedGradL: Float = Float.NaN
    private var cachedGradR: Float = Float.NaN
    private var cachedGradTop: Float = Float.NaN
    private var cachedGradColor: Int = 0

    fun updateState(newState: LiveGripUiState) {
        state = newState
        if (!newState.active) {
            animS = 0f
            animY = newState.gripYRatio.coerceIn(0.25f, 0.85f)
        } else {
            animS += (newState.scoreS.coerceIn(-1f, 1f) - animS) * 0.45f
            animY += (newState.gripYRatio.coerceIn(0.25f, 0.85f) - animY) * 0.40f
        }
        invalidate()
    }

    private fun isDark(): Boolean {
        val mask = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mask == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val dp = resources.displayMetrics.density
        val dark = isDark()

        val isLeft = state.side == HandSide.LEFT
        val unlearnedFallback = state.active && state.tierLabel == "未学习·兜底"
        val standby = !state.active
        val harmony = com.gripsense.caller.ui.UiStyle.isFresh(context)
        val accentColor: Int
        val textPrimary: Int
        val textSecondary: Int
        val surfaceTint: Int
        val borderStroke: Int
        if (harmony) {
            accentColor = if (unlearnedFallback || standby) {
                if (dark) Color.rgb(255, 165, 90) else Color.rgb(230, 126, 34)
            } else if (isLeft) {
                com.gripsense.caller.ui.UiStyle.color(context, com.gripsense.caller.R.attr.gsAccent)
            } else {
                com.gripsense.caller.ui.UiStyle.color(context, com.gripsense.caller.R.attr.gsGreen)
            }
            textPrimary = com.gripsense.caller.ui.UiStyle.color(context, com.gripsense.caller.R.attr.gsTextPrimary)
            textSecondary = com.gripsense.caller.ui.UiStyle.color(context, com.gripsense.caller.R.attr.gsTextSecondary)
            surfaceTint = com.gripsense.caller.ui.UiStyle.color(context, com.gripsense.caller.R.attr.gsSurface)
            borderStroke = com.gripsense.caller.ui.UiStyle.color(context, com.gripsense.caller.R.attr.gsCardStroke)
        } else {
            // 原风格：与历史版本逐像素一致，且不触发每帧 StyledAttributes 分配
            accentColor = if (unlearnedFallback || standby) {
                if (dark) Color.rgb(210, 155, 60) else Color.rgb(196, 128, 20)
            } else if (isLeft) {
                if (dark) Color.rgb(10, 132, 255) else Color.rgb(0, 122, 255)
            } else {
                if (dark) Color.rgb(48, 209, 88) else Color.rgb(52, 199, 89)
            }
            textPrimary = if (dark) Color.WHITE else Color.rgb(28, 28, 30)
            textSecondary = if (dark) Color.rgb(152, 152, 159) else Color.rgb(108, 108, 112)
            surfaceTint = if (dark) Color.rgb(36, 36, 40) else Color.rgb(242, 242, 247)
            borderStroke = if (dark) Color.argb(42, 255, 255, 255) else Color.argb(26, 0, 0, 0)
        }

        // 1. 左侧手机握姿剪影（宽约 54dp，居中放置）
        val phoneW = 52f * dp
        val phoneH = (h - 16f * dp).coerceAtLeast(86f * dp)
        val phoneLeft = 10f * dp
        val phoneTop = (h - phoneH) * 0.5f
        phoneRect.set(phoneLeft, phoneTop, phoneLeft + phoneW, phoneTop + phoneH)

        // 手机机身底色
        paint.style = Paint.Style.FILL
        paint.color = surfaceTint
        canvas.drawRoundRect(phoneRect, 14f * dp, 14f * dp, paint)

        // 前摄开孔：华为风居中挖孔圆点，苹果风灵动岛胶囊
        if (harmony) {
            paint.color = if (dark) Color.rgb(58, 62, 70) else Color.rgb(70, 74, 82)
            canvas.drawCircle(phoneRect.centerX(), phoneRect.top + 7.5f * dp, 2.1f * dp, paint)
        } else {
            val islandW = 16f * dp
            val islandH = 4f * dp
            rect.set(
                phoneRect.centerX() - islandW * 0.5f,
                phoneRect.top + 6f * dp,
                phoneRect.centerX() + islandW * 0.5f,
                phoneRect.top + 6f * dp + islandH
            )
            paint.color = if (dark) Color.rgb(66, 66, 72) else Color.rgb(198, 198, 204)
            canvas.drawRoundRect(rect, 2f * dp, 2f * dp, paint)
        }

        // 手机边框
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f * dp
        paint.color = borderStroke
        canvas.drawRoundRect(phoneRect, 14f * dp, 14f * dp, paint)

        // 实时握持位置光带（精确标出左手/右手握到的垂直位置！）
        val gripCenterY = phoneRect.top + phoneRect.height() * animY.coerceIn(0.22f, 0.85f)
        val gripHalfH = 14f * dp
        val gripBarW = 5.5f * dp
        val gripX = if (isLeft) phoneRect.left - 1.5f * dp else phoneRect.right - gripBarW + 1.5f * dp

        // 外发光晕
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(if (state.hasActiveGripTouch) 78 else 42, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        pillRect.set(
            gripX - 4f * dp,
            (gripCenterY - gripHalfH - 4f * dp).coerceAtLeast(phoneRect.top),
            gripX + gripBarW + 4f * dp,
            (gripCenterY + gripHalfH + 4f * dp).coerceAtMost(phoneRect.bottom)
        )
        canvas.drawRoundRect(pillRect, 8f * dp, 8f * dp, paint)

        // 实体握位指示胶囊
        paint.color = accentColor
        pillRect.set(
            gripX,
            (gripCenterY - gripHalfH).coerceAtLeast(phoneRect.top + 8f * dp),
            gripX + gripBarW,
            (gripCenterY + gripHalfH).coerceAtMost(phoneRect.bottom - 8f * dp)
        )
        canvas.drawRoundRect(pillRect, 3f * dp, 3f * dp, paint)

        // 内部水平参考点
        val dotX = if (isLeft) phoneRect.left + 12f * dp else phoneRect.right - 12f * dp
        paint.color = Color.argb(190, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        canvas.drawCircle(dotX, gripCenterY, 3.2f * dp, paint)

        // 2. 右侧实时信息面板
        val infoLeft = phoneRect.right + 18f * dp
        val infoRight = w - 4f * dp
        val infoWidth = (infoRight - infoLeft).coerceAtLeast(40f * dp)

        // 右上角证据等级胶囊（如「触控·强」「握姿·稳」「未学习」）
        val badgeText = if (unlearnedFallback) "未学习" else state.tierLabel
        paint.style = Paint.Style.FILL
        paint.typeface = boldTypeface
        paint.textSize = 11f * dp
        val badgeTw = paint.measureText(badgeText)
        val badgeW = badgeTw + 16f * dp
        val badgeH = 22f * dp
        rect.set(infoRight - badgeW, phoneTop + 4f * dp, infoRight, phoneTop + 4f * dp + badgeH)
        paint.color = Color.argb(if (dark) 52 else 30, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        canvas.drawRoundRect(rect, 11f * dp, 11f * dp, paint)
        paint.color = accentColor
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(badgeText, rect.centerX(), rect.centerY() + 4f * dp, paint)

        // 顶部状态标题（与右侧 badge 共用一行，按剩余宽度自动省略）
        val handText = when {
            standby -> "待机（未判定）"
            unlearnedFallback -> "握姿待识别"
            isLeft -> "左手握持"
            else -> "右手握持"
        }
        paint.textAlign = Paint.Align.LEFT
        paint.typeface = boldTypeface
        paint.textSize = 18.5f * dp
        paint.color = if (unlearnedFallback || standby) textSecondary else textPrimary
        val titleMaxWidth = (infoWidth - badgeW - 8f * dp).coerceAtLeast(28f * dp)
        canvas.drawText(fitText(handText, paint, titleMaxWidth), infoLeft, phoneTop + 21f * dp, paint)

        // 第二行：握持位置高度与来源（直接回答“右手握到的地方”）
        val pct = (animY * 100f).roundToInt()
        paint.textAlign = Paint.Align.LEFT
        paint.typeface = normalTypeface
        paint.textSize = 12.5f * dp
        paint.color = textSecondary
        val posLine = "握持位置：${state.gripZoneLabel} $pct% · ${state.gripSourceTag}"
        canvas.drawText(fitText(posLine, paint, infoWidth), infoLeft, phoneTop + 42f * dp, paint)

        // 第三行：姿态角与换手次数
        val rollInt = state.rollDeg.roundToInt()
        val pitchInt = state.pitchDeg.roundToInt()
        val metaLine = "滚转 ${if (rollInt >= 0) "+$rollInt" else "$rollInt"}°  ·  倾角 ${pitchInt}°  ·  换手 ${state.handoffCount} 次"
        paint.textSize = 11.5f * dp
        canvas.drawText(fitText(metaLine, paint, infoWidth), infoLeft, phoneTop + 60f * dp, paint)

        // 底部 S 方向平衡条（-1.0 左 <-> 0 <-> +1.0 右）
        val barTop = phoneTop + 74f * dp
        val barH = 8f * dp
        trackRect.set(infoLeft, barTop, infoRight, barTop + barH)
        paint.color = surfaceTint
        canvas.drawRoundRect(trackRect, barH * 0.5f, barH * 0.5f, paint)

        val midX = trackRect.centerX()
        val halfW = trackRect.width() * 0.5f
        val sClamped = animS.coerceIn(-1f, 1f)
        val fillEnd = midX + sClamped * halfW
        if (abs(sClamped) > 0.02f) {
            val l = minOf(midX, fillEnd)
            val r = maxOf(midX, fillEnd)
            if (cachedGradient == null ||
                cachedGradL != l ||
                cachedGradR != r ||
                cachedGradTop != barTop ||
                cachedGradColor != accentColor
            ) {
                cachedGradient = LinearGradient(
                    l, barTop, r, barTop,
                    Color.argb(120, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)),
                    accentColor,
                    Shader.TileMode.CLAMP
                )
                cachedGradL = l
                cachedGradR = r
                cachedGradTop = barTop
                cachedGradColor = accentColor
            }
            paint.shader = cachedGradient
            rect.set(l, barTop, r, barTop + barH)
            canvas.drawRoundRect(rect, barH * 0.5f, barH * 0.5f, paint)
            paint.shader = null
        }

        // 中线刻度
        paint.color = if (dark) Color.argb(90, 255, 255, 255) else Color.argb(70, 0, 0, 0)
        canvas.drawRect(midX - 0.75f * dp, barTop - 2f * dp, midX + 0.75f * dp, barTop + barH + 2f * dp, paint)

        // 滑块圆点
        paint.color = accentColor
        canvas.drawCircle(fillEnd, barTop + barH * 0.5f, 5.5f * dp, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(fillEnd, barTop + barH * 0.5f, 2.3f * dp, paint)

        // 刻度文案
        paint.textSize = 10f * dp
        paint.color = textSecondary
        paint.textAlign = Paint.Align.LEFT
        canvas.drawText("左手 (-1.0)", infoLeft, barTop + barH + 14f * dp, paint)
        paint.textAlign = Paint.Align.CENTER
        val sStr = if (animS >= 0f) "+%.2f".format(animS) else "%.2f".format(animS)
        paint.color = accentColor
        paint.typeface = boldTypeface
        canvas.drawText("S = $sStr", midX, barTop + barH + 14f * dp, paint)
        paint.typeface = normalTypeface
        paint.color = textSecondary
        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText("(+1.0) 右手", infoRight, barTop + barH + 14f * dp, paint)

        // 置信度可视化：|S| 越大证据越强；过低时明确提示弃权而非假装确定
        val confPct = (abs(sClamped) * 100f).roundToInt()
        val confLabel = when {
            standby -> "置信度 —（待机）"
            unlearnedFallback -> "置信度不足 · 点屏幕或速记教它识别"
            confPct >= 60 -> "判断置信度 $confPct% · 证据强"
            confPct >= 30 -> "判断置信度 $confPct% · 证据中"
            else -> "判断置信度 $confPct% · 证据弱，保持当前侧"
        }
        paint.textAlign = Paint.Align.LEFT
        paint.textSize = 11f * dp
        paint.color = if (confPct >= 30 && !standby && !unlearnedFallback) accentColor else textSecondary
        canvas.drawText(fitText(confLabel, paint, infoWidth), infoLeft, barTop + barH + 30f * dp, paint)
    }

    /** 将过长文字裁成带省略号的单行，保证右侧信息栏永远不会越界压到 left/right 之外。 */
    private fun fitText(text: String, paint: Paint, maxWidth: Float): String {
        if (maxWidth <= 0f) return ""
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsis = "…"
        var end = text.length
        while (end > 0 && paint.measureText(text, 0, end) + paint.measureText(ellipsis) > maxWidth) {
            end--
        }
        return if (end <= 0) ellipsis else text.substring(0, end) + ellipsis
    }
}
