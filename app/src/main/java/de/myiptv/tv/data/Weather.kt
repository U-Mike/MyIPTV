package de.myiptv.tv.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Aktuelles Wetter für den Tageszeit-Hintergrund. */
data class Weather(
    /** WMO-Wettercode (0 = klar, 3 = bedeckt, 45 Nebel, 61 Regen, 71 Schnee, 95 Gewitter …) */
    val code: Int,
    /** Bewölkung in Prozent */
    val cloudCover: Int,
    val temperature: Double,
    /** Niederschlag der letzten Stunde in mm */
    val precipitation: Double = 0.0,
    val isDay: Boolean = true,
    /** Schneehöhe in cm im Schönfelder Hochland bei Dresden (Schönfeld, ~310 m) – Open-Meteo snow_depth; an anderen Orten 0 */
    val snowDepthCm: Double = 0.0,
    /** Schneehöhe in cm in der Stadt Dresden bzw. am gewählten Ort ([WeatherPlace]) */
    val citySnowCm: Double = 0.0,
    /** Windgeschwindigkeit in 10 m Höhe, km/h */
    val windSpeed: Double = 0.0,
    /** Windrichtung (woher der Wind kommt) in Grad: 0 = Nord, 90 = Ost, 180 = Süd, 270 = West */
    val windDirection: Double = 0.0,
) {
    /**
     * Seitlicher Wind im Bild in km/h: positiv = nach rechts. Wolken und Niederschlag richten sich nach dem
     * Sternhimmel, und der schaut nach Norden (links Westen, rechts Osten; Nutzerhinweis 18.12.2026 – vorher
     * galt Blick nach Süden): Westwind (aus 270°) treibt nach rechts, Ostwind nach links; Nord-/Südwind weht
     * in die Bildtiefe und zählt nicht seitlich. Sonne und Mond bleiben bei Blick nach Süden.
     */
    val windScreenX: Double get() = -Math.sin(Math.toRadians(windDirection)) * windSpeed

    val isRain: Boolean get() = code in 51..67 || code in 80..82 || code >= 95
    val isSnow: Boolean get() = code in 71..77 || code in 85..86
    val isFog: Boolean get() = code == 45 || code == 48
    val isStorm: Boolean get() = code >= 95
    val isDrizzle: Boolean get() = code in 51..57

    /**
     * Stärke des Niederschlags 0 (keiner) … 3 (stark): aus dem Wettercode (leicht/mäßig/stark),
     * nach oben korrigiert, wenn die gemessene Menge deutlich mehr ist.
     */
    val intensity: Int
        get() {
            if (!isRain && !isSnow) return 0
            val byCode = when (code) {
                51, 56, 61, 66, 71, 77, 80, 85 -> 1
                53, 63, 73, 81 -> 2
                else -> 3
            }
            val byAmount = when {
                precipitation >= 4.0 -> 3
                precipitation >= 1.0 -> 2
                else -> 1
            }
            return maxOf(byCode, byAmount)
        }

    /** Kurze Beschreibung, z. B. „leichter Regen“. */
    fun describe(): String = when (code) {
        0 -> if (isDay) "sonnig" else "klar"
        1 -> if (isDay) "überwiegend sonnig" else "überwiegend klar"
        2 -> "teils bewölkt"
        3 -> "bedeckt"
        45 -> "Nebel"
        48 -> "Reifnebel"
        51 -> "leichter Nieselregen"
        53 -> "Nieselregen"
        55 -> "starker Nieselregen"
        56, 57 -> "gefrierender Nieselregen"
        61 -> "leichter Regen"
        63 -> "Regen"
        65 -> "starker Regen"
        66, 67 -> "gefrierender Regen"
        71 -> "leichter Schneefall"
        73 -> "Schneefall"
        75 -> "starker Schneefall"
        77 -> "Schneegriesel"
        80 -> "leichte Regenschauer"
        81 -> "Regenschauer"
        82 -> "starke Regenschauer"
        85 -> "leichte Schneeschauer"
        86 -> "starke Schneeschauer"
        95 -> "Gewitter"
        96, 99 -> "Gewitter mit Hagel"
        else -> "wechselhaft"
    }
}

