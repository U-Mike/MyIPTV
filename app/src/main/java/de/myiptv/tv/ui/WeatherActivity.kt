package de.myiptv.tv.ui

import android.animation.ArgbEvaluator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnLayout
import androidx.lifecycle.lifecycleScope
import de.myiptv.tv.R
import de.myiptv.tv.data.Http
import de.myiptv.tv.data.HttpStatusException
import de.myiptv.tv.data.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLException
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Wetterseite für den eingestellten Ort ([de.myiptv.tv.data.WeatherPlace], Vorgabe Dresden): jetzt (mit gefühlter Temperatur, Wind, Luftfeuchte, Luftdruck), die nächsten 24 Stunden
 * als Verlauf mit Regenwahrscheinlichkeit, Niederschlagsradar der letzten Stunde (animiert) und 7 Tage mit Höchst-
 * und Tiefstwerten. Quellen: Open-Meteo (Vorhersage), RainViewer (Radar), CARTO/OpenStreetMap (Karte) – alle frei
 * und ohne Konto; abgefragt wird nur der eingestellte Ort. Zurück schließt die Seite.
 */
class WeatherActivity : AppActivity() {
    companion object {
        private const val FORECAST = "https://api.open-meteo.com/v1/forecast?" +
            "current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,is_day,wind_speed_10m," +
            "wind_direction_10m,wind_gusts_10m,pressure_msl,cloud_cover,precipitation" +
            "&hourly=temperature_2m,precipitation_probability,precipitation,weather_code,is_day&forecast_hours=24" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_sum," +
            "precipitation_probability_max,sunrise,sunset,uv_index_max,wind_speed_10m_max&forecast_days=7&"
        private const val RADAR_INDEX = "https://api.rainviewer.com/public/weather-maps.json"
        private const val ESRI = "https://services.arcgisonline.com/ArcGIS/rest/services/Canvas"

        /** Kartenausschnitt: Zoomstufe 8 ≈ 290 × 195 km um den Ort (Dresden: Sachsen, Nordböhmen) */
        private const val ZOOM = 8

        /** RainViewer liefert Radar nur bis Zoomstufe 7 (darüber „Zoom Level Not Supported“) */
        private const val RADAR_ZOOM = 7
        private const val MAP_W = 768
        private const val MAP_H = 512
        private const val RADAR_FRAMES = 7

        /** Abstand zwischen den Glas-Kacheln (dp) */
        private const val GAP = 8
        /** offene Seite: so oft Werte und Radar neu laden */
        private const val REFRESH_MS = 10L * 60 * 1000
        /** Vorhersage laden: Versuche mit Wartezeit davor – kurze Aussetzer (z. B. WLAN nach dem Aufwachen) überbrücken */
        private val RETRY_DELAYS_MS = longArrayOf(0L, 2000L, 5000L)
        /** alle Versuche gescheitert: so bald noch einmal probieren */
        private const val RETRY_MS = 30_000L
        /** zuletzt geladene Vorhersage so lange als Ersatz zeigen, wenn Open-Meteo gerade nicht antwortet */
        private const val CACHE_MAX_AGE_MS = 12L * 60 * 60 * 1000
        private const val TAG = "MyIPTV-Weather"

        /** Farbe zur Temperatur: eisblau (≤ −10°) über hellblau, weiß (10°), gelb, orange bis rot (≥ 32°) */
        fun temperatureColor(t: Float): Int {
            val stops = floatArrayOf(-10f, 0f, 10f, 18f, 25f, 32f)
            val colors = intArrayOf(
                0xFF4F8DFF.toInt(), 0xFF8FD0FF.toInt(), 0xFFF2F6FA.toInt(),
                0xFFFFE27A.toInt(), 0xFFFFA043.toInt(), 0xFFFF4B33.toInt(),
            )
            if (t <= stops.first()) return colors.first()
            if (t >= stops.last()) return colors.last()
            val i = stops.indexOfFirst { it > t } - 1
            val f = (t - stops[i]) / (stops[i + 1] - stops[i])
            return ArgbEvaluator().evaluate(f, colors[i], colors[i + 1]) as Int
        }

        fun emoji(code: Int, day: Boolean): String = when (code) {
            0 -> if (day) "☀️" else "🌙"
            1 -> if (day) "🌤" else "🌙"
            2 -> "⛅"
            3 -> "☁️"
            45, 48 -> "🌫"
            51, 53, 55, 56, 57 -> "🌦"
            61, 63, 65, 66, 67, 80, 81, 82 -> "🌧"
            71, 73, 75, 77, 85, 86 -> "🌨"
            95, 96, 99 -> "⛈"
            else -> "☁️"
        }

        /** weißes Symbol für die Wetterkachel der Startseite */
        fun icon(code: Int, day: Boolean): Int = when (code) {
            0 -> if (day) R.drawable.ic_wx_sun else R.drawable.ic_wx_moon
            1 -> if (day) R.drawable.ic_wx_partly else R.drawable.ic_wx_moon
            2 -> if (day) R.drawable.ic_wx_partly else R.drawable.ic_wx_partly_night
            45, 48 -> R.drawable.ic_wx_fog
            51, 53, 55, 56, 57 -> R.drawable.ic_wx_drizzle
            61, 63, 65, 66, 67, 80, 81, 82 -> R.drawable.ic_wx_rain
            71, 73, 75, 77, 85, 86 -> R.drawable.ic_wx_snow
            95, 96, 99 -> R.drawable.ic_wx_storm
            else -> R.drawable.ic_wx_cloud
        }

        fun describe(code: Int, day: Boolean): String =
            de.myiptv.tv.data.Weather(code, 0, 0.0, isDay = day).describe().replaceFirstChar { it.uppercase() }

        private fun compass(deg: Double): String =
            arrayOf("N", "NO", "O", "SO", "S", "SW", "W", "NW")[(((deg % 360) + 382.5) / 45).toInt() % 8]
    }

