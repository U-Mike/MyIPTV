package de.myiptv.tv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import androidx.core.graphics.createBitmap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.random.Random

/**
 * Beleuchtete Fenster im Startbild (Orte mit eigenem Bild): Jeder Raum geht für sich in zufälligen Abständen an und
 * aus (Nutzerwunsch 27.12.2026), im Schnitt leuchten rund drei von fünf. Wie hell alles ist – nur abends und
 * nachts –, bestimmt SkyView. Welche Fenster es gibt, steht in `assets/fenster.txt`.
 */
internal class WindowLights(rooms: List<Room>, lights: Bitmap) {
    /** [panes] = x0, y0, x1, y1 ohne Endpunkt in Bildpunkten; [steady] = leuchtet dauernd (Lampe an der Hauswand) */
    class Room(val alpha: Int, val steady: Boolean, val panes: List<IntArray>)

    private class Pane(val src: Rect, val glow: Bitmap)

    private class State(val steady: Boolean, val panes: List<Pane>) {
        var on = steady || Random.nextFloat() < 0.6f
        var level = if (on) 1f else 0f
        var wait = duration(on) * Random.nextFloat()
    }

    private val states = rooms.map { r -> State(r.steady, r.panes.map { Pane(Rect(it[0], it[1], it[2], it[3]), glowOf(it, lights)) }) }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val glowPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) }
    private val dst = RectF()

    fun step(dt: Float) {
        if (dt <= 0f) return
        for (s in states) {
            if (s.steady) continue
            s.wait -= dt
            if (s.wait <= 0f) {
                s.on = !s.on
                s.wait = duration(s.on)
            }
            s.level = (s.level + if (s.on) dt / FADE_S else -dt / FADE_S).coerceIn(0f, 1f)
        }
    }

    /** [land] = Lage des Bildes auf dem Schirm, [alpha] = Helligkeit nach der Tageszeit (0 am Tag) */
    fun draw(canvas: Canvas, lights: Bitmap, land: RectF, alpha: Int) {
        val k = land.width() / lights.width
        for (s in states) if (s.level > 0f) for (p in s.panes) {
            glowPaint.alpha = (alpha * 0.9f * s.level).toInt()
            place(land, k, p.src, REACH)
            canvas.drawBitmap(p.glow, null, dst, glowPaint)
        }
        for (s in states) if (s.level > 0f) for (p in s.panes) {
            paint.alpha = (alpha * s.level).toInt()
            place(land, k, p.src, 0)
            canvas.drawBitmap(lights, p.src, dst, paint)
        }
    }

    private fun place(land: RectF, k: Float, r: Rect, grow: Int) = dst.set(
        land.left + (r.left - grow) * k, land.top + (r.top - grow) * k,
        land.left + (r.right + grow) * k, land.top + (r.bottom + grow) * k,
    )

    companion object {
        /** so lange (Sekunden) dauert das An- und Ausgehen */
        private const val FADE_S = 0.5f

        /** so weit (Bildpunkte) reicht der Lichtschein um ein Fenster, SIGMA = seine Weichheit */
        private const val REACH = 40
        private const val SIGMA = 13.9

        /** wie lange (Sekunden) ein Raum hell bzw. dunkel bleibt */
        private fun duration(on: Boolean) = 0.1f * if (on) 90f + Random.nextFloat() * 390f else 60f + Random.nextFloat() * 240f

        /** Räume eines Bildes: eigener Abschnitt „[ort_jahreszeit]“, sonst der des Orts; keine in den Dresden-Bildern */
        fun rooms(context: Context, key: String): List<Room> {
            if ('_' !in key) return emptyList()
            val all = HashMap<String, MutableList<Room>>()
            var now: MutableList<Room>? = null
            context.assets.open("fenster.txt").bufferedReader().useLines { lines ->
                for (l in lines) {
                    if (l.isBlank() || l.startsWith("#")) continue
                    if (l.startsWith("[")) {
                        now = all.getOrPut(l.trim('[', ']', ' ')) { mutableListOf() }
                        continue
                    }
                    val p = l.trim().split(' ')
                    now?.add(Room(p[0].trimStart('*').toInt(), l.startsWith("*"), p.drop(1).map { b -> b.split(',').map { it.toInt() }.toIntArray() }))
                }
            }
            return all[key] ?: all[key.substringBefore('_')] ?: emptyList()
        }

        /** weicher Lichtschein eines Fensters in halber Auflösung, in dessen mittlerer Farbe */
        private fun glowOf(r: IntArray, lights: Bitmap): Bitmap {
            val pw = r[2] - r[0]
            val ph = r[3] - r[1]
            val px = IntArray(pw * ph)
            lights.getPixels(px, 0, pw, r[0], r[1], pw, ph)
            var cr = 0
            var cg = 0
            var cb = 0
            var n = 0
            var a = 0
            for (c in px) if (Color.alpha(c) > 0) {
                cr += Color.red(c); cg += Color.green(c); cb += Color.blue(c); a += Color.alpha(c); n++
            }
            val w = (pw + 2 * REACH) / 2
            val h = (ph + 2 * REACH) / 2
            val fx = profile(w, pw)
            val fy = profile(h, ph)
            val out = IntArray(w * h)
            if (n > 0) for (y in 0 until h) for (x in 0 until w) {
                val v = min(255f, 2f * a / n * fx[x] * fy[y]).toInt()
                out[y * w + x] = if (v == 0) 0 else Color.argb(v, cr / n, cg / n, cb / n)
            }
            return createBitmap(w, h).apply { setPixels(out, 0, w, 0, 0, w, h) }
        }

        /** Verlauf quer über ein [size] Punkte breites Fenster: weichgezeichnete Kante, am Rand der Fläche genau 0 */
        private fun profile(count: Int, size: Int) = FloatArray(count) { i ->
            val x = (i + 0.5) * (size + 2 * REACH) / count - REACH
            val v = 0.5 * (erf(x / (SIGMA * 1.4142)) - erf((x - size) / (SIGMA * 1.4142)))
            val edge = 0.5 * (erf(REACH / (SIGMA * 1.4142) + size / (SIGMA * 1.4142)) - erf(REACH / (SIGMA * 1.4142)))
            (v - edge).coerceAtLeast(0.0).toFloat()
        }

        /** Fehlerfunktion (Näherung nach Abramowitz/Stegun 7.1.26) */
        private fun erf(v: Double): Double {
            val t = 1 / (1 + 0.3275911 * abs(v))
            val y = 1 - ((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * exp(-v * v)
            return if (v < 0) -y else y
        }
    }
}