/**
 * Wetter von Open-Meteo (frei, ohne Konto) für den eingestellten Ort ([WeatherPlace], Vorgabe Dresden) – der Standort
 * des Geräts wird nicht abgefragt.
 * Das Ergebnis wird 15 Minuten wiederverwendet.
 */
object WeatherService {
    private const val URL = "https://api.open-meteo.com/v1/forecast?" +
        "current=temperature_2m,weather_code,cloud_cover,precipitation,is_day,snow_depth,wind_speed_10m,wind_direction_10m&"
    /** Schneehöhe im Hochland um Dresden (Nutzerwunsch): Schönfeld im Schönfelder Hochland, ~310 m */
    private const val SNOW_URL = "https://api.open-meteo.com/v1/forecast?latitude=51.035&longitude=13.905" +
        "&current=snow_depth&timezone=Europe%2FBerlin"
    /** wie die offene Wetterseite (REFRESH_MS): alle 10 Minuten neu */
    private const val MAX_AGE_MS = 10L * 60 * 1000

    private var last: Weather? = null
    private var lastTime = 0L
    private var place = WeatherPlace.DRESDEN

    /** Ort wechseln: der Stand des alten Orts gilt nicht mehr */
    private fun use(p: WeatherPlace) {
        if (p == place) return
        place = p
        last = null
        lastTime = 0L
    }

    /** Letzter bekannter Stand, ohne Netzabfrage. */
    val cached: Weather? get() = last

    /**
     * Frischer Stand von der Wetterseite (gleiche Open-Meteo-Abfrage für den Ort [from], „current“-Block):
     * übernehmen, damit Startseite und Wetterseite dasselbe Symbol und dieselbe Temperatur zeigen.
     * Schneehöhen (eigene Abfragen) bleiben vom letzten Stand.
     */
    fun takeFrom(c: JSONObject, from: WeatherPlace) {
        if (from != place) return
        val t = c.optDouble("temperature_2m")
        if (t.isNaN() || !c.has("weather_code")) return
        val old = last
        last = Weather(
            code = c.optInt("weather_code"),
            cloudCover = c.optInt("cloud_cover", old?.cloudCover ?: 0),
            temperature = t,
            precipitation = c.optDouble("precipitation", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            isDay = c.optInt("is_day", 1) == 1,
            windSpeed = c.optDouble("wind_speed_10m", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            windDirection = c.optDouble("wind_direction_10m", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            citySnowCm = old?.citySnowCm ?: 0.0,
            snowDepthCm = old?.snowDepthCm ?: 0.0,
        )
        // Schneehöhen noch unbekannt: beim nächsten current() regulär nachladen
        if (old != null) lastTime = System.currentTimeMillis()
    }

    suspend fun current(context: Context): Weather? {
        use(Store.weatherPlace(context))
        val p = place
        val now = System.currentTimeMillis()
        if (last != null && now - lastTime < MAX_AGE_MS) return last
        val fresh = withContext(Dispatchers.IO) {
            try {
                val c = JSONObject(Http.getString(URL + p.query)).getJSONObject("current")
                Weather(
                    code = c.optInt("weather_code"),
                    cloudCover = c.optInt("cloud_cover"),
                    temperature = c.optDouble("temperature_2m"),
                    precipitation = c.optDouble("precipitation", 0.0),
                    isDay = c.optInt("is_day", 1) == 1,
                    windSpeed = c.optDouble("wind_speed_10m", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                    windDirection = c.optDouble("wind_direction_10m", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                    citySnowCm = c.optDouble("snow_depth", 0.0).takeIf { !it.isNaN() }?.times(100) ?: 0.0,
                    snowDepthCm = if (!p.isDresden) 0.0 else runCatching {
                        JSONObject(Http.getString(SNOW_URL)).getJSONObject("current").optDouble("snow_depth", 0.0) * 100
                    }.getOrNull()?.takeIf { !it.isNaN() } ?: (last?.snowDepthCm ?: 0.0),
                )
            } catch (_: Exception) {
                null // ohne Netz: alten Stand behalten
            }
        }
        // inzwischen anderer Ort eingestellt: diese Antwort gehört noch zum alten
        if (fresh != null && p == place) {
            last = fresh
            lastTime = now
        }
        return last
    }
}
