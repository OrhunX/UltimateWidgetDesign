package com.sen0413.ultimatewidget.ui.kit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** A thin rounded progress bar in the app's colors. [fraction] runs from 0 to 1. */
class ProgressStrip(context: Context) : View(context) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ink.LAVENDER }
    private val box = RectF()

    var fraction: Float = 0f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (v != field) {
                field = v
                invalidate()
            }
        }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        box.set(0f, 0f, width.toFloat(), h)
        canvas.drawRoundRect(box, h / 2, h / 2, track)
        if (fraction > 0f) {
            box.set(0f, 0f, maxOf(h, width * fraction), h)
            canvas.drawRoundRect(box, h / 2, h / 2, fill)
        }
    }
}
