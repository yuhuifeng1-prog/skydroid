package com.skyphone.overlay.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.*
import android.widget.*
import androidx.core.graphics.PathParser
import kotlin.math.roundToInt

fun Context.dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
val Context.dark get() = resources.configuration.isNightModeActive
val Context.paper get() = if (dark) 0xff111f22.toInt() else 0xfff6faf9.toInt()
val Context.ink get() = if (dark) 0xfff6f6f6.toInt() else 0xff19343b.toInt()
val Context.muted get() = if (dark) 0xffb5b5b5.toInt() else 0xff616161.toInt()
val Context.soft get() = if (dark) 0xff252525.toInt() else 0xffe6f1ef.toInt()
val Context.edge get() = if (dark) 0xff414141.toInt() else 0xffe7e7e7.toInt()
val Context.alert get() = if (dark) 0xffff9289.toInt() else 0xffb12d26.toInt()

fun Context.shape(fill: Int, radius: Int = 32, border: Boolean = false) = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(radius).toFloat()
    if (border) setStroke(dp(1), edge)
}

fun View.action(fill: Int = Color.TRANSPARENT, radius: Int = 32, click: () -> Unit) {
    val ripple = if (fill == context.ink) context.paper else context.ink
    background = RippleDrawable(ColorStateList.valueOf((ripple and 0xffffff) or 0x28000000),
        context.shape(fill, radius), context.shape(Color.WHITE, radius))
    isFocusable = true
    minimumHeight = context.dp(48)
    minimumWidth = context.dp(48)
    accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = Button::class.java.name
        }
    }
    var last = -500L
    setOnClickListener {
        val now = SystemClock.elapsedRealtime()
        if (now - last >= 400) {
            last = now
            click()
        }
    }
}

fun Context.label(copy: String, sp: Int = 16, color: Int = ink, bold: Boolean = false) =
    TextView(this).apply {
        text = copy
        textSize = sp.toFloat()
        setTextColor(color)
        includeFontPadding = false
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
    }

fun Context.button(copy: String, primary: Boolean = false, click: () -> Unit) =
    label(copy, 17, if (primary) Color.WHITE else ink, true).apply {
        action(if (primary) 0xff007c6e.toInt() else soft, radius = 18, click = click)
        minimumHeight = dp(56)
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }

fun Context.stack(vertical: Boolean = true) = LinearLayout(this).apply {
    orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER
}

fun LinearLayout.put(child: View, top: Int = 0, w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, weight: Float = 0f) {
    addView(child, LinearLayout.LayoutParams(w, h, weight).apply { topMargin = context.dp(top) })
}

enum class Glyph(val data: String) {
    SETTINGS("M3 7h4m4 0h10M3 17h10m4 0h4M11 7a2 2 0 1 1 -4 0a2 2 0 1 1 4 0M17 17a2 2 0 1 1 -4 0a2 2 0 1 1 4 0"),
    BACK("M20 12H4m7 -7l-7 7 7 7"),
    NEXT("M10 6l6 6 -6 6"),
    CLOSE("M6 6l12 12M6 18L18 6"),
    MIC("M9 6a3 3 0 0 1 6 0v5a3 3 0 0 1 -6 0ZM5 11a7 7 0 0 0 14 0M12 18v3"),
    SEND("M12 20V4m-7 7 7 -7 7 7"),
    RETRY("M4 10a8 8 0 1 1 1 7M4 5v5h5"),
    PLAY("M7 4L20 12 7 20Z"),
    STOP("M7 5h10q2 0 2 2v10q0 2 -2 2H7q-2 0 -2 -2V7q0 -2 2 -2Z"),
    CHECK("M4 12l5 5 11 -11"),
}

fun Context.icon(symbol: Glyph, description: String? = null, fill: Int = Color.TRANSPARENT, click: (() -> Unit)? = null): View =
    object : View(this) {
        val path = PathParser.createPathFromPathData(symbol.data)
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (fill == ink) paper else ink
            style = if (symbol == Glyph.STOP) Paint.Style.FILL else Paint.Style.STROKE
            strokeWidth = 1.85f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }

        init {
            contentDescription = description
            if (click != null) action(fill, click = click)
        }

        override fun onDraw(canvas: Canvas) {
            canvas.translate(width / 2f, height / 2f)
            val scale = dp(22) / 24f
            canvas.scale(scale, scale)
            canvas.translate(-12f, -12f)
            canvas.drawPath(path, pen)
        }
    }
