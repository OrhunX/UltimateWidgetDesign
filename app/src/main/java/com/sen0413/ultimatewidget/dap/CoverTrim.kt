package com.sen0413.ultimatewidget.dap

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/**
 * Album art for the DAP look: plain borders (transparent, or one flat color on all four sides)
 * are cut off, then the centre square is taken, so a round cover has no empty space in it.
 */
object CoverTrim {
    private const val PROBE = 64

    fun square(src: Bitmap, size: Int): Bitmap {
        var left = 0f; var top = 0f; var right = 1f; var bottom = 1f
        runCatching {
            val p = Bitmap.createScaledBitmap(src, PROBE, PROBE, true)
            val px = IntArray(PROBE * PROBE)
            p.getPixels(px, 0, PROBE, 0, 0, PROBE, PROBE)
            val corners = intArrayOf(px[0], px[PROBE - 1], px[PROBE * (PROBE - 1)], px[PROBE * PROBE - 1])
            val c0 = corners[0]
            if (corners.all { near(it, c0, 24) }) {
                var x0 = PROBE; var y0 = PROBE; var x1 = -1; var y1 = -1
                for (y in 0 until PROBE) for (x in 0 until PROBE) {
                    if (!near(px[y * PROBE + x], c0, 40)) {
                        if (x < x0) x0 = x; if (x > x1) x1 = x
                        if (y < y0) y0 = y; if (y > y1) y1 = y
                    }
                }
                val w = x1 - x0 + 1; val h = y1 - y0 + 1
                // only a real frame: content left in the middle, at least a third of the picture across
                if (x1 >= 0 && w >= PROBE / 3 && h >= PROBE / 3 && (w < PROBE - 2 || h < PROBE - 2)) {
                    left = (x0 + 1f) / PROBE; top = (y0 + 1f) / PROBE
                    right = x1.toFloat() / PROBE; bottom = y1.toFloat() / PROBE
                }
            }
        }
        val bw = (right - left) * src.width
        val bh = (bottom - top) * src.height
        val side = minOf(bw, bh).toInt().coerceAtLeast(1)
        val cx = (left + right) / 2 * src.width
        val cy = (top + bottom) / 2 * src.height
        val x = (cx - side / 2f).toInt().coerceIn(0, (src.width - side).coerceAtLeast(0))
        val y = (cy - side / 2f).toInt().coerceIn(0, (src.height - side).coerceAtLeast(0))
        val cut = Bitmap.createBitmap(src, x, y, side.coerceAtMost(src.width), side.coerceAtMost(src.height))
        return Bitmap.createScaledBitmap(cut, size, size, true)
    }

    private fun near(a: Int, b: Int, tol: Int): Boolean {
        val aa = Color.alpha(a); val ba = Color.alpha(b)
        if (aa < 16 && ba < 16) return true
        return abs(aa - ba) <= tol && abs(Color.red(a) - Color.red(b)) <= tol &&
            abs(Color.green(a) - Color.green(b)) <= tol && abs(Color.blue(a) - Color.blue(b)) <= tol
    }
}
