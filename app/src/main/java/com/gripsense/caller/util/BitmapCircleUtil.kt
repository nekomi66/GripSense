package com.gripsense.caller.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

object BitmapCircleUtil {

    fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        if (drawable is BitmapDrawable) {
            val b = drawable.bitmap
            if (b != null && !b.isRecycled) {
                return Bitmap.createScaledBitmap(b, sizePx, sizePx, true)
            }
        }
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bmp
    }

    fun toCircle(source: Bitmap, sizePx: Int, borderColor: Int = Color.TRANSPARENT): Bitmap {
        val s = sizePx.coerceAtLeast(8)
        val scaled = Bitmap.createScaledBitmap(source, s, s, true)
        val out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val shader: Shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader }
        val radius = s / 2f
        canvas.drawCircle(radius, radius, radius, paint)
        if (borderColor != Color.TRANSPARENT) {
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (s * 0.04f).coerceAtLeast(1f)
                color = borderColor
            }
            canvas.drawCircle(radius, radius, radius - borderPaint.strokeWidth / 2f, borderPaint)
        }
        return out
    }

    fun iconToCircle(drawable: Drawable, sizePx: Int, borderColor: Int = Color.TRANSPARENT): Bitmap {
        return toCircle(drawableToBitmap(drawable, sizePx), sizePx, borderColor)
    }
}
