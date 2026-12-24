package com.skyphone.overlay.capture

import android.content.Context
import android.view.Surface
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.roundToInt

data class AppliedCapture(val videoW: Int, val videoH: Int, val rotation: Int)

data class ScreenGeometry(
    val physW: Int,
    val physH: Int,
    val videoW: Int,
    val videoH: Int,
    val rotation: Int,
) {
    fun toPhysicalX(vx: Float): Float =
        (vx * physW.toFloat() / videoW.toFloat()).coerceIn(0f, (physW - 1).toFloat())

    fun toPhysicalY(vy: Float): Float =
        (vy * physH.toFloat() / videoH.toFloat()).coerceIn(0f, (physH - 1).toFloat())

    fun toVideoX(px: Float): Float =
        (px * videoW.toFloat() / physW.toFloat()).coerceIn(0f, (videoW - 1).toFloat())

    fun toVideoY(py: Float): Float =
        (py * videoH.toFloat() / physH.toFloat()).coerceIn(0f, (videoH - 1).toFloat())
}

object Geometry {
    const val DEFAULT_MAX_LONG_EDGE = 1056

    /** Null when the sample is unusable or already applied. A rotation that arrives before the bounds swap still counts, so a later size change is not dropped. */
    fun nextAppliedCapture(current: AppliedCapture?, geo: ScreenGeometry): AppliedCapture? {
        if (geo.physW < 1 || geo.physH < 1 || geo.videoW < 16 || geo.videoH < 16) return null
        val next = AppliedCapture(geo.videoW, geo.videoH, geo.rotation)
        return next.takeUnless { it == current }
    }

    fun align16(value: Int): Int = (value and -16).coerceAtLeast(16)

    fun computeStreamSize(physW: Int, physH: Int, maxLongEdge: Int = DEFAULT_MAX_LONG_EDGE): Pair<Int, Int> {
        if (physW <= 0 || physH <= 0) return 0 to 0
        val maxEdge = maxLongEdge.coerceAtLeast(16)
        val longEdge = max(physW, physH)
        val (rw, rh) = if (longEdge <= maxEdge) {
            physW to physH
        } else {
            val scale = maxEdge.toDouble() / longEdge.toDouble()
            (physW * scale).roundToInt() to (physH * scale).roundToInt()
        }
        return if (rw >= rh) {
            val h = align16(rh)
            val w = (rw + 8) and -16
            w.coerceAtLeast(16) to h.coerceAtLeast(16)
        } else {
            val w = align16(rw)
            val h = (rh + 8) and -16
            w.coerceAtLeast(16) to h.coerceAtLeast(16)
        }
    }

    @Suppress("DEPRECATION")
    fun current(context: Context, maxLongEdge: Int = DEFAULT_MAX_LONG_EDGE): ScreenGeometry {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.maximumWindowMetrics.bounds
        val display = wm.defaultDisplay
        val rotation = display?.rotation ?: Surface.ROTATION_0
        val pw = bounds.width().coerceAtLeast(1)
        val ph = bounds.height().coerceAtLeast(1)
        val (vw, vh) = computeStreamSize(pw, ph, maxLongEdge)
        return ScreenGeometry(pw, ph, vw, vh, rotation)
    }
}
