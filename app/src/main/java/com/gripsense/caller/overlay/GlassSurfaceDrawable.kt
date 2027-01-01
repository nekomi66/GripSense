package com.gripsense.caller.overlay

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.core.graphics.ColorUtils
import com.gripsense.caller.statemachine.HandSide
import java.util.Random
import kotlin.math.roundToInt

enum class CapsuleMaterialMode(val label: String) {
    SYSTEM_BLUR("原生毛玻璃"),
    FROSTED("经典磨砂"),
    LIQUID("液态玻璃"),
    SOLID("纯色");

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
 * - LIQUID：液态玻璃（更低不透明度折射底 + 环境色散光晕 + 双层棱线厚度高光 + 斜向流动彩光带）。
 *
 * 功耗纪律：phase（流光相位）只在入场或触摸瞬间由短时 ValueAnimator 驱动更新；
 * 静止时维持固定漂亮角度，绝不 60fps 空转刷新耗电。
 */
class GlassSurfaceDrawable(
    appearance: CapsuleAppearance,
    dark: Boolean,
    side: HandSide,
    private val density: Float
) : Drawable() {

    constructor(
        mode: CapsuleMaterialMode,
        dark: Boolean,
        side: HandSide,
        blurActive: Boolean,
        density: Float
    ) : this(
        appearance = CapsuleAppearance(
            materialMode = mode,
            blurActive = blurActive
        ),
        dark = dark,
        side = side,
        density = density
    )

    private var appearance: CapsuleAppearance = appearance
    private var dark: Boolean = dark
    private var side: HandSide = side
    private var palette: CapsuleSkinPalette = appearance.resolvePalette(dark)

    @Volatile
    var phase: Float = 0.28f
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    private var drawableAlpha: Int = 255

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokeOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, density * 0.72f)
    }
    private val strokeInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, density * 0.38f)
    }
    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val path = Path()
    private val strokePath = Path()
    private val innerStrokePath = Path()
    private val rect = RectF()
    private val innerRect = RectF()
    private val innerStrokeRect = RectF()

    companion object {
        private val SHIMMER_COS = kotlin.math.cos(Math.toRadians(32.0)).toFloat()
        private val SHIMMER_SIN = kotlin.math.sin(Math.toRadians(32.0)).toFloat()
        private val SHIMMER_POSITIONS = floatArrayOf(0f, 0.42f, 0.5f, 0.58f, 1f)
        private val OUTER_STROKE_ALPHAS = intArrayOf(0x66, 0x22, 0x10, 0x42)
        private val OUTER_STROKE_POSITIONS = floatArrayOf(0f, 0.3f, 0.72f, 1f)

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
    private val innerStrokeInset: Float = density * 2.2f
    private var radii: FloatArray = FloatArray(8)
    private var innerRadii: FloatArray = FloatArray(8)

    private var noiseAlpha: Int = 8
    private var shimmerColors: IntArray = IntArray(5)

    private var cachedW: Float = -1f
    private var cachedH: Float = -1f
    private var baseShader: Shader? = null
    private var glowShader: Shader? = null
    private var topSpecShader: Shader? = null
    private var outerStrokeShader: Shader? = null
    private var shimmerShader: Shader? = null
    private var cachedShimmerPhase: Float = Float.NaN

    init {
        refreshStyleDerivedFields()
    }

    /**
     * 复用同一个 GlassSurfaceDrawable 实例更新外观配置，保留当前 phase（不中断正在进行的流光动画）。
     */
    fun updateConfig(
        appearance: CapsuleAppearance,
        dark: Boolean,
        side: HandSide
    ) {
        if (this.appearance == appearance && this.dark == dark && this.side == side) {
            return
        }
        this.appearance = appearance
        this.dark = dark
        this.side = side
        this.palette = appearance.resolvePalette(dark)
        refreshStyleDerivedFields()
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w > 0f && h > 0f) {
            rebuildCache(w, h)
        } else {
            cachedW = -1f
            cachedH = -1f
        }
        invalidateSelf()
    }

    private fun refreshStyleDerivedFields() {
        val mode = appearance.materialMode
        val opacityScale = appearance.opacityScale
        val rimScale = maxOf(0.45f, opacityScale)

        val baseNoiseAlpha = when (mode) {
            CapsuleMaterialMode.LIQUID -> if (dark) 12 else 9
            CapsuleMaterialMode.FROSTED -> 22
            CapsuleMaterialMode.SYSTEM_BLUR -> if (appearance.blurActive) 8 else 20
            CapsuleMaterialMode.SOLID -> 0
        }
        noiseAlpha = (baseNoiseAlpha * opacityScale).roundToInt().coerceIn(0, 255)

        val shimmerAlphaScale = when (mode) {
            CapsuleMaterialMode.LIQUID -> 1f
            CapsuleMaterialMode.SOLID -> 0f
            else -> 0.45f
        } * opacityScale
        val peakAlpha = (if (dark) 64 else 95) * shimmerAlphaScale
        val tintRgb = palette.shimmerTintColor
        val tintR = Color.red(tintRgb)
        val tintG = Color.green(tintRgb)
        val tintB = Color.blue(tintRgb)
        shimmerColors = intArrayOf(
            Color.TRANSPARENT,
            Color.argb((peakAlpha * 0.25f).roundToInt().coerceIn(0, 255), tintR, tintG, tintB),
            Color.argb(peakAlpha.roundToInt().coerceIn(0, 255), 255, 255, 255),
            Color.argb((peakAlpha * 0.25f).roundToInt().coerceIn(0, 255), tintR, tintG, tintB),
            Color.TRANSPARENT
        )

        strokeInnerPaint.color = scaleColorAlpha(palette.innerStrokeColor, rimScale)
        strokeInnerPaint.alpha = (Color.alpha(strokeInnerPaint.color) * drawableAlpha / 255).coerceIn(0, 255)

        strokeOuterPaint.strokeWidth = when (appearance.edgeStyle) {
            CapsuleEdgeStyle.OFF -> 0f
            CapsuleEdgeStyle.STD -> maxOf(1f, density * 0.72f)
            CapsuleEdgeStyle.STRONG -> maxOf(1f, density * 1.5f)
        }
    }

    private fun outerCornerRadiusPx(h: Float): Float {
        return when (appearance.cornerStyle) {
            CapsuleCornerStyle.EDGE -> minOf(outerRadiusPx, h / 2f)
            CapsuleCornerStyle.ROUND,
            CapsuleCornerStyle.SQUARE,
            CapsuleCornerStyle.SOFT -> minOf(appearance.cornerStyle.fixedDp * density, h / 2f)
            CapsuleCornerStyle.PILL -> h / 2f
        }
    }

    private fun innerRadiusPxForHeight(h: Float): Float {
        return when (appearance.cornerStyle) {
            CapsuleCornerStyle.ROUND,
            CapsuleCornerStyle.SQUARE,
            CapsuleCornerStyle.SOFT -> minOf(appearance.cornerStyle.fixedDp * density, h / 2f)
            CapsuleCornerStyle.PILL -> h / 2f
            CapsuleCornerStyle.EDGE -> minOf(CapsuleMetrics.formInnerRadiusDp(appearance.formStyle) * density, h / 2f)
        }
    }

    private fun buildRadii(h: Float): FloatArray {
        val o = outerCornerRadiusPx(h)
        val i = innerRadiusPxForHeight(h)
        return if (side.isLeft) {
            floatArrayOf(o, o, i, i, i, i, o, o)
        } else {
            floatArrayOf(i, i, o, o, o, o, i, i)
        }
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rebuildCache(bounds.width().toFloat(), bounds.height().toFloat())
    }

    private fun rebuildCache(w: Float, h: Float) {
        cachedW = w
        cachedH = h
        cachedShimmerPhase = Float.NaN
        shimmerShader = null
        if (w <= 0f || h <= 0f) {
            path.reset()
            strokePath.reset()
            innerStrokePath.reset()
            baseShader = null
            glowShader = null
            topSpecShader = null
            outerStrokeShader = null
            return
        }

        radii = buildRadii(h)
        innerRadii = FloatArray(8) { idx ->
            (radii[idx] - innerStrokeInset).coerceAtLeast(2f)
        }

        rect.set(0f, 0f, w, h)
        path.reset()
        path.addRoundRect(rect, radii, Path.Direction.CW)

        val opacityScale = appearance.opacityScale
        val rimScale = maxOf(0.45f, opacityScale)

        val scaledBaseColors = IntArray(palette.baseColors.size) { idx ->
            scaleColorAlpha(palette.baseColors[idx], opacityScale)
        }
        val basePositions = if (scaledBaseColors.size == 2) floatArrayOf(0f, 1f) else floatArrayOf(0f, 0.55f, 1f)
        baseShader = LinearGradient(0f, 0f, w, h, scaledBaseColors, basePositions, Shader.TileMode.CLAMP)

        val glowCenterX = if (side.isLeft) w * 0.82f else w * 0.18f
        val scaledGlowColor = scaleColorAlpha(palette.glowColor, opacityScale)
        glowShader = if (scaledGlowColor != Color.TRANSPARENT) {
            RadialGradient(
                glowCenterX, h * 0.85f, maxOf(1f, w * 0.9f),
                scaledGlowColor, Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
        } else {
            null
        }

        val topSpecBase = if (dark) Color.parseColor("#30FFFFFF") else Color.parseColor("#B0FFFFFF")
        topSpecShader = LinearGradient(
            0f, 0f, 0f, h * 0.38f,
            scaleColorAlpha(topSpecBase, opacityScale),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )

        val rimRgb = ColorUtils.setAlphaComponent(palette.outerStrokeColor, 255)
        val edgeBoost = when (appearance.edgeStyle) {
            CapsuleEdgeStyle.OFF -> 0f
            CapsuleEdgeStyle.STD -> 1f
            CapsuleEdgeStyle.STRONG -> 1.9f
        }
        val outerStrokeColors = IntArray(OUTER_STROKE_ALPHAS.size) { idx ->
            val a = (OUTER_STROKE_ALPHAS[idx] * rimScale * edgeBoost).roundToInt().coerceIn(0, 255)
            ColorUtils.setAlphaComponent(rimRgb, a)
        }
        outerStrokeShader = LinearGradient(
            0f, 0f, w, h,
            outerStrokeColors,
            OUTER_STROKE_POSITIONS,
            Shader.TileMode.CLAMP
        )

        val insetHalf = strokeOuterPaint.strokeWidth / 2f
        innerRect.set(insetHalf, insetHalf, w - insetHalf, h - insetHalf)
        strokePath.reset()
        strokePath.addRoundRect(innerRect, radii, Path.Direction.CW)

        if (appearance.materialMode == CapsuleMaterialMode.LIQUID) {
            innerStrokeRect.set(innerStrokeInset, innerStrokeInset, w - innerStrokeInset, h - innerStrokeInset)
            innerStrokePath.reset()
            innerStrokePath.addRoundRect(innerStrokeRect, innerRadii, Path.Direction.CW)
        }
    }

    private fun ensureShimmerShader(w: Float, h: Float): Shader {
        val currentPhase = phase
        val existing = shimmerShader
        if (existing != null && cachedShimmerPhase == currentPhase) {
            return existing
        }
        val bandLength = (w + h) * 1.35f
        val centerShift = -bandLength * 0.5f + currentPhase * bandLength
        val sx = w * 0.5f + SHIMMER_COS * centerShift - SHIMMER_COS * w * 0.55f
        val sy = h * 0.5f + SHIMMER_SIN * centerShift - SHIMMER_SIN * h * 0.55f
        val ex = sx + SHIMMER_COS * bandLength
        val ey = sy + SHIMMER_SIN * bandLength
        val created = LinearGradient(
            sx, sy, ex, ey,
            shimmerColors,
            SHIMMER_POSITIONS,
            Shader.TileMode.CLAMP
        )
        shimmerShader = created
        cachedShimmerPhase = currentPhase
        return created
    }

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        if (w != cachedW || h != cachedH) {
            rebuildCache(w, h)
        }

        canvas.save()
        canvas.clipPath(path)

        // 1. 玻璃基底折射渐变
        fillPaint.shader = baseShader
        canvas.drawRect(rect, fillPaint)
        fillPaint.shader = null

        // 2. 液态/磨砂环境色散光晕（内侧下方的柔光团，模拟光线穿过玻璃色散）
        val glow = glowShader
        if (glow != null) {
            overlayPaint.shader = glow
            overlayPaint.alpha = drawableAlpha
            canvas.drawRect(rect, overlayPaint)
            overlayPaint.shader = null
        }

        // 3. 细腻磨砂噪点纹理（消除纯半透明塑料感，形成玻璃雾面颗粒）
        overlayPaint.shader = noiseShader
        overlayPaint.alpha = (noiseAlpha * drawableAlpha / 255).coerceIn(0, 255)
        canvas.drawRect(rect, overlayPaint)
        overlayPaint.shader = null
        overlayPaint.alpha = drawableAlpha

        // 4. 顶部镜面聚光渐变（玻璃上沿反光）
        overlayPaint.shader = topSpecShader
        canvas.drawRect(rect, overlayPaint)
        overlayPaint.shader = null

        // 5. 斜向液态流光色带（相位静态角度固定，触摸/入场时轻微流动）
        overlayPaint.shader = ensureShimmerShader(w, h)
        canvas.drawRect(rect, overlayPaint)
        overlayPaint.shader = null

        canvas.restore()

        // 6. 外沿折射渐变描边（左上亮 -> 侧翼暗 -> 底边微反光，真实玻璃厚度感）；关闭高光边框时不描边
        if (appearance.edgeStyle != CapsuleEdgeStyle.OFF) {
            strokeOuterPaint.shader = outerStrokeShader
            canvas.drawPath(strokePath, strokeOuterPaint)
            strokeOuterPaint.shader = null
        }
        // 6b. 高光边框「强」：顶部 1dp 镜面高光线
        if (appearance.edgeStyle == CapsuleEdgeStyle.STRONG) {
            overlayPaint.shader = null
            overlayPaint.color = Color.argb(200, 255, 255, 255)
            val lineH = maxOf(1f, density * 1f)
            canvas.save()
            canvas.clipRect(0f, 0f, w, h * 0.32f)
            canvas.drawRect(0f, 0f, w, lineH, overlayPaint)
            canvas.restore()
        }

        // 7. 内层极细棱线（液态玻璃双层厚度）
        if (appearance.materialMode == CapsuleMaterialMode.LIQUID) {
            canvas.drawPath(innerStrokePath, strokeInnerPaint)
        }
    }

    override fun getOutline(outline: Outline) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) {
            outline.setEmpty()
            return
        }
        if (w != cachedW || h != cachedH || path.isEmpty) {
            rebuildCache(w, h)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            outline.setPath(path)
        } else {
            @Suppress("DEPRECATION")
            outline.setConvexPath(path)
        }
        // 半透明玻璃必须将 outline.alpha 设为 0f，否则 Android RenderThread 会在玻璃正下方渲染整块黑色投影并透射进胶囊内部
        outline.alpha = 0f
    }

    override fun setAlpha(alpha: Int) {
        val clamped = alpha.coerceIn(0, 255)
        if (drawableAlpha == clamped) return
        drawableAlpha = clamped
        fillPaint.alpha = clamped
        overlayPaint.alpha = clamped
        strokeOuterPaint.alpha = clamped
        val rimScale = maxOf(0.45f, appearance.opacityScale)
        val innerColor = scaleColorAlpha(palette.innerStrokeColor, rimScale)
        strokeInnerPaint.color = innerColor
        strokeInnerPaint.alpha = (Color.alpha(innerColor) * clamped / 255).coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        overlayPaint.colorFilter = colorFilter
        strokeOuterPaint.colorFilter = colorFilter
        strokeInnerPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
