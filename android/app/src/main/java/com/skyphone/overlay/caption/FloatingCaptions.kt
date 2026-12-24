package com.skyphone.overlay.caption

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.roundToInt
import android.graphics.PixelFormat
import android.view.WindowInsets
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import com.skyphone.overlay.input.ControlInput
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.ui.dp

internal class FloatingCaptions private constructor(
    private val context: Context,
    type: Int,
    private val onDoubleTap: (() -> Unit)? = null,
) : AutoCloseable {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val prefs = context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
    private val ring = CaptionRing(context)
    val state get() = ring.state
    private val size = context.dp(42)
    private val viewConfig = ViewConfiguration.get(context)
    private val slop = viewConfig.scaledTouchSlop
    private val doubleTapSlop = viewConfig.scaledDoubleTapSlop
    private var closed = false
    private lateinit var area: RingArea
    private var screenWidth = 0
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var origin: RingPosition? = null
    @Volatile var bounds: Rect? = null
        private set

    // Only this small window receives touches. The full caption always passes them through.
    private val handle = object : View(context) {
        override fun onDraw(canvas: Canvas) = ring.drawHandle(canvas)

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            post { resize() }
        }
    }

    private fun params(width: Int, type: Int, flags: Int) = LayoutParams(width, size, type,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_SECURE or flags,
        PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        setFitInsetsTypes(0)
        if (Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
    }

    private val touch = params(size, type, LayoutParams.FLAG_NOT_TOUCH_MODAL).apply {
        title = "SkyDroid 圆环拖动"
    }
    private val visual = params(LayoutParams.WRAP_CONTENT, type, LayoutParams.FLAG_NOT_TOUCHABLE).apply {
        title = "SkyDroid 实时字幕"
        if (type == LayoutParams.TYPE_APPLICATION_OVERLAY) {
            alpha = minOf(.79f, context.getSystemService(android.hardware.input.InputManager::class.java)
                .maximumObscuringOpacityForTouch)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun open() {
        ring.handle = handle
        ring.visibility = View.INVISIBLE
        handle.setOnTouchListener { _, event -> onTouch(event) }
        resize()
        wm.addView(ring, visual)
        wm.addView(handle, touch)
    }

    fun resize() {
        if (closed) return
        origin = null
        ring.dragging = false
        val metrics = wm.currentWindowMetrics
        val safe = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        screenWidth = metrics.bounds.width()
        area = RingArea(safe.left, safe.top, screenWidth - safe.right - size,
            metrics.bounds.height() - safe.bottom - size)
        move(if (prefs.contains(X) && prefs.contains(Y))
            area.restore(prefs.getFloat(X, 0f), prefs.getFloat(Y, 0f))
        else area.clamp(safe.left + context.dp(12), safe.top + context.dp(8)))
    }

    private fun move(pos: RingPosition) {
        val leftward = area.extendLeft(pos)
        touch.x = pos.x
        touch.y = pos.y
        visual.gravity = Gravity.TOP or (if (leftward) Gravity.RIGHT else Gravity.LEFT)
        visual.x = if (leftward) screenWidth - pos.x - size else pos.x
        visual.y = pos.y
        ring.anchor(leftward, size + area.textRoom(pos))
        bounds = Rect(pos.x, pos.y, pos.x + size, pos.y + size)
        if (handle.isAttachedToWindow) {
            wm.updateViewLayout(ring, visual)
            wm.updateViewLayout(handle, touch)
        }
    }

    private fun onTouch(event: MotionEvent): Boolean {
        if (closed) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                downAt = SystemClock.uptimeMillis()
                origin = RingPosition(touch.x, touch.y)
                ring.dragging = false
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val start = origin ?: return true
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (!ring.dragging && dx*dx + dy*dy > slop*slop) {
                    ring.dragging = true
                    lastTapAt = 0L
                }
                if (ring.dragging) {
                    val pos = area.clamp(start.x + dx.roundToInt(), start.y + dy.roundToInt())
                    if (pos.x != touch.x || pos.y != touch.y) move(pos)
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        prefs.edit().putFloat(X, area.fractionX(pos)).putFloat(Y, area.fractionY(pos)).apply()
                    }
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val now = SystemClock.uptimeMillis()
                    if (now - downAt < 500L && onDoubleTap != null) {
                        val tapDx = event.rawX - lastTapX
                        val tapDy = event.rawY - lastTapY
                        val withinSlop = tapDx * tapDx + tapDy * tapDy <= doubleTapSlop * doubleTapSlop
                        if (lastTapAt > 0L && (now - lastTapAt) in 40L..380L && withinSlop) {
                            lastTapAt = 0L
                            runCatching { handle.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
                            onDoubleTap.invoke()
                        } else {
                            lastTapAt = now
                            lastTapX = event.rawX
                            lastTapY = event.rawY
                        }
                    } else {
                        lastTapAt = 0L
                    }
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    origin = null
                    ring.dragging = false
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                origin?.let { move(it) }
                origin = null
                lastTapAt = 0L
                ring.dragging = false
            }
        }
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        bounds = null
        state.clear(true)
        runCatching { wm.removeViewImmediate(handle) }
        runCatching { wm.removeViewImmediate(ring) }
    }

    companion object {
        private const val X = "caption_ring_x"
        private const val Y = "caption_ring_y"
        const val PREF = "show_live_captions"
        fun enabled(context: Context) = context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
            .getBoolean(PREF, true)

        fun show(context: Context, onDoubleTap: (() -> Unit)? = null): FloatingCaptions? {
            val service = ControlInput.instance as? SkyAccessibilityService
            if (service != null) attach(service, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, onDoubleTap)?.let { return it }
            if (!Settings.canDrawOverlays(context)) return null
            return attach(context, LayoutParams.TYPE_APPLICATION_OVERLAY, onDoubleTap)
        }

        private fun attach(owner: Context, type: Int, onDoubleTap: (() -> Unit)?): FloatingCaptions? = runCatching {
            val window = if (type == LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) owner
                else owner.createDisplayContext(owner.getSystemService(android.hardware.display.DisplayManager::class.java)
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY)).createWindowContext(type, null)
            val floating = FloatingCaptions(window, type, onDoubleTap)
            try {
                floating.open()
                floating
            } catch (e: Exception) {
                floating.close()
                throw e
            }
        }.getOrNull()
    }
}
