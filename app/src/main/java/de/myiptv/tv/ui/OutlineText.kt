package de.myiptv.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.util.AttributeSet
import android.widget.TextClock
import androidx.appcompat.widget.AppCompatTextView

/**
 * Umriss-Schrift (innen durchsichtig) für die Ruheansicht. Nicht per `Paint.Style.STROKE`: manche Ziffern (4, 6, 9)
 * bestehen aus sich überlappenden Teilen, deren innere Konturen dann sichtbar durch die Füllung laufen
 * (Nutzerhinweis). Stattdessen: Text gefüllt und um die Randbreite dicker zeichnen, dann die eigentliche
 * Zeichenfläche wieder ausstanzen – es bleibt nur der äußere Rand der ganzen Ziffer.
 */
private val CUT = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)

/**
 * Zeichnet den (einzeiligen) Text selbst als Pfad – unabhängig vom inneren Zeichenweg des Textfelds (bei
 * TextClock wirkte das Ausstanzen dort nicht). Der Pfad vereint überlappende Teile einer Ziffer.
 */
private fun drawOutline(c: Canvas, tv: android.widget.TextView, width: Float, draw: (Canvas) -> Unit) {
    val layout = tv.layout
    val text = tv.text?.toString().orEmpty()
    if (width <= 0f || layout == null || text.isEmpty()) { draw(c); return }
    val x = tv.compoundPaddingLeft + layout.getLineLeft(0)
    val y = tv.extendedPaddingTop + layout.getLineBaseline(0).toFloat()
    val path = android.graphics.Path()
    val base = Paint(tv.paint).apply { style = Paint.Style.FILL; xfermode = null; clearShadowLayer() }
    base.getTextPath(text, 0, text.length, x, y, path)
    val layer = c.saveLayer(0f, 0f, tv.width.toFloat(), tv.height.toFloat(), null)
    // 1. gefüllt + Rand, mit Schein für die Lesbarkeit vor hellen Wolken
    val outer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tv.currentTextColor
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = width * 2f
        strokeJoin = Paint.Join.ROUND
        if (tv.shadowRadius > 0f) setShadowLayer(tv.shadowRadius, tv.shadowDx, tv.shadowDy, tv.shadowColor)
    }
    c.drawPath(path, outer)
    // 2. die Zeichenfläche selbst ausstanzen – es bleibt nur der äußere Rand
    val cut = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; xfermode = CUT }
    c.drawPath(path, cut)
    c.restoreToCount(layer)
}

class OutlineTextClock @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : TextClock(context, attrs) {
    /** Randbreite in Pixeln (0 = normale, gefüllte Schrift) */
    var outlineWidth = 0f
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) = drawOutline(canvas, this, outlineWidth) { super.onDraw(it) }
}

class OutlineTextView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : AppCompatTextView(context, attrs) {
    var outlineWidth = 0f
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) = drawOutline(canvas, this, outlineWidth) { super.onDraw(it) }
}
