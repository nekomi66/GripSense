package com.gripsense.caller.util

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build

object BitmapCircleUtil {

    fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        val s = sizePx.coerceAtLeast(8)
        if (drawable is BitmapDrawable) {
            val b = drawable.bitmap
            if (b != null && !b.isRecycled) {
                val softwareBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && b.config == Bitmap.Config.HARDWARE) {
                    b.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    b
                }
                if (softwareBitmap != null) {
                    val scaled = Bitmap.createScaledBitmap(softwareBitmap, s, s, true)
                    if (softwareBitmap !== b && scaled !== softwareBitmap) {
                        softwareBitmap.recycle()
                    }
                    return scaled
                }
            }
        }
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val prevBounds = Rect(drawable.bounds)
        drawable.setBounds(0, 0, s, s)
        drawable.draw(canvas)
        drawable.bounds = prevBounds
        return bmp
    }

    fun toCircle(source: Bitmap, sizePx: Int, borderColor: Int = Color.TRANSPARENT): Bitmap {
        val s = sizePx.coerceAtLeast(8)
        if (source.isRecycled) {
            return Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        }
        val softwareSource = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && source.config == Bitmap.Config.HARDWARE) {
            source.copy(Bitmap.Config.ARGB_8888, false) ?: return Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        } else {
            source
        }
        val scaled = Bitmap.createScaledBitmap(softwareSource, s, s, true)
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
        if (scaled !== softwareSource && scaled !== source) {
            scaled.recycle()
        }
        if (softwareSource !== source) {
            softwareSource.recycle()
        }
        return out
    }

    fun iconToCircle(drawable: Drawable, sizePx: Int, borderColor: Int = Color.TRANSPARENT): Bitmap {
        return toCircle(drawableToBitmap(drawable, sizePx), sizePx, borderColor)
    }
}
