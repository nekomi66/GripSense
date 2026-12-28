package com.gripsense.caller.overlay

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import com.gripsense.caller.statemachine.HandSide
import java.util.Random

enum class CapsuleMaterialMode(val label: String) {
    SYSTEM_BLUR("原生毛玻璃"),
    FROSTED("经典磨砂"),
    LIQUID("液态玻璃");

    companion object {
        fun fromName(name: String?): CapsuleMaterialMode {
            return values().firstOrNull { it.name == name } ?: SYSTEM_BLUR
        }
    }
}

/**
 * 自绘玻璃材质 Drawable（不依赖 BlurView / Haze，跨应用背景模糊只走原生 FLAG_BLUR_BEHIND）。
 *
 * 三种可自由切换的视觉模式：
 * - SYSTEM_BLUR：Android 12+ 叠加真窗口背景模糊 + 通透色层；低版本（如 P40 Pro API 29）自动精绘磨砂质感；
 * - FROSTED：经典磨砂毛玻璃（高雾感噪点、柔和顶光、细腻渐变外沿）；
 * - LIQUID：液态玻璃（更低不透明度折射底 + 青蓝/暖紫环境色散光晕 + 双层棱线厚度高光 + 斜向流动彩光带）。
 *
 * 功耗纪律：phase（流光相位）只在入场或触摸瞬间由短时 ValueAnimator 驱动更新；
 * 静止时维持固定漂亮角度，绝不 60fps 空转刷新耗电。
 */
