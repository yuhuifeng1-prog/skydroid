package com.skyphone.overlay.caption

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import kotlin.math.*

/** The in-app preview and both overlay modes share the same renderer. */
internal class CaptionRing(context: Context) : View(context) {
    val state = CaptionState(SystemClock::uptimeMillis)
    private val d = resources.displayMetrics.density
    private val diameter = 42f * d
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = 15f * d * resources.configuration.fontScale.coerceIn(1f, 1.25f)
        color = Color.WHITE
    }
    private val wave = Path()
    private val rotation = Matrix()
    private val gradient = SweepGradient(0f, 0f, intArrayOf(0xff63ffd6.toInt(), 0xff43caef.toInt(),
        0xff9182ff.toInt(), 0xffcbfaff.toInt(), 0xff63ffd6.toInt()), null)
    private var angle = 0f
    private var phase = 0f
    private var expandLeft = false
    private var widthLimit = Int.MAX_VALUE
    var dragging = false
        set(value) {
            field = value
            updateVisibility()
        }

    private fun updateVisibility() {
        // Keep the window out of screen capture while only the handle is visible.
        if (handle != null) visibility = if (dragging || expanded == 0f) INVISIBLE else VISIBLE
    }

    fun anchor(leftward: Boolean, maxWidth: Int) {
        expandLeft = leftward
        if (widthLimit != maxWidth) {
            widthLimit = maxWidth
            if (caption.isNotEmpty()) requestLayout()
        }
        invalidate()
    }

    private var frame = state.snapshot()
    private var caption = ""
    private var visibleText = ""
    private var expanded = 0f
    private var working = 0f
    private var lastFrame = 0L
    private var fullWidth = 0
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val dt = (now - lastFrame).coerceIn(0L, 64L)
            lastFrame = now
            frame = state.snapshot()
            val open = frame.voice.isNotEmpty()
            expanded = (expanded + dt / (if (open) 200f else -160f)).coerceIn(0f, 1f)
            working = (working + dt / (if (frame.working && !frame.speaking) 150f else -230f)).coerceIn(0f, 1f)
            angle = (angle + dt * (.19f * working)) % 360f
            phase += dt * (if (frame.speaking) .007f else .0024f)
            if ((open || expanded == 0f) && caption != frame.voice) {
                caption = frame.voice
                requestLayout()
            }
            handle?.invalidate()
            updateVisibility()
            if (visibility == VISIBLE) invalidate()
            val animated = frame.speaking || working > 0f || (expanded > 0f && expanded < 1f)
            postDelayed(this, if (animated) 25 else 50)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrame = SystemClock.uptimeMillis()
        state.onTextChanged = {
            // Make the first glyph readable on the next frame, even from the collapsed ring.
            if (state.snapshot().voice.isNotEmpty()) expanded = max(expanded, .66f)
            removeCallbacks(tick)
            tick.run()
        }
        post(tick)
    }

    override fun onDetachedFromWindow() {
        state.onTextChanged = null
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limit = min(widthLimit, resolveSize((380f*d).toInt(), widthMeasureSpec))
        val available = (limit - 64*d).coerceAtLeast(1f)
        visibleText = TextUtils.ellipsize(caption, text, available, TextUtils.TruncateAt.START).toString()
        fullWidth = if (caption.isEmpty()) diameter.roundToInt()
            else min(limit, ceil(64*d + text.measureText(visibleText)).toInt())
        // Reserve the available space on the left so incremental text never moves the window.
        val measured = if (expandLeft && handle != null) limit else fullWidth
        setMeasuredDimension(resolveSize(measured, widthMeasureSpec), resolveSize(diameter.roundToInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (handle != null && expanded == 0f) return
        val open = 1f - (1f - expanded).pow(3)
        val w = diameter + (min(width, fullWidth) - diameter)*open
        val cy = diameter / 2f
        if (expandLeft) canvas.translate(width - w, 0f)
        fill.color = 0xf4111e2b.toInt()
        canvas.drawRoundRect(0f, 0f, w, diameter, cy, cy, fill)
        pen.shader = null
        pen.color = 0x3556ead7
        pen.strokeWidth = d*.8f
        canvas.drawRoundRect(.5f*d,.5f*d,w-.5f*d,diameter-.5f*d,cy,cy,pen)

        if (handle == null) drawSymbol(canvas, cy)
        if (open < .05f || visibleText.isEmpty()) return
        canvas.save()
        val start = if (expandLeft) w - fullWidth + 16*d else 48*d
        if (expandLeft) canvas.clipRect(10*d, 0f, w - 44*d, diameter)
        else canvas.clipRect(44*d, 0f, w - 10*d, diameter)
        text.alpha = (open * 255).toInt()
        canvas.drawText(visibleText, start, cy - (text.ascent()+text.descent())*.5f, text)
        canvas.restore()
    }

    // A separate handle keeps Android's window resize animation from moving the icon.
    var handle: View? = null

    fun drawHandle(canvas: Canvas) {
        val center = diameter / 2f
        fill.color = 0xf4111e2b.toInt()
        canvas.drawCircle(center, center, center, fill)
        pen.shader = null
        pen.color = 0x3556ead7
        pen.strokeWidth = .8f*d
        canvas.drawCircle(center, center, center - .5f*d, pen)
        drawSymbol(canvas, center)
    }

    private fun drawSymbol(canvas: Canvas, cx: Float) {
        val t = (SystemClock.uptimeMillis() % 60000L) / 1000f
        canvas.save()
        canvas.translate(cx, diameter / 2f)
        canvas.save()
        canvas.rotate(angle)
        drawVoiceRing(canvas, t)
        canvas.restore()
        if (working < 1f) {
            fill.color = if (frame.muted) 0xffb3bfcb.toInt() else 0xffc0fff4.toInt()
            fill.alpha = (255*(1f-working)).toInt()
            for (i in -1..1) {
                val bar = (if (frame.muted) 1f else if (frame.speaking) 3.7f + 2.3f*sin(t*15 + i*2)
                    else 1.6f + (1 - abs(i))*1.8f + .5f*sin(t*4+i))*d
                canvas.drawRoundRect((i*3.6f-1)*d, -bar, (i*3.6f+1)*d, bar, d,d,fill)
            }
        }
        canvas.restore()
    }

    private fun drawVoiceRing(canvas: Canvas, t: Float) {
        rotation.setRotate(t * if (frame.speaking) 180f else 60f)
        gradient.setLocalMatrix(rotation)
        if (!frame.muted) pen.shader = gradient else pen.color = 0xff9aa5b5.toInt()
        val amplitude = if (frame.speaking) 1.95f else .78f + 1.17f*working
        for (layer in 0..2) {
            wave.rewind()
            for (i in 0..72) {
                val a = i * PI / 36
                val radius = (12.6 + layer*.52 + amplitude * sin(a*3 + phase + layer*1.6) +
                    .7*cos(a*2 - phase*.8 + layer))*d
                val x = (radius*cos(a)).toFloat()
                val y = (radius*sin(a)).toFloat()
                if (i == 0) wave.moveTo(x,y) else wave.lineTo(x,y)
            }
            wave.close()
            pen.alpha = when (layer) { 0 -> 42; 1 -> 190; else -> 255 }
            pen.strokeWidth = (if (layer == 0) 6f else if (layer == 1) 2.1f else 1.25f)*d
            canvas.drawPath(wave,pen)
        }
    }
}