    class Hour(val label: String, val temp: Float, val prob: Int, val mm: Float, val code: Int, val day: Boolean)

    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    /** ändert sich nicht, solange die Seite offen ist (Einstellungen nur auf der Startseite) */
    private val place by lazy { Store.weatherPlace(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var radarFrames: List<Pair<Long, Bitmap>> = emptyList()
    private var radarIndex = 0
    private lateinit var radarImage: ImageView
    private lateinit var radarLabel: TextView
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.GERMANY)

    private val radarTick = object : Runnable {
        override fun run() {
            if (radarFrames.isEmpty()) return
            radarIndex = (radarIndex + 1) % radarFrames.size
            showRadarFrame()
            // auf dem neuesten Bild etwas länger stehen bleiben
            handler.postDelayed(this, if (radarIndex == radarFrames.size - 1) 2500L else 600L)
        }
    }

    private val d get() = resources.displayMetrics.density

    /** Glas-Kacheln: im 3D-Modus abgedunkelt – dahinter liegt der Himmel und schien zu stark durch (Nutzer) */
    private val glassRes get() = if (Stereo.enabled(this)) R.drawable.glass_panel_dark else R.drawable.glass_panel
    private fun dp(v: Int) = (v * d).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        root.setBackgroundResource(R.drawable.app_bg)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(16), dp(28), dp(12))
        }
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        status = text("Wetterdaten werden geladen …", 18f, Color.WHITE).apply { gravity = Gravity.CENTER }
        root.addView(status, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        load()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun text(s: CharSequence, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(3f, 0f, 1f, 0x99000000.toInt())
    }

    /** Bleibt die Seite offen, alle 10 Minuten neu laden (Werte und Radar; RainViewer liefert alle 10 Min.) */
    private val refresh = Runnable { load() }

    /** „Stand hh:mm“ oben rechts – bei fehlender Verbindung mit Hinweis */
    private var standLabel: TextView? = null
    private var standTime = 0L

    /** letzte erfolgreich geladene Vorhersage (Rohtext), Ersatz bei kurzen Aussetzern von Netz oder Server */
    private val forecastCache get() = File(cacheDir, "weather_${place.key}.json")

    private fun load() {
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, REFRESH_MS)
        lifecycleScope.launch {
            // beim Öffnen sofort den zuletzt geladenen Stand zeigen (höchstens 12 h alt), frisch geladen wird gleich danach
            if (content.childCount == 0) {
                withContext(Dispatchers.IO) { cachedForecast() }?.let { (json, time) -> show(json, time, fresh = false) }
            }
            val (json, reason) = fetchForecast()
            if (json != null) {
                show(json, System.currentTimeMillis(), fresh = true)
            } else {
                // Netz oder Server gerade gestört (Nutzer 18.12.2026: Meldung trotz WLAN): alten Stand stehen lassen
                // und in 30 s erneut versuchen statt erst beim nächsten Öffnen
                handler.removeCallbacks(refresh)
                handler.postDelayed(refresh, RETRY_MS)
                if (content.childCount == 0) {
                    status.text = "Wetterdaten konnten nicht geladen werden" + (reason?.let { "\n($it)" } ?: "") +
                        "\nNeuer Versuch in 30 Sekunden …"
                    return@launch
                }
                standLabel?.text = "Stand " + clockFmt.format(Date(standTime)) + " · keine Verbindung"
            }
            // Radar dauert länger (viele Kartenkacheln) – kommt nach
            val frames = withContext(Dispatchers.IO) { runCatching { loadRadar() }.getOrDefault(emptyList()) }
            if (frames.isEmpty()) {
                if (radarFrames.isEmpty()) radarLabel.text = "Radar nicht verfügbar"
                return@launch
            }
            handler.removeCallbacks(radarTick)
            radarFrames = frames
            radarIndex = frames.size - 1
            showRadarFrame()
            handler.postDelayed(radarTick, 2500L)
        }
    }

    /**
     * Vorhersage laden, bei Fehler bis zu dreimal (gleich, nach 2 s, nach 5 s). Ergebnis: Vorhersage oder null mit
     * kurzem Grund für die Meldung (DNS, Zeitüberschreitung, HTTP-Code …), der auch ins Protokoll geht.
     */
    private suspend fun fetchForecast(): Pair<JSONObject?, String?> = withContext(Dispatchers.IO) {
        var reason: String? = null
        for (wait in RETRY_DELAYS_MS) {
            if (wait > 0) delay(wait)
            try {
                val text = Http.getString(FORECAST + place.query)
                val json = JSONObject(text)
                runCatching { forecastCache.writeText(text) }
                return@withContext json to null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reason = when (e) {
                    is UnknownHostException -> "Server nicht gefunden"
                    is SocketTimeoutException -> "Zeitüberschreitung"
                    is HttpStatusException -> "Server antwortet mit HTTP ${e.code}"
                    is SSLException -> "sichere Verbindung fehlgeschlagen"
                    else -> e.javaClass.simpleName
                }
                Log.w(TAG, "Vorhersage nicht geladen: $reason", e)
            }
        }
        null to reason
    }

    /** zuletzt geladene Vorhersage mit ihrem Zeitpunkt, wenn höchstens [CACHE_MAX_AGE_MS] alt */
    private fun cachedForecast(): Pair<JSONObject, Long>? = runCatching {
        val f = forecastCache
        val time = f.lastModified()
        if (!f.exists() || System.currentTimeMillis() - time > CACHE_MAX_AGE_MS) null
        else JSONObject(f.readText()) to time
    }.getOrNull()

    /** Seite neu aufbauen; das bisherige Radar läuft im neuen Feld weiter, bis die neuen Bilder da sind */
    private fun show(json: JSONObject, time: Long, fresh: Boolean) {
        status.visibility = View.GONE
        handler.removeCallbacks(radarTick)
        content.removeAllViews()
        build(json, time, fresh)
        if (radarFrames.isNotEmpty()) {
            radarIndex = radarIndex.coerceAtMost(radarFrames.size - 1)
            showRadarFrame()
            handler.postDelayed(radarTick, 600L)
        }
    }

    // ---------------------------------------------------------------- Aufbau

    /** [time] = Stand der Daten; [fresh] = gerade geladen (nur dann gilt er auch für die Startseite) */
    private fun build(json: JSONObject, time: Long, fresh: Boolean) {
        val cur = json.getJSONObject("current")
        // gleicher Stand auf der Startseite (Kachel, Ruheansicht, Himmel) – nicht mit einer alten Vorhersage
        if (fresh) de.myiptv.tv.data.WeatherService.takeFrom(cur, place)
        standTime = time
        val daily = json.getJSONObject("daily")
        val temp = cur.optDouble("temperature_2m").toFloat()
        val isDay = cur.optInt("is_day", 1) == 1
        val code = cur.optInt("weather_code")

        // Kopfzeile
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        head.addView(text("Wetter in ${place.name}", 16f, 0xFF9AA4AF.toInt()), LinearLayout.LayoutParams(0, -2, 1f))
        val stand = text("Stand " + clockFmt.format(Date(time)), 16f, 0xFF9AA4AF.toInt())
        standLabel = stand
        head.addView(stand)
        content.addView(head)

        // jetzt: links eine große Glas-Kachel mit Symbol, Temperatur und Beschreibung, rechts 12 kleine
        // Glas-Kacheln mit den Werten für heute (6 × 2)
        val now = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // feste Breite: die Kachel bleibt gleich groß, egal ob 3° oder −12°; Inhalt waagerecht und senkrecht mittig
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(glassRes)
            setPadding(dp(8), dp(4), dp(8), dp(6))
        }
        val big = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        big.addView(text(emoji(code, isDay), 36f, Color.WHITE).apply { includeFontPadding = false })
        big.addView(
            text("${temp.roundToInt()}°", 44f, temperatureColor(temp), bold = true).apply { includeFontPadding = false },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) },
        )
        left.addView(big, LinearLayout.LayoutParams(-1, -2))
        left.addView(text(describe(code, isDay), 20f, Color.WHITE, bold = true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2))
        now.addView(left, LinearLayout.LayoutParams(dp(200), -1).apply { marginEnd = dp(GAP) })

        val max0 = daily.getJSONArray("temperature_2m_max").optDouble(0).toFloat()
        val min0 = daily.getJSONArray("temperature_2m_min").optDouble(0).toFloat()
        val feels = cur.optDouble("apparent_temperature").toFloat()
        val sum0 = daily.getJSONArray("precipitation_sum").optDouble(0, 0.0)
        val prob0 = daily.getJSONArray("precipitation_probability_max").optInt(0)
        val dim = 0xFFD6DCE3.toInt()
        val blue = 0xFF8FC1FF.toInt()
        // nur Symbole aus älteren Unicode-Versionen – Fire OS 6 (Android 7.1) kennt neuere nicht
        val stats = listOf(
            Stat("⬆", "${max0.roundToInt()}°", "Höchstwert", temperatureColor(max0)),
            Stat("⬇", "${min0.roundToInt()}°", "Tiefstwert", temperatureColor(min0)),
            Stat("🌡", "${feels.roundToInt()}°", "gefühlt", temperatureColor(feels)),
            Stat("🍃", "${cur.optDouble("wind_speed_10m").roundToInt()} km/h", "Wind aus " + compass(cur.optDouble("wind_direction_10m")), dim),
            Stat("🌬", "${cur.optDouble("wind_gusts_10m").roundToInt()} km/h", "Böen", dim),
            Stat("☔", if (sum0 >= 0.1) String.format(Locale.GERMANY, "%.1f mm", sum0) else "$prob0 %",
                if (sum0 >= 0.1) "Regen ($prob0 %)" else "Regen", blue),
            Stat("💧", "${cur.optInt("relative_humidity_2m")} %", "Luftfeuchte", blue),
            Stat("☁", "${cur.optInt("cloud_cover")} %", "Bewölkung", dim),
            Stat("⏲", "${cur.optDouble("pressure_msl").roundToInt()}", "hPa", dim),
            Stat("🌅", daily.getJSONArray("sunrise").optString(0).takeLast(5), "Aufgang", 0xFFFFD27A.toInt()),
            Stat("🌇", daily.getJSONArray("sunset").optString(0).takeLast(5), "Untergang", 0xFFFFA86B.toInt()),
            Stat("☀", "${daily.getJSONArray("uv_index_max").optDouble(0).roundToInt()}", "UV-Index", 0xFFFFE27A.toInt()),
        )
        // eine große Glas-Kachel mit 6 × 2 gleich breiten, mittig ausgerichteten Feldern, getrennt durch dünne
        // senkrechte und waagerechte Linien; sie endet an der rechten Linie
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(glassRes)
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        for (r in 0 until 2) {
            if (r > 0) grid.addView(divider(), LinearLayout.LayoutParams(-1, 1).apply { setMargins(dp(8), dp(5), dp(8), dp(5)) })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 6) {
                if (c > 0) row.addView(divider(), LinearLayout.LayoutParams(1, -1).apply { setMargins(0, dp(4), 0, dp(4)) })
                row.addView(statView(stats[r * 6 + c]), LinearLayout.LayoutParams(0, -2, 1f))
            }
            grid.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        now.addView(grid, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(now, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // nächste 24 Stunden in einer eigenen Glas-Kachel
        val chartBox = FrameLayout(this).apply {
            setBackgroundResource(glassRes)
            setPadding(dp(14), dp(6), dp(14), dp(4))
        }
        chartBox.addView(HourlyChart(this, hours(json)), FrameLayout.LayoutParams(-1, dp(118)))
        content.addView(chartBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(GAP) })

        // unten: Radar links, 7 Tage rechts
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // Radar so groß wie möglich: ganze Höhe bis zum unteren Rand, Breite im Seitenverhältnis des Kartenbilds;
        // Uhrzeit des Bildes oben links und Quellen unten rechts direkt im Bild
        // Radarbild in einer Glas-Kachel; das Bild selbst mit abgerundeten Ecken zugeschnitten, so dass es genau
        // in den Rahmen passt und nirgends übersteht
        // Bild füllt die Kachel ganz aus (Ecken mit demselben Radius); der Glasrand liegt als Vordergrund darüber,
        // damit er vollständig zu sehen ist
        val radarFrame = FrameLayout(this).apply {
            foreground = getDrawable(R.drawable.glass_border)
        }
        val radarBox = FrameLayout(this).apply {
            setBackgroundColor(0xFF1B2230.toInt())
            val r = dp(16).toFloat()
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
            clipToOutline = true
        }
        radarFrame.addView(radarBox, FrameLayout.LayoutParams(-1, -1))
        radarImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY }
        radarBox.addView(radarImage, FrameLayout.LayoutParams(-1, -1))
        // Uhrzeit ohne Kasten, leicht durchscheinend mit dunkler Kontur – lesbar, verdeckt aber kaum Karte
        radarLabel = text("Radar wird geladen …", 13f, 0xD9FFFFFF.toInt(), bold = true).apply {
            setShadowLayer(4f, 0f, 1f, 0xCC000000.toInt())
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        radarBox.addView(radarLabel, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        bottom.addView(radarFrame, LinearLayout.LayoutParams(dp(330), -1))
        // 7 Tage in einer Glas-Kachel über den ganzen Platz rechts neben dem Radar bis zum unteren Rand
        bottom.addView(days(daily), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(GAP) })
        content.addView(bottom, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(GAP) })
        bottom.doOnLayout {
            // Bild im Seitenverhältnis der Karte
            val w = bottom.height * MAP_W / MAP_H
            if (w > 0 && radarFrame.layoutParams.width != w) {
                radarFrame.layoutParams = radarFrame.layoutParams.apply { width = w }
            }
        }
    }

    /** Ein Wert im Raster oben rechts: Symbol und Wert nebeneinander, darunter klein die Bezeichnung */
    private class Stat(val icon: String, val value: String, val label: String, val color: Int)

    /** dünne helle Trennlinie (Breite bzw. Höhe 1 px über die LayoutParams) */
    private fun divider() = View(this).apply { setBackgroundColor(0x33FFFFFF) }

    /** Ein Feld in der Werte-Kachel: Symbol und Wert nebeneinander, darunter klein die Bezeichnung – mittig */
    private fun statView(s: Stat): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        // wrap_content, sonst füllt die Zeile die ganze Breite und steht links
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        top.addView(text(s.icon, 16f, s.color))
        top.addView(
            text(s.value, 18f, s.color, bold = true).apply { maxLines = 1 },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(5) },
        )
        box.addView(top, LinearLayout.LayoutParams(-2, -2))
        box.addView(text(s.label, 12f, 0xFFB0B9C3.toInt()).apply { maxLines = 1 }, LinearLayout.LayoutParams(-2, -2))
        return box
    }

    private fun hours(json: JSONObject): List<Hour> {
        val h = json.getJSONObject("hourly")
        val time = h.getJSONArray("time")
        val t = h.getJSONArray("temperature_2m")
        val p = h.getJSONArray("precipitation_probability")
        val mm = h.getJSONArray("precipitation")
        val c = h.getJSONArray("weather_code")
        val day = h.getJSONArray("is_day")
        return (0 until time.length()).map { i ->
            Hour(
                label = time.optString(i).substring(11, 13),
                temp = t.optDouble(i).toFloat(),
                prob = p.optInt(i),
                mm = mm.optDouble(i, 0.0).toFloat(),
                code = c.optInt(i),
                day = day.optInt(i, 1) == 1,
            )
        }
    }

    /**
     * 7 Tage: Wochentag, Symbol, Höchst-/Tiefstwert (farbig), Niederschlag und Wind. Die Zeilen teilen sich die
     * ganze Höhe, die Spalten die ganze Breite; jede zweite Zeile leicht hinterlegt, damit man sie gut auseinanderhält.
     */
    private fun days(daily: JSONObject): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(glassRes)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val dates = daily.getJSONArray("time")
        val parse = SimpleDateFormat("yyyy-MM-dd", Locale.GERMANY)
        val fmt = SimpleDateFormat("EE dd.MM.", Locale.GERMANY)
        for (i in 0 until dates.length()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val name = if (i == 0) "Heute" else runCatching { fmt.format(parse.parse(dates.optString(i))!!) }.getOrDefault("")
            val max = daily.getJSONArray("temperature_2m_max").optDouble(i).toFloat()
            val min = daily.getJSONArray("temperature_2m_min").optDouble(i).toFloat()
            val sum = daily.getJSONArray("precipitation_sum").optDouble(i, 0.0)
            val prob = daily.getJSONArray("precipitation_probability_max").optInt(i)
            val wind = daily.getJSONArray("wind_speed_10m_max").optDouble(i).roundToInt()
            // dünne Trennlinie zwischen den Tagen (passt besser zur abgerundeten Kachel als farbige Streifen)
            if (i > 0) box.addView(View(this).apply { setBackgroundColor(0x33FFFFFF) }, LinearLayout.LayoutParams(-1, 1).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            })
            row.setPadding(dp(10), 0, dp(10), 0)
            // alles einzeilig; Spaltenbreiten so verteilt, dass auch „12,5 mm“ und „35 km/h“ passen
            fun cell(s: String, sp: Float, color: Int, weight: Float, bold: Boolean = false, end: Boolean = false) {
                row.addView(
                    text(s, sp, color, bold).apply {
                        maxLines = 1
                        if (end) gravity = Gravity.END
                    },
                    LinearLayout.LayoutParams(0, -2, weight),
                )
            }
            cell(name, 16f, Color.WHITE, 1.25f, bold = i == 0)
            cell(emoji(daily.getJSONArray("weather_code").optInt(i), true), 18f, Color.WHITE, 0.55f)
            cell("↑ ${max.roundToInt()}°", 17f, temperatureColor(max), 0.85f, bold = true)
            cell("↓ ${min.roundToInt()}°", 17f, temperatureColor(min), 0.85f)
            val rain = if (sum >= 0.1) String.format(Locale.GERMANY, "💧 %.1f mm", sum) else "💧 –"
            cell(rain, 14f, 0xFF8FC1FF.toInt(), 1.15f)
            cell("$prob %", 14f, 0xFF8FC1FF.toInt(), 0.65f, end = true)
            // „💨“ sieht auf dem Fire TV wie eine Wolke aus – daher Text
            cell("$wind km/h", 14f, 0xFFD6DCE3.toInt(), 1.0f, end = true)
            box.addView(row, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        return box
    }

    // ---------------------------------------------------------------- Radar

    private fun showRadarFrame() {
        val (time, bmp) = radarFrames.getOrNull(radarIndex) ?: return
        radarImage.setImageBitmap(bmp)
        val newest = radarIndex == radarFrames.size - 1
        radarLabel.text = clockFmt.format(Date(time)) + " Uhr" + if (newest) "  ·  aktuell" else ""
    }

    private fun tile(url: String): Bitmap? = runCatching {
        val c = Http.open(url)
        try {
            c.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    /**
     * Linke obere Ecke des Ausschnitts in Pixeln der Kartenzoomstufe [ZOOM] (der Ort in der Mitte) und die
     * Kacheln, die ihn abdecken – bei [size] Pixeln je Kachel (512 für die doppelt vergrößerten Radarkacheln)
     */
    private fun origin(): Pair<Double, Double> {
        val n = 1 shl ZOOM
        val gx = (place.lon + 180.0) / 360.0 * n * 256
        val latR = Math.toRadians(place.lat)
        val gy = (1 - ln(tan(latR) + 1 / cos(latR)) / PI) / 2 * n * 256
        return (gx - MAP_W / 2) to (gy - MAP_H / 2)
    }

    private fun tiles(ox: Double, oy: Double, size: Int): List<Pair<Int, Int>> {
        val list = ArrayList<Pair<Int, Int>>()
        for (tx in floor(ox / size).toInt()..floor((ox + MAP_W - 1) / size).toInt()) {
            for (ty in floor(oy / size).toInt()..floor((oy + MAP_H - 1) / size).toInt()) list += tx to ty
        }
        return list
    }

    /** Kachelspalte, auch über die Datumsgrenze hinweg */
    private fun column(x: Int, zoom: Int) = x.mod(1 shl zoom)

    /** Karte einmal laden, dann für jedes Radarbild die Niederschlagskacheln darüberlegen */
    private suspend fun loadRadar(): List<Pair<Long, Bitmap>> = coroutineScope {
        val maps = JSONObject(Http.getString(RADAR_INDEX))
        val host = maps.getString("host")
        val past = maps.getJSONObject("radar").getJSONArray("past")
        val frames = (maxOf(0, past.length() - RADAR_FRAMES) until past.length()).map { past.getJSONObject(it) }
        val (ox, oy) = origin()
        val list = tiles(ox, oy, 256)
        // Radar gibt es nur bis Zoomstufe 7: eine Stufe gröber laden und doppelt so groß zeichnen
        val scale = 1 shl (ZOOM - RADAR_ZOOM)
        val radarSize = 256 * scale
        val radarTiles = tiles(ox, oy, radarSize)
        val base = Bitmap.createBitmap(MAP_W, MAP_H, Bitmap.Config.ARGB_8888)
        val bc = Canvas(base)
        bc.drawColor(0xFF1B2230.toInt())
        // Esri „Dark Gray Canvas“: frei ohne Schlüssel (CARTO verlangt inzwischen einen); Reihenfolge z/y/x
        list.map { (x, y) -> async(Dispatchers.IO) { Triple(x, y, tile("$ESRI/World_Dark_Gray_Base/MapServer/tile/$ZOOM/$y/${column(x, ZOOM)}")) } }
            .awaitAll()
            .forEach { (x, y, b) -> b?.let { bc.drawBitmap(it, (x * 256 - ox).toFloat(), (y * 256 - oy).toFloat(), null) } }
        // Ortsnamen und Grenzen – kommen über das Radar, damit sie lesbar bleiben
        val labels = list.map { (x, y) ->
            async(Dispatchers.IO) { Triple(x, y, tile("$ESRI/World_Dark_Gray_Reference/MapServer/tile/$ZOOM/$y/${column(x, ZOOM)}")) }
        }.awaitAll()
        val overlay = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 215 }
        val dst = android.graphics.RectF()
        val out = frames.map { f ->
            val path = f.getString("path")
            val bmp = base.copy(Bitmap.Config.ARGB_8888, true)
            val c = Canvas(bmp)
            radarTiles.map { (x, y) -> async(Dispatchers.IO) { Triple(x, y, tile("$host$path/256/$RADAR_ZOOM/${column(x, RADAR_ZOOM)}/$y/2/1_1.png")) } }
                .awaitAll()
                .forEach { (x, y, b) ->
                    b?.let {
                        val l = (x * radarSize - ox).toFloat()
                        val t = (y * radarSize - oy).toFloat()
                        dst.set(l, t, l + radarSize, t + radarSize)
                        c.drawBitmap(it, null, dst, overlay)
                    }
                }
            labels.forEach { (x, y, b) -> b?.let { c.drawBitmap(it, (x * 256 - ox).toFloat(), (y * 256 - oy).toFloat(), null) } }
            // kleiner roter Punkt direkt unter dem Ortsnamen der Karte
            marker(c)
            f.getLong("time") * 1000 to bmp
        }
        out
    }

    /**
     * Kleiner roter Punkt unter dem Ortsnamen: Die Karte schreibt den Namen (z. B. „Dresden“) mittig auf die Stadt (Bildmitte),
     * die Schrift reicht etwa 7 Bildpunkte nach unten – der Punkt sitzt knapp darunter.
     */
    private fun marker(c: Canvas) {
        val cx = MAP_W / 2f
        val cy = MAP_H / 2f + 13f
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0xCC000000.toInt()
        c.drawCircle(cx, cy, 5f, p)
        p.color = 0xFFE53935.toInt()
        c.drawCircle(cx, cy, 3.6f, p)
    }

    // ---------------------------------------------------------------- 24-Stunden-Verlauf

    /** Je Stunde: Uhrzeit, Symbol, Temperaturkurve (farbig) und darunter die Regenwahrscheinlichkeit als Balken */
    private class HourlyChart(context: Context, private val hours: List<Hour>) : View(context) {
        private val d = resources.displayMetrics.density
        private fun sp(v: Float) = android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
        private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF9AA4AF.toInt()
            textSize = sp(12f)
            textAlign = Paint.Align.CENTER
        }
        private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sp(16f)
            textAlign = Paint.Align.CENTER
        }
        private val tempText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sp(14f)
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(3f, 0f, 1f, 0x99000000.toInt())
        }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3 * d
            strokeCap = Paint.Cap.ROUND
        }
        private val bar = Paint().apply { color = 0xFF3A8DFF.toInt() }
        private val barBg = Paint().apply { color = 0x22FFFFFF }

        override fun onDraw(canvas: Canvas) {
            if (hours.isEmpty()) return
            val w = width.toFloat()
            // erster Balken beginnt genau links, letzter endet genau rechts (gleiche Linien wie der Rest der Seite)
            val step = w / (hours.size - 0.4f)
            val bw = step * 0.6f
            fun cxOf(i: Int) = bw / 2 + step * i
            val tMin = hours.minOf { it.temp }
            val tMax = hours.maxOf { it.temp }
            val span = (tMax - tMin).coerceAtLeast(1f)
            val curveTop = 50 * d
            val curveBottom = 72 * d
            fun yOf(t: Float) = curveBottom - (t - tMin) / span * (curveBottom - curveTop)
            val barTop = 82 * d
            val barBottom = 101 * d
            for ((i, h) in hours.withIndex()) {
                val cx = cxOf(i)
                canvas.drawText(h.label, cx, 12 * d, small)
                if (i % 2 == 0) canvas.drawText(emoji(h.code, h.day), cx, 32 * d, icon)
                // Linie zur nächsten Stunde in der Farbe ihrer Temperatur
                hours.getOrNull(i + 1)?.let { n ->
                    line.color = temperatureColor((h.temp + n.temp) / 2)
                    canvas.drawLine(cx, yOf(h.temp), cxOf(i + 1), yOf(n.temp), line)
                }
                if (i % 2 == 0) {
                    tempText.color = temperatureColor(h.temp)
                    canvas.drawText("${h.temp.roundToInt()}°", cx, yOf(h.temp) - 7 * d, tempText)
                }
                // Regenwahrscheinlichkeit
                canvas.drawRect(cx - bw / 2, barTop, cx + bw / 2, barBottom, barBg)
                if (h.prob > 0) {
                    bar.alpha = (90 + h.prob * 165 / 100).coerceAtMost(255)
                    canvas.drawRect(cx - bw / 2, barBottom - (barBottom - barTop) * h.prob / 100f, cx + bw / 2, barBottom, bar)
                }
                if (h.prob >= 10) canvas.drawText("${h.prob}%", cx, barBottom + 13 * d, small)
            }
        }
    }
}
