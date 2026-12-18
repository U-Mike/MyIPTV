package de.myiptv.tv.ui

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView

/**
 * Rahmen mit 3D für Videobrillen (VITURE im 3D-Modus, Side-by-Side halbe Breite): jedes Kind wird je Auge in
 * seine Bildhälfte gestaucht und seitlich versetzt gezeichnet. [SkyView] zeichnet seine Ebenen selbst je Auge.
 *
 * Seiten (über [Stereo.installPage]) haben drei Ebenen plus Schatten:
 * - hinten: [backDrawable] bzw. ein Hintergrund-Kind (Himmel oder unscharfes Plakat)
 * - Mitte: die großen Glasflächen der Seite ([panels], ihre Hintergründe werden hier gezeichnet)
 * - vorn: der Inhalt [content] (Plakate, Listen, Texte, Knöpfe)
 * - Schatten: weich, dunkel, auf der hinteren Ebene unter Glasflächen und sichtbaren Listeneinträgen
 * Bedienung/Fokus bleiben unverändert (es ändert sich nur das Zeichnen).
 */
class StereoFrameLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    var stereo = false
        set(value) { field = value; invalidate() }

    /** wie weit ein Kind vor die Bildebene tritt (Bildpunkte bezogen auf 1080 Zeilen) */
    var depthOf: (View) -> Float = { 8f }

    // Fokus wird NICHT zusätzlich hervorgehoben: ein Doppelrahmen ums gewählte Element wirkte unscharf (Nutzer)

    /** Hintergrund der Seite – im 3D-Modus ganz hinten */
    var backDrawable: Drawable? = null
        set(value) {
            field = value
            setWillNotDraw(value == null)
            invalidate()
        }

    /** feste Tiefe für einzelne Kinder (z. B. Video im Player: 0 = genau in der Bildebene) */
    val depthOverride = HashMap<View, Float>()

    /** Seiteninhalt (vorn); vor ihm werden Schatten und Glasflächen gezeichnet */
    var content: View? = null

    /** Glasflächen der Seite: ihr Hintergrund liegt auf der mittleren Ebene */
    val panels = ArrayList<Pair<View, Drawable>>()

    /** Listen, deren sichtbare Einträge einen Schatten werfen */
    val shadowLists = ArrayList<RecyclerView>()

    /** weitere Flächen mit Schatten (Glasflächen, die vorn beim Inhalt bleiben) */
    val shadowViews = ArrayList<View>()

    var panelDepth = 2f
    var shadowDepth = -6f

    private val rect = Rect()
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
    private var shadowBlur = 0f

    override fun onDraw(canvas: Canvas) {
        val bg = backDrawable ?: return
        if (!stereo) {
            bg.setBounds(0, 0, width, height)
            bg.draw(canvas)
            return
        }
        eyes(canvas, Stereo.PAGE_BACK) {
            // etwas breiter, damit am Rand durch den Versatz nichts fehlt
            val pad = kotlin.math.abs(Stereo.PAGE_BACK * height / 1080f).toInt() + 2
            bg.setBounds(-pad, 0, width + pad, height)
            bg.draw(it)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!stereo) {
            // ohne 3D: die Glasflächen wieder an ihrem Platz zeichnen (ihr Hintergrund wurde herausgenommen)
            if (panels.isNotEmpty() && content != null) {
                for (i in 0 until childCount) {
                    val c = getChildAt(i)
                    if (c === content) drawPanels(canvas)
                    drawChild(canvas, c, drawingTime)
                }
            } else super.dispatchDraw(canvas)
            return
        }
        val time = drawingTime
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility != VISIBLE) continue
            if (c is SkyView) {
                drawChild(canvas, c, time)
                continue
            }
            if (c === content) {
                eyes(canvas, shadowDepth) { drawShadows(it) }
                eyes(canvas, panelDepth) { drawPanels(it) }
            }
            val depth = depthOf(c)
            if (depth < 0f && c !== content && c.width >= width) {
                // bildschirmfüllende hintere Ebene (Filmbild + Abdunklung): etwas breiter zeichnen, damit der Versatz
                // (und der überstehende Weichzeichner-Rand) an den Seiten keinen hellen Streifen freilegt
                val sx = (width + 2f * (-depth * height / 1080f) + 24f) / width
                eyes(canvas, depth) {
                    it.scale(sx, 1f, width / 2f, 0f)
                    drawChild(it, c, time)
                }
            } else {
                eyes(canvas, depth) { drawChild(it, c, time) }
            }
        }
    }

    private fun drawPanels(canvas: Canvas) {
        for ((v, d) in panels) {
            if (!v.isShown) continue
            rect.set(0, 0, v.width, v.height)
            offsetDescendantRectToMyCoords(v, rect)
            d.bounds = rect
            d.draw(canvas)
        }
    }

    /** weicher Schatten nach unten rechts unter Glasflächen und sichtbaren Listeneinträgen */
    private fun drawShadows(canvas: Canvas) {
        val dp = resources.displayMetrics.density
        if (shadowBlur == 0f) {
            shadowBlur = 10f * dp
            shadowPaint.maskFilter = BlurMaskFilter(shadowBlur, BlurMaskFilter.Blur.NORMAL)
        }
        val off = 4f * dp
        val r = 12f * dp
        fun shadow(v: View) {
            rect.set(0, 0, v.width, v.height)
            offsetDescendantRectToMyCoords(v, rect)
            canvas.drawRoundRect(rect.left + off, rect.top + off, rect.right + off, rect.bottom + off, r, r, shadowPaint)
        }
        for ((v, _) in panels) if (v.isShown) shadow(v)
        for (v in shadowViews) if (v.isShown) shadow(v)
        for (list in shadowLists) {
            if (!list.isShown) continue
            for (i in 0 until list.childCount) {
                val item = list.getChildAt(i)
                if (item.visibility == VISIBLE && item.width > 0) shadow(item)
            }
        }
    }

    /** einmal je Auge in die jeweilige Bildhälfte zeichnen, um [depth] versetzt (positiv = vor der Bildebene) */
    private inline fun eyes(canvas: Canvas, depth: Float, draw: (Canvas) -> Unit) {
        val w = width.toFloat()
        val h = height.toFloat()
        val d = depth * h / 1080f
        for (k in 0..1) {
            val eye = if (k == 0) -1 else 1
            canvas.save()
            canvas.clipRect(k * w / 2f, 0f, (k + 1) * w / 2f, h)
            canvas.translate(k * w / 2f, 0f)
            canvas.scale(0.5f, 1f)
            // vor der Bildebene: linkes Bild nach rechts, rechtes nach links (gekreuzter Versatz)
            canvas.translate(-eye * d, 0f)
            draw(canvas)
            canvas.restore()
        }
    }

    companion object {
        /** Glasflächen und Listen einer Seite einsammeln (einmal beim Einrichten) */
        fun collect(root: View, frame: StereoFrameLayout, minSize: Int, movePanels: Boolean = true) {
            if (root is RecyclerView) {
                frame.shadowLists += root
                return
            }
            if (root !is ViewGroup) return
            for (i in 0 until root.childCount) {
                val c = root.getChildAt(i)
                val bg = c.background
                val lp = c.layoutParams
                fun big(v: Int) = v == ViewGroup.LayoutParams.MATCH_PARENT || v >= minSize || v == 0
                // große Flächen mit eigenem Hintergrund (Glas-Spalten wie Kategorien/Infos): auf die mittlere Ebene
                if (bg != null && c is ViewGroup && c !is RecyclerView && lp != null && big(lp.width) && big(lp.height)) {
                    if (movePanels) {
                        frame.panels += c to bg
                        c.background = null
                    } else {
                        // bleibt vorn beim Inhalt, wirft nur einen Schatten
                        frame.shadowViews += c
                    }
                }
                collect(c, frame, minSize, movePanels)
            }
        }
    }
}