class GlassSurfaceDrawable(
    private val mode: CapsuleMaterialMode,
    private val dark: Boolean,
    private val side: HandSide,
    private val blurActive: Boolean,
    private val density: Float
) : Drawable() {

    @Volatile
    var phase: Float = 0.28f
        set(value) {
            field = value
            invalidateSelf()
        }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokeOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val strokeInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val innerRect = RectF()

    companion object {
        private val noiseBitmap: Bitmap by lazy {
            val size = 64
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val rnd = Random(20260606L)
            val pixels = IntArray(size * size)
            for (i in pixels.indices) {
                val v = rnd.nextInt(256)
                pixels[i] = Color.argb(255, v, v, v)
            }
            bmp.setPixels(pixels, 0, size, 0, 0, size, size)
            bmp
        }

        private val noiseShader: BitmapShader by lazy {
            BitmapShader(noiseBitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
    }

    private val outerRadiusPx: Float = 6f * density
    private val innerRadiusPx: Float = 30f * density

    private fun buildRadii(): FloatArray {
        val o = outerRadiusPx
        val i = innerRadiusPx
        return if (side.isLeft) {
            floatArrayOf(o, o, i, i, i, i, o, o)
        } else {
            floatArrayOf(i, i, o, o, o, o, i, i)
        }
    }

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return

        rect.set(0f, 0f, w, h)
        val radii = buildRadii()
        path.reset()
        path.addRoundRect(rect, radii, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(path)

        // 1. 玻璃基底折射渐变
        val baseColors: IntArray
        when (mode) {
            CapsuleMaterialMode.SYSTEM_BLUR -> {
                baseColors = if (blurActive) {
                    if (dark) intArrayOf(Color.parseColor("#A81B1E26"), Color.parseColor("#9E242833"))
                    else intArrayOf(Color.parseColor("#B8F5F8FD"), Color.parseColor("#A8ECF2FA"))
                } else {
                    // API 29（如鸿蒙 4.2）降级磨砂：更高雾度与上下渐变层次
                    if (dark) intArrayOf(Color.parseColor("#D61A1D24"), Color.parseColor("#C52A303C"), Color.parseColor("#D11D2028"))
                    else intArrayOf(Color.parseColor("#E5F9FBFE"), Color.parseColor("#D4EEF4FB"), Color.parseColor("#E0F6F9FD"))
                }
            }

            CapsuleMaterialMode.FROSTED -> {
                baseColors = if (dark) {
                    intArrayOf(Color.parseColor("#E21D212B"), Color.parseColor("#CF2C3342"), Color.parseColor("#DE1B1F28"))
                } else {
                    intArrayOf(Color.parseColor("#ECFFFFFF"), Color.parseColor("#DEEAF2F9"), Color.parseColor("#E8F5F9FD"))
                }
            }

            CapsuleMaterialMode.LIQUID -> {
                baseColors = if (dark) {
                    intArrayOf(Color.parseColor("#A61C1C1E"), Color.parseColor("#7A2C2C2E"), Color.parseColor("#A61C1C1E"))
                } else {
                    intArrayOf(Color.parseColor("#B8FFFFFF"), Color.parseColor("#9ADFF1FF"), Color.parseColor("#B3EEF7FF"))
                }
            }
        }
        val basePositions = if (baseColors.size == 2) floatArrayOf(0f, 1f) else floatArrayOf(0f, 0.55f, 1f)
        fillPaint.shader = LinearGradient(0f, 0f, w, h, baseColors, basePositions, Shader.TileMode.CLAMP)
        canvas.drawRect(rect, fillPaint)
        fillPaint.shader = null

        // 2. 液态/磨砂环境色散光晕（内侧下方的青蓝柔光团，模拟光线穿过玻璃色散）
        val glowCenterX = if (side.isLeft) w * 0.82f else w * 0.18f
        val glowColor = when (mode) {
            CapsuleMaterialMode.LIQUID -> if (dark) Color.argb(48, 56, 189, 248) else Color.argb(56, 125, 211, 252)
            CapsuleMaterialMode.FROSTED -> if (dark) Color.argb(24, 94, 234, 212) else Color.argb(28, 186, 230, 253)
            CapsuleMaterialMode.SYSTEM_BLUR -> Color.TRANSPARENT
        }
        if (glowColor != Color.TRANSPARENT) {
            overlayPaint.shader = RadialGradient(
                glowCenterX, h * 0.85f, w * 0.9f,
                glowColor, Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawRect(rect, overlayPaint)
            overlayPaint.shader = null
        }

        // 3. 细腻磨砂噪点纹理（消除纯半透明塑料感，形成玻璃雾面颗粒）
        overlayPaint.shader = noiseShader
        overlayPaint.alpha = when (mode) {
            CapsuleMaterialMode.LIQUID -> if (dark) 12 else 9
            CapsuleMaterialMode.FROSTED -> 22
            CapsuleMaterialMode.SYSTEM_BLUR -> if (blurActive) 8 else 20
        }
        canvas.drawRect(rect, overlayPaint)
        overlayPaint.shader = null
        overlayPaint.alpha = 255

        // 4. 顶部镜面聚光渐变（玻璃上沿反光）
        overlayPaint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.38f,
            if (dark) Color.parseColor("#30FFFFFF") else Color.parseColor("#B0FFFFFF"),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(rect, overlayPaint)
        overlayPaint.shader = null

        // 5. 斜向液态流光色带（相位静态角度固定，触摸/入场时轻微流动）
        val angleRad = Math.toRadians(32.0)
        val dx = kotlin.math.cos(angleRad).toFloat()
        val dy = kotlin.math.sin(angleRad).toFloat()
        val bandLength = (w + h) * 1.35f
        val centerShift = -bandLength * 0.5f + phase * bandLength
        val sx = w * 0.5f + dx * centerShift - dx * w * 0.55f
        val sy = h * 0.5f + dy * centerShift - dy * h * 0.55f
        val ex = sx + dx * bandLength
        val ey = sy + dy * bandLength
        val shimmerAlphaScale = if (mode == CapsuleMaterialMode.LIQUID) 1f else 0.45f
        val peakAlpha = (if (dark) 64 else 95) * shimmerAlphaScale
        overlayPaint.shader = LinearGradient(
            sx, sy, ex, ey,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb((peakAlpha * 0.25f).toInt(), 224, 242, 254),
                Color.argb(peakAlpha.toInt(), 255, 255, 255),
                Color.argb((peakAlpha * 0.25f).toInt(), 241, 245, 249),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.42f, 0.5f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(rect, overlayPaint)
        overlayPaint.shader = null

        canvas.restore()

        // 6. 外沿折射渐变描边（左上亮 -> 侧翼暗 -> 底边微反光，真实玻璃厚度感）
        strokeOuterPaint.strokeWidth = maxOf(1f, density * 0.72f)
        strokeOuterPaint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(
                Color.parseColor("#66FFFFFF"),
                Color.parseColor("#22FFFFFF"),
                Color.parseColor("#10FFFFFF"),
                Color.parseColor("#42FFFFFF")
            ),
            floatArrayOf(0f, 0.3f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        val insetHalf = strokeOuterPaint.strokeWidth / 2f
        innerRect.set(insetHalf, insetHalf, w - insetHalf, h - insetHalf)
        // 直接按内缩 rect 重绘外描边路径，保证描边完整落在 View 内
        val strokePath = Path().apply { addRoundRect(innerRect, radii, Path.Direction.CW) }
        canvas.drawPath(strokePath, strokeOuterPaint)
        strokeOuterPaint.shader = null

        // 7. 内层极细棱线（液态玻璃双层厚度）
        if (mode == CapsuleMaterialMode.LIQUID) {
            strokeInnerPaint.strokeWidth = maxOf(1f, density * 0.38f)
            strokeInnerPaint.color = if (dark) Color.argb(30, 255, 255, 255) else Color.argb(110, 255, 255, 255)
            val in2 = density * 2.2f
            val r2 = RectF(in2, in2, w - in2, h - in2)
            val p2 = Path().apply { addRoundRect(r2, radii.map { (it - in2).coerceAtLeast(2f) }.toFloatArray(), Path.Direction.CW) }
            canvas.drawPath(p2, strokeInnerPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        fillPaint.colorFilter = colorFilter
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
