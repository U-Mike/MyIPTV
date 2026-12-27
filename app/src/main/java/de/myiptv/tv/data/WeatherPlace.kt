package de.myiptv.tv.data

import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.abs

/**
 * Ort für das Wetter (Einstellungen → Darstellung, Nutzerwunsch 26.12.2026), nur dieses Gerät; Vorgabe Dresden.
 * Er gilt für Wetterkachel, Wetterseite, Radar und den Himmel der Startseite: Wetter, Sonne, Mond, Planeten, Sterne.
 * Das Bild bleibt Dresden, außer der Ort hat ein eigenes ([scene]).
 */
data class WeatherPlace(
    val name: String,
    /** Landkreis, Land – zum Unterscheiden gleichnamiger Orte */
    val region: String,
    val lat: Double,
    val lon: Double,
) {
    val isDresden: Boolean get() = this == DRESDEN

    /** Ort mit eigenem Bild auf der Startseite (`SkyView.SCENES`), sonst null = Dresden */
    val scene: String? get() = PICTURED.firstOrNull { (p, _) -> abs(lat - p.lat) < 0.03 && abs(lon - p.lon) < 0.04 }?.second

    /** Ort und Zeitzone für die Abfragen bei Open-Meteo (Zeiten kommen in der Ortszeit) */
    val query: String get() = String.format(Locale.US, "latitude=%.4f&longitude=%.4f&timezone=auto", lat, lon)

    /** Teil des Dateinamens der gemerkten Vorhersage, je Ort eine eigene */
    val key: String get() = String.format(Locale.US, "%.4f_%.4f", lat, lon)

    fun toJson(): String = JSONObject().put("name", name).put("region", region).put("lat", lat).put("lon", lon).toString()

    companion object {
        val DRESDEN = WeatherPlace("Dresden", "Sachsen, Deutschland", 51.05, 13.74)

        /**
         * Orte mit eigenem Hintergrundbild und Schlüssel ihrer Bilder in `SkyView.SCENES` – stehen im Menü zur Auswahl
         * (Nutzerwunsch 27.12.2026). Neuer Ort: hier und in SCENES eintragen, iOS `Place.pictured`.
         */
        val PICTURED: List<Pair<WeatherPlace, String?>> = listOf(
            DRESDEN to null,
            WeatherPlace("Wehrsdorf", "Sachsen, Deutschland", 51.0548, 14.3875) to "wehrsdorf",
        )
        private const val SEARCH = "https://geocoding-api.open-meteo.com/v1/search?count=50&language=de&format=json&name="
        private const val MAX_HITS = 12

        fun fromJson(text: String?): WeatherPlace? = runCatching {
            val o = JSONObject(text ?: return null)
            WeatherPlace(o.getString("name"), o.optString("region"), o.getDouble("lat"), o.getDouble("lon"))
        }.getOrNull()

        /** Orte zu einem Namen, deutsche und große zuerst; wirft bei Netzfehlern. Nicht im Hauptthread aufrufen. */
        fun search(name: String): List<WeatherPlace> = parse(Http.getString(SEARCH + URLEncoder.encode(name.trim(), "UTF-8"), 15000))

        fun parse(json: String): List<WeatherPlace> {
            val a = JSONObject(json).optJSONArray("results") ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
                .filter { it.has("latitude") && it.has("longitude") && it.optString("name").isNotEmpty() }
                .sortedByDescending {
                    val people = it.optLong("population")
                    if (it.optString("country_code") == "DE") people * 10 + 5000 else people
                }
                .map { o ->
                    val n = o.getString("name")
                    val p = WeatherPlace(
                        n, listOf("admin3", "admin1", "country").map { o.optString(it) }.filter { it.isNotEmpty() && it != n }.distinct().joinToString(", "),
                        o.getDouble("latitude"), o.getDouble("longitude"),
                    )
                    // Dresden aus der Suche = die Vorgabe (mit Hochland-Schnee)
                    if (n == DRESDEN.name && abs(p.lat - DRESDEN.lat) < 0.03 && abs(p.lon - DRESDEN.lon) < 0.03) DRESDEN else p
                }
                .distinct().take(MAX_HITS)
        }
    }
}
