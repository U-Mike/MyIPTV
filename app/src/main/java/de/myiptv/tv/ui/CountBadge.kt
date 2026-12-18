package de.myiptv.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable

/**
 * Kleine runde Zahl unten rechts auf einer Kachel (als foreground), z. B. die Anzahl neuer,
 * noch nicht angeklickter Aufnahmen auf der Downloads-Kachel.
 */
class CountBadge(c: Context, count: Int) : Drawable() {
    private val density = c.resources.displayMetrics.density
    private val text = if (count > 99) "99+" else count.toString()
    // halb durchsichtig wie der rote Aufnahme-Punkt der Live-TV-Kachel (#99E53935)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FILL }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 11f, c.resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val h = 18f * density
        val w = maxOf(h, label.measureText(text) + 10f * density)
        val margin = 9f * density
        val right = b.right - margin
        val bottom = b.bottom - margin
        canvas.drawRoundRect(right - w, bottom - h, right, bottom, h / 2, h / 2, fill)
        val fm = label.fontMetrics
        canvas.drawText(text, right - w / 2, bottom - h / 2 - (fm.ascent + fm.descent) / 2, label)
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha * (FILL ushr 24) / 255
        label.alpha = alpha * 0xCC / 255
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        label.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        const val FILL = 0x99E53935.toInt()
    }
}
