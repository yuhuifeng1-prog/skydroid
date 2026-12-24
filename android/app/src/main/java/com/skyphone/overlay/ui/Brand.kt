package com.skyphone.overlay.ui

import android.content.Context
import android.graphics.*
import android.view.View

class Brand @JvmOverloads constructor(context: Context, private val intro: Boolean = false) : View(context) {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val size=minOf(width,height).toFloat()
        canvas.save()
        canvas.translate(width/2f,height/2f)
        canvas.scale(size/128,size/128)
        brush.color=0x1f1bbd98
        canvas.drawCircle(0f,0f,63f,brush)
        brush.alpha=255
        brush.shader=LinearGradient(-32f,-52f,29f,44f,0xff46d8b2.toInt(),0xff00695e.toInt(),Shader.TileMode.CLAMP)
        canvas.drawCircle(0f,0f,53f,brush)
        brush.shader=null
        brush.color=Color.WHITE
        brush.strokeCap=Paint.Cap.ROUND
        brush.strokeWidth=5f
        intArrayOf(4,11,17,10,23,15,7,12,4).forEachIndexed { index, half ->
            val x = (index-4)*8f
            canvas.drawLine(x,-half.toFloat(),x,half.toFloat(),brush)
        }
        canvas.restore()
    }
}
