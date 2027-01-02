package com.gripsense.caller.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale

/**
 * 通用调色盘：色相 / 饱和度 / 明度三条渐变滑杆 + HEX 输入 + 预设色块。
 * 应用内所有「自定义颜色」入口统一走这里。
 */
object ColorPaletteDialog {

    val PRESETS: IntArray = intArrayOf(
        0xFF007AFF.toInt(), 0xFF5856D6.toInt(), 0xFFAF52DE.toInt(), 0xFFFF2D55.toInt(),
        0xFFFF3B30.toInt(), 0xFFFF9500.toInt(), 0xFFFFCC00.toInt(), 0xFF34C759.toInt(),
        0xFF00C7BE.toInt(), 0xFF32ADE6.toInt(), 0xFFF472B6.toInt(), 0xFFA78BFA.toInt(),
        0xFF2DD4BF.toInt(), 0xFF84CC16.toInt(), 0xFFA16207.toInt(), 0xFF64748B.toInt(),
        0xFF1C1C1E.toInt(), 0xFFFFFFFF.toInt()
    )

    fun show(activity: Activity, title: String, initial: Int, onApply: (Int) -> Unit) {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Float) = (v * d).toInt()

        val hsv = FloatArray(3)
        Color.colorToHSV(initial or 0xFF000000.toInt(), hsv)

        val preview = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44f))
        }
        val hexInput = EditText(activity).apply {
            hint = "#RRGGBB"
            setSingleLine(true)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }
        var updating = false

        fun currentColor(): Int = Color.HSVToColor(hsv)

        lateinit var hueBar: SeekBar
        lateinit var satBar: SeekBar
        lateinit var valBar: SeekBar

        fun gradientTrack(colors: IntArray): GradientDrawable =
            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
                cornerRadius = dp(6f).toFloat()
                setSize(0, dp(10f))
            }

        fun refreshAll(fromHex: Boolean = false) {
            updating = true
            val c = currentColor()
            preview.background = GradientDrawable().apply {
                cornerRadius = dp(12f).toFloat()
                setColor(c)
                setStroke(dp(1f), Color.argb(60, 128, 128, 128))
            }
            satBar.progressDrawable = gradientTrack(
                intArrayOf(Color.HSVToColor(floatArrayOf(hsv[0], 0f, hsv[2])), Color.HSVToColor(floatArrayOf(hsv[0], 1f, hsv[2])))
            )
            valBar.progressDrawable = gradientTrack(
                intArrayOf(Color.BLACK, Color.HSVToColor(floatArrayOf(hsv[0], hsv[1], 1f)))
            )
            hueBar.progress = hsv[0].roundToInt().coerceIn(0, 360)
            satBar.progress = (hsv[1] * 100f).roundToInt().coerceIn(0, 100)
            valBar.progress = (hsv[2] * 100f).roundToInt().coerceIn(0, 100)
            hexInput.error = null
            if (!fromHex) hexInput.setText(String.format(Locale.US, "#%06X", 0xFFFFFF and c))
            updating = false
        }

        fun bar(max: Int, onChange: (Int) -> Unit): SeekBar = SeekBar(activity).apply {
            this.max = max
            thumbTintList = android.content.res.ColorStateList.valueOf(UiStyle.color(activity, com.gripsense.caller.R.attr.gsAccent))
            splitTrack = false
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser || updating) return
                    onChange(p)
                    refreshAll()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }

        hueBar = bar(360) { hsv[0] = it.toFloat().coerceIn(0f, 359.9f) }
        hueBar.progressDrawable = gradientTrack(
            IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f % 360f, 1f, 1f)) }
        )
        satBar = bar(100) { hsv[1] = it / 100f }
        valBar = bar(100) { hsv[2] = it / 100f }

        fun label(t: String) = TextView(activity).apply {
            text = t
            textSize = 12f
            alpha = 0.7f
            setPadding(0, dp(8f), 0, 0)
        }

        hexInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                if (updating) return
                val raw = s?.toString()?.trim()?.removePrefix("#") ?: return
                if (raw.matches(Regex("^[0-9a-fA-F]{6}$"))) {
                    Color.colorToHSV(Color.parseColor("#$raw"), hsv)
                    refreshAll(fromHex = true)
                }
            }
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
        })

        // 预设色块（每行 6 个）
        val presetBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10f), 0, 0)
        }
        PRESETS.toList().chunked(6).forEach { rowColors ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            rowColors.forEach { c ->
                val cell = android.widget.FrameLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f)
                    contentDescription = "预设色 #%06X".format(c and 0xFFFFFF)
                    isFocusable = true
                    isClickable = true
                    setOnClickListener {
                        Color.colorToHSV(c, hsv)
                        refreshAll()
                    }
                }
                val dot = View(activity).apply {
                    layoutParams = android.widget.FrameLayout.LayoutParams(dp(36f), dp(36f), Gravity.CENTER)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(c)
                        setStroke(dp(1f), Color.argb(70, 128, 128, 128))
                    }
                }
                cell.addView(dot)
                row.addView(cell)
            }
            presetBox.addView(row)
        }

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22f), dp(8f), dp(22f), dp(4f))
            addView(preview)
            addView(label("色相"))
            addView(hueBar)
            addView(label("饱和度"))
            addView(satBar)
            addView(label("明度"))
            addView(valBar)
            addView(label("HEX 色值"))
            addView(hexInput)
            addView(label("预设颜色"))
            addView(presetBox)
        }
        val scroll = android.widget.ScrollView(activity).apply { addView(content) }
        refreshAll()

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("应用", null)
            .setNegativeButton("取消", null)
            .show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val raw = hexInput.text.toString().trim().removePrefix("#")
            if (!raw.matches(Regex("^[0-9a-fA-F]{6}$"))) {
                hexInput.error = "请输入六位色值，例如 #007AFF"
                hexInput.requestFocus()
                return@setOnClickListener
            }
            onApply(Color.parseColor("#$raw"))
            dialog.dismiss()
        }
    }
}
