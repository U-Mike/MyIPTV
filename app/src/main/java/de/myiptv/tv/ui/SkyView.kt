package de.myiptv.tv.ui

import android.animation.ArgbEvaluator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import de.myiptv.tv.R
import de.myiptv.tv.data.Weather
import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.tan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Startbildschirm-Hintergrund „Tageszeit“: das Dresden-Bild als Landschaft, darüber ein animierter Himmel.
 *
 * - Der Himmel des Bildes wird beim ersten Start automatisch erkannt und ausgeschnitten (von oben her, so weit
 *   die Farbe gleichmäßig weiterläuft – an Kuppeln, Türmen und Hügeln hört er auf).
 * - An seine Stelle tritt der eigene Himmel: Farbe nach Uhrzeit, Sonne bzw. Mond in der aktuellen Phase, Sterne,
 *   ziehende Wolken und das aktuelle [weather] (Bewölkung, Regen, Schnee, Nebel, Gewitter).
 * - Die Uhrzeit steuert Helligkeit und Farbton der Landschaft; nachts leuchten Laternen und Fenster aus dem Bild weiter.
 *
 * Der ruhige Teil (Himmelsverlauf, Sonne/Mond, Färbung der Landschaft) wird einmal pro Minute berechnet,
 * pro Bildschirmbild (~30 fps) werden nur Wolken, Sterne, Regen und Schnee neu gezeichnet.
 */
