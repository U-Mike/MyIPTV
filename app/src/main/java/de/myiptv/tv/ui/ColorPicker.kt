package de.myiptv.tv.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import de.myiptv.tv.R

/**
 * Farbskala für die Fernbedienung: ◄ ► Farbton, ▲ ▼ Helligkeit, darunter sofort die Vorschau; OK springt auf
 * „Übernehmen“ (Nutzerwunsch), erst dort gilt die Farbe.
 * [current] = gewähltes Feld (−1 = Vorgabe), [onPick] bekommt das neue (−1 = „Standard“), [onBack] = Zurück.
 */
fun Activity.colorPicker(
    title: String, sub: String, kind: Look.Kind, current: Int, onBack: () -> Unit, onPick: (Int) -> Unit,
): AlertDialog {
    val dp = resources.displayMetrics.density
    fun px(v: Int) = (v * dp).toInt()
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(24), px(6), px(24), px(4))
    }
    box.addView(TextView(this).apply {
        text = sub
        textSize = 12.5f
        setTextColor(0xFFB4BFD0.toInt())
    })
    val sample = LookPreview(this, Look.preview(this, kind, current))
    // Vorgabe: die Marke steht auf dem Feld, das ihr am nächsten kommt
    val start = if (current >= 0) current else when (kind) {
        Look.Kind.SELECTION -> Look.COLUMNS + 21
        Look.Kind.BACKGROUND -> 4 * Look.COLUMNS + 23
        Look.Kind.FRAME -> Look.COLUMNS - 1
    }
    val field = ColorField(this, Look.scale(this, kind), start) { sample.look = Look.preview(this, kind, it) }
    box.addView(field, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(140)).apply { topMargin = px(10) })
    box.addView(sample, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(92)).apply { topMargin = px(12) })
    val dialog = AlertDialog.Builder(this)
        .setTitle(title)
        .setView(box)
        .setPositiveButton("Übernehmen") { _, _ -> onPick(field.index) }
        .setNeutralButton("Standard") { _, _ -> onPick(-1) }
        .setOnCancelListener { onBack() }
        .show3d()
    field.setOnClickListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus() }
    if (!Stereo.enabled(this)) dialog.window?.setLayout(px(640), ViewGroup.LayoutParams.WRAP_CONTENT)
    field.requestFocus()
    return dialog
}

/** die Skala selbst: Farbtöne nebeneinander (rechts Grau), oben hell, unten dunkel */
private class ColorField(
    c: Context, private val colors: IntArray, start: Int, private val onMove: (Int) -> Unit,
) : View(c) {
    private var col = start % Look.COLUMNS
    private var row = start / Look.COLUMNS
    val index get() = row * Look.COLUMNS + col
    private val dp = resources.displayMetrics.density
    private val fill = Paint()
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val r = RectF()

    init {
        isFocusable = true
        isClickable = true
        if (Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            // der Farbkreis hat kein Ende: am Rand geht es auf der anderen Seite weiter
            KeyEvent.KEYCODE_DPAD_LEFT -> col = (col + Look.COLUMNS - 1) % Look.COLUMNS
            KeyEvent.KEYCODE_DPAD_RIGHT -> col = (col + 1) % Look.COLUMNS
            KeyEvent.KEYCODE_DPAD_UP -> if (row > 0) row--
            // unter der letzten Zeile kommen die Knöpfe
            KeyEvent.KEYCODE_DPAD_DOWN -> if (row < Look.ROWS - 1) row++ else return super.onKeyDown(keyCode, event)
            else -> return super.onKeyDown(keyCode, event)
        }
        invalidate()
        onMove(index)
        return true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val m = 5 * dp // Platz für die Marke am Rand
        val cw = (width - 2 * m) / Look.COLUMNS
        val ch = (height - 2 * m) / Look.ROWS
        for (i in colors.indices) {
            val x = m + i % Look.COLUMNS * cw
            val y = m + i / Look.COLUMNS * ch
            fill.color = colors[i]
            // minimal überlappend, damit keine Fugen entstehen
            canvas.drawRect(x, y, x + cw + 0.5f, y + ch + 0.5f, fill)
        }
        r.set(m + col * cw, m + row * ch, m + (col + 1) * cw, m + (row + 1) * ch)
        r.inset(-3 * dp, -2 * dp)
        ring.color = 0xCC000000.toInt()
        ring.strokeWidth = 5 * dp
        canvas.drawRoundRect(r, 4 * dp, 4 * dp, ring)
        ring.color = if (isFocused) Color.WHITE else 0x99FFFFFF.toInt()
        ring.strokeWidth = 2.5f * dp
        canvas.drawRoundRect(r, 4 * dp, 4 * dp, ring)
    }
}

/** Vorschau: Seite mit Infofeld, einer ausgewählten und einer normalen Kachel */
private class LookPreview(c: Context, look: Context) : View(c) {
    var look: Context = look
        set(v) { field = v; invalidate() }
    private val dp = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    private fun box(canvas: Canvas, l: Float, t: Float, rr: Float, b: Float, radius: Float, start: Int, end: Int, edge: Int) {
        r.set(l, t, rr, b)
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        p.shader = LinearGradient(l, t, rr, b, start, end, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(r, radius * dp, radius * dp, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.5f * dp
        p.color = edge
        canvas.drawRoundRect(r, radius * dp, radius * dp, p)
    }

    private fun text(canvas: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean = false) {
        p.style = Paint.Style.FILL
        p.color = color
        p.textSize = size * dp
        p.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        canvas.drawText(s, x, y, p)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        fun c(attr: Int) = Look.color(look, attr)
        box(canvas, dp, dp, w - dp, h - dp, 12f, c(R.attr.bgPageCenter), c(R.attr.bgPageEnd), c(R.attr.edgeSoft))
        val t = 12 * dp
        val b = h - t
        val tile = b - t
        // Kacheln: links ausgewählt, daneben normal
        box(canvas, t, t, t + tile, b, 11f, c(R.attr.selStart), c(R.attr.selEnd), c(R.attr.edgeFocus))
        text(canvas, "Filme", t + 16 * dp, h / 2 + 5 * dp, 14f, Color.WHITE)
        val x = t + tile + 12 * dp
        box(canvas, x, t, x + tile, b, 11f, 0x38FFFFFF, 0x14FFFFFF, c(R.attr.edgeStrong))
        text(canvas, "Serien", x + 14 * dp, h / 2 + 5 * dp, 14f, Color.WHITE)
        val i = x + tile + 12 * dp
        box(canvas, i, t, w - t, b, 11f, c(R.attr.bgInfoStart), c(R.attr.bgInfoEnd), c(R.attr.edgeSoft))
        text(canvas, "Infofeld", i + 14 * dp, t + 22 * dp, 14f, Color.WHITE, bold = true)
        text(canvas, "20:15 – 22:00", i + 14 * dp, t + 40 * dp, 12f, c(R.attr.selText))
        // Fortschritt
        val y = b - 12 * dp
        val end = w - t - 14 * dp
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = 4 * dp
        p.color = 0x40FFFFFF
        canvas.drawLine(i + 16 * dp, y, end, y, p)
        p.color = c(R.attr.selSolid)
        canvas.drawLine(i + 16 * dp, y, i + 16 * dp + (end - i - 16 * dp) * 0.45f, y, p)
        p.strokeCap = Paint.Cap.BUTT
    }
}
