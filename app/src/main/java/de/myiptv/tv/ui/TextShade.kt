package de.myiptv.tv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import kotlin.math.max

/**
 * Weicher, dunkler Schatten hinter Texten der Startseite (Uhr mit Datum, Playlist-Zeilen) – nur für Bilder, die
 * dort hell sind (Schnee in Wehrsdorf). Liegt zwischen Himmel und Texten, in der Ruheansicht mit ausgeblendet.
 */
class TextShade @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** je Gruppe ein gemeinsamer Fleck */
    private var groups: List<List<View>> = emptyList()
    private val spots = HashMap<Int, Pair<Rect, Bitmap>>()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { color = 0x99000000.toInt() }
    private val r = Rect()
    private val all = Rect()
    private val dst = RectF()

    fun attach(vararg g: List<View>) {
        groups = g.toList()
        for (v in groups.flatten()) v.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> invalidate() }
    }

    override fun onDraw(canvas: Canvas) {
        val root = parent as? ViewGroup ?: return
        val dp = resources.displayMetrics.density
        val pad = 24 * dp
        groups.forEachIndexed { i, g ->
            all.setEmpty()
            for (v in g) {
                if (v.width == 0 || v.height == 0) continue
                r.set(0, 0, v.width, v.height)
                root.offsetDescendantRectToMyCoords(v, r)
                all.union(r)
            }
            if (all.isEmpty) return@forEachIndexed
            var spot = spots[i]
            if (spot == null || spot.first != all) {
                spot = Rect(all) to spot(all.width(), all.height(), pad, dp)
                spots[i] = spot
            }
            dst.set(all)
            dst.inset(-pad, -pad)
            canvas.drawBitmap(spot.second, null, dst, paint)
        }
    }

    /** klein gerechnet (1/8) und weichgezeichnet; beim Zeichnen vergrößert */
    private fun spot(w: Int, h: Int, pad: Float, dp: Float): Bitmap {
        val k = 8f
        val bmp = Bitmap.createBitmap(max(1, ((w + 2 * pad) / k).toInt()), max(1, ((h + 2 * pad) / k).toInt()), Bitmap.Config.ALPHA_8)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { maskFilter = BlurMaskFilter(16 * dp / k, BlurMaskFilter.Blur.NORMAL) }
        val x = pad / k
        val round = 14 * dp / k
        Canvas(bmp).drawRoundRect(RectF(x, x, bmp.width - x, bmp.height - x), round, round, p)
        return bmp
    }
}
