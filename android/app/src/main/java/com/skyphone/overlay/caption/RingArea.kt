package com.skyphone.overlay.caption

import kotlin.math.roundToInt

internal data class RingPosition(val x: Int, val y: Int)

/** Insets and diameter have already been subtracted from the available travel. */
internal class RingArea(val left: Int, val top: Int, right: Int, bottom: Int) {
    private val dx = (right - left).coerceAtLeast(0)
    private val dy = (bottom - top).coerceAtLeast(0)

    fun clamp(x: Int, y: Int) = RingPosition(x.coerceIn(left, left + dx), y.coerceIn(top, top + dy))
    fun fractionX(pos: RingPosition) = (pos.x - left).toFloat() / dx.coerceAtLeast(1)
    fun fractionY(pos: RingPosition) = (pos.y - top).toFloat() / dy.coerceAtLeast(1)
    fun restore(x: Float, y: Float) = clamp(left + (dx*x).roundToInt(), top + (dy*y).roundToInt())
    fun extendLeft(pos: RingPosition) = pos.x - left > dx / 2
    fun textRoom(pos: RingPosition) = maxOf(pos.x - left, left + dx - pos.x)
}
