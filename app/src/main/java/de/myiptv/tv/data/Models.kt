package de.myiptv.tv.data

import org.json.JSONObject

enum class Kind { LIVE, MOVIE, SERIES }

enum class ProfileType { XTREAM, M3U }

data class Profile(
    val name: String,
    val type: ProfileType,
    val url: String,
    val user: String = "",
    val pass: String = ""
) {
    val key: String get() = "${type.name}|$url|$user"

    /** Kurzer, unkritischer Bezeichner für Einstellungs-Schlüssel (enthält keine Zugangsdaten). */
    val hash: String get() = key.hashCode().toString()

    /**
     * Passwort (und bei M3U die Adresse, die oft Zugangsdaten enthält) werden verschlüsselt abgelegt.
     * Klappt der Keystore nicht, bleibt als Rückfall der Klartext.
     */
    fun toJson(): JSONObject {
        val o = JSONObject().put("name", name).put("type", type.name).put("user", user)
        val encUrl = if (type == ProfileType.M3U) Crypto.encrypt(url) else null
        if (encUrl != null) o.put("urlEnc", encUrl) else o.put("url", url)
        if (pass.isNotEmpty()) {
            val encPass = Crypto.encrypt(pass)
            if (encPass != null) o.put("passEnc", encPass) else o.put("pass", pass)
        }
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): Profile {
            val urlEnc = o.optString("urlEnc")
            val passEnc = o.optString("passEnc")
            val url = (if (urlEnc.isNotEmpty()) Crypto.decrypt(urlEnc) else null) ?: o.optString("url")
            val pass = (if (passEnc.isNotEmpty()) Crypto.decrypt(passEnc) else null) ?: o.optString("pass")
            return Profile(
                o.optString("name"),
                runCatching { ProfileType.valueOf(o.optString("type")) }.getOrDefault(ProfileType.XTREAM),
                url,
                o.optString("user"),
                pass
            )
        }
    }
}

data class Category(val id: String, val name: String)

/**
 * Ein Eintrag in einer Liste: Sender, Film, Episode oder (folder = true) eine Serie,
 * deren Episoden erst noch geladen werden.
 *
 * Bei Xtream-Einträgen bleibt [url] leer: Die Adresse wird erst beim Abspielen aus dem Profil
 * gebaut (siehe Source.streamUrl). So stehen keine Passwörter in Favoriten, und ein geändertes
 * Passwort macht Favoriten nicht unbrauchbar. Bei M3U und lokalen Dateien steht die Adresse in [url].
 */
data class StreamItem(
    val kind: Kind,
    val id: String,
    val name: String,
    val icon: String = "",
    val url: String = "",
    val folder: Boolean = false,
    val group: String = "",
    val ext: String = "",
    /** Bewertung vom Anbieter (meist 0–10), leer wenn unbekannt. */
    val rating: String = "",
    /** vom Anbieter als Erwachseneninhalt markiert (wird nicht gespeichert, nur für die Suche) */
    val adult: Boolean = false,
    /** Zeitpunkt, an dem der Anbieter den Eintrag eingestellt hat (Unix-Sekunden, 0 = unbekannt) – zum Sortieren */
    val added: Long = 0L,
    /** Erscheinungsjahr laut Anbieter (0 = unbekannt) */
    val year: Int = 0,
    /** Genre(s) laut Anbieter, z. B. „Drama, Krimi“ (bei Serien schon in der Liste, bei Filmen aus den Details) */
    val genre: String = "",
) {
    /** Erscheinungsjahr: vom Anbieter, sonst aus dem Titel („… - 2024“, „… (2024)“); 0 = unbekannt */
    // einmal je Eintrag berechnet – beim Sortieren tausender Filme würde sonst bei jedem Vergleich der Titel gelesen
    val releaseYear: Int by lazy(LazyThreadSafetyMode.PUBLICATION) { if (year > 0) year else Titles.yearOf(name) }

    /** Titel für die Anzeige: bei Filmen/Serien ohne vorangestelltes Kürzel „(DE-)“ und ohne „- 2026“ am Ende */
    val displayName: String get() = if (kind == Kind.LIVE) Titles.stripCountry(name) else Titles.clean(name)

    /** Serien (Ordner) und Episoden haben getrennte Nummernkreise – deshalb gehört "folder" in den Schlüssel. */
    val favKey: String get() = kind.name + (if (folder) ":F:" else ":E:") + id

    fun toJson(): JSONObject = JSONObject()
        .put("kind", kind.name).put("id", id).put("name", name).put("icon", icon)
        .put("url", url).put("folder", folder).put("group", group).put("ext", ext).put("rating", rating).put("added", added)
        .put("year", year).put("genre", genre)

    companion object {
        fun fromJson(o: JSONObject): StreamItem {
            val url = o.optString("url")
            var ext = o.optString("ext")
            if (ext.isEmpty() && url.isNotEmpty()) {
                // ältere Favoriten: Endung aus der damals gespeicherten Adresse übernehmen
                val e = url.substringBefore('?').substringAfterLast('.', "")
                if (e.length in 2..4 && e.all { it.isLetterOrDigit() }) ext = e
            }
            return StreamItem(
                runCatching { Kind.valueOf(o.optString("kind")) }.getOrDefault(Kind.LIVE),
                o.optString("id"),
                o.optString("name"),
                o.optString("icon"),
                url,
                o.optBoolean("folder"),
                o.optString("group"),
                ext,
                o.optString("rating"),
                added = o.optLong("added"),
                year = o.optInt("year"),
                genre = o.optString("genre"),
            )
        }
    }
}

