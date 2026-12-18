package de.myiptv.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Akkusymbol der Statuszeile (Startseite oben rechts): Füllung nach Ladestand – grün, ab 50 % abwärts gelb,
 * unter 20 % rot. Beim Laden läuft die Füllung animiert vom Ladestand bis voll hoch (immer wieder).
 */
class BatteryIcon @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var level = 1f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }
    var charging = false
        set(value) { field = value; invalidate() }

    private val d = resources.displayMetrics.density
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.3f * d
        color = 0xE6FFFFFF.toInt()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val tip = 2f * d
        val s = frame.strokeWidth
        // Gehäuse und Pluspol rechts
        box.set(s / 2, s / 2, w - tip - s / 2, h - s / 2)
        canvas.drawRoundRect(box, 2f * d, 2f * d, frame)
        fill.color = frame.color
        canvas.drawRect(w - tip, h * 0.32f, w, h * 0.68f, fill)
        // Füllung (beim Laden animiert hochlaufend)
        var shown = level
        if (charging) {
            val t = (SystemClock.uptimeMillis() % 1600L) / 1600f
            shown = level + (1f - level) * t
        }
        fill.color = when {
            charging -> 0xFF5BD46B.toInt()
            level < 0.2f -> 0xFFFF5A4F.toInt()
            level < 0.5f -> 0xFFFFC94A.toInt()
            else -> 0xFF5BD46B.toInt()
        }
        val pad = s + 1f * d
        val inner = box.width() - 2 * pad
        canvas.drawRect(box.left + pad, box.top + pad, box.left + pad + inner * shown, box.bottom - pad, fill)
        if (charging) postInvalidateOnAnimation()
    }
}

/** WLAN-Symbol der Statuszeile: Fächer mit 4 Stufen nach Empfangsstärke; [level] −1 = kein WLAN (durchgestrichen) */
class WifiIcon @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var level = -1
        set(value) { field = value; invalidate() }

    private val d = resources.displayMetrics.density
    private val on = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFF.toInt()
        strokeWidth = 1.6f * d
        strokeCap = Paint.Cap.ROUND
    }
    private val off = Paint(on).apply { color = 0x50FFFFFF }
    private val oval = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2
        val bottom = h - 1.2f * d
        val r = min(w / 2, h) - 1.2f * d
        // Stufe 0: Punkt unten, Stufen 1–3: Bögen nach außen
        on.style = Paint.Style.FILL
        off.style = Paint.Style.FILL
        canvas.drawCircle(cx, bottom, 1.3f * d, if (level >= 0) on else off)
        on.style = Paint.Style.STROKE
        off.style = Paint.Style.STROKE
        for (i in 1..3) {
            val rr = r * (0.18f + 0.82f * i / 3f)
            oval.set(cx - rr, bottom - rr, cx + rr, bottom + rr)
            canvas.drawArc(oval, 225f, 90f, false, if (level >= i) on else off)
        }
        // kein WLAN: schräg durchgestrichen
        if (level < 0) canvas.drawLine(cx - r * 0.7f, bottom - r * 0.95f, cx + r * 0.7f, bottom - r * 0.05f, on)
    }
}