class SkyView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** Aktuelles Wetter am eingestellten Ort – Bewölkung, Regen, Schnee, Nebel, Gewitter. */
    var weather: Weather? = null
        set(value) {
            field = value
            backDirty = true
            setupParticles()
            value?.let { checkSeason(it) }
        }

    /** Zum Testen: feste Uhrzeit in Stunden statt der echten. */
    var fixedHour: Float? = null
        set(value) {
            field = value
            backDirty = true
        }

    // ---------------------------------------------------------------- Farben über den Tag

    private class Key(val hour: Float, val top: Int, val mid: Int, val horizon: Int)

    private val keys = listOf(
        Key(0f, 0xFF02040E.toInt(), 0xFF080E26.toInt(), 0xFF141B3E.toInt()),
        Key(4.5f, 0xFF03061A.toInt(), 0xFF0B1230.toInt(), 0xFF1D2049.toInt()),
        Key(6f, 0xFF101A47.toInt(), 0xFF3B3F7A.toInt(), 0xFF9A5A78.toInt()),
        Key(7f, 0xFF27458E.toInt(), 0xFF6F7FB8.toInt(), 0xFFF2A070.toInt()),
        Key(8.5f, 0xFF1F5BB8.toInt(), 0xFF4D8AD6.toInt(), 0xFFA9CFF0.toInt()),
        Key(13f, 0xFF1652B4.toInt(), 0xFF3E80D2.toInt(), 0xFF9CC8EF.toInt()),
        Key(16.5f, 0xFF1D55AE.toInt(), 0xFF4F86CF.toInt(), 0xFFB5CDEB.toInt()),
        Key(18.3f, 0xFF2A3B83.toInt(), 0xFF7A6AA6.toInt(), 0xFFF29A62.toInt()),
        Key(19.5f, 0xFF1B1E55.toInt(), 0xFF4A3874.toInt(), 0xFFB45A6A.toInt()),
        Key(21f, 0xFF050A22.toInt(), 0xFF111739.toInt(), 0xFF2A2350.toInt()),
        Key(24f, 0xFF02040E.toInt(), 0xFF080E26.toInt(), 0xFF141B3E.toInt()),
    )

    private val argb = ArgbEvaluator()
    private fun mix(a: Int, b: Int, f: Float): Int = argb.evaluate(f.coerceIn(0f, 1f), a, b) as Int
    private fun withAlpha(c: Int, a: Int): Int = (c and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

    /**
     * Fließender Lichtschein (Sonne, Mond): Helligkeit fällt exponentiell ab ([sharp] = wie steil) und läuft am
     * Rand mit Steigung 0 aus – 32 Stützstellen statt 3–4 Stufen, sonst sah man Knicke als Ringe/Kanten (Nutzer).
     */
    private fun glowShader(cx: Float, cy: Float, radius: Float, color: Int, alpha: Float, sharp: Float): Shader {
        val n = 32
        val colors = IntArray(n + 1)
        val stops = FloatArray(n + 1)
        val tail = exp(-sharp)
        for (i in 0..n) {
            val t = i / n.toFloat()
            val e = (exp(-sharp * t) - tail) / (1f - tail)
            val fade = (1f - t * t).let { it * it }
            stops[i] = t
            colors[i] = withAlpha(color, (alpha * e * fade + 0.5f).toInt())
        }
        return RadialGradient(cx, cy, max(radius, 1f), colors, stops, Shader.TileMode.CLAMP)
    }

    /**
     * „Himmels-Uhrzeit“ für Farben, Dämmerung und Licht: Die Farbverläufe oben sind für einen Tag mit
     * Sonnenaufgang 7 Uhr, Höchststand 13 Uhr und Untergang 18:36 gemacht. Die echte Uhrzeit wird so umgerechnet,
     * dass diese Punkte auf den heutigen echten Sonnenaufgang, -höchststand und -untergang am eingestellten Ort fallen –
     * im Winter wird es also früh dunkel, im Sommer spät.
     */
    private fun hourNow(): Float {
        fixedHour?.let { return it }
        val ms = System.currentTimeMillis()
        val real = solarHour(ms)
        val t = sunTimes(ms)
        if (t == null) {
            // Polartag bzw. -nacht: allein nach dem Sonnenstand, vormittags aufsteigend, nachmittags absteigend
            val e = solar(ms)[0]
            if (e >= SUN_HORIZON) {
                val f = ((e - SUN_HORIZON) / 12.0).toFloat().coerceAtMost(1f)
                return if (real < 12f) 7f + f * 6f else 18.6f - f * 5.6f
            }
            val f = ((SUN_HORIZON - e) / (SUN_HORIZON - NIGHT_ELEV)).toFloat().coerceIn(0f, 1f)
            return if (real < 12f) 7f - f * 2.5f else 18.6f + f * 2.4f
        }
        if (real >= t[0] && real <= t[2]) {
            // Tag: Aufgang → 7, Höchststand → 13, Untergang → 18,6
            return if (real <= t[1]) 7f + (real - t[0]) / (t[1] - t[0]) * 6f
            else 13f + (real - t[1]) / (t[2] - t[1]) * 5.6f
        }
        // Tiefe Nacht (Sonne unter NIGHT_ELEV): gleichmäßig von 21 Uhr über Mitternacht bis 4:30
        val darkStart = t[3]
        val darkEnd = t[4]
        if (darkStart > 0f && darkEnd > 0f && (real >= darkStart || real < darkEnd)) {
            val since = if (real >= darkStart) real - darkStart else real + 24f - darkStart
            val len = 24f - darkStart + darkEnd
            return (21f + (since / len).coerceIn(0f, 1f) * 7.5f) % 24f
        }
        // Dämmerung nach echtem Sonnenstand (im Winter ist es eine Dreiviertelstunde nach Untergang schon dunkel)
        val elev = solar(ms)[0]
        val depth = ((SUN_HORIZON - elev) / (SUN_HORIZON - NIGHT_ELEV)).toFloat().coerceIn(0f, 1f)
        return if (real > t[2]) 18.6f + depth * 2.4f else 7f - depth * 2.5f
    }

    // ---------------------------------------------------------------- echter Sonnenstand am eingestellten Ort

    /**
     * Ort des Himmels (Nutzerwunsch 26.12.2026: wie das Wetter, vorher immer Dresden): Sonne, Mond, Planeten und
     * Sterne stehen so, wie sie dort gerade stehen. Das Bild der Stadt bleibt Dresden.
     */
    private var place = de.myiptv.tv.data.Store.weatherPlace(context)
    private val lat get() = Math.toRadians(place.lat)

    /** Ort wurde in den Einstellungen gewechselt: Himmel gleich neu rechnen */
    fun reloadPlace() {
        place = de.myiptv.tv.data.Store.weatherPlace(context)
        sunDay = Long.MIN_VALUE
        projTime = 0L
        if (shownSeason != picture()) startLandscape()
        // das Wetter des neuen Orts gilt gleich ganz, statt vom alten aus zu gleiten
        coverSet = false
        weather = null
        invalidate()
    }

    /** Sonnentag am Ort: beginnt, wenn dort die Sonne am tiefsten steht – unabhängig von der Zeitzone des Geräts */
    private fun solarDays(ms: Long): Double = ms / 86_400_000.0 + place.lon / 360.0

    /** Uhrzeit nach dem Sonnenstand am Ort in Stunden, 12 = Mittag (auf eine Viertelstunde) */
    private fun solarHour(ms: Long): Float = solarDays(ms).let { ((it - floor(it)) * 24).toFloat() }

    private var sunDay = Long.MIN_VALUE
    private var sunTimesCache: FloatArray? = null

    /** heutiger Sonnenaufgang, Höchststand, Untergang in Stunden wie [solarHour] (null bei Polartag/-nacht) */
    private fun sunTimes(ms: Long): FloatArray? {
        val day = floor(solarDays(ms)).toLong()
        if (day == sunDay) return sunTimesCache
        val midnight = ((day - place.lon / 360.0) * 86_400_000.0).toLong()
        var rise = -1f
        var set = -1f
        var noon = 12f
        var darkEnd = -1f
        var darkStart = -1f
        var best = -90.0
        var prev = solar(midnight)[0]
        // alle 2 Minuten den Sonnenstand prüfen – genau genug und billig (einmal am Tag)
        for (m in 2..1440 step 2) {
            val e = solar(midnight + m * 60_000L)[0]
            if (prev < SUN_HORIZON && e >= SUN_HORIZON && rise < 0f) rise = m / 60f
            if (prev >= SUN_HORIZON && e < SUN_HORIZON) set = m / 60f
            if (prev < NIGHT_ELEV && e >= NIGHT_ELEV && darkEnd < 0f) darkEnd = m / 60f
            if (prev >= NIGHT_ELEV && e < NIGHT_ELEV) darkStart = m / 60f
            if (e > best) {
                best = e
                noon = m / 60f
            }
            prev = e
        }
        sunDay = day
        // [3]/[4] = Beginn/Ende der tiefen Nacht (−1, wenn die Sonne nicht so tief sinkt, z. B. im Juni)
        sunTimesCache = if (rise > 0f && set > rise) {
            if (darkStart < set || darkEnd > rise) { darkStart = -1f; darkEnd = -1f }
            floatArrayOf(rise, noon, set, darkStart, darkEnd)
        } else null
        return sunTimesCache
    }

    /**
     * Anteil der Nacht für die Mondbahn: 0 = Sonnenuntergang (links), 1 = Sonnenaufgang (rechts) – stetig mit der
     * echten Uhrzeit, damit der Mond gleichmäßig wandert und nicht springt.
     */
    private fun nightProgress(): Float {
        fixedHour?.let { return ((it - 19f + 24f) % 24f / 11f).coerceIn(0f, 1f) }
        val ms = System.currentTimeMillis()
        val real = solarHour(ms)
        val t = sunTimes(ms) ?: return 0.5f
        val len = 24f - t[2] + t[0]
        val since = if (real >= t[2]) real - t[2] else real + 24f - t[2]
        return (since / len).coerceIn(0f, 1f)
    }

    /** Ort des Monds auf dem Bogen; auf der Südhalbkugel zieht er von rechts nach links */
    private fun moonPath(): Float = nightProgress().let { if (place.lat < 0) 1f - it else it }

    /** Horizont-Höhe aus dem letzten Neuaufbau (für die Mondbahn in voller Auflösung) */
    private var moonHorizonY = 0f

    /** Mondscheibe jedes Bild neu auf ihre Bahn setzen – so gleitet sie statt minütlich zu springen */
    private fun updateMoonPosition(w: Int, h: Int) {
        if (moonR <= 0f || moonHorizonY <= 0f) return
        val p = moonPath()
        moonX = w * (0.08f + 0.84f * p)
        moonY = moonHorizonY + h * 0.06f - (moonHorizonY - h * 0.1f) * sin(PI * p).toFloat()
    }

    /**
     * Sonnenhöhe und Himmelsrichtung (Grad; Richtung von Norden über Osten) am Ort zum Zeitpunkt [ms], dazu Deklination
     * – vereinfachte astronomische Formeln, auf etwa eine Minute genau.
     */
    private fun solar(ms: Long): DoubleArray {
        val d = ms / 86_400_000.0 + 2440587.5 - 2451545.0
        val g = Math.toRadians((357.529 + 0.98560028 * d) % 360)
        val q = (280.459 + 0.98564736 * d) % 360
        val l = Math.toRadians((q + 1.915 * sin(g) + 0.020 * sin(2 * g)) % 360)
        val e = Math.toRadians(23.439 - 0.00000036 * d)
        val ra = atan2(cos(e) * sin(l), cos(l))
        val dec = asin(sin(e) * sin(l))
        val gmst = ((18.697374558 + 24.06570982441908 * d) % 24 + 24) % 24
        val ha = Math.toRadians(gmst * 15 + place.lon) - ra
        val lat = this.lat
        val elev = asin(sin(lat) * sin(dec) + cos(lat) * cos(dec) * cos(ha))
        val az = atan2(-sin(ha), tan(dec) * cos(lat) - sin(lat) * cos(ha))
        return doubleArrayOf(Math.toDegrees(elev), (Math.toDegrees(az) + 360) % 360, Math.toDegrees(dec))
    }

    /** 0 = Tag, 1 = tiefe Nacht */
    private fun nightness(h: Float): Float = when {
        h < 5f -> 1f
        h < 7.5f -> 1f - (h - 5f) / 2.5f
        h < 18.5f -> 0f
        h < 21f -> (h - 18.5f) / 2.5f
        else -> 1f
    }

    // Werte des aktuellen Zustands (werden einmal pro Minute neu bestimmt)
    private var night = 0f
    private var cover = 0.25f
    private var coverSet = false
    private var horizonColor = 0
    private var cloudFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.MULTIPLY)

    // ---------------------------------------------------------------- Landschaft (Dresden-Bild ohne Himmel)

    /** Bild mit durchsichtigem Himmel; null, solange es noch vorbereitet wird. */
    @Volatile private var land: Bitmap? = null

    /** Nur die hellen, warmen Lichter des Bildes (Laternen, Fenster, Spiegelungen) – leuchten nachts weiter. */
    @Volatile private var lights: Bitmap? = null

    /** Lichterkette der Augustusbrücke – leuchtet nur abends, nicht tagsüber und nicht tief in der Nacht. */
    @Volatile private var bridgeLights: Bitmap? = null

    /** Spiegelungen der Lichter in der Elbe – flimmern leicht */
    @Volatile private var waterLights: Bitmap? = null

    /** weicher Lichtschein um die Laternen (nachts) */
    @Volatile private var glow: Bitmap? = null

    private val waterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val glowPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        xfermode = android.graphics.PorterDuffXfermode(PorterDuff.Mode.ADD)
    }
    private val waterDst = RectF()
    private val bridgePaint = Paint(Paint.FILTER_BITMAP_FLAG)


    /** Wo der Himmel im Bild endet (Anteil der Bildhöhe) – bis dorthin reicht der eigene Himmelsverlauf. */
    @Volatile private var horizonFrac = 0.5f

    private val landPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val lightPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val landDst = RectF()

    /** Nummer des laufenden Ladens – ein älteres (andere Jahreszeit gewählt) setzt sein Ergebnis nicht mehr ein */
    @Volatile private var landGen = 0

    init {
        startLandscape()
    }

    /** Himmel ausschneiden dauert einen Moment – im Hintergrund, die Ansicht zeichnet solange das bisherige Bild */
    private fun startLandscape() {
        val gen = ++landGen
        val s = picture()
        shownSeason = s
        Thread({ prepareLandscape(s, gen) }, "SkyView-Landschaft").start()
    }

    /** Jahreszeit wurde in den Einstellungen umgestellt: Bild neu laden */
    fun reloadSeason() = startLandscape()

    /** meldet das Bild, das ab jetzt zu sehen ist (Schlüssel wie bei [picture]); beim Setzen auch das jetzige */
    var onPicture: ((String) -> Unit)? = null
        set(v) {
            field = v
            visiblePicture?.let { v?.invoke(it) }
        }
    @Volatile private var visiblePicture: String? = null

    private fun prepareLandscape(season: String, gen: Int) {
        if (loadCache(season, gen)) return
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val bmp = BitmapFactory.decodeResource(resources, seasonImage(season), opts) ?: return
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        // Himmel = schwarz eingefärbte Fläche im Bild: vom oberen Rand aus alles Schwarze
        val limit = (h * 0.62f).toInt()
        val sky = BooleanArray(w * h)
        val queue = IntArray(w * limit)
        var head = 0
        var tail = 0
        for (x in 0 until w) {
            if (black(px[x])) {
                sky[x] = true
                queue[tail++] = x
            }
        }
        while (head < tail) {
            val i = queue[head++]
            val x = i % w
            val y = i / w
            fun visit(j: Int) {
                if (!sky[j] && black(px[j])) {
                    sky[j] = true
                    queue[tail++] = j
                }
            }
            if (x > 0) visit(i - 1)
            if (x < w - 1) visit(i + 1)
            if (y > 0) visit(i - w)
            if (y < limit - 1) visit(i + w)
        }

        // Eingeschlossene schwarze Flächen oberhalb des Horizonts (die Fenster in der Laterne der Frauenkirche)
        // gehören ebenfalls zum Himmel
        val firstLand = IntArray(w)
        for (x in 0 until w) {
            var y = 0
            while (y < limit && sky[y * w + x]) y++
            firstLand[x] = y
        }
        // Bilder anderer Orte: Lücken in Baumkronen reichen etwas unter die Horizontlinie
        val fine = '_' in season
        val horizonRow = firstLand.sortedArray()[w / 2] + if (fine) 14 else 0
        val seen = BooleanArray(w * h)
        val region = IntArray(w * limit)
        for (start in 0 until horizonRow * w) {
            if (sky[start] || seen[start] || !black(px[start])) continue
            var n = 0
            var rHead = 0
            region[n++] = start
            seen[start] = true
            var inside = true
            while (rHead < n) {
                val i = region[rHead++]
                val x = i % w
                val y = i / w
                if (y >= horizonRow) inside = false
                for (j in intArrayOf(i - 1, i + 1, i - w, i + w)) {
                    if (j < 0 || j >= w * limit || seen[j] || !black(px[j])) continue
                    if ((j == i - 1 && x == 0) || (j == i + 1 && x == w - 1)) continue
                    seen[j] = true
                    region[n++] = j
                }
            }
            // nur echte Öffnungen (einige Bildpunkte groß), keine einzelnen dunklen Schattenpunkte
            if (inside && n >= 6) for (k in 0 until n) sky[region[k]] = true
        }

        // Kante: JPEG-Bilder haben am Übergang Mischpunkte aus Schwarz und Gebäude. Ihre Deckkraft richtet sich
        // danach, wie hell sie sind; die Farbe kommt vom Gebäude direkt daneben, damit kein dunkler Saum bleibt.
        val alpha = IntArray(w * h) { 255 }
        val lowest = IntArray(w)
        for (y in 0 until limit) for (x in 0 until w) {
            val i = y * w + x
            if (sky[i]) {
                alpha[i] = 0
                lowest[x] = y
            }
        }
        // Kante (Nutzerhinweis: weiße Linie und Stufen am Horizont): die JPEG-Bilder haben am Übergang
        // Schwarz → Landschaft ein, zwei Mischpixel – teils dunkler, durch die JPEG-Überschwinger aber auch HELLER
        // als die Landschaft (= weiße Linie). Ein Mischpixel ist Landschaft × Deckkraft + Schwarz × Rest, also:
        //  • Deckkraft = Helligkeit des Pixels / Helligkeit der Landschaft dahinter (höchstens 1)
        //  • Farbe = die der Landschaft dahinter (nicht die eigene – so verschwinden die Überschwinger)
        // Danach die Deckkraft am Rand um einen Pixel glätten (weiche statt treppiger Kante beim Vergrößern).
        // Bilder anderer Orte: schmale Kante (1 statt 3 Pixel) – dunkle, feine Teile wie die Turmspitze von
        // Wehrsdorf würden sonst durchsichtig. Dresden bleibt, wie vom Nutzer abgenommen.
        val edge = if (fine) 1 else 3
        val band = BooleanArray(w * h)
        for (y in 3 until limit) for (x in 3 until w - 3) {
            val i = y * w + x
            if (sky[i]) continue
            // bis 3 Pixel neben dem Himmel
            var near = false
            for (dy in -edge..edge) {
                for (dx in -edge..edge) if (sky[(y + dy) * w + x + dx]) { near = true; break }
                if (near) break
            }
            if (near) band[i] = true
        }
        fun lum(c: Int) = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
        val fixed = px.copyOf()
        for (y in 3 until limit) for (x in 3 until w - 3) {
            val i = y * w + x
            if (!band[i]) continue
            // Landschaft dahinter: Mittel der sicheren Landpunkte (weder Himmel noch Kante) in der Nähe,
            // bevorzugt darunter
            var rs = 0
            var gs = 0
            var bs = 0
            var n = 0
            for (dy in (if (fine) -2..2 else 0..5)) for (dx in -2..2) {
                val yy = y + dy
                if (yy >= h) continue
                val j = yy * w + x + dx
                if (sky[j] || band[j]) continue
                val c = px[j]
                rs += Color.red(c); gs += Color.green(c); bs += Color.blue(c); n++
            }
            var least = 1
            if (n == 0 && fine) {
                // nur wenige Punkte breit: der hellste in der Nähe; haarfeine dunkle Teile (Stab der Wetterfahne)
                // nur angedeutet statt als schwarze Punkte
                var best = px[i]
                for (dy in -2..2) for (dx in -2..2) px[(y + dy) * w + x + dx].let { if (lum(it) > lum(best)) best = it }
                rs = Color.red(best); gs = Color.green(best); bs = Color.blue(best); n = 1
                least = 80
            }
            if (n == 0) for (dy in -4..4) for (dx in -4..4) {
                val yy = (y + dy).coerceIn(0, h - 1)
                val j = yy * w + (x + dx).coerceIn(0, w - 1)
                if (sky[j] || band[j]) continue
                val c = px[j]
                rs += Color.red(c); gs += Color.green(c); bs += Color.blue(c); n++
            }
            if (n == 0) continue
            val land = Color.rgb(rs / n, gs / n, bs / n)
            val a = (lum(px[i]).toFloat() / max(least, lum(land))).coerceIn(0f, 1f)
            alpha[i] = (a * 255).toInt()
            // nur die Kantenpixel direkt am Himmel bekommen die Landfarbe; weiter innen bleibt das Bild,
            // ist es aber heller als die Landschaft (Überschwinger), wird es auf diese begrenzt
            fixed[i] = if (a < 0.98f || lum(px[i]) > lum(land) + 12) land else px[i]
        }
        // die äußersten drei Spalten haben keine Kantenrechnung: dort wie die vierte (sonst dunkle Punkte am Bildrand)
        if (fine) for (y in 0 until limit) for (k in 0..2) {
            fixed[y * w + k] = fixed[y * w + 3]
            alpha[y * w + k] = alpha[y * w + 3]
            fixed[y * w + w - 1 - k] = fixed[y * w + w - 4]
            alpha[y * w + w - 1 - k] = alpha[y * w + w - 4]
        }
        // kein zusätzliches Weichzeichnen der Kante – ohne sieht der Horizont gut aus (Nutzer, 29.11.2026)
        for (i in px.indices) {
            px[i] = if (alpha[i] == 0) 0 else withAlpha(fixed[i], alpha[i])
        }
        lowest.sort()
        horizonFrac = (lowest[w / 2] + 2f) / h // Median: typische Horizontlinie

        // Lichter für Abend und Nacht – nur dort, wo es in echt welche gibt:
        //  • Laternen an der Promenade und am Ufer (schmaler Streifen über der Ufermauer)
        //  • ihre Spiegelungen in der Elbe
        //  • die Lichterkette der Augustusbrücke (eigene Ebene, nur abends)
        // Die Gebäude selbst leuchten nicht (die Fenster lassen sich im gemalten Bild nicht sicher erkennen).
        val lum = IntArray(w * h) { i ->
            val c = px[i]
            (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
        }
        // Summenbild für schnelle Mittelwerte über ein 15x15-Fenster
        val sum = LongArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0L
            for (x in 0 until w) {
                row += lum[y * w + x]
                sum[(y + 1) * (w + 1) + x + 1] = sum[y * (w + 1) + x + 1] + row
            }
        }
        val rad = 7
        val lightPx = IntArray(w * h)
        val waterPx = IntArray(w * h)
        val bridgePx = IntArray(w * h)
        // Bereiche als Anteil der Bildgröße (passend zu diesem Dresden-Bild)
        val lampTop = (h * 0.695f).toInt()
        val waterTop = (h * 0.79f).toInt()
        val waterRight = (w * 0.75f).toInt()
        val bridgeL = (w * 0.76f).toInt()
        val bridgeR = (w * 0.94f).toInt()
        val bridgeT = (h * 0.655f).toInt()
        val bridgeB = (h * 0.72f).toInt()
        for (y in bridgeT until h) for (x in 0 until w) {
            val i = y * w + x
            val c = px[i]
            if (Color.alpha(c) < 250) continue
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            val inBridge = x in bridgeL until bridgeR && y in bridgeT until bridgeB
            val inLamps = y in lampTop until waterTop && !inBridge
            val inWater = y >= waterTop && x < waterRight
            if (!inBridge && !inLamps && !inWater) continue
            // Spiegelungen sind weicher und dunkler als die Lampen selbst
            val warm = if (inWater) r > 150 && r - b > 45 else r > 200 && g > 130 && r - b > 60
            if (!warm) continue
            val x0 = max(0, x - rad)
            val y0 = max(0, y - rad)
            val x1 = min(w, x + rad + 1)
            val y1 = min(h, y + rad + 1)
            val area = (x1 - x0) * (y1 - y0)
            val s = sum[y1 * (w + 1) + x1] - sum[y0 * (w + 1) + x1] - sum[y1 * (w + 1) + x0] + sum[y0 * (w + 1) + x0]
            val contrast = lum[i] - s / area
            when {
                inBridge && contrast > 35 -> bridgePx[i] = c
                inLamps && contrast > 50 -> lightPx[i] = c
                inWater && contrast > 22 -> waterPx[i] = c
            }
        }
        // Laternen FEST eingetragen (Nutzerhinweis: die Erkennung fand viele Punkte ohne Laterne und verpasste
        // die drei an der Straße unter der Frauenkirche). Alle Jahreszeit-Bilder haben denselben Ausschnitt;
        // es leuchtet nur der helle Lampenkopf des Bildes an diesen Stellen. Spiegelungen nur unter Laternen
        // am Wasser (Straße, Anleger, Brücke), nicht unter den hohen Terrassen-Laternen.
        java.util.Arrays.fill(lightPx, 0)
        java.util.Arrays.fill(bridgePx, 0)
        // je Spalte: bis zu welcher Zeile Spiegelungen erlaubt sind (0 = keine)
        val reflectTo = IntArray(w)
        // rechts der Mitte liegen unter dem schmalen Wasserstreifen am Ufer Schiff, Ufer und Weg
        val nearShore = (h * 625f / 756f).toInt()
        // nur in den Dresden-Bildern; in Bildern anderer Orte sind keine Laternen eingetragen
        for (lamp in if (fine) emptyArray<FloatArray>() else LAMPS) {
            val cx = (lamp[0] * w).toInt()
            val cy = (lamp[1] * h).toInt()
            val target = if (lamp[2] == LAMP_BRIDGE) bridgePx else lightPx
            // Brückenlampen kleiner und schwächer (Nutzerhinweis: zu groß und zu hell)
            val bridge = lamp[2] == LAMP_BRIDGE
            val r2 = if (bridge) 4 else 16
            // am Mast ohne Bildlicht nichts aus dem Bild übernehmen: dahinter liegt ein helles Zeltdach
            if (lamp[2] != LAMP_MAST) for (dy in -4..4) for (dx in -4..4) {
                if (dx * dx + dy * dy > r2) continue
                val x = cx + dx
                val y = cy + dy
                if (x !in 0 until w || y !in 0 until h) continue
                val i = y * w + x
                val c = px[i]
                // nur der helle, warme Lampenkopf – nicht die Umgebung
                if (Color.alpha(c) >= 250 && lum[i] > 140 && Color.red(c) > Color.blue(c) + 30) {
                    target[i] = if (bridge) withAlpha(c, 150) else c
                }
            }
            // warmer Lampenkern – auch für Laternen, die im Bild nicht leuchten (Mast an der Straße, erste
            // Brückenlampe); Brücke nur winzig und gedämpft
            if (bridge) {
                val i = cy * w + cx
                if (i in target.indices && target[i] == 0) target[i] = withAlpha(0xFFFFE0A0.toInt(), 150)
            } else for (dy in -2..2) for (dx in -2..2) {
                if (dx * dx + dy * dy > 4) continue
                val x = cx + dx
                val y = cy + dy
                if (x !in 0 until w || y !in 0 until h) continue
                val i = y * w + x
                if (target[i] == 0) target[i] = if (dx == 0 && dy == 0) 0xFFFFF0C8.toInt() else 0xFFFFC870.toInt()
            }
            // Spiegelungen unter allen Laternen am Wasser: links freies Wasser bis unten; rechts nur der schmale
            // Wasserstreifen am Ufer (darunter Schiff, Ufer, Weg – dort entstanden Lichtpunkte, Nutzerhinweis).
            // Auch die hohen Terrassen-Laternen (Nutzerwunsch). Brücke schmal (±1 px, sonst zu breit).
            val limit = if (lamp[0] < 0.5f) h else nearShore
            val spread = if (bridge) 1 else 3
            for (dx in -spread..spread) if (cx + dx in 0 until w) reflectTo[cx + dx] = max(reflectTo[cx + dx], limit)
        }
        for (i in waterPx.indices) if (waterPx[i] != 0 && i / w >= reflectTo[i % w]) waterPx[i] = 0
        // je Spalte nur der erste zusammenhängende Streifen (mind. 4 px): abgetrennte Stücke weiter unten
        // (z. B. in der Spiegelung der Frauenkirche) und einzelne Pünktchen am Ufer fallen weg (Nutzerhinweis)
        for (x in 0 until w) {
            if (reflectTo[x] == 0) continue
            var y = 0
            var kept = false
            while (y < h) {
                if (waterPx[y * w + x] == 0) { y++; continue }
                var end = y
                // Lücken bis 2 px gehören noch zum selben Streifen
                while (end + 1 < h && (waterPx[(end + 1) * w + x] != 0 ||
                        (end + 2 < h && waterPx[(end + 2) * w + x] != 0) ||
                        (end + 3 < h && waterPx[(end + 3) * w + x] != 0))) end++
                val keep = !kept && end - y + 1 >= 4
                if (keep) kept = true else for (yy in y..end) waterPx[yy * w + x] = 0
                y = end + 1
            }
        }
        // Fenster in Bildern anderer Orte: Scheiben hell, Sprossen (im Bild heller als das Glas) dunkler; hohe
        // Kirchenfenster oben rund
        for (f in WINDOWS[season.substringBefore('_')].orEmpty()) {
            var lo = 255
            var hi = 0
            for (y in f[1] until f[3]) for (x in f[0] until f[2]) {
                lo = min(lo, lum[y * w + x])
                hi = max(hi, lum[y * w + x])
            }
            for (y in f[1] until f[3]) for (x in f[0] until f[2]) {
                if (f[3] - f[1] > 20 && y == f[1] && (x == f[0] || x == f[2] - 1)) continue
                val k = 1f - 0.5f * (lum[y * w + x] - lo) / max(1, hi - lo)
                lightPx[y * w + x] = Color.argb(f[4], (255 * k).toInt(), (188 * k).toInt(), (96 * k).toInt())
            }
        }
        // in ein NEUES Bild mit Durchsichtigkeit schreiben: das JPEG-Bild ist „undurchsichtig“ – schreibt man
        // halbdurchsichtige Pixel hinein und schaltet erst danach auf durchsichtig, rechnet Android sie falsch um
        // (grelle, fast weiße Farben an der Kante = die weiße Linie am Horizont)
        val cut = createBitmap(w, h)
        cut.setPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        val lb = createBitmap(w, h)
        lb.setPixels(lightPx, 0, w, 0, 0, w, h)
        val wb = createBitmap(w, h)
        wb.setPixels(waterPx, 0, w, 0, 0, w, h)
        val bb = createBitmap(w, h)
        bb.setPixels(bridgePx, 0, w, 0, 0, w, h)
        saveCache(season, cut, lb, wb, bb)
        publishLandscape(season, gen, cut, lb, wb, bb)
    }

    /**
     * Oberkante der Stadt je Bildspalte (Anteil der Bildhöhe): erste Zeile von oben, die nicht mehr Himmel ist.
     * Sternschnuppen enden darüber – sie sollen nur am Himmel fliegen, nicht zwischen Türmen in die Stadt.
     */
    @Volatile private var skyline: FloatArray? = null

    private fun makeSkyline(bmp: Bitmap): FloatArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        return FloatArray(w) { x ->
            var y = 0
            while (y < h && (px[y * w + x] ushr 24) < 64) y++
            y.toFloat() / h
        }
    }

    /** Oberkante der Stadt in Bildschirm-Pixeln an der Stelle [x] (ohne Landschaft: mittlere Horizontlinie) */
    private fun skylineAt(x: Float, w: Int, h: Int): Float {
        val sl = skyline
        val lb = land
        if (sl == null || lb == null) return h * horizonFrac
        layoutLand(w, h, lb)
        val col = (x / w * sl.size).toInt().coerceIn(0, sl.size - 1)
        return landDst.top + landDst.height() * sl[col]
    }

    /** Fertige Ebenen übernehmen und den Lichtschein der Laternen erzeugen. */
    private fun publishLandscape(key: String, gen: Int, bmp: Bitmap, lb: Bitmap, wb: Bitmap, bb: Bitmap) {
        if (gen != landGen) return
        skyline = makeSkyline(bmp)
        glow = makeGlow(lb, if ('_' in key) 2f else 6f)
        bridgeLights = bb
        waterLights = wb
        lights = lb
        land = bmp
        backDirty = true
        postInvalidateOnAnimation()
        visiblePicture = key
        post { if (gen == landGen) onPicture?.invoke(key) }
    }

    /**
     * Weicher, runder Lichtschein um die Laternen: Lichter auf 1/4 verkleinern, mehrfach weichzeichnen
     * (Kastenfilter, dreimal hintereinander ≈ Gauß) und etwas verstärken.
     */
    private fun makeGlow(lb: Bitmap, strength: Float): Bitmap {
        val sw = max(1, lb.width / 4)
        val sh = max(1, lb.height / 4)
        val small = lb.scale(sw, sh)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        // Kanäle als vormultiplizierte Werte (Farbe × Deckkraft), damit durchsichtige Punkte nicht abdunkeln
        val ch = Array(4) { FloatArray(sw * sh) }
        for (i in px.indices) {
            val c = px[i]
            val a = Color.alpha(c) / 255f
            ch[0][i] = Color.red(c) * a; ch[1][i] = Color.green(c) * a; ch[2][i] = Color.blue(c) * a; ch[3][i] = a * 255f
        }
        val tmp = FloatArray(sw * sh)
        val r = 3
        repeat(3) {
            for (c in ch) {
                for (y in 0 until sh) {
                    var acc = 0f
                    for (x in -r..r) acc += c[y * sw + x.coerceIn(0, sw - 1)]
                    for (x in 0 until sw) {
                        tmp[y * sw + x] = acc / (2 * r + 1)
                        acc += c[y * sw + (x + r + 1).coerceAtMost(sw - 1)] - c[y * sw + (x - r).coerceAtLeast(0)]
                    }
                }
                for (x in 0 until sw) {
                    var acc = 0f
                    for (y in -r..r) acc += tmp[y.coerceIn(0, sh - 1) * sw + x]
                    for (y in 0 until sh) {
                        c[y * sw + x] = acc / (2 * r + 1)
                        acc += tmp[(y + r + 1).coerceAtMost(sh - 1) * sw + x] - tmp[(y - r).coerceAtLeast(0) * sw + x]
                    }
                }
            }
        }
        for (i in px.indices) {
            val a = (ch[3][i] * strength).coerceAtMost(255f)
            if (a < 1f) {
                px[i] = 0
                continue
            }
            val k = 255f / max(1f, ch[3][i])
            px[i] = Color.argb(
                a.toInt(), (ch[0][i] * k).toInt().coerceIn(0, 255), (ch[1][i] * k).toInt().coerceIn(0, 255),
                (ch[2][i] * k).toInt().coerceIn(0, 255),
            )
        }
        val out = createBitmap(sw, sh)
        out.setPixels(px, 0, sw, 0, 0, sw, sh)
        return out
    }

    /**
     * Dresden-Bild der aktuellen Jahreszeit (meteorologisch): Frühling März–Mai, Sommer Juni–Aug.,
     * Herbst Sept.–Nov., Winter Dez.–Feb. Alle vier haben denselben Ausschnitt, schwarzer Himmel.
     */
    // Funktion statt Feld: der Hintergrund-Thread aus init läuft schon, bevor spätere Felder angelegt sind.
    // In den Einstellungen fest gewählt (Store.seasonOverride) geht vor. Automatik außer im Sommer, jeweils für
    // den ganzen Tag: lag heute in der Stadt Dresden Schnee → Winterbild; nur im Hochland → Hochland-Bild
    // (Schnee auf den Feldern im Hintergrund, Stadt ohne Schnee).
    private fun season(): String {
        de.myiptv.tv.data.Store.seasonOverride(context)?.let { return it }
        val byDate = when (Calendar.getInstance().get(Calendar.MONTH)) {
            Calendar.MARCH, Calendar.APRIL, Calendar.MAY -> "spring"
            Calendar.JUNE, Calendar.JULY, Calendar.AUGUST -> "summer"
            Calendar.SEPTEMBER, Calendar.OCTOBER, Calendar.NOVEMBER -> "autumn"
            else -> "winter"
        }
        if (byDate == "summer") return byDate
        val day = today()
        return when {
            de.myiptv.tv.data.Store.citySnowDay(context) == day -> "winter"
            de.myiptv.tv.data.Store.snowDay(context) == day -> "highland"
            // Winterzeit ohne Schnee (Nutzerwunsch): Dezember/Januar noch Herbst, Februar schon Frühling
            byDate == "winter" ->
                if (Calendar.getInstance().get(Calendar.MONTH) == Calendar.FEBRUARY) "spring" else "autumn"
            else -> byDate
        }
    }

    /** heutiges Datum yyyy-MM-dd (Gerätezeit) */
    private fun today(): String {
        val c = Calendar.getInstance()
        return "%04d-%02d-%02d".format(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    /** Jahreszeit des gezeigten bzw. gerade ladenden Bildes */
    @Volatile private var shownSeason: String? = null

    /**
     * Neues Wetter: liegt Schnee, diesen Tag merken. Passt das Bild danach nicht mehr (Schnee gefallen, neuer Tag,
     * Jahreszeitenwechsel um Mitternacht), wird neu geladen.
     */
    fun checkSeason(wx: Weather) {
        if (wx.snowDepthCm > 0.0) de.myiptv.tv.data.Store.setSnowDay(context, today())
        if (wx.citySnowCm > 0.0) de.myiptv.tv.data.Store.setCitySnowDay(context, today())
        if (shownSeason != null && shownSeason != picture()) startLandscape()
    }

    /**
     * Schlüssel des gezeigten Bildes: für Dresden die Jahreszeit („autumn“), für Orte mit eigenen Bildern
     * „<Ort>_<Jahreszeit>“. Gibt es dort die Jahreszeit (noch) nicht, gilt das erste Bild des Orts.
     */
    private fun picture(): String {
        val s = season()
        val scene = place.scene ?: return s
        val own = SCENES[scene] ?: return s
        val key = "${scene}_$s"
        return if (key in own) key else own.keys.first()
    }

    private fun seasonImage(season: String): Int = SCENES[season.substringBefore('_')]?.get(season) ?: when (season) {
        "spring" -> R.drawable.dresden_spring
        "summer" -> R.drawable.dresden_summer
        "autumn" -> R.drawable.dresden_autumn
        "highland" -> R.drawable.dresden_highland
        else -> R.drawable.dresden_winter
    }

    // ---- Zwischenspeicher: das Ausschneiden dauert, das Ergebnis wird einmal je App-Version und Jahreszeit
    // gespeichert (beim Jahreszeitenwechsel wird einmal neu gerechnet) ----

    private fun cachePrefix(): String {
        val stamp = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)
        return "sky_${stamp}_${BLACK}_"
    }

    private fun cacheDir(season: String) = File(context.cacheDir, cachePrefix() + season)

    private val cacheNames = arrayOf("land.png", "lamps.png", "water.png", "bridge.png")

    private fun saveCache(season: String, vararg layers: Bitmap) {
        try {
            // alte Stände (frühere App-Versionen) wegräumen; die anderen Jahreszeiten dieser Version bleiben
            val prefix = cachePrefix()
            context.cacheDir.listFiles { f -> f.name.startsWith("sky_") && !f.name.startsWith(prefix) }?.forEach { it.deleteRecursively() }
            val dir = cacheDir(season)
            dir.mkdirs()
            layers.forEachIndexed { i, b ->
                FileOutputStream(File(dir, cacheNames[i])).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            File(dir, "horizon.txt").writeText(horizonFrac.toString())
        } catch (_: Exception) {
            // ohne Zwischenspeicher wird beim nächsten Start eben neu gerechnet
        }
    }

    private fun loadCache(season: String, gen: Int): Boolean {
        return try {
            val dir = cacheDir(season)
            val h = File(dir, "horizon.txt").takeIf { it.isFile }?.readText()?.toFloatOrNull() ?: return false
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val layers = cacheNames.map { BitmapFactory.decodeFile(File(dir, it).path, opts) ?: return false }
            horizonFrac = h
            publishLandscape(season, gen, layers[0], layers[1], layers[2], layers[3])
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun maxChannel(c: Int): Int = max(Color.red(c), max(Color.green(c), Color.blue(c)))

    /** Im Bild schwarz eingefärbt = Himmel (mit etwas Spielraum für JPEG-Rauschen). */
    private fun black(c: Int): Boolean = maxChannel(c) <= BLACK

    private companion object {
        /** 3D-Modus: so weit (Bogenmaß) ist die Mondkugel je Auge gedreht – rund 5 Bildpunkte Tiefe in der Mitte */
        private const val MOON_TURN = 0.2f

        /**
         * Eigene Bilder für Orte ([de.myiptv.tv.data.WeatherPlace.scene], Nutzerwunsch 26.12.2026): 1344×756, schwarzer
         * Himmel, Name „<ort>_<jahreszeit>“ (spring, summer, autumn, winter). Neue Jahreszeiten nur hier eintragen.
         */
        val SCENES = mapOf(
            "wehrsdorf" to mapOf(
                "wehrsdorf_autumn" to R.drawable.wehrsdorf_autumn,
                "wehrsdorf_winter" to R.drawable.wehrsdorf_winter,
                "wehrsdorf_spring" to R.drawable.wehrsdorf_spring,
                "wehrsdorf_summer" to R.drawable.wehrsdorf_summer,
            ),
        )

        /**
         * Nachts warm beleuchtete Fenster (Nutzerwunsch 26.12.2026), einzeln aus dem Bild abgelesen: x0, y0, x1, y1 (ohne
         * Endpunkt) in Bildpunkten, Deckkraft. Gilt für alle Jahreszeiten des Orts (gleicher Ausschnitt), gleich wie
         * in `ios/tools/bilder.py`.
         */
        private fun window(x0: Int, y0: Int, x1: Int, y1: Int, alpha: Int) = intArrayOf(x0, y0, x1, y1, alpha)
        val WINDOWS = mapOf(
            "wehrsdorf" to listOf(
                window(321, 525, 327, 532, 235), window(371, 525, 377, 532, 235), window(371, 549, 377, 557, 235),
                window(640, 523, 644, 530, 235), window(655, 522, 660, 529, 235), window(693, 520, 697, 526, 235),
                window(714, 518, 719, 524, 235), window(636, 550, 642, 558, 235), window(654, 548, 660, 556, 235),
                window(609, 546, 613, 556, 200), window(761, 482, 765, 490, 235), window(788, 481, 792, 488, 235),
                window(810, 510, 814, 517, 235), window(839, 510, 842, 516, 235), window(861, 509, 864, 515, 235),
                window(820, 530, 824, 537, 235), window(962, 483, 965, 488, 220), window(271, 454, 275, 461, 220),
                window(277, 469, 282, 477, 220), window(1235, 494, 1240, 499, 200), window(482, 462, 489, 483, 150), window(512, 462, 519, 473, 150), window(541, 461, 548, 482, 150),
            ),
        )

        /** hellster Kanalwert, der noch als Schwarz (Himmel) zählt */
        const val BLACK = 22

        const val DRESDEN_LAT = 51.05
        /** Höhe des Himmelspols (Polarstern) im Bild, Anteil der Höhe */
        const val POLE_Y = 0.07f
        /** Sonnenhöhe bei Auf-/Untergang (Oberrand am Horizont, mit Lichtbrechung) */
        const val SUN_HORIZON = -0.833

        /** Sonnenhöhe, ab der der Himmel als volle Nacht gilt (Ende der nautischen Dämmerung) */
        const val NIGHT_ELEV = -12.0
        const val BACK_FADE_S = 3f // Überblendung des Himmelsbilds bei jeder Neuberechnung

        // Laternen in den Dresden-Bildern (alle 1344×756, gleicher Ausschnitt): x, y als Anteil, Art.
        // Art: an der Straße/am Wasser (spiegelt sich), hoch auf der Terrasse (keine Spiegelung), Brücke (nur abends)
        const val LAMP_LOW = 0f
        const val LAMP_HIGH = 1f
        const val LAMP_BRIDGE = 2f
        /** im Bild ein unbeleuchteter Mast: nur der gezeichnete Lampenkern leuchtet */
        const val LAMP_MAST = 3f
        private fun lamp(x: Int, y: Int, kind: Float) = floatArrayOf(x / 1344f, y / 756f, kind)
        val LAMPS = arrayOf(
            // Brühlsche Terrasse
            lamp(174, 530, LAMP_HIGH), lamp(298, 530, LAMP_HIGH), lamp(361, 531, LAMP_HIGH),
            lamp(394, 530, LAMP_HIGH),
            // Straße unter der Frauenkirche (die 4. bei x 619 ist im Bild ein unbeleuchteter, höherer Mast;
            // das Licht sitzt wie bei den ersten drei rund 16 Bildpunkte über der Straße, Nutzerwunsch)
            lamp(298, 572, LAMP_LOW), lamp(373, 569, LAMP_LOW), lamp(483, 562, LAMP_LOW), lamp(619, 556, LAMP_MAST),
            // Anleger, Torbogen, Treppe und Brückenkopf
            // Torbogen-Licht klein und gedämpft wie die Brückenlampen (Nutzerwunsch)
            lamp(744, 554, LAMP_LOW), lamp(843, 550, LAMP_BRIDGE),
            // Brückenkopf: wie die Brückenlampen (Nutzerwunsch: gleich groß und hell)
            lamp(942, 540, LAMP_BRIDGE), lamp(959, 533, LAMP_BRIDGE), lamp(988, 532, LAMP_BRIDGE),
            lamp(1011, 531, LAMP_BRIDGE), lamp(1027, 530, LAMP_BRIDGE),
            // Augustusbrücke
            lamp(1065, 525, LAMP_BRIDGE), lamp(1091, 525, LAMP_BRIDGE), lamp(1116, 523, LAMP_BRIDGE),
            lamp(1144, 520, LAMP_BRIDGE), lamp(1168, 520, LAMP_BRIDGE), lamp(1194, 518, LAMP_BRIDGE),
            lamp(1229, 517, LAMP_BRIDGE),
        )

        /** Wolkenvorlagen: Anzahl und Größe */
        const val CLOUD_SHAPES = 12
        const val CLOUD_W = 512
        const val CLOUD_H = 256

        /** so viele Satelliten höchstens gleichzeitig */
        const val MAX_SATELLITES = 3

        /** so lange gelten die berechneten Sternörter (der Himmel dreht sich in der Zeit unter 0,1 Bildpunkte) */
        const val SKY_STEP_MS = 250L
    }

    /** Färbung der Landschaft: tagsüber wie im Bild, abends wärmer und dunkler, nachts dunkelblau; bei trübem Wetter blasser. */
    private fun updateLandFilter(hour: Float, grey: Float) {
        val dusk = when {
            hour in 5.5f..8f -> 1f - abs(hour - 6.75f) / 1.25f
            hour in 17f..20.5f -> 1f - abs(hour - 18.75f) / 1.75f
            else -> 0f
        }.coerceIn(0f, 1f)
        val bright = 1f - 0.7f * night - 0.12f * dusk - 0.1f * grey
        val cm = ColorMatrix()
        cm.setSaturation(1f - 0.35f * grey - 0.3f * night)
        // nachts blauer, in der Dämmerung etwas wärmer
        val r = bright * (1f + 0.08f * dusk - 0.12f * night)
        val g = bright * (1f - 0.02f * dusk - 0.05f * night)
        val b = bright * (1f - 0.08f * dusk + 0.18f * night)
        cm.postConcat(ColorMatrix(floatArrayOf(r, 0f, 0f, 0f, 0f, 0f, g, 0f, 0f, 0f, 0f, 0f, b, 0f, 0f, 0f, 0f, 0f, 1f, 0f)))
        landPaint.colorFilter = ColorMatrixColorFilter(cm)
        // Laternen gehen in der Dämmerung an und bleiben die ganze Nacht an
        lightPaint.alpha = (255 * min(1f, (night + dusk * 0.6f) * 1.4f)).toInt()
        // Brückenlampen wie die Laternen: die ganze Nacht an (keine Zeitschaltung mehr, Nutzerwunsch)
        bridgePaint.alpha = lightPaint.alpha
    }

    /** Position der Landschaft: volle Breite, unten bündig. */
    private fun layoutLand(w: Int, h: Int, bmp: Bitmap) {
        val scale = w.toFloat() / bmp.width
        val dh = bmp.height * scale
        landDst.set(0f, h - dh, w.toFloat(), h.toFloat())
    }

    // ---------------------------------------------------------------- ruhiger Himmel (1x pro Minute)

    private var back: Bitmap? = null
    private var backDirty = true
    private var backTime = 0L
    // Überblendung: neues Himmelsbild wird über BACK_FADE_S weich über das vorige gelegt (vorher sprang es 1×/Min.)
    private var backPrev: Bitmap? = null
    private var backFade = 1f
    private val fadePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    // DITHER: dunkle Himmelsverläufe sonst mit sichtbaren Farbstufen (Nutzerhinweis)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val dst = RectF()

    /** eigener Stift für das Himmelsbild – der allgemeine [paint] trägt Deckkraft/Farbe vom letzten Bild mit */
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private var backPixels: IntArray? = null
    private var ditherSeed = 0x2545F491

    /**
     * Himmelsverlauf (oben → Mitte bei 60 % → Horizont bei [end]) plus Wolkendecke selbst in Fließkomma rechnen und
     * mit feinem Rauschen (±1 Stufe, Dreiecksverteilung) auf 8 Bit runden. Ein normaler LinearGradient zeigt im dunklen
     * Nachtblau nur ~15–20 Stufen über die ganze Höhe = sichtbare waagerechte Streifen; DITHER_FLAG wirkt bei 8888 nicht.
     */
    private fun fillSkyDithered(bmp: Bitmap, end: Float, top: Int, mid: Int, hor: Int, deckColor: Int, deck: Float) {
        val bw = bmp.width
        val bh = bmp.height
        val px = backPixels?.takeIf { it.size == bw * bh } ?: IntArray(bw * bh).also { backPixels = it }
        fun ch(c: Int, s: Int) = ((c shr s) and 0xFF).toFloat()
        var seed = ditherSeed
        for (y in 0 until bh) {
            val t = ((y + 0.5f) / end).coerceIn(0f, 1f)
            val (a, b, f) = if (t <= 0.6f) Triple(top, mid, t / 0.6f) else Triple(mid, hor, (t - 0.6f) / 0.4f)
            var r = ch(a, 16) + (ch(b, 16) - ch(a, 16)) * f
            var g = ch(a, 8) + (ch(b, 8) - ch(a, 8)) * f
            var bl = ch(a, 0) + (ch(b, 0) - ch(a, 0)) * f
            if (deck > 0f && y < end) {
                // Deckkraft der Decke: 235·deck oben, 150·deck bei 55 %, 40 am Horizont
                val al = (if (t <= 0.55f) 235f * deck + (150f * deck - 235f * deck) * (t / 0.55f)
                else 150f * deck + (40f - 150f * deck) * ((t - 0.55f) / 0.45f)) / 255f
                r += (ch(deckColor, 16) - r) * al
                g += (ch(deckColor, 8) - g) * al
                bl += (ch(deckColor, 0) - bl) * al
            }
            val row = y * bw
            for (x in 0 until bw) {
                // xorshift: zwei Zufallszahlen, je Farbe zwei Bytes → Dreiecksrauschen −1…+1
                seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
                val n1 = seed
                seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
                val n2 = seed
                val nr = ((n1 and 0xFF) + ((n1 ushr 8) and 0xFF) - 255) / 255f
                val ng = (((n1 ushr 16) and 0xFF) + ((n1 ushr 24) and 0xFF) - 255) / 255f
                val nb = ((n2 and 0xFF) + ((n2 ushr 8) and 0xFF) - 255) / 255f
                val ri = (r + nr + 0.5f).toInt().coerceIn(0, 255)
                val gi = (g + ng + 0.5f).toInt().coerceIn(0, 255)
                val bi = (bl + nb + 0.5f).toInt().coerceIn(0, 255)
                px[row + x] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }
        ditherSeed = seed
        bmp.setPixels(px, 0, bw, 0, 0, bw, bh)
    }

    private fun rebuildBack(w: Int, h: Int) {
        // halbe Auflösung genügt für weiche Verläufe und spart Rechenzeit
        val bw = max(1, w / 2)
        val bh = max(1, h / 2)
        // in das freie zweite Bild rechnen; das gezeigte bleibt als Ausgangsbild der Überblendung erhalten
        val shown = back?.takeIf { it.width == bw && it.height == bh }
        val bmp = backPrev?.takeIf { it.width == bw && it.height == bh && it !== shown } ?: createBitmap(bw, bh)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)
        val hour = hourNow()
        val wx = weather
        night = nightness(hour)
        // Bewölkung (Wolkendecke, Himmelsgrau, Sternhelligkeit) gleitet zum neuen Wert statt zu springen:
        // höchstens 5 Prozentpunkte je Neuberechnung (mind. jede Minute) – nur beim ersten Bild sofort
        val coverTarget = (wx?.cloudCover ?: 25) / 100f
        cover = if (!coverSet) coverTarget else cover + (coverTarget - cover).coerceIn(-0.05f, 0.05f)
        if (wx != null) coverSet = true

        // Horizont: wo der Himmel des Bildes endet
        land?.let { layoutLand(w, h, it) }
        val horizonY = if (land != null) landDst.top + landDst.height() * horizonFrac else h * 0.52f

        // Himmelsfarben: Stützpunkte weich gemischt, bei trübem Wetter grauer, bei Gewitter dunkler
        val i = keys.indexOfLast { it.hour <= hour }.coerceIn(0, keys.size - 2)
        val a = keys[i]
        val b = keys[i + 1]
        val t = ((hour - a.hour) / (b.hour - a.hour)).coerceIn(0f, 1f)
        val s = t * t * (3 - 2 * t)
        val grey = (cover - 0.35f).coerceAtLeast(0f) * 0.85f +
            (if (wx?.isRain == true || wx?.isSnow == true) 0.18f else 0f) + (if (wx?.isFog == true) 0.35f else 0f)
        val dark = if (wx?.isStorm == true) 0.35f else 0f
        fun tone(clear: Int, dayGrey: Int, nightGrey: Int) =
            mix(mix(clear, mix(dayGrey, nightGrey, night), grey), Color.BLACK, dark)
        val top = tone(mix(a.top, b.top, s), 0xFF5B6675.toInt(), 0xFF12151C.toInt())
        val mid = tone(mix(a.mid, b.mid, s), 0xFF7C8695.toInt(), 0xFF1B1F28.toInt())
        horizonColor = tone(mix(a.horizon, b.horizon, s), 0xFFA9B1BB.toInt(), 0xFF262A34.toInt())

        // starke Bewölkung: geschlossene, nach unten auslaufende Wolkendecke – wird gleich mit in den Verlauf gerechnet
        val deck = ((cover - 0.6f) / 0.4f).coerceIn(0f, 1f)
        val deckColor = mix(mix(0xFFB9C0C9.toInt(), 0xFF8C949F.toInt(), if (wx?.isRain == true) 1f else 0.3f), 0xFF1A1D25.toInt(), night)
        fillSkyDithered(bmp, horizonY / 2f, top, mid, horizonColor, deckColor, deck)

        // Sonne am echten Ort: Blick auf die Altstadt geht nach Süden – Osten links, Westen rechts; Höhe über
        // dem Horizont wie am Himmel (Wintermittag tief, Sommermittag hoch). Mond nachts auf einem Bogen.
        val sun = if (fixedHour == null) solar(System.currentTimeMillis()) else {
            val fp = ((hour - 6f) / 14f).toDouble()
            doubleArrayOf(60.0 * sin(PI * fp), 90.0 + 180.0 * fp, -90.0)
        }
        val sunUp = sun[0] > -1.5
        moonR = 0f // tagsüber kein Mond
        sunR = 0f // nachts keine Sonne
        // zieht die Sonne dort über den Norden (Südhalbkugel, zeitweise die Tropen), geht der Blick nach Norden:
        // Osten rechts, Westen links
        val north = fixedHour == null && sun[2] > place.lat
        val side = if (north) 0.5 + (if (sun[1] > 180) sun[1] - 360 else sun[1]) / 180.0 else (sun[1] - 90.0) / 180.0
        val p = if (sunUp) side.toFloat().coerceIn(0.02f, 0.98f) else moonPath()
        moonHorizonY = horizonY
        val arc = if (sunUp) (sun[0] / 30.0).toFloat().coerceIn(0f, 1f) else sin(PI * p).toFloat()
        val sx = w * (0.08f + 0.84f * p) / 2f
        val sy = if (sunUp) {
            (horizonY - (horizonY - h * 0.1f) * (sun[0] / 60.0).toFloat().coerceAtMost(1f)) / 2f
        } else {
            (horizonY + h * 0.06f - (horizonY - h * 0.1f) * arc) / 2f
        }
        val r = bh * 0.055f
        // Lichthof liegt jetzt über der Wolkendecke (die steckt schon im Verlauf) – daher bei Decke entsprechend matter
        val hidden = (if (wx?.isRain == true || wx?.isSnow == true || wx?.isFog == true) 0.3f else 1f) * (1f - cover * 0.75f) *
            (1f - 0.75f * deck)
        if (sunUp) {
            // orange/rot nur ganz tief (unter ~8°) – darüber ist die Sonne weiß, auch am Wintermittag
            val core = mix(0xFFFF6A28.toInt(), 0xFFFFF4DC.toInt(), (sun[0] / 8.0).toFloat().coerceIn(0f, 1f))
            // Streulicht: der Himmel um die Sonne ist heller (bei tiefer Sonne breiter und wärmer)
            val glowR = r * (5f + 5f * (1f - arc))
            paint.shader = glowShader(sx, sy, glowR, core, 110f * hidden, 4.2f)
            c.drawCircle(sx, sy, glowR, paint)
            // die Scheibe selbst zeichnet [drawSun] scharf in voller Auflösung
            prepareSun(sx * 2f, sy * 2f, h, sun[0].toFloat(), hidden)
        } else {
            val moon = 0xFFF4ECCF.toInt()
            val mr = r * 0.42f // deutlich kleiner als die Sonne (die wirkt durch ihren Schein größer)
            // Lichthof: je voller der Mond und je klarer die Nacht, desto heller – bei Wolken nur ein matter Schein
            val phase = moonPhase()
            val lit = (1f - cos(2.0 * PI * phase).toFloat()) / 2f
            val clear = (1f - cover).coerceIn(0f, 1f)
            val glow = hidden * (0.25f + 0.75f * lit) * (0.6f + 1.1f * clear)
            val haloR = mr * (6f + 6f * clear * lit)
            paint.shader = glowShader(sx, sy, haloR, moon, (110f * glow).coerceAtMost(200f), 4f)
            c.drawCircle(sx, sy, haloR, paint)
            moonBright = 0.85f + 0.15f * clear
            // die Mondscheibe selbst wird mit voller Auflösung in onDraw gezeichnet (siehe [drawMoon])
            moonX = sx * 2f
            moonY = sy * 2f
            moonR = mr * 2f
            moonAlpha = hidden
            moonLightNow = moonLight(System.currentTimeMillis())
        }
        paint.shader = null

        // die scharfe Sonnenscheibe liegt über dem Himmelsbild – hinter der Decke entsprechend matter
        sunAlpha *= 1f - 0.9f * deck

        // Wolkenfarbe: tagsüber weiß mit grauem Bauch, bei Regen grau, abends rosa, nachts dunkel
        val base = if (wx?.isRain == true || wx?.isStorm == true) 0xFF9AA2AD.toInt() else Color.WHITE
        val warm = if (hour in 6f..8f || hour in 17.5f..20f) 0.35f else 0f
        val cloudTint = mix(mix(base, 0xFFFFB38A.toInt(), warm), mix(horizonColor, Color.BLACK, 0.2f), night * 0.85f)
        cloudFilter = PorterDuffColorFilter(cloudTint, PorterDuff.Mode.MULTIPLY)

        updateLandFilter(hour, grey)
        backPrev = shown
        backFade = if (shown != null) 0f else 1f
        back = bmp
        backDirty = false
        backTime = SystemClock.uptimeMillis()

        // Helligkeit hinter der Uhr (oben rechts) melden, damit sie ihren Schein anpassen kann
        val behindClock = mix(mix(top, mid, 0.25f), mix(0xFFC7CDD5.toInt(), 0xFF1A1D25.toInt(), night), max(deck, cover * 0.6f * (1f - night)))
        val light = luminance(behindClock) > 0.5f
        if (light != lastLight) {
            lastLight = light
            post { onBrightness?.invoke(light) }
        }
    }

    /** true = heller Himmel hinter der Uhr, false = dunkler Himmel. */
    var onBrightness: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            lastLight?.let { value?.invoke(it) }
        }
    private var lastLight: Boolean? = null

    private fun luminance(c: Int): Float =
        (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f

    // ---------------------------------------------------------------- Sonne

    private var sunX = 0f
    private var sunY = 0f

    /** Radius der Scheibe in vollen Pixeln, 0 = keine Sonne */
    private var sunR = 0f
    private var sunAlpha = 1f

    /** tief am Horizont durch die Lichtbrechung leicht abgeplattet */
    private var sunFlat = 1f
    private var sunBloomR = 0f
    private var sunBloom: Shader? = null
    private var sunDisc: Shader? = null
    private val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)

    /**
     * Sonne wie ein Foto: kleine Scheibe (so groß wie der Mond), hoch am Himmel überstrahlt weiß mit engem, hellem
     * Hof; tief am Horizont orange bis rot, mit dunklerem Rand (Randverdunkelung), kaum Blendung und abgeplattet.
     * [elev] = Sonnenhöhe in Grad.
     */
    private fun prepareSun(x: Float, y: Float, h: Int, elev: Float, hidden: Float) {
        // Farbe/Blendung nach echter Höhe: unter ~8° wird sie gelb, orange, am Horizont rot
        val arc = (elev / 8f).coerceIn(0f, 1f)
        sunX = x
        sunY = y
        sunR = h * 0.019f
        sunAlpha = hidden
        sunFlat = 1f - 0.14f * (1f - (elev / 4f).coerceIn(0f, 1f))
        val center = mix(0xFFFFC27A.toInt(), Color.WHITE, arc)
        val limb = mix(0xFFEE5A1E.toInt(), 0xFFFFEFC8.toInt(), arc)
        sunDisc = RadialGradient(
            0f, 0f, sunR * 1.06f,
            intArrayOf(center, center, limb, withAlpha(limb, 0)),
            floatArrayOf(0f, 0.55f, 0.92f, 1f), Shader.TileMode.CLAMP,
        )
        // Blendung: hoch kräftig und hell, tief am Horizont schwach (man kann hineinsehen)
        val glare = 0.3f + 0.7f * arc
        val halo = mix(0xFFFF8A3C.toInt(), 0xFFFFF8E8.toInt(), arc)
        sunBloomR = sunR * (2.2f + 2.3f * arc)
        sunBloom = glowShader(0f, 0f, sunBloomR, halo, 230f * glare, 3f)
    }

    private fun drawSun(canvas: Canvas) {
        if (sunR <= 0f || sunAlpha <= 0.02f) return
        canvas.save()
        canvas.translate(sunX, sunY)
        sunPaint.alpha = (255 * sunAlpha).toInt().coerceIn(0, 255)
        sunPaint.shader = sunBloom
        canvas.drawCircle(0f, 0f, sunBloomR, sunPaint)
        canvas.scale(1f, sunFlat)
        sunPaint.shader = sunDisc
        canvas.drawCircle(0f, 0f, sunR * 1.06f, sunPaint)
        canvas.restore()
    }

    // ---------------------------------------------------------------- Mond in der aktuellen Phase

    private var moonX = 0f
    private var moonY = 0f
    private var moonR = 0f
    private var moonAlpha = 1f
    /** Richtung zur Sonne am Mond (rechts, oben, zum Betrachter) und Drehung der Scheibe, siehe [moonLight] */
    private var moonLightNow = floatArrayOf(1f, 0f, 0f, 0f)

    /** in klaren Nächten strahlt der Mond voll, hinter Dunst etwas matter */
    private var moonBright = 1f
    private var moonTex: IntArray? = null
    private var moonTexSize = 0
    private var fogShader: Shader? = null
    private var fogHeight = 0
    private val moonPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /**
     * Mondoberfläche: echte Aufnahme des Vollmonds (NASA/GSFC/Arizona State University, Lunar Reconnaissance Orbiter,
     * gemeinfrei; `drawable-nodpi/moon.jpg`, Scheibe füllt das Bild, Norden oben) in der Größe [s] – schrittweise
     * halbiert, sonst flimmert sie auf der kleinen Scheibe (Nutzerwunsch 22.12.2026, vorher gezeichnet).
     */
    private fun moonTexture(s: Int): IntArray? {
        moonTex?.let { if (moonTexSize == s) return it }
        val opts = BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeResource(resources, R.drawable.moon, opts) ?: return null
        while (bmp.width >= 2 * s) bmp = bmp.scale(bmp.width / 2, bmp.height / 2)
        if (bmp.width != s) bmp = bmp.scale(s, s)
        val px = IntArray(s * s)
        bmp.getPixels(px, 0, s, 0, 0, s, s)
        moonTex = px
        moonTexSize = s
        return px
    }

    /** fertige Mondscheiben: [0] flach, im 3D-Modus [0]/[1] für linkes/rechtes Auge; dazu Licht und Drehung */
    private val moonLit = arrayOfNulls<Bitmap>(2)
    private val moonLitDir = arrayOfNulls<FloatArray>(2)

    /**
     * Richtung zur Sonne, wie man sie vom eingestellten Ort aus am Mond sieht: x = rechts, y = oben (zum Zenit),
     * z = zum Betrachter. Aus dem echten Stand von Sonne ([solar]) und Mond ([lunar]) – so stimmen
     * Fülle UND Neigung der Lichtseite (zunehmender Abendmond im Winter z. B. von rechts unten).
     * Viertens: um so viel (Bogenmaß, nach rechts) ist Norden am Mond gegen „oben“ gedreht – beim Aufgang liegt er
     * nach links, beim Untergang nach rechts, die dunklen Flecken drehen sich also mit.
     */
    private fun moonLight(ms: Long): FloatArray {
        fun vec(altDeg: Double, azDeg: Double): DoubleArray {
            val alt = Math.toRadians(altDeg)
            val az = Math.toRadians(azDeg)
            return doubleArrayOf(cos(alt) * sin(az), cos(alt) * cos(az), sin(alt)) // Ost, Nord, oben
        }
        val sa = solar(ms)
        val ma = lunar(ms)
        val s = vec(sa[0], sa[1])
        val m = vec(ma[0], ma[1])
        // „oben“ am Mond: Richtung zum Zenit senkrecht zur Blickrichtung
        var u = doubleArrayOf(-m[2] * m[0], -m[2] * m[1], 1 - m[2] * m[2])
        val ul = kotlin.math.sqrt(u[0] * u[0] + u[1] * u[1] + u[2] * u[2])
        u = if (ul < 1e-6) doubleArrayOf(0.0, 1.0, 0.0) else doubleArrayOf(u[0] / ul, u[1] / ul, u[2] / ul)
        // „rechts“ = Blickrichtung × oben
        val r = doubleArrayOf(m[1] * u[2] - m[2] * u[1], m[2] * u[0] - m[0] * u[2], m[0] * u[1] - m[1] * u[0])
        fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
        val phi = lat
        val pole = doubleArrayOf(0.0, cos(phi), sin(phi))
        val turn = atan2(dot(pole, r), dot(pole, u))
        return floatArrayOf(dot(s, r).toFloat(), dot(s, u).toFloat(), (-dot(s, m)).toFloat(), turn.toFloat())
    }

    /**
     * Mondhöhe und Himmelsrichtung (Grad, Richtung von Norden über Osten) am Ort – vereinfachte
     * Mondbahn (Hauptstörungen), auf etwa ½ Grad genau; reicht für die Neigung der Lichtseite.
     */
    private fun lunar(ms: Long): DoubleArray {
        val d = ms / 86_400_000.0 + 2440587.5 - 2451545.0
        fun rad(x: Double) = Math.toRadians(((x % 360) + 360) % 360)
        val l0 = 218.316 + 13.176396 * d
        val mm = rad(134.963 + 13.064993 * d)
        val ms0 = rad(357.529 + 0.98560028 * d)
        val f = rad(93.272 + 13.229350 * d)
        val dd = rad(297.850 + 12.190749 * d)
        val lon = Math.toRadians(
            l0 + 6.289 * sin(mm) + 1.274 * sin(2 * dd - mm) + 0.658 * sin(2 * dd) +
                0.214 * sin(2 * mm) - 0.186 * sin(ms0) - 0.114 * sin(2 * f),
        )
        val lat = Math.toRadians(5.128 * sin(f))
        val e = Math.toRadians(23.439 - 0.00000036 * d)
        val ra = atan2(sin(lon) * cos(e) - tan(lat) * sin(e), cos(lon))
        val dec = asin(sin(lat) * cos(e) + cos(lat) * sin(e) * sin(lon))
        val gmst = ((18.697374558 + 24.06570982441908 * d) % 24 + 24) % 24
        val ha = Math.toRadians(gmst * 15 + place.lon) - ra
        val phi = Math.toRadians(place.lat)
        val elev = asin(sin(phi) * sin(dec) + cos(phi) * cos(dec) * cos(ha))
        val az = atan2(-sin(ha), tan(dec) * cos(phi) - sin(phi) * cos(ha))
        return doubleArrayOf(Math.toDegrees(elev), (Math.toDegrees(az) + 360) % 360)
    }

    /**
     * Mond wie eine echte Kugel beleuchtet: jeder Punkt der Scheibe bekommt Licht je nach Winkel zur Sonne
     * ([light] aus [moonLight]). Die Schattengrenze ist dadurch weich, die Seite zur Sonne hin am hellsten;
     * die Nachtseite bleibt durchsichtig (der Himmel scheint durch).
     *
     * [eye] −1/1 (3D-Modus, Nutzerwunsch 22.12.2026): Jedes Auge sieht die Kugel um [MOON_TURN] nach seiner Seite
     * gedreht – Flecken und Schattengrenze verschieben sich in der Mitte am meisten, am Rand gar nicht, dadurch wölbt
     * sich der Mond zum Betrachter. Dazu ein etwas dunklerer Rand.
     */
    private fun litMoon(light: FloatArray, s: Int, eye: Int): Bitmap? {
        val slot = if (eye > 0) 1 else 0
        val cached = moonLit[slot]
        val prev = moonLitDir[slot]
        if (cached != null && cached.width == s && prev != null &&
            abs(prev[0] - light[0]) + abs(prev[1] - light[1]) + abs(prev[2] - light[2]) + abs(prev[3] - light[3]) +
            abs(prev[4] - eye) < 0.004f
        ) return cached
        val src = moonTexture(s) ?: return null
        val sinT = sin(light[3])
        val cosT = cos(light[3])
        val lx = light[0]
        val ly = light[1]
        val lz = light[2]
        val out = IntArray(s * s)
        val half = s / 2f
        val sinE = sin(eye * MOON_TURN)
        val cosE = cos(eye * MOON_TURN)
        for (y in 0 until s) for (x in 0 until s) {
            val sx = (x + 0.5f - half) / half
            val ny = (y + 0.5f - half) / half
            val rr = sx * sx + ny * ny
            if (rr >= 1f) continue
            val sz = kotlin.math.sqrt(1f - rr)
            // Punkt auf der Kugel, den dieses Auge hier sieht (ohne 3D unverändert)
            val nx = sx * cosE + sz * sinE
            val nz = sz * cosE - sx * sinE
            // Bild-y wächst nach unten, ly zeigt nach oben
            val d = nx * lx - ny * ly + nz * lz
            // weicher Übergang an der Schattengrenze
            val t = ((d + 0.06f) / 0.22f).coerceIn(0f, 1f)
            val light = t * t * (3 - 2 * t)
            if (light <= 0.004f) continue
            // etwas heller zur Sonne hin, Rand der Scheibe weich ausblenden
            val shade = (0.82f + 0.18f * d.coerceIn(0f, 1f)) * (if (eye == 0) 1f else 0.72f + 0.28f * sz)
            val edge = ((1f - kotlin.math.sqrt(rr)) * half / 1.2f).coerceIn(0f, 1f)
            // Stelle in der Aufnahme (Norden oben), zwischen vier Bildpunkten gemittelt
            val tx = ((nx * cosT + ny * sinT) * half + half - 0.5f).coerceIn(0f, s - 1.001f)
            val ty = ((ny * cosT - nx * sinT) * half + half - 0.5f).coerceIn(0f, s - 1.001f)
            val i = ty.toInt() * s + tx.toInt()
            val fx = tx - tx.toInt()
            val fy = ty - ty.toInt()
            val w1 = fx * (1 - fy)
            val w2 = (1 - fx) * fy
            val w3 = fx * fy
            val w0 = 1f - w1 - w2 - w3
            val a = src[i]
            val b = src[i + 1]
            val c = src[i + s]
            val e = src[i + s + 1]
            val red = Color.red(a) * w0 + Color.red(b) * w1 + Color.red(c) * w2 + Color.red(e) * w3
            val green = Color.green(a) * w0 + Color.green(b) * w1 + Color.green(c) * w2 + Color.green(e) * w3
            val blue = Color.blue(a) * w0 + Color.blue(b) * w1 + Color.blue(c) * w2 + Color.blue(e) * w3
            out[y * s + x] = Color.argb(
                (255 * light * edge).toInt(), (red * shade).toInt().coerceIn(0, 255),
                (green * shade).toInt().coerceIn(0, 255), (blue * shade).toInt().coerceIn(0, 255),
            )
        }
        val bmp = cached?.takeIf { it.width == s } ?: createBitmap(s, s)
        bmp.setPixels(out, 0, s, 0, 0, s, s)
        moonLit[slot] = bmp
        moonLitDir[slot] = light.copyOf(5).also { it[4] = eye.toFloat() }
        return bmp
    }

    /** Mondscheibe mit Oberfläche: nur der beleuchtete Teil in der aktuellen Phase. */
    private fun drawMoon(canvas: Canvas, eye: Int) {
        if (moonR <= 0f || moonAlpha <= 0.02f) return
        // nur der beleuchtete Teil mit weicher Schattengrenze – die dunkle Seite bleibt unsichtbar
        // doppelt so groß wie auf dem Bildschirm gerechnet: beim Verkleinern werden je vier Punkte gemittelt
        val tex = litMoon(moonLightNow, (moonR * 4f).toInt().coerceIn(48, 512), eye) ?: return
        dst.set(moonX - moonR, moonY - moonR, moonX + moonR, moonY + moonR)
        moonPaint.alpha = (255 * moonAlpha * moonBright).toInt()
        canvas.drawBitmap(tex, null, dst, moonPaint)
    }

    /** Mondalter als Anteil des Mondmonats: 0 = Neumond, 0.5 = Vollmond. */
    private fun moonPhase(): Float {
        val synodic = 29.530588853 * 86_400_000.0
        val knownNewMoon = 947_182_440_000.0 // 6. Januar 2000, 18:14 UTC
        val age = ((System.currentTimeMillis() - knownNewMoon) % synodic + synodic) % synodic
        return (age / synodic).toFloat()
    }

    // ---------------------------------------------------------------- bewegte Teile

    /**
     * Wolke: [depth] 0 = weit hinten (kleiner, blasser, langsamer), 1 = vorn. [flip]/[stretch] = gespiegelt bzw.
     * höher/flacher – so sieht dieselbe Vorlage jedes Mal anders aus.
     */
    private class Cloud(
        var x: Float, val y: Float, val scale: Float, val speed: Float, var tex: Int, val depth: Float,
        var flip: Boolean = false, var stretch: Float = 1f,
    )
    private val cloudMatrix = Matrix()
    private var deckShader: Shader? = null
    private var deckHorizon = -1f
    /** Regentropfen */
    private class Drop(var x: Float, var y: Float, val len: Float, val speed: Float)

    /**
     * Schneeflocke: [depth] 0 = weit hinten (winzig, langsam, blass), 1 = ganz vorn (groß, schneller, unscharf).
     * Pendelt mit eigenem Takt und taumelt (dreht sich), damit die unregelmäßige Form lebendig wirkt.
     */
    private class Flake(
        var x: Float, var y: Float, val size: Float, val speed: Float, val depth: Float, val tex: Int,
        var rot: Float, val spin: Float, val sway: Float, val swayFreq: Float, val phase: Float, val alpha: Int,
    )

    private val flakes = ArrayList<Flake>()
    private val flakeTex = ArrayList<Bitmap>()
    private val flakeMatrix = Matrix()
    private var flakeTint = 0
    private val flakePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /**
     * Flockentextur: echte Schneeflocken sind aus der Ferne lockere, unregelmäßige Büschel aus vielen
     * verhakten Kristallen – also mehrere kleine, weich auslaufende Tupfen um einen dichteren Kern.
     */
    private fun makeFlakeTexture(seed: Int): Bitmap {
        val s = 64
        val bmp = createBitmap(s, s)
        val c = Canvas(bmp)
        val r = Random(seed)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val mid = s / 2f
        // dichter Kern
        p.shader = RadialGradient(mid, mid, s * 0.24f, intArrayOf(withAlpha(Color.WHITE, 255), withAlpha(Color.WHITE, 170), withAlpha(Color.WHITE, 0)), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(mid, mid, s * 0.24f, p)
        // lockere Tupfen drumherum – ungleichmäßig, mal einseitig ausgefranst
        val lobes = 5 + r.nextInt(6)
        val bias = r.nextFloat() * 6.28f
        repeat(lobes) {
            val a = r.nextFloat() * 6.28f
            val pull = 0.6f + 0.4f * cos(a - bias) // eine Seite ausladender
            val dist = s * (0.08f + r.nextFloat() * 0.2f) * pull
            val pr = s * (0.07f + r.nextFloat() * 0.11f)
            val px = (mid + cos(a) * dist).coerceIn(pr, s - pr)
            val py = (mid + sin(a) * dist).coerceIn(pr, s - pr)
            val core = 150 + r.nextInt(90)
            p.shader = RadialGradient(px, py, pr, intArrayOf(withAlpha(Color.WHITE, core), withAlpha(Color.WHITE, core / 2), withAlpha(Color.WHITE, 0)), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            c.drawCircle(px, py, pr, p)
        }
        // ein paar feine Kristallspitzen, die im Licht glitzern
        p.shader = null
        p.color = Color.WHITE
        p.strokeWidth = 1.2f
        repeat(2 + r.nextInt(3)) {
            val a = r.nextFloat() * 6.28f
            val len = s * (0.18f + r.nextFloat() * 0.14f)
            p.alpha = 70 + r.nextInt(60)
            c.drawLine(mid, mid, mid + cos(a) * len, mid + sin(a) * len, p)
        }
        return bmp
    }

    private val cloudTex = ArrayList<Bitmap>()
    private val clouds = ArrayList<Cloud>()
    private val drops = ArrayList<Drop>()
    /**
     * Hintergrundsterne: zufällig, aber fest an der Himmelskugel (bis −40° Deklination),
     * drehen sich daher mit den echten Sternbildern um den Polarstern. Felder: Polabstand (rad), sin/cos RA,
     * sin/cos Dek., Größe, Phase, Funkeltempo, Farbnummer (in [starTints]), Bildstelle x/y. Wie am echten Himmel viele
     * schwache und nur wenige helle; leicht bläulich, weiß oder gelblich.
     */
    private val starTints = intArrayOf(0xFFCFE0FF.toInt(), Color.WHITE, Color.WHITE, 0xFFFFF2D6.toInt(), 0xFFFFE2C4.toInt())
    private val stars = Random(7).let { r ->
        // zu großen Polabständen hin dichter gesät: dort (links/rechts im Bild) zieht die Projektion den Himmel
        // auseinander – so ist das Bild überall etwa gleich dicht (Nutzer: links/rechts zu wenig Sterne)
        List(1500) {
            val m = r.nextFloat()
            val size = 0.35f + m * m * m * 1.6f // meist winzig, selten hell (die hellen liefert der Katalog)
            var dec: Double
            do {
                dec = asin(1 - r.nextDouble() * (1 + sin(Math.toRadians(40.0))))
                val pd = min(100.0, 90 - Math.toDegrees(dec)) / 90
            } while (r.nextDouble() > (1 + 2.2 * pd * pd) / 3.8)
            val sd = sin(dec).toFloat()
            val ra = r.nextDouble() * 2 * PI
            floatArrayOf(
                (PI / 2 - dec).toFloat(), sin(ra).toFloat(), cos(ra).toFloat(), sd, cos(dec).toFloat(),
                size, r.nextFloat() * 6.28f, 1.2f + r.nextFloat() * 3.2f, r.nextInt(5).toFloat(),
                0f, 0f, // Bildstelle, siehe SKY_STEP_MS
            )
        }
    }

    /** Hintergrundsterne des Südhimmels – über Dresden nie zu sehen, nur an Orten nahe dem Äquator und südlich davon */
    private val southStars = Random(11).let { r ->
        val from = sin(Math.toRadians(40.0))
        List(480) {
            val m = r.nextFloat()
            val dec = -asin(from + r.nextDouble() * (1 - from))
            val ra = r.nextDouble() * 2 * PI
            floatArrayOf(
                (PI / 2 - dec).toFloat(), sin(ra).toFloat(), cos(ra).toFloat(), sin(dec).toFloat(), cos(dec).toFloat(),
                0.35f + m * m * m * 1.6f, r.nextFloat() * 6.28f, 1.2f + r.nextFloat() * 3.2f, r.nextInt(5).toFloat(), 0f, 0f,
            )
        }
    }

    private val allStars = stars + southStars

    // Projektion des Nachthimmels (je Bild einmal gesetzt): Blick nach Norden, Polarstern oben mittig, Sterne kreisen
    // nach echter Sternzeit des Orts gegen den Uhrzeigersinn um den Pol. Stereografisch um den Nordpunkt des
    // Horizonts (wie in Planetariumsprogrammen, seit 22.12.2026): Der Horizont ist eine gerade Linie von Westen (linker
    // Rand) bis Osten (rechter Rand), Sternbilder behalten ihre Form, zu den Seiten hin werden sie größer. Vorher war
    // der Abstand vom Pol linear – dann lag links und rechts unten alles unter dem Horizont, die Ecken blieben leer.
    private var skySinL = 0f
    private var skyCosL = 1f
    private var poleX = 0f
    private var poleY = 0f
    private var skyScale = 1f // doppelter Radius der Himmelskugel in Bildpunkten
    private var skyHorizon = 0f
    private var projX = 0f
    private var projY = 0f
    private var sinLat = 0f
    private var cosLat = 1f

    private var projTime = 0L
    private var projW = 0
    private var projH = 0

    /** Ergebnis true = Sternörter neu rechnen, sonst gelten die gemerkten noch (spart je Bild über 2000 Umrechnungen) */
    private fun setupSkyProjection(w: Int, h: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val horizon = if (moonHorizonY > 0f) moonHorizonY else h * 0.5f
        if (w == projW && h == projH && horizon == skyHorizon && now - projTime < SKY_STEP_MS) return false
        projTime = now
        projW = w
        projH = h
        val d = System.currentTimeMillis() / 86_400_000.0 + 2440587.5 - 2451545.0
        val lst = Math.toRadians(((280.46061837 + 360.98564736629 * d + place.lon) % 360 + 360) % 360)
        skySinL = sin(lst).toFloat()
        skyCosL = cos(lst).toFloat()
        poleX = w / 2f
        poleY = h * POLE_Y
        // genau unter dem Pol liegt der Nordhorizont, der Pol steht um die geografische Breite darüber: ab der Breite
        // von Dresden immer oben im Bild, an südlicheren Orten im selben Maßstab entsprechend tiefer (am Äquator
        // am Horizont, südlich davon darunter)
        sinLat = sin(lat).toFloat()
        cosLat = cos(lat).toFloat()
        skyHorizon = horizon
        skyScale = (skyHorizon - poleY) / tan(max(lat, Math.toRadians(DRESDEN_LAT)) / 2).toFloat()
        return true
    }

    /** Stern an die Bildstelle ([projX], [projY]) rechnen; Ergebnis = Sichtbarkeit 0…1 (unter dem
     * Horizont 0, weit hinter dem Betrachter −1 = keine brauchbare Bildstelle) */
    private fun projectStar(sinRa: Float, cosRa: Float, sinDec: Float, cosDec: Float): Float {
        // Stundenwinkel H = Sternzeit − RA (über Additionstheoreme, ohne Winkelfunktionen je Stern)
        val sinH = skySinL * cosRa - skyCosL * sinRa
        val cosH = skyCosL * cosRa + skySinL * sinRa
        // Richtung am Himmel: Osten, Norden, oben
        val sinAlt = sinLat * sinDec + cosLat * cosDec * cosH
        val east = -cosDec * sinH
        val denom = 1f + cosLat * sinDec - sinLat * cosDec * cosH
        if (denom < 0.25f) { projX = -1e4f; projY = 1e4f; return -1f }
        projX = poleX + skyScale * east / denom
        projY = skyHorizon - skyScale * sinAlt / denom
        return (sinAlt / 0.05f).coerceIn(0f, 1f)
    }
    private var shooting: FloatArray? = null // x, y, vx, vy, Lebenszeit
    private var lastFrame = 0L
    private var rainLevel = 1
    private val rnd = Random(3)

    /**
     * Wolke – einmal vorberechnet. Weiche, flache Schichtwolken statt Haufen (Nutzerwunsch: weicher, nicht so
     * „haufig“, unten nicht gerade). Drei Arten je nach [seed]: 0 = lockere, flache Wolke, 1 = langgezogenes
     * Band, 2 = kleiner Fetzen. Aufbau: eine wellige Mittellinie, Dicke über die Breite wechselnd; Ober- UND
     * Unterkante unregelmäßig (oben etwas mehr Volumen), weiche Ballen, oben hell, unten leicht grau. Zum Schluss
     * weichgezeichnet (verkleinert und wieder vergrößert).
     */
    private fun makeCloudTexture(seed: Int): Bitmap {
        val w = CLOUD_W
        val h = CLOUD_H
        val bmp = createBitmap(w, h)
        val c = Canvas(bmp)
        val r = Random(seed * 7919 + 13)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val type = seed % 3
        val halfW = w * when (type) { 0 -> 0.38f; 1 -> 0.45f; else -> 0.26f }
        val cx = w / 2f + (r.nextFloat() - 0.5f) * w * 0.06f
        // Dicke über die Breite: einige weiche Anschwellungen, zu den Seiten auslaufend
        val bumps = 3 + r.nextInt(4)
        val bx = FloatArray(bumps) { cx + (r.nextFloat() * 2f - 1f) * halfW * 0.8f }
        val bt = FloatArray(bumps) {
            h * when (type) {
                0 -> 0.12f + r.nextFloat() * 0.14f
                1 -> 0.07f + r.nextFloat() * 0.07f
                else -> 0.08f + r.nextFloat() * 0.09f
            }
        }
        val bw = FloatArray(bumps) { w * (0.07f + r.nextFloat() * 0.12f) }
        // langsame Wellen für Mittellinie und Unterkante, damit nichts gerade ist
        val ph1 = r.nextFloat() * 6.28f
        val ph2 = r.nextFloat() * 6.28f
        val f1 = 1.5f + r.nextFloat() * 2f
        val f2 = 3f + r.nextFloat() * 4f
        fun wave(x: Float, ph: Float, f: Float) = sin((x / w) * f * 6.28f + ph)
        fun thick(x: Float): Float {
            val edge = (1f - abs(x - cx) / halfW).coerceIn(0f, 1f)
            var t = h * 0.03f
            for (k in 0 until bumps) {
                val d = (x - bx[k]) / bw[k]
                t = max(t, bt[k] * kotlin.math.exp(-d * d))
            }
            return t * kotlin.math.sqrt(edge)
        }
        val midBase = h * 0.55f
        fun mid(x: Float) = midBase + wave(x, ph1, f1) * h * 0.05f
        val maxT = bt.max()

        class Blob(val x: Float, val y: Float, val rad: Float, val a: Int)
        val blobs = ArrayList<Blob>()
        fun add(x: Float, y: Float, rad: Float, a: Int) {
            // Bällchen bleiben ganz im Bild – sonst entstehen harte Kanten; winzige würden als einzelne
            // Pünktchen neben der Wolke stehen
            if (rad < h * 0.045f) return
            blobs.add(Blob(x.coerceIn(rad, w - rad), y.coerceIn(rad, h - rad), rad, a))
        }
        // Körper: große, sehr weiche Ballen um die Mittellinie, oben etwas mehr als unten
        repeat(if (type == 2) 16 else 34) {
            val x = cx + (r.nextFloat() * 2f - 1f) * halfW
            val t = thick(x)
            if (t < h * 0.05f) return@repeat
            val rad = t * (0.9f + r.nextFloat() * 0.6f)
            add(x, mid(x) + (r.nextFloat() * 1.6f - 1.0f) * t * 0.5f, rad, 95)
        }
        // Oberkante: lockere, flache Ausbuchtungen
        repeat(if (type == 2) 14 else 30) {
            val x = cx + (r.nextFloat() * 2f - 1f) * halfW
            val t = thick(x)
            if (t < h * 0.04f) return@repeat
            val rad = t * (0.45f + r.nextFloat() * 0.4f)
            add(x, mid(x) - t * (0.5f + r.nextFloat() * 0.45f), rad, 75)
        }
        // Unterkante: unregelmäßig, mal hängend, mal zurückweichend (eigene Welle + Zufall)
        repeat(if (type == 2) 10 else 24) {
            val x = cx + (r.nextFloat() * 2f - 1f) * halfW * 0.95f
            val t = thick(x)
            if (t < h * 0.04f) return@repeat
            val sag = (0.25f + 0.25f * wave(x, ph2, f2) + r.nextFloat() * 0.25f) * t
            val rad = t * (0.35f + r.nextFloat() * 0.35f)
            add(x, mid(x) + sag, rad, 60)
        }
        // dunklere (untere) zuerst, hellere obere darüber
        blobs.sortByDescending { it.y }
        val bottomCol = Color.rgb(196, 202, 214)
        for (b in blobs) {
            val lift = ((midBase + maxT * 0.6f - b.y) / max(1f, maxT * 1.6f)).coerceIn(0f, 1f)
            val col = mix(bottomCol, Color.WHITE, 0.3f + 0.7f * lift)
            val a = if (type == 2) b.a * 4 / 5 else b.a
            p.shader = RadialGradient(
                b.x, b.y, b.rad,
                intArrayOf(withAlpha(col, a), withAlpha(col, a * 3 / 4), withAlpha(col, a / 3), withAlpha(col, 0)),
                floatArrayOf(0f, 0.35f, 0.7f, 1f), Shader.TileMode.CLAMP,
            )
            c.drawCircle(b.x, b.y, b.rad, p)
        }
        // zerfaserte Ränder: hier und da etwas wegnehmen
        p.xfermode = android.graphics.PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        repeat(if (type == 2) 22 else 14) {
            val x = cx + (r.nextFloat() * 2f - 1f) * halfW * 1.05f
            val t = thick(x)
            val y = mid(x) + (if (r.nextBoolean()) -1f else 0.7f) * t * (0.6f + r.nextFloat() * 0.5f)
            val rad = h * (0.04f + r.nextFloat() * 0.06f)
            p.shader = RadialGradient(x, y, rad, intArrayOf(withAlpha(Color.BLACK, 90), withAlpha(Color.BLACK, 0)), null, Shader.TileMode.CLAMP)
            c.drawCircle(x, y, rad, p)
        }
        p.xfermode = null
        p.shader = null
        // weichzeichnen: auf ein Viertel verkleinern und gefiltert wieder vergrößern
        val small = bmp.scale(w / 4, h / 4)
        val soft = small.scale(w, h)
        small.recycle()
        bmp.recycle()
        return soft
    }

    /** Wolke eine neue Gestalt geben (beim Start und wenn sie das Bild verlassen hat) */
    private fun reshape(cl: Cloud) {
        cl.tex = rnd.nextInt(cloudTex.size)
        cl.flip = rnd.nextBoolean()
        cl.stretch = 0.8f + rnd.nextFloat() * 0.45f
    }

    /** gewünschte Wolkenzahl nach aktueller Bewölkung; die vorhandenen nähern sich ihr am Rand an */
    private var cloudTarget = 0
    /** Bewölkung (0–1), nach der neue Wolken ihre Größe bekommen */
    private var cloudCoverNow = 0.25f
    /** Bildgröße, für die die Wolken angelegt wurden (andere Größe = neu anlegen) */
    private var cloudW = 0
    private var cloudH = 0
    /** Sekunden bis zur nächsten neu hereinziehenden Wolke (kommen einzeln, nicht alle auf einmal) */
    private var cloudSpawnIn = 0f
    /** Einblenden der Wolken nach dem ersten Anlegen (0 → 1 in 2 s) */
    private var cloudAppear = 1f
    /** Art und Stärke des Niederschlags, für die Tropfen/Flocken angelegt wurden */
    private var precipKey = ""

    /** neue Wolke an Stelle [x]; Größe nach Bewölkung [c], Höhe nach Tiefe */
    private fun newCloud(w: Int, h: Int, c: Float, x: Float): Cloud {
        val depth = rnd.nextFloat()
        // bei dichter Bewölkung größere Wolken; hintere kleiner
        val scale = (0.5f + rnd.nextFloat() * 0.45f) * (0.65f + depth * 0.5f) * (1f + c * c * 0.9f) * w / 1920f
        val texH = CLOUD_H * scale
        return Cloud(
            x = x,
            // komplett oberhalb der Kacheln (die beginnen bei gut einem Drittel der Höhe); hintere höher
            y = rnd.nextFloat() * max(1f, h * 0.33f - texH) * (0.5f + depth * 0.5f) - texH * 0.2f,
            scale = scale,
            // px pro Sekunde: gemächlich, hintere langsamer (Parallaxe)
            speed = w * (0.003f + rnd.nextFloat() * 0.004f) * (0.5f + depth),
            tex = 0,
            depth = depth,
        ).also { reshape(it) }
    }

    /** Wolke nach Tiefe einsortieren (hinten zuerst zeichnen) */
    private fun insertCloud(cl: Cloud) {
        val i = clouds.indexOfFirst { it.depth > cl.depth }
        if (i < 0) clouds.add(cl) else clouds.add(i, cl)
    }

    private fun setupParticles() {
        val w = width
        val h = height
        if (w == 0 || h == 0) return
        if (cloudTex.isEmpty()) repeat(CLOUD_SHAPES) { cloudTex.add(makeCloudTexture(it)) }
        val wx = weather
        // ohne Wetterdaten (Neustart der App) noch KEINE Wolken – kein zufälliger Himmel; sie entstehen erst mit
        // den geladenen Daten und blenden dann weich ein (Nutzer 17.12.2026)
        if (wx == null) {
            clouds.clear()
            cloudTarget = 0
            cloudW = 0
            cloudH = 0
            return
        }
        val c = wx.cloudCover / 100f
        // Anzahl nach Bewölkung; nur im oberen Bereich, damit sie nicht über die Kacheln ziehen
        // stark bewölkt: deutlich mehr Wolken (100 % ≈ 22)
        val count = if (wx?.cloudCover == 0) 0 else (2 + (c * 8 + c * c * 12).toInt())
        cloudTarget = count
        cloudCoverNow = c
        // nur beim ersten Mal (oder neuer Bildgröße) alle Wolken anlegen; neue Wetterdaten ändern den Himmel
        // nicht mehr schlagartig (Nutzer 17.12.2026) – Wolken ziehen dann einzeln hinaus bzw. herein ([drawScene])
        if (cloudW != w || cloudH != h) {
            cloudW = w
            cloudH = h
            clouds.clear()
            repeat(count) { insertCloud(newCloud(w, h, c, rnd.nextFloat() * w * 1.3f - w * 0.15f)) }
            cloudAppear = 0f
        }
        // Menge und Tempo nach der echten Stärke: leicht → wenige, feine Tropfen; stark → dichter, länger, schneller
        val level = (wx?.intensity ?: 0).coerceIn(1, 3)
        // Tropfen/Flocken nur neu anlegen, wenn sich Art oder Stärke ändert (nicht bei jeder neuen Temperatur)
        val key = "${wx?.isRain == true}|${wx?.isDrizzle == true}|${wx?.isSnow == true}|$level|$w|$h"
        if (key == precipKey) return
        precipKey = key
        drops.clear()
        flakes.clear()
        when {
            wx?.isRain == true -> {
                val drizzle = wx.isDrizzle
                val count = if (drizzle) intArrayOf(60, 110, 170)[level - 1] else intArrayOf(110, 230, 420)[level - 1]
                val len = if (drizzle) 0.012f else 0.018f + 0.008f * level
                val speed = if (drizzle) 0.7f else 0.95f + 0.25f * level
                repeat(count) {
                    drops.add(Drop(rnd.nextFloat() * w, rnd.nextFloat() * h, h * (len + rnd.nextFloat() * len), h * (speed + rnd.nextFloat() * 0.5f)))
                }
            }
            wx?.isSnow == true -> {
                if (flakeTex.isEmpty()) repeat(10) { flakeTex.add(makeFlakeTexture(40 + it)) }
                repeat(intArrayOf(110, 220, 380)[level - 1]) {
                    // Tiefe: die meisten Flocken weit hinten, nur wenige weiter vorn
                    val m = rnd.nextFloat()
                    val depth = m * m * m
                    // Größe (halbe Breite) in Bildhöhe: hinten Pünktchen, vorn größere Flocken (keine unscharfen Riesen – Nutzerwunsch)
                    val size = h * (0.0018f + depth * (0.007f + 0.002f * level) + rnd.nextFloat() * 0.0012f)
                    flakes.add(
                        Flake(
                            x = rnd.nextFloat() * w, y = rnd.nextFloat() * h, size = size,
                            // nahe Flocken ziehen schneller durchs Bild (Parallaxe); Schnee sinkt aber immer gemächlich
                            speed = h * (0.03f + depth * 0.11f + rnd.nextFloat() * 0.02f + 0.008f * level),
                            depth = depth,
                            tex = rnd.nextInt(flakeTex.size),
                            rot = rnd.nextFloat() * 360f, spin = (rnd.nextFloat() - 0.5f) * 90f,
                            sway = h * (0.006f + depth * 0.02f) * (0.5f + rnd.nextFloat()),
                            swayFreq = 0.4f + rnd.nextFloat() * 0.9f, phase = rnd.nextFloat() * 6.28f,
                            alpha = (120 + depth * 135 + rnd.nextInt(30)).toInt().coerceAtMost(255),
                        ),
                    )
                }
            }
        }
        rainLevel = level
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        backDirty = true
        setupParticles()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrame = 0L
        postInvalidateOnAnimation()
    }

    /** Im Hintergrund (Film läuft, andere Seite offen) hält die Animation an; bei Rückkehr läuft sie weiter. */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            lastFrame = 0L
            backDirty = true
            postInvalidateOnAnimation()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            lastFrame = 0L
            postInvalidateOnAnimation()
        }
    }

    /**
     * 3D für Videobrillen (VITURE im 3D-Modus, Side-by-Side halbe Breite): links das Bild fürs linke Auge,
     * rechts fürs rechte, jeweils auf halbe Breite gestaucht. Die Ebenen werden je Auge seitlich versetzt:
     * Himmel/Sterne/Mond hinten, Wolken davor, Dresden in der Bildebene, Regen/Schnee davor.
     */
    var stereo = false
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w == 0 || h == 0) return
        val now = SystemClock.uptimeMillis()
        if (backDirty || back == null || now - backTime > 60_000L) rebuildBack(w, h)
        val dt = if (lastFrame == 0L) 0f else min(0.1f, (now - lastFrame) / 1000f)
        lastFrame = now
        val seconds = now / 1000f
        val wx = weather
        if (!stereo) {
            drawScene(canvas, w, h, dt, seconds, wx, 0)
        } else {
            // je Auge eine Bildhälfte; die Bewegung (dt) nur einmal je Bild fortschreiben
            for (k in 0..1) {
                canvas.save()
                canvas.clipRect(k * w / 2f, 0f, (k + 1) * w / 2f, h.toFloat())
                canvas.translate(k * w / 2f, 0f)
                canvas.scale(0.5f, 1f)
                drawScene(canvas, w, h, if (k == 0) dt else 0f, seconds, wx, if (k == 0) -1 else 1)
                canvas.restore()
            }
        }
        // nächstes Bild: flüssig, solange sichtbar
        if (isShown) postInvalidateOnAnimation()
    }

    /** Versatz je Auge in Bildpunkten (bezogen auf 1080 Zeilen): positiv = hinter der Bildebene */
    private fun disparity(h: Int, eye: Int, depth: Float) = eye * depth * h / 1080f

    private fun drawScene(canvas: Canvas, w: Int, h: Int, dt: Float, seconds: Float, wx: Weather?, eye: Int) {
        // Himmel, Sonne/Mond, Sterne: ganz hinten
        val farShift = disparity(h, eye, 14f)
        canvas.save()
        canvas.translate(farShift, 0f)
        val pad = abs(farShift) + 2f
        dst.set(-pad, 0f, w + pad, h.toFloat())
        val prev = backPrev
        if (prev != null && backFade < 1f) {
            if (dt > 0f) backFade = (backFade + dt / BACK_FADE_S).coerceAtMost(1f)
            canvas.drawBitmap(prev, null, dst, bitmapPaint)
            val f = backFade * backFade * (3 - 2 * backFade)
            fadePaint.alpha = (255 * f).toInt()
            back?.let { canvas.drawBitmap(it, null, dst, fadePaint) }
        } else {
            back?.let { canvas.drawBitmap(it, null, dst, bitmapPaint) }
        }

        drawSun(canvas)
        updateMoonPosition(w, h)
        drawMoon(canvas, eye)

        // Sterne funkeln (nachts, hinter Wolken schwächer) und ab und zu eine Sternschnuppe
        if (night > 0.02f) {
            val unit = h / 1080f * 2f
            val sky = night * (1f - cover * 0.9f)
            val moved = setupSkyProjection(w, h)
            val field = if (place.lat < 20) allStars else stars
            for (s in field) {
                // Hintergrundsterne: nur die Lage zählt (die Landschaft verdeckt ohnehin alles unter dem Horizont)
                if (moved) {
                    projectStar(s[1], s[2], s[3], s[4])
                    s[9] = projX
                    s[10] = projY
                }
                val x = s[9]
                val y = s[10]
                if (x < -4f || x > w + 4f || y < -4f || y > h) continue
                // Funkeln: zwei überlagerte Schwingungen ergeben ein unregelmäßiges Flackern; helle Sterne
                // funkeln kräftiger, schwache leuchten ruhiger
                val size = s[5]
                val bright = (size - 0.35f) / 1.6f
                val flicker = sin(seconds * s[7] + s[6]) * sin(seconds * s[7] * 1.73f + s[6] * 2.1f)
                val tw = (0.8f + (0.12f + 0.2f * bright) * flicker).coerceIn(0f, 1f)
                val a = (255 * sky * tw * (0.4f + 0.5f * bright)).toInt().coerceIn(0, 255)
                if (a < 4) continue
                // echte Sterne sind nur Lichtpunkte: auch die hellsten kaum größer als ein, zwei Bildpunkte
                val rad = (0.45f + size * 0.3f) * unit * 0.5f
                paint.color = starTints[s[8].toInt()]
                paint.alpha = a
                canvas.drawCircle(x, y, rad, paint)
                // nur die allerhellsten: ein ganz feiner Schimmer, im Funkeln ein kurzer, zarter Glanz
                if (size > 1.75f) {
                    paint.alpha = a / 8
                    canvas.drawCircle(x, y, rad * 2f, paint)
                    val glint = ((flicker - 0.5f) / 0.5f).coerceIn(0f, 1f)
                    if (glint > 0f) {
                        paint.alpha = (a * 0.3f * glint).toInt()
                        paint.strokeWidth = max(1f, rad * 0.3f)
                        val len = rad * 3f
                        canvas.drawLine(x - len, y, x + len, y, paint)
                        canvas.drawLine(x, y - len, x, y + len, paint)
                    }
                }
            }
            drawConstellations(canvas, w, h, sky, seconds, unit, moved)
            drawSatellite(canvas, w, h, dt, sky, unit)
            paint.color = Color.WHITE
            drawShootingStar(canvas, w, h, dt)
        }
        canvas.restore()

        // Wolken ziehen langsam von links nach rechts
        paint.colorFilter = cloudFilter
        if (cloudAppear < 1f) cloudAppear = min(1f, cloudAppear + dt / 2f)
        paint.alpha = (255 * (0.55f + 0.45f * min(1f, cover + 0.3f)) * (1f - night * 0.45f) * cloudAppear).toInt().coerceIn(0, 255)
        val cloudAlpha = paint.alpha
        // Wolkendecke: ab ~60 % Bewölkung ein grauer Schleier über dem ganzen Himmel, bei 100 % fast geschlossen
        val deck = ((cover - 0.6f) / 0.4f).coerceIn(0f, 1f)
        if (deck > 0f) {
            // Horizont im Bild (wie in der Himmelsebene); horizonFrac ist nur die mittlere Linie –
            // die Decke reicht daher bis weit unter den Horizont, die Stadt wird danach darübergezeichnet
            // (sonst bleibt dort, wo die Silhouette tiefer liegt, ein heller Streifen, z. B. neben der Frauenkirche)
            val lb = land
            if (lb != null) layoutLand(w, h, lb)
            val horizon = if (lb != null) landDst.top + landDst.height() * horizonFrac else h * horizonFrac
            val deckBottom = if (lb != null) landDst.top + landDst.height() * min(1f, horizonFrac + 0.15f) else horizon
            if (deckHorizon != horizon || deckShader == null) {
                deckHorizon = horizon
                deckShader = LinearGradient(
                    0f, 0f, 0f, horizon, intArrayOf(0xFFB4BAC4.toInt(), 0xFFA9B0BB.toInt(), withAlpha(0xFFA9B0BB.toInt(), 120)),
                    floatArrayOf(0f, 0.75f, 1f), Shader.TileMode.CLAMP,
                )
            }
            val save = paint.alpha
            paint.shader = deckShader
            paint.alpha = (200 * deck * (1f - night * 0.5f) * cloudAppear).toInt()
            canvas.drawRect(0f, 0f, w.toFloat(), deckBottom, paint)
            paint.shader = null
            paint.alpha = save
        }
        // Zugrichtung und Tempo nach dem echten Wind, ausgerichtet wie der Sternhimmel (Blick nach Norden:
        // Westwind → nach rechts, Ostwind → nach links); 15 km/h seitlich = bisheriges Grundtempo (ohne
        // Wetterdaten wie üblicher Westwind), reiner Nord-/Südwind = kaum seitlich
        val windX = (wx?.windScreenX ?: 15.0).toFloat()
        // Fallwinkel von Regen und Schnee: seitliche Windstärke in km/h = Winkel in Grad (Nutzerwunsch,
        // 12 km/h → 12° schräg), höchstens 60°; als seitlicher Weg je Fallstrecke
        val precipSlant = tan(Math.toRadians(windX.coerceIn(-60f, 60f).toDouble())).toFloat()
        val cloudWind = (windX / 15f).coerceIn(-4f, 4f).let { if (abs(it) < 0.12f) (if (it < 0f) -0.12f else 0.12f) else it }
        // Wolken auf der Seite, von der der Wind kommt, knapp außerhalb des Bildes beginnen lassen
        fun entryX(cl: Cloud) = if (cloudWind > 0f) -cloudTex[cl.tex].width * cl.scale else w.toFloat()
        // zu wenige (Bewölkung nahm zu): einzeln vom Rand herein, alle 4–12 s eine
        if (dt > 0f && clouds.size < cloudTarget) {
            cloudSpawnIn -= dt
            if (cloudSpawnIn <= 0f) {
                cloudSpawnIn = 4f + rnd.nextFloat() * 8f
                val cl = newCloud(w, h, cloudCoverNow, 0f)
                cl.x = entryX(cl)
                insertCloud(cl)
            }
        }
        var gone: ArrayList<Cloud>? = null
        for (cl in clouds) {
            cl.x += cl.speed * cloudWind * dt
            val tex = cloudTex[cl.tex]
            val cw = tex.width * cl.scale
            // aus dem Bild gezogen: auf der Gegenseite als neue Wolke (Gestalt/Größe nach aktueller Bewölkung)
            // wieder herein – oder gar nicht mehr, wenn es inzwischen zu viele sind (Bewölkung nahm ab)
            if ((cloudWind > 0f && cl.x > w + cw * 0.1f) || (cloudWind < 0f && cl.x < -cw * 1.1f)) {
                (gone ?: ArrayList<Cloud>().also { gone = it }).add(cl)
                continue
            }
            val sy = cl.scale * cl.stretch
            cloudMatrix.setScale(if (cl.flip) -cl.scale else cl.scale, sy)
            // gestreckt: Unterkante bleibt, die Wolke wächst nach oben
            // 3D: hintere Wolken weiter hinten als vordere
            val cd = disparity(h, eye, 11f - cl.depth * 6f)
            cloudMatrix.postTranslate((if (cl.flip) cl.x + cw else cl.x) + cd, cl.y + tex.height * (cl.scale - sy))
            // hintere Wolken etwas blasser (Dunst)
            paint.alpha = (cloudAlpha * (0.6f + 0.4f * cl.depth)).toInt()
            canvas.drawBitmap(tex, cloudMatrix, paint)
        }
        gone?.let { list ->
            for (cl in list) {
                clouds.remove(cl)
                if (clouds.size < cloudTarget) {
                    val n = newCloud(w, h, cloudCoverNow, 0f)
                    n.x = entryX(n)
                    insertCloud(n)
                }
            }
        }
        paint.colorFilter = null
        paint.alpha = 255

        // Dresden: Landschaft nach Tageszeit gefärbt, nachts leuchten Laternen und Fenster
        land?.let { bmp ->
            layoutLand(w, h, bmp)
            canvas.drawBitmap(bmp, null, landDst, landPaint)
            val lb = lights
            if (lb != null && lightPaint.alpha > 0) {
                // nachts: weicher Schein um die Laternen, dann die Lichter selbst
                val gl = glow
                if (gl != null) {
                    glowPaint.alpha = (lightPaint.alpha * 0.9f).toInt()
                    canvas.drawBitmap(gl, null, landDst, glowPaint)
                }
                canvas.drawBitmap(lb, null, landDst, lightPaint)
                // Spiegelungen im Wasser: flimmern sanft und zittern ein wenig seitlich
                val wl = waterLights
                if (wl != null) {
                    val flicker = 0.78f + 0.22f * sin(seconds * 2.3f) * sin(seconds * 0.9f + 1.3f)
                    waterPaint.alpha = (lightPaint.alpha * flicker).toInt().coerceIn(0, 255)
                    val dx = sin(seconds * 1.7f) * landDst.width() / 1400f
                    waterDst.set(landDst.left + dx, landDst.top, landDst.right + dx, landDst.bottom)
                    canvas.drawBitmap(wl, null, waterDst, waterPaint)
                }
            }
            val bb = bridgeLights
            if (bb != null && bridgePaint.alpha > 0) canvas.drawBitmap(bb, null, landDst, bridgePaint)
        }

        // Regen fällt nach dem Wind schräg (ohne Wind senkrecht), Schnee schwebt, pendelt und treibt mit dem Wind
        if (wx?.isRain == true) {
            paint.color = mix(0xFFD5DDE8.toInt(), 0xFF7C8AA2.toInt(), night)
            paint.alpha = if (wx.isStorm) 150 else 80 + rainLevel * 20
            paint.strokeWidth = h / (if (wx.isDrizzle) 1300f else 1000f - rainLevel * 100f)
            val slant = precipSlant
            val spread = abs(slant) * h // so weit wandert ein Tropfen auf dem Weg nach unten seitlich
            val rd = disparity(h, eye, -5f) // 3D: Regen vor der Stadt
            for (d in drops) {
                d.y += d.speed * dt
                d.x += d.speed * slant * dt
                if (d.y > h) {
                    d.y = -d.len
                    // neu oben einsetzen, auf der Windseite auch außerhalb, damit unten alles bedeckt ist
                    d.x = rnd.nextFloat() * (w + spread) - (if (slant > 0f) spread else 0f)
                }
                canvas.drawLine(d.x + rd, d.y, d.x - d.len * slant + rd, d.y - d.len, paint)
            }
        } else if (wx?.isSnow == true && flakeTex.isNotEmpty()) {
            // nachts bläulich-grau statt leuchtend weiß, am Tag zart kühlweiß
            val tint = mix(0xFFF4F7FF.toInt(), 0xFF9AA6BC.toInt(), night)
            if (tint != flakeTint) { flakeTint = tint; flakePaint.colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.MULTIPLY) }
            // echter Wind treibt die Flocken seitlich (Schnee sinkt langsam, ~4 km/h → schon leichter Wind
            // treibt kräftig); dazu Böen, die mit der Windstärke zunehmen – ohne Wind nur das eigene Pendeln
            val snowSlant = precipSlant
            val gust = (sin(seconds * 0.13f) * 0.6f + sin(seconds * 0.37f + 1.1f) * 0.4f) * h * 0.035f *
                (abs(windX) / 15f).coerceAtMost(1.5f)
            for (f in flakes) {
                f.y += f.speed * dt
                // jede Flocke pendelt in eigenem Takt; vordere spüren den Wind stärker
                f.x += (cos(seconds * f.swayFreq + f.phase) * f.sway * f.swayFreq +
                    f.speed * snowSlant + gust * (0.4f + f.depth)) * dt
                f.rot += f.spin * dt
                if (f.y - f.size > h) { f.y = -f.size * 2f; f.x = rnd.nextFloat() * w * 1.1f - w * 0.05f }
                if (f.x < -f.size * 2f) f.x += w + f.size * 4f else if (f.x > w + f.size * 2f) f.x -= w + f.size * 4f
                val tex = flakeTex[f.tex]
                val scale = f.size * 2f / tex.width
                flakeMatrix.setTranslate(-tex.width / 2f, -tex.height / 2f)
                flakeMatrix.postRotate(f.rot)
                // taumeln: die Flocke kippt, dadurch wirkt sie mal breiter, mal schmaler
                flakeMatrix.postScale(scale, scale * (0.75f + 0.25f * sin(seconds * f.swayFreq * 1.3f + f.phase)))
                // 3D: Schnee vor der Stadt, vordere Flocken näher
                flakeMatrix.postTranslate(f.x + disparity(h, eye, -3f - f.depth * 8f), f.y)
                flakePaint.alpha = f.alpha
                canvas.drawBitmap(tex, flakeMatrix, flakePaint)
            }
        }
        if (wx?.isFog == true) {
            // Nebelschleier, der langsam auf und ab wogt
            val breathe = 0.85f + 0.15f * sin(seconds * 0.2f)
            // Verlauf nur bei neuer Höhe anlegen; das Wogen übernimmt die Deckkraft des Stifts
            if (fogHeight != h) {
                fogHeight = h
                fogShader = LinearGradient(
                    0f, h * 0.4f, 0f, h.toFloat(), withAlpha(0xFFC9CED6.toInt(), 0), withAlpha(0xFFC9CED6.toInt(), 170),
                    Shader.TileMode.CLAMP,
                )
            }
            paint.shader = fogShader
            paint.alpha = (255 * breathe).toInt()
            canvas.drawRect(0f, h * 0.4f, w.toFloat(), h.toFloat(), paint)
            paint.shader = null
            paint.alpha = 255
        }
        // Gewitter: seltenes Wetterleuchten (bei 3D nur einmal je Bild würfeln)
        if (wx?.isStorm == true && eye <= 0 && rnd.nextFloat() < 0.004f) flashUntil = SystemClock.uptimeMillis() + 60
        if (SystemClock.uptimeMillis() < flashUntil) canvas.drawColor(withAlpha(Color.WHITE, 70))
    }

    private var flashUntil = 0L

    /**
     * Sternbild mit echten Sternörtern (J2000, Eigenbewegung/Präzession sind fürs Auge vernachlässigbar):
     * je Stern Rektaszension (Stunden), Deklination (Grad), Helligkeit (mag), Farbnummer (in [starTints]);
     * dazu Verbindungslinien (Paare von Sternnummern). Ohne Linien = einzelne helle Sterne.
     */
    private class Constellation(val name: String?, data: Array<DoubleArray>, val lines: IntArray) {
        val n = data.size
        /** Stern steht schon in einem anderen Sternbild: Linien ja, Punkt nein */
        val hidden = BooleanArray(n) { data[it][2] > 90 }
        val sinRa = FloatArray(n) { sin(Math.toRadians(data[it][0] * 15)).toFloat() }
        val cosRa = FloatArray(n) { cos(Math.toRadians(data[it][0] * 15)).toFloat() }
        val sinDec = FloatArray(n) { sin(Math.toRadians(data[it][1])).toFloat() }
        val cosDec = FloatArray(n) { cos(Math.toRadians(data[it][1])).toFloat() }
        val bright = FloatArray(n) { ((5.0 - data[it][2]) / 5.0).coerceIn(0.05, 1.1).toFloat() }
        val tint = IntArray(n) { data[it][3].toInt() }
        val x = FloatArray(n)
        val y = FloatArray(n)
        val vis = FloatArray(n)
    }

    private fun st(raH: Double, dec: Double, mag: Double, tint: Int = 1) = doubleArrayOf(raH, dec, mag, tint.toDouble())

    /**
     * Alle Sternbilder, die in Dresden über den Horizont kommen (22.12.2026, vorher nur 20): Kleiner und Großer Wagen
     * hier, die übrigen 63 aus `assets/sternbilder.txt` (echte Sternörter und übliche Linien, nichts erfunden).
     */
    private val constellations = listOf(
        // Kleiner Wagen: Polaris, Yildun, ε, ζ, Kochab, Pherkad, η
        Constellation(
            "Kleiner Wagen",
            arrayOf(
                st(2.530, 89.264, 1.98, 3), st(17.537, 86.586, 4.36), st(16.766, 82.037, 4.21),
                st(15.734, 77.795, 4.32), st(14.845, 74.156, 2.08, 4), st(15.346, 71.834, 3.05), st(16.292, 75.755, 4.95),
            ),
            intArrayOf(0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 3),
        ),
        // Großer Wagen: Dubhe, Merak, Phecda, Megrez, Alioth, Mizar, Alkaid, Alcor
        Constellation(
            "Großer Wagen",
            arrayOf(
                st(11.062, 61.751, 1.79, 4), st(11.031, 56.382, 2.37), st(11.897, 53.695, 2.44), st(12.257, 57.033, 3.31),
                st(12.900, 55.960, 1.77), st(13.399, 54.925, 2.27), st(13.792, 49.313, 1.86, 0), st(13.420, 54.988, 3.99),
            ),
            intArrayOf(0, 1, 1, 2, 2, 3, 3, 0, 3, 4, 4, 5, 5, 6),
        ),
    ) + loadConstellations() + listOf(
        // Plejaden, Alkyone (der hellste) zuerst
        Constellation(
            null,
            arrayOf(
                st(3.791, 24.105, 2.87, 0), st(3.819, 24.053, 3.62, 0), st(3.747, 24.113, 3.70, 0), st(3.764, 24.368, 3.87, 0),
                st(3.772, 23.948, 4.18, 0), st(3.753, 24.467, 4.30, 0),
            ),
            intArrayOf(),
        ),
    )

    /** `assets/sternbilder.txt` lesen; fehlt die Datei oder ist eine Zeile unbrauchbar, bleibt es bei den übrigen */
    private fun loadConstellations(): List<Constellation> = runCatching {
        context.assets.open("sternbilder.txt").bufferedReader().useLines { rows ->
            rows.filter { it.isNotBlank() && !it.startsWith("//") }.mapNotNull { row ->
                runCatching {
                    val (name, lines, data) = row.split('|')
                    Constellation(
                        name,
                        data.split(' ').map { p -> p.split(',').map { it.toDouble() }.toDoubleArray() }.toTypedArray(),
                        lines.split(' ', ',').map { it.toInt() }.toIntArray(),
                    )
                }.getOrNull()
            }.toList()
        }
    }.getOrDefault(emptyList())

    /**
     * Sternbilder dezent: echte Sterne nach Helligkeit und hauchdünne Verbindungslinien, nur bei klarer Nacht.
     * Lage aus [setupSkyProjection] (vorher im selben Bild aufgerufen); unter dem Horizont ausgeblendet.
     */
    private fun drawConstellations(canvas: Canvas, w: Int, h: Int, sky: Float, seconds: Float, unit: Float, moved: Boolean) {
        updateLabelFade()
        val label = labelFade
        if (label > 0f) {
            labelPaint.textSize = h * 0.019f
        }
        for ((n, c) in constellations.withIndex()) {
            if (moved) for (i in 0 until c.n) {
                c.vis[i] = projectStar(c.sinRa[i], c.cosRa[i], c.sinDec[i], c.cosDec[i])
                c.x[i] = projX
                c.y[i] = projY
            }
            // Linien nur bei klarer Nacht; mit eingeblendeten Namen etwas deutlicher
            if (sky >= 0.15f && lineFade > 0f) {
                paint.color = 0xFFB8C8E8.toInt()
                paint.strokeWidth = max(1f, unit * (0.35f + 0.15f * label))
                for (k in c.lines.indices step 2) {
                    val a = c.lines[k]
                    val b = c.lines[k + 1]
                    // geht ein Sternbild gerade auf oder unter bzw. ragt es aus dem Bild: die Linie läuft bis hinter
                    // die Stadt/zum Bildrand weiter (Nutzerwunsch: anteilig zeigen)
                    if (min(c.vis[a], c.vis[b]) < 0f) continue
                    val v = max(c.vis[a], c.vis[b])
                    if (v <= 0f || max(c.x[a], c.x[b]) < 0f || min(c.x[a], c.x[b]) > w || max(c.y[a], c.y[b]) < 0f) continue
                    paint.alpha = ((22 + 38 * label) * sky * v * lineFade).toInt()
                    canvas.drawLine(c.x[a], c.y[a], c.x[b], c.y[b], paint)
                }
            }
            // Name dezent in der Mitte der Sterne, die im Bild zu sehen sind (ab zwei, auch bei angeschnittenen)
            if (label > 0f && c.name != null) {
                var sx = 0f; var sy = 0f
                val seen = ArrayList<PointF>()
                for (i in 0 until c.n) {
                    if (c.vis[i] <= 0f || c.x[i] < 0f || c.x[i] > w || c.y[i] < 0f || c.y[i] > skylineAt(c.x[i], w, h)) continue
                    sx += c.x[i]; sy += c.y[i]
                    seen += PointF(c.x[i], c.y[i])
                }
                if (seen.size >= 2) {
                    pendingLabels += SkyLabel(c.name, sx / seen.size, sy / seen.size, sky * label * 0.55f, false, seen)
                }
            }
            for (i in 0 until c.n) {
                if (c.hidden[i] || c.vis[i] <= 0f || c.x[i] < -6f || c.x[i] > w + 6f || c.y[i] < -6f || c.y[i] > h) continue
                val b = c.bright[i]
                val flicker = sin(seconds * (1.5f + i * 0.37f) + n * 2.1f + i)
                paint.color = starTints[c.tint[i]]
                paint.alpha = (255 * sky * c.vis[i] * (0.35f + 0.6f * min(1f, b)) * (0.88f + 0.12f * flicker)).toInt().coerceIn(0, 255)
                val rad = (0.4f + 0.75f * b) * unit * 0.5f
                canvas.drawCircle(c.x[i], c.y[i], rad, paint)
                if (b > 0.8f) { // die hellsten (Wega, Kapella, Arktur …) mit feinem Schimmer
                    paint.alpha /= 8
                    canvas.drawCircle(c.x[i], c.y[i], rad * 2.2f, paint)
                }
            }
        }
        // einzelne Namen: Polarstern (unter dem Stern) und Plejaden
        if (label > 0f) {
            val umi = constellations[0]
            if (umi.vis[0] > 0f) drawSkyLabel("Polarstern", umi.x[0], umi.y[0] + h * 0.03f, w, h, sky * label * 0.55f)
            val single = constellations.last()
            if (single.vis[0] > 0f) {
                drawSkyLabel("Plejaden", single.x[0], single.y[0] + h * 0.025f, w, h, sky * label * 0.55f)
            }
        }
        drawPlanets(canvas, w, h, sky, unit, label)
        flushSkyLabels(canvas, w, h)
    }

    // ---------- Namen ein-/ausblenden (◄/► in der Ruheansicht) ----------

    /** Namen der Sternbilder und Planeten zeigen; blendet weich ein/aus */
    var showLabels = false
    private var labelFade = 0f
    private var labelTick = 0L
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFC8D6F0.toInt()
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
        letterSpacing = 0.08f
        setShadowLayer(3f, 0f, 0f, 0x66000000)
    }

    /** Verbindungslinien der Sternbilder zeigen (► in der Ruheansicht schaltet um); blendet weich ein/aus */
    var showLines = true
    private var lineFade = -1f

    private fun updateLabelFade() {
        val now = SystemClock.uptimeMillis()
        val dt = if (labelTick == 0L) 0f else ((now - labelTick) / 1000f).coerceAtMost(0.1f)
        labelTick = now
        val step = dt / 0.8f // 0,8 s für ganz ein/aus
        val target = if (showLabels) 1f else 0f
        if (labelFade != target) {
            labelFade = if (target > labelFade) min(target, labelFade + step) else max(target, labelFade - step)
        }
        val lineTarget = if (showLines) 1f else 0f
        if (lineFade < 0f) lineFade = lineTarget // beim Start ohne Überblendung
        if (lineFade != lineTarget) {
            lineFade = if (lineTarget > lineFade) min(lineTarget, lineFade + step) else max(lineTarget, lineFade - step)
        }
    }

    /** Name, der in diesem Bild noch gesetzt werden muss; [fixed] = gehört zu einem Punkt (Stern/Planet) */
    private class SkyLabel(val text: String, val x: Float, val y: Float, val alpha: Float, val fixed: Boolean,
        /** Sternbild: seine sichtbaren Sterne – letzte Ausweichstellen für den Namen */
        val stars: List<PointF> = emptyList(),
    )
    private val pendingLabels = ArrayList<SkyLabel>()
    private val placedLabels = ArrayList<RectF>()
    private val labelRect = RectF()

    /** Flächen, die Namen frei lassen (Uhr und Temperatur der Ruheansicht), in Bildpunkten dieser Ansicht */
    var labelAvoid: List<RectF> = emptyList()

    /**
     * Ausweichstellen eines Namens, falls er sich mit einem schon gesetzten überschneidet (Nutzer: „Kleiner Wagen“
     * lag auf „Polarstern“): je Paar Versatz in halben Textbreiten und Zeilenhöhen – erst darüber/darunter, dann seitlich.
     */
    private val labelSlots = floatArrayOf(
        0f, 0f, 0f, -1f, 0f, 1f, 0f, -2f, 0f, 2f, 1.2f, 0f, -1.2f, 0f,
        1.2f, -1f, -1.2f, -1f, 1.2f, 1f, -1.2f, 1f, 0f, -3f, 0f, 3f, 0f, -4f, 0f, 4f,
    )

    /** Namen nur vormerken – gezeichnet werden sie gesammelt in [flushSkyLabels], damit sie sich nicht überlappen */
    private fun drawSkyLabel(text: String, x: Float, y: Float, w: Int, h: Int, alpha: Float, fixed: Boolean = true) {
        if (alpha <= 0.01f) return
        // der Punkt selbst (Stern/Planet) muss im Bild und über der Stadt stehen
        if (x < 0f || x > w || y < 0f || y > skylineAt(x, w, h) + h * 0.03f) return
        pendingLabels += SkyLabel(text, x, y, alpha, fixed)
    }

    /**
     * Alle vorgemerkten Namen setzen: Namen an Punkten (Polarstern, Plejaden, Planeten) zuerst, dann die
     * Sternbilder; überschneidet sich einer mit einem schon gesetzten, rückt er auf die nächste freie Ausweichstelle,
     * findet er keine, entfällt er in diesem Bild. Jeder Name steht vollständig im Bild, über der Stadt und neben der
     * großen Uhr ([labelAvoid]): Am Rand rückt er nach innen (Nutzerwunsch 22.12.2026: immer ganz lesbar).
     */
    private fun flushSkyLabels(canvas: Canvas, w: Int, h: Int) {
        if (pendingLabels.isEmpty()) return
        placedLabels.clear()
        val lh = labelPaint.textSize * 1.25f
        val pad = labelPaint.textSize * 0.4f
        if (labelAvoid.isNotEmpty()) placedLabels += labelAvoid
        // Punkte zuerst, dann kleine Sternbilder vor großen (die finden leichter eine andere Stelle)
        val order = pendingLabels.sortedBy { if (it.fixed) 0 else it.stars.size }
        for (l in order) {
            val half = labelPaint.measureText(l.text) / 2f + pad
            val slots = labelSlots.size / 2
            var placed = false
            var k = 0
            while (k < slots + l.stars.size * 2 && !placed) {
                var x: Float
                var y: Float
                if (k < slots) {
                    x = l.x + labelSlots[2 * k] * half
                    y = l.y + labelSlots[2 * k + 1] * lh
                } else {
                    // neben der Mitte ist nichts frei: unter bzw. über einem seiner Sterne
                    val p = l.stars[(k - slots) / 2]
                    x = p.x
                    y = p.y + if ((k - slots) % 2 == 0) lh else -lh
                }
                k++
                if (half * 2 >= w) break
                x = x.coerceIn(half, w - half)
                // nicht hinter die Stadt: Oberkante unter dem ganzen Namen
                var roof = h.toFloat()
                for (q in 0..8) roof = min(roof, skylineAt(x - half + half * q / 4f, w, h))
                val low = roof - lh * 0.65f
                if (low < lh * 0.6f) continue
                y = y.coerceIn(lh * 0.6f, low)
                labelRect.set(x - half, y - lh / 2f, x + half, y + lh / 2f)
                if (placedLabels.any { RectF.intersects(it, labelRect) }) continue
                placedLabels += RectF(labelRect)
                labelPaint.alpha = (255 * l.alpha).toInt().coerceIn(0, 255)
                canvas.drawText(l.text, x, y + labelPaint.textSize * 0.35f, labelPaint)
                placed = true
            }
        }
        pendingLabels.clear()
    }

    // ---------- Planeten (echte Örter, genäherte Bahnelemente nach JPL/Standish, gültig 1800–2050) ----------

    private class Planet(val name: String, val color: Int, val mag: Float, val el: DoubleArray)

    // je Planet: a, e, I, L, ϖ, Ω (J2000) und deren Änderung je Jahrhundert
    private val planets = listOf(
        Planet("Merkur", 0xFFFFF0D8.toInt(), 0.0f, doubleArrayOf(
            0.38709927, 0.20563593, 7.00497902, 252.25032350, 77.45779628, 48.33076593,
            0.00000037, 0.00001906, -0.00594749, 149472.67411175, 0.16047689, -0.12534081)),
        Planet("Venus", 0xFFFFF8E8.toInt(), -4.2f, doubleArrayOf(
            0.72333566, 0.00677672, 3.39467605, 181.97909950, 131.60246718, 76.67984255,
            0.00000390, -0.00004107, -0.00078890, 58517.81538729, 0.00268329, -0.27769418)),
        Planet("Mars", 0xFFFFB27A.toInt(), 0.5f, doubleArrayOf(
            1.52371034, 0.09339410, 1.84969142, -4.55343205, -23.94362959, 49.55953891,
            0.00001847, 0.00007882, -0.00813131, 19140.30268499, 0.44441088, -0.29257343)),
        Planet("Jupiter", 0xFFFFF0D0.toInt(), -2.4f, doubleArrayOf(
            5.20288700, 0.04838624, 1.30439695, 34.39644051, 14.72847983, 100.47390909,
            -0.00011607, -0.00013253, -0.00183714, 3034.74612775, 0.21252668, 0.20469106)),
        Planet("Saturn", 0xFFFFE8B8.toInt(), 0.6f, doubleArrayOf(
            9.53667594, 0.05386179, 2.48599187, 49.95424423, 92.59887831, 113.66242448,
            -0.00125060, -0.00050991, 0.00193609, 1222.49362201, -0.41897216, -0.28867794)),
    )
    private val earthEl = doubleArrayOf(
        1.00000261, 0.01671123, -0.00001531, 100.46457166, 102.93768193, 0.0,
        0.00000562, -0.00004392, -0.01294668, 35999.37244981, 0.32327364, 0.0)

    /** je Planet: Polabstand, sin/cos RA, sin/cos Dek. – einmal pro Minute neu berechnet */
    private val planetPos = Array(planets.size) { FloatArray(5) }
    private var planetMinute = -1L

    /** heliozentrische Ekliptik-Koordinaten (AE) aus den Bahnelementen zum Zeitpunkt [t] (Jahrhunderte ab J2000) */
    private fun helio(el: DoubleArray, t: Double): DoubleArray {
        val a = el[0] + el[6] * t
        val e = el[1] + el[7] * t
        val inc = Math.toRadians(el[2] + el[8] * t)
        val l = el[3] + el[9] * t
        val peri = el[4] + el[10] * t
        val node = el[5] + el[11] * t
        val w = Math.toRadians(peri - node)
        val o = Math.toRadians(node)
        val m = Math.toRadians(((l - peri) % 360 + 540) % 360 - 180)
        var ea = m + e * sin(m)
        repeat(8) { ea -= (ea - e * sin(ea) - m) / (1 - e * cos(ea)) }
        val xp = a * (cos(ea) - e)
        val yp = a * sqrt(1 - e * e) * sin(ea)
        val cw = cos(w); val sw = sin(w); val co = cos(o); val so = sin(o); val ci = cos(inc); val si = sin(inc)
        return doubleArrayOf(
            (cw * co - sw * so * ci) * xp + (-sw * co - cw * so * ci) * yp,
            (cw * so + sw * co * ci) * xp + (-sw * so + cw * co * ci) * yp,
            (sw * si) * xp + (cw * si) * yp,
        )
    }

    private fun updatePlanets() {
        val ms = System.currentTimeMillis()
        val minute = ms / 60_000
        if (minute == planetMinute) return
        planetMinute = minute
        val t = (ms / 86_400_000.0 + 2440587.5 - 2451545.0) / 36525.0
        val earth = helio(earthEl, t)
        val eps = Math.toRadians(23.43928)
        for ((i, p) in planets.withIndex()) {
            val hp = helio(p.el, t)
            val x = hp[0] - earth[0]
            val y = hp[1] - earth[1]
            val z = hp[2] - earth[2]
            val ye = y * cos(eps) - z * sin(eps)
            val ze = y * sin(eps) + z * cos(eps)
            val ra = atan2(ye, x)
            val dec = atan2(ze, sqrt(x * x + ye * ye))
            planetPos[i][0] = (PI / 2 - dec).toFloat()
            planetPos[i][1] = sin(ra).toFloat()
            planetPos[i][2] = cos(ra).toFloat()
            planetPos[i][3] = sin(dec).toFloat()
            planetPos[i][4] = cos(dec).toFloat()
        }
    }

    /** Planeten als ruhige (nicht funkelnde) Lichtpunkte, mit Namen wenn eingeblendet */
    private fun drawPlanets(canvas: Canvas, w: Int, h: Int, sky: Float, unit: Float, label: Float) {
        updatePlanets()
        for ((i, p) in planets.withIndex()) {
            val q = planetPos[i]
            val vis = projectStar(q[1], q[2], q[3], q[4])
            if (vis <= 0f) continue
            val x = projX
            val y = projY
            if (x < -6f || x > w + 6f || y < -6f || y > h) continue
            val b = ((5f - p.mag) / 5f).coerceIn(0.3f, 1.6f)
            val rad = (0.45f + 0.55f * b) * unit * 0.5f
            paint.color = p.color
            paint.alpha = (255 * sky * vis * min(1f, 0.55f + 0.35f * b)).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, rad, paint)
            paint.alpha = (paint.alpha * 0.14f * b).toInt()
            canvas.drawCircle(x, y, rad * 2.4f, paint)
            if (label > 0f) drawSkyLabel(p.name, x, y + h * 0.028f, w, h, sky * vis * label * 0.6f)
        }
    }

    /** Satelliten am Himmel (höchstens [MAX_SATELLITES]): x, y (jetzt), vx, vy (oben am Himmel), Zeit, Lebensdauer, Ausblenddauer, Einblenddauer (0 = vom Rand) */
    private val satellites = ArrayList<FloatArray>()

    /**
     * Satelliten (Nutzerwunsch 17.12.2026): ganz kleine, ruhige Lichtpunkte (funkeln nicht), ziehen in zufälliger
     * Richtung langsam über den Himmel. Meist vom Bildrand (oben/links/rechts) herein und durch bis zum Rand bzw.
     * hinter die Stadt, seit 22.12.2026 auch von unten hinter der Stadt herauf; je 10 % tauchen mitten am Himmel aus dem Erdschatten auf bzw. verschwinden darin. Wie in echt zum Horizont hin langsamer (weiter weg = kleinere Winkelgeschwindigkeit):
     * Tempo × (0,08 + 0,92 · Höhe^1,4), über die unteren 15 % Bildhöhe über der Stadt langsam ausgeblendet, Höhe = Anteil zwischen Horizont und Bildoberkante – waagerecht ziehende
     * behalten ihr Tempo. Im Schnitt etwa alle 30 s ein neuer (unabhängig von Wolken), bis zu 3 gleichzeitig; Bewölkung dämpft wie bei den Sternen; nahe der
     * Stadt-Silhouette ausgeblendet.
     */
    private fun drawSatellite(canvas: Canvas, w: Int, h: Int, dt: Float, sky: Float, unit: Float) {
        // wie in echt: Satelliten fliegen über den Wolken – Häufigkeit unabhängig vom Wetter (Nutzer 17.12.2026)
        val horizon = if (moonHorizonY > 0f) moonHorizonY else h * 0.52f
        if (satellites.size < MAX_SATELLITES && night >= 0.6f && rnd.nextFloat() < dt / 30f) {
            val speed = w * (0.018f + rnd.nextFloat() * 0.017f)
            val pi = PI.toFloat()
            val x0: Float
            val y0: Float
            val angle: Float
            var fadeIn = 0f
            if (rnd.nextFloat() < 0.1f) {
                // selten: taucht mitten am Himmel aus dem Erdschatten auf (blendet ein), beliebige Richtung
                x0 = w * (0.05f + rnd.nextFloat() * 0.9f)
                y0 = h * 0.04f + (horizon * 0.75f - h * 0.04f) * rnd.nextFloat()
                angle = rnd.nextFloat() * 2f * pi
                fadeIn = 3f
            } else {
                // sonst kommt er vom Rand herein (Nutzerwunsch): oben, links, rechts oder unten hinter der
                // Stadt hervor – Rand nach Länge gewichtet,
                // knapp außerhalb des Bildes beginnend und nach innen gerichtet
                val side = (horizon * 0.8f).coerceAtLeast(1f)
                val pick = rnd.nextFloat() * (2f * w + 2f * side)
                when {
                    pick < w -> { x0 = pick; y0 = -6f; angle = pi * (0.1f + 0.8f * rnd.nextFloat()) }
                    pick < w + side -> { x0 = -6f; y0 = h * 0.03f + (side - h * 0.03f) * rnd.nextFloat(); angle = pi * (-0.45f + 0.9f * rnd.nextFloat()) }
                    pick > w + 2f * side -> {
                        // steigt über den Horizont: beginnt ausgeblendet und langsam, wird nach oben heller und schneller
                        x0 = pick - w - 2f * side
                        y0 = skylineAt(x0, w, h) - h * 0.04f - 1f
                        angle = -pi * (0.15f + 0.7f * rnd.nextFloat())
                    }
                    else -> { x0 = w + 6f; y0 = h * 0.03f + (side - h * 0.03f) * rnd.nextFloat(); angle = pi * (0.55f + 0.9f * rnd.nextFloat()) }
                }
            }
            // selten: verschwindet unterwegs im Erdschatten (langsam ausblenden); sonst fliegt er durch, bis er
            // das Bild verlässt oder hinter der Stadt verschwindet
            val shadow = rnd.nextFloat() < 0.1f
            val life = if (shadow) 15f + rnd.nextFloat() * 25f else 600f
            satellites += floatArrayOf(x0, y0, speed * cos(angle), speed * sin(angle), 0f, life, if (shadow) 6f else 3f, fadeIn)
        }
        if (satellites.isEmpty()) return
        fun smooth(v: Float) = v.coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
        val margin = h * 0.04f
        val it = satellites.iterator()
        while (it.hasNext()) {
            val s = it.next()
            // Perspektive: nahe dem Horizont langsamer
            val elev = ((horizon - s[1]) / horizon).coerceIn(0f, 1f)
            // tief am Himmel deutlich stärker gebremst (Nutzer): am Horizont nur noch 8 % des Tempos
            val f = 0.08f + 0.92f * Math.pow(elev.toDouble(), 1.4).toFloat()
            s[0] += s[2] * f * dt
            s[1] += s[3] * f * dt
            s[4] += dt
            val t = s[4]
            val x = s[0]
            val y = s[1]
            val edge = skylineAt(x, w, h) - margin
            // vorbei: Zeit um, aus dem Bild oder hinter der Stadt verschwunden
            if (t > s[5] || x < -8f || x > w + 8f || y < -8f || y > edge) {
                it.remove()
                continue
            }
            val fadeIn = if (s[7] > 0f) smooth(t / s[7]) else 1f
            // zum Horizont hin langsam schwächer (dickere Luftschicht): über 15 % der Bildhöhe ausblenden statt 4 %
            val fade = fadeIn * smooth((s[5] - t) / s[6]) * smooth((edge - y) / (h * 0.15f))
            // Bewölkung dämpft ihn genau wie die Sterne ([sky]): sind Sterne zu sehen, ist auch er zu sehen;
            // volle Deckkraft (vorher 200) wie ein heller Stern, damit er bei halber Bewölkung nicht untergeht
            val a = (255 * sky * fade).toInt().coerceIn(0, 255)
            if (a < 3) continue
            paint.color = 0xFFF2F4FF.toInt()
            paint.alpha = a
            canvas.drawCircle(x, y, max(0.8f, unit * 0.28f), paint)
        }
    }

    /**
     * Eigener Zufall mit wechselndem Startwert: [rnd] beginnt bei jedem Start gleich, die ersten Sternschnuppen kamen
     * darum immer an denselben Stellen (Nutzer 22.12.2026).
     */
    private val meteorRnd = Random(System.nanoTime())
    /** Anfangsstellen der letzten Sternschnuppen */
    private val lastMeteors = ArrayDeque<Pair<Float, Float>>()

    /** Anfang irgendwo am Himmel: von acht zufälligen Stellen die, die am weitesten von den letzten weg liegt */
    private fun meteorStart(w: Int, h: Int): Pair<Float, Float> {
        var best = w / 2f to 0f
        var bestGap = -1f
        repeat(8) {
            val x = w * (0.02f + 0.96f * meteorRnd.nextFloat())
            val room = (skylineAt(x, w, h) - h * 0.12f).coerceAtLeast(h * 0.1f)
            val y = room * meteorRnd.nextFloat()
            val gap = lastMeteors.minOfOrNull { (px, py) -> hypot((x - px) / w, (y - py) / h) } ?: Float.MAX_VALUE
            if (gap > bestGap) {
                bestGap = gap
                best = x to y
            }
        }
        return best
    }

    private fun drawShootingStar(canvas: Canvas, w: Int, h: Int, dt: Float) {
        var s = shooting
        if (s == null) {
            // wie in echt: im Schnitt etwa alle 20 Sekunden eine, sehr schnell und nach einem Wimpernschlag weg
            // (0,3–0,6 s), Richtung leicht verschieden, meist schräg nach unten
            // bei Bewölkung seltener (nur durch Lücken sichtbar), bei geschlossener Decke gar nicht
            val clear = ((0.95f - cover) / 0.95f).coerceIn(0f, 1f)
            if (night > 0.6f && clear > 0f && meteorRnd.nextFloat() < dt / 20f * clear) {
                // kleiner als früher (Nutzer 22.12.2026) und über den ganzen Himmel verteilt, auch flach und steil
                val dir = if (meteorRnd.nextBoolean()) 1f else -1f
                val speed = w * (0.55f + meteorRnd.nextFloat() * 0.45f)
                val angle = 0.1f + meteorRnd.nextFloat() * 1.1f
                val from = meteorStart(w, h)
                // Helligkeit wie in echt: meist schwach, selten eine hellere (Nutzer: manche waren zu auffällig);
                // dazu passend kurzer Schweif
                val r = meteorRnd.nextFloat()
                val bright = 0.25f + 0.45f * r * r * r
                s = floatArrayOf(
                    from.first, from.second,
                    dir * speed * cos(angle), speed * sin(angle), 0f, 0.25f + meteorRnd.nextFloat() * 0.25f,
                    bright, 0.03f + 0.025f * r,
                )
                // nur am Himmel: verglüht, bevor sie der Stadt-Silhouette nahe kommt (Abstand 4 % der Höhe)
                val margin = h * 0.04f
                var t = 0f
                while (t < s[5]) {
                    val hx = s[0] + s[2] * t
                    val hy = s[1] + s[3] * t
                    if (hy > skylineAt(hx, w, h) - margin) break
                    t += 0.01f
                }
                if (t < s[5]) s[5] = t * 0.9f
                if (s[5] < 0.15f) return
                shooting = s
                lastMeteors.addLast(from)
                if (lastMeteors.size > 6) lastMeteors.removeFirst()
            } else {
                return
            }
        }
        s[4] += dt
        val life = s[5]
        if (s[4] > life) {
            shooting = null
            return
        }
        val x = s[0] + s[2] * s[4]
        val y = s[1] + s[3] * s[4]
        val fade = sin(PI * s[4] / life).toFloat()
        val tail = s[7]
        paint.shader = LinearGradient(x, y, x - s[2] * tail, y - s[3] * tail, withAlpha(Color.WHITE, (255 * s[6] * fade * (1f - cover * 0.6f)).toInt()), withAlpha(Color.WHITE, 0), Shader.TileMode.CLAMP)
        paint.strokeWidth = max(1f, h / 1200f)
        canvas.drawLine(x, y, x - s[2] * tail, y - s[3] * tail, paint)
        paint.shader = null
    }
}