/** Titel für die Anzeige aufräumen. */
object Titles {
    // „(DE-) “, „[DE] “, „(V|DE) “ am Anfang
    private val PREFIX = Regex("^\\s*[(\\[][^)\\]]{1,12}[)\\]]\\s*[-–:|]?\\s*")

    /** „ - 2026“, „ (2026)“ am Ende – nur mit Trennzeichen, damit z. B. „Blade Runner 2049“ bleibt */
    private val YEAR = Regex("\\s*(?:[-–]\\s*|[(\\[])(?:19|20)\\d{2}[)\\]]?\\s*$")

    // Live-TV: „DE: “, „DE “, „DE | “, „DE - “ am Anfang
    private val COUNTRY = Regex("^\\s*DE\\s*(?:[:|\\-]\\s*|\\s+)")

    // Anbieter-Kürzel in senkrechten Strichen am Anfang, z. B. „|AMZ| “
    private val PIPE_TAG = Regex("^\\s*\\|[^|]{1,10}\\|\\s*")

    /** Länderkürzel „DE“ vor Sender- und Kategorienamen im Live-TV entfernen. */
    fun stripCountry(name: String): String = name.replace(COUNTRY, "").replace(PIPE_TAG, "").replace(COUNTRY, "").trim().ifEmpty { name }

    private val YEAR_NUM = Regex("(?:19|20)\\d{2}")

    /** Jahreszahl am Titelende (mit Trennzeichen davor) bzw. in Klammern im Titel; 0 = keine */
    fun yearOf(name: String): Int {
        YEAR.find(name)?.let { m -> YEAR_NUM.find(m.value)?.let { return it.value.toInt() } }
        Regex("[(\\[]((?:19|20)\\d{2})[)\\]]").findAll(name).lastOrNull()?.let { return it.groupValues[1].toInt() }
        return 0
    }

    /** Nur das Kürzel am Anfang entfernen – für Kategorien, bei denen die Jahreszahl wichtig ist („Filme - 2026“). */
    fun stripPrefix(name: String): String = name.replace(PREFIX, "").trim().ifEmpty { name }

    fun clean(name: String): String {
        val s = name.replace(PREFIX, "").replace(YEAR, "").trim()
        return s.ifEmpty { name }
    }
}

/** Kurzangaben für Vorschau und Filter (Genre, Altersfreigabe, Jahr, Laufzeit); leere Felder = unbekannt. */
data class QuickInfo(val genre: String = "", val age: String = "", val year: String = "", val durationSecs: Long = 0L)

data class EpgEntry(val title: String, val description: String, val startMs: Long, val endMs: Long)

/**
 * Manche Anbieter liefern zwei Programmfassungen gemischt (z. B. altes Programm und kurzfristig eingeschobenes
 * Live-Spiel) – im Raster überdecken sich dann Sendungen. Bereinigung: was ganz in einer längeren Sendung
 * liegt, fällt weg (das eingeschobene Spiel gewinnt); bei teilweiser Überschneidung endet die frühere
 * Sendung, wo die spätere beginnt (Anfangszeiten bleiben richtig); gleicher Beginn: die längere bleibt.
 */
fun List<EpgEntry>.withoutOverlaps(): List<EpgEntry> {
    val s = filter { it.endMs > it.startMs }.distinctBy { Triple(it.title, it.startMs, it.endMs) }.sortedBy { it.startMs }
    val kept = s.filter { e ->
        s.none { o -> o !== e && o.startMs <= e.startMs && o.endMs >= e.endMs && o.endMs - o.startMs > e.endMs - e.startMs }
    }
    val out = ArrayList<EpgEntry>(kept.size)
    for (e in kept) {
        val prev = out.lastOrNull()
        when {
            prev == null || e.startMs >= prev.endMs -> out += e
            e.startMs == prev.startMs -> if (e.endMs > prev.endMs) out[out.size - 1] = e
            else -> {
                out[out.size - 1] = prev.copy(endMs = e.startMs)
                out += e
            }
        }
    }
    return out
}

/** Angaben für die Film-Infoseite; leere Felder werden dort ausgelassen. */
data class MovieInfo(
    val title: String = "",
    val originalTitle: String = "",
    val plot: String = "",
    val genre: String = "",
    val director: String = "",
    val cast: String = "",
    val country: String = "",
    val year: String = "",
    val rating: String = "",
    /** Altersfreigabe, z. B. „FSK 12“; leer wenn unbekannt */
    val age: String = "",
    val durationSecs: Long = 0L,
    val poster: String = "",
    val backdrops: List<String> = emptyList(),
    /** z. B. "1080p · HEVC · AC3 5.1" */
    val tech: String = "",
    /** Technische Eigenschaften für das Eigenschaften-Fenster: Bezeichnung → Wert */
    val props: List<Pair<String, String>> = emptyList(),
)
