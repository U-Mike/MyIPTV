package de.myiptv.tv.data

import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.Collections
import java.util.TreeMap

class XtreamSource(private val p: Profile, private val cacheDir: File? = null) : Source {
    private val base = p.url

    /** Gesamtlisten („Alle“), die in dieser Sitzung aus der Datei kamen und noch nicht aufgefrischt wurden. */
    private val fromDisk: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** Kleiner LRU-Cache: höchstens 12 Listen bleiben im Speicher, die am längsten ungenutzte fliegt raus. */
    private val cache: MutableMap<String, Any> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Any>(16, 0.75f, true) {
            // höchstens 12 Einträge – aber die Gesamtlisten („Alle“, z. B. 72.000 Filme) nie verdrängen: viele kleine
            // Abfragen (Filmdetails für Empfehlungen) würden sie sonst hinausschieben, und sie müssten jedes Mal
            // sekundenlang neu von der Datei gelesen werden
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>?): Boolean {
                if (size <= 12) return false
                val it = entries.iterator()
                while (it.hasNext()) {
                    if (!it.next().key.endsWith("_$CATEGORY_ALL")) {
                        it.remove()
                        break
                    }
                }
                return false
            }
        },
    )

    /**
     * Je Liste nur ein Ladevorgang gleichzeitig: Öffnen der Seite und Suchindex fragen die Gesamtliste fast
     * gleichzeitig an – ohne Sperre würde sie doppelt geladen und die Datei gegenseitig überschrieben.
     */
    private val locks = ConcurrentHashMap<String, Mutex>()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun apiUrl(action: String?, extra: String = ""): String {
        val sb = StringBuilder(base).append("/player_api.php?username=").append(enc(p.user))
            .append("&password=").append(enc(p.pass))
        action?.let { sb.append("&action=").append(it) }
        sb.append(extra)
        return sb.toString()
    }

    /** Für kleine Antworten (Anmeldung, Serien-Info, EPG). */
    private fun api(action: String?, extra: String = ""): String = Http.getString(apiUrl(action, extra))

    /**
     * Liest ein JSON-Array von Objekten als Datenstrom, ohne die ganze Antwort im Speicher zu halten.
     * Wichtig bei "Alle"-Listen mit zehntausenden Einträgen auf Geräten mit wenig RAM.
     */
    private fun streamObjects(url: String, wanted: Set<String>, each: (Map<String, String>) -> Unit) {
        val conn = Http.open(url)
        try {
            JsonReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { r ->
                r.isLenient = true
                if (r.peek() != JsonToken.BEGIN_ARRAY) {
                    r.skipValue()
                    return
                }
                r.beginArray()
                val map = HashMap<String, String>()
                while (r.hasNext()) {
                    if (r.peek() != JsonToken.BEGIN_OBJECT) {
                        r.skipValue()
                        continue
                    }
                    map.clear()
                    r.beginObject()
                    while (r.hasNext()) {
                        val name = r.nextName()
                        if (name in wanted) {
                            when (r.peek()) {
                                JsonToken.STRING, JsonToken.NUMBER -> map[name] = r.nextString()
                                JsonToken.BOOLEAN -> map[name] = r.nextBoolean().toString()
                                else -> r.skipValue()
                            }
                        } else {
                            r.skipValue()
                        }
                    }
                    r.endObject()
                    each(map)
                }
                r.endArray()
            }
        } catch (_: EOFException) {
            // leere Antwort = keine Einträge
        } finally {
            conn.disconnect()
        }
    }

    private fun str(o: JSONObject, key: String): String {
        val v = o.opt(key)
        return if ((v == null) || (v == JSONObject.NULL)) "" else v.toString()
    }

    @Suppress("UNCHECKED_CAST")
    private inline fun <T : Any> cached(key: String, load: () -> T): T {
        val hit = cache[key]
        if (hit != null) return hit as T
        val v = load()
        cache[key] = v
        return v
    }

    /** Prüft die Zugangsdaten; wirft eine Exception mit lesbarer Meldung bei Fehlern. */
    suspend fun authenticate(): Unit = withContext(Dispatchers.IO) {
        val text = api(null).trim()
        if (!text.startsWith("{")) throw IOException("Unerwartete Antwort vom Server")
        val info = JSONObject(text).optJSONObject("user_info")
            ?: throw IOException("Unerwartete Antwort vom Server")
        if (str(info, "auth") != "1") throw IOException("Benutzername oder Passwort falsch")
        val status = str(info, "status")
        if (status.isNotEmpty() && !status.equals("Active", ignoreCase = true)) {
            throw IOException("Konto-Status: $status")
        }
    }

    /** Ablaufdatum des Zugangs in ms; 0 = unbegrenzt, null = unbekannt. */
    override suspend fun expiry(): Long? = withContext(Dispatchers.IO) {
        val text = api(null).trim()
        if (!text.startsWith("{")) return@withContext null
        val info = JSONObject(text).optJSONObject("user_info") ?: return@withContext null
        val raw = str(info, "exp_date")
        if (raw.isEmpty() || raw == "null") 0L else raw.toLongOrNull()?.let { it * 1000L }
    }

    override suspend fun connections(): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        try {
            val text = Http.getString(apiUrl(null), timeoutMs = 4000).trim()
            if (!text.startsWith("{")) return@withContext null
            val info = JSONObject(text).optJSONObject("user_info") ?: return@withContext null
            val active = str(info, "active_cons").toIntOrNull() ?: return@withContext null
            val max = str(info, "max_connections").toIntOrNull() ?: 1
            active to max
        } catch (_: Exception) {
            null
        }
    }

    override fun streamUrl(item: StreamItem, alt: Boolean): String {
        if (item.url.isNotEmpty()) return if (alt) "" else item.url
        if (item.folder) return ""
        val cred = p.user + "/" + p.pass
        val ext = item.ext.ifBlank { "mp4" }
        return when {
            item.kind == Kind.LIVE -> "$base/live/$cred/${item.id}." + (if (alt) "m3u8" else "ts")
            alt -> ""
            item.kind == Kind.MOVIE -> "$base/movie/$cred/${item.id}.$ext"
            else -> "$base/series/$cred/${item.id}.$ext"
        }
    }

    override suspend fun otherAddresses(item: StreamItem): List<String> = withContext(Dispatchers.IO) {
        if (item.kind != Kind.MOVIE || item.folder || item.url.isNotEmpty()) return@withContext emptyList()
        // die Liste auf dem Gerät kann älter sein: Endung und Nummer frisch erfragen
        val data = try {
            JSONObject(api("get_vod_info", "&vod_id=" + enc(item.id))).optJSONObject("movie_data")
        } catch (_: Exception) {
            null
        }
        val id = data?.let { str(it, "stream_id") }?.takeIf { it.isNotBlank() } ?: item.id
        val fresh = data?.let { str(it, "container_extension") }?.takeIf { it.isNotBlank() }
        val known = streamUrl(item)
        (listOfNotNull(fresh) + listOf("mkv", "mp4", "avi", "ts")).map { streamUrl(item.copy(id = id, ext = it)) }
            .distinct().filter { it != known }
    }

    override suspend fun categories(kind: Kind): List<Category> = withContext(Dispatchers.IO) {
        cached<List<Category>>("cat_$kind") {
            val action = when (kind) {
                Kind.LIVE -> "get_live_categories"
                Kind.MOVIE -> "get_vod_categories"
                Kind.SERIES -> "get_series_categories"
            }
            val list = ArrayList<Category>()
            streamObjects(apiUrl(action), setOf("category_id", "category_name")) { o ->
                list.add(Category(o["category_id"] ?: "", o["category_name"] ?: ""))
            }
            list.add(Category(CATEGORY_ALL, "Alle"))
            list
        }
    }

    // ---- Gesamtliste auf dem Gerät zwischenspeichern: macht die erste Suche nach einem App-Start sofort schnell ----

    private fun allFile(kind: Kind): File? = cacheDir?.let { File(it, "xtall_${p.hash}_${kind.name}.tsv") }

    private fun clean(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    private fun writeAll(kind: Kind, list: List<StreamItem>) {
        val f = allFile(kind) ?: return
        try {
            val tmp = File(f.parentFile, f.name + "." + System.nanoTime() + ".tmp")
            tmp.bufferedWriter().use { w ->
                for (i in list) {
                    w.write(clean(i.id)); w.write("\t")
                    w.write(clean(i.name)); w.write("\t")
                    w.write(clean(i.icon)); w.write("\t")
                    w.write(clean(i.group)); w.write("\t")
                    w.write(clean(i.ext)); w.write("\t")
                    w.write(clean(i.rating)); w.write("\t")
                    w.write(if (i.adult) "1" else "0"); w.write("\t")
                    w.write(i.added.toString()); w.write("\t")
                    w.write(i.year.toString()); w.write("\t")
                    w.write(clean(i.genre)); w.write("\n")
                }
            }
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) tmp.delete()
            }
        } catch (e: Exception) {
            // ohne Datei lädt die App beim nächsten Mal einfach wieder aus dem Netz
            android.util.Log.w("MyIPTV", "Gesamtliste nicht gespeichert", e)
        }
    }

    private fun readAll(kind: Kind): List<StreamItem>? {
        val f = allFile(kind) ?: return null
        if (!f.exists() || System.currentTimeMillis() - f.lastModified() > MAX_FILE_AGE_MS) return null
        return try {
            val list = ArrayList<StreamItem>()
            f.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val c = line.split('\t')
                    // älteres Dateiformat ohne Einstelldatum/Jahr/Genre: lieber frisch vom Anbieter laden
                    if (c.size < 10) return null
                    list.add(
                        StreamItem(
                            kind, c[0], c[1], c[2], folder = kind == Kind.SERIES, group = c[3], ext = c[4],
                            rating = c[5], adult = c[6] == "1", added = c[7].toLongOrNull() ?: 0L,
                            year = c[8].toIntOrNull() ?: 0, genre = c[9],
                        ),
                    )
                }
            }
            list.trimToSize()
            list.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            android.util.Log.w("MyIPTV", "Gesamtliste nicht lesbar", e)
            null
        }
    }

    /**
     * Holt die Gesamtliste frisch vom Anbieter, falls sie in dieser Sitzung bisher nur aus der Datei kam.
     * Liefert true, wenn dabei neue Daten übernommen wurden.
     */
    override suspend fun refreshAll(kind: Kind): Boolean = withContext(Dispatchers.IO) {
        val key = "items_${kind}_$CATEGORY_ALL"
        if (!fromDisk.contains(key)) return@withContext false
        val list = loadItems(kind, CATEGORY_ALL)
        if (list.isEmpty()) return@withContext false
        cache[key] = list
        fromDisk.remove(key)
        writeAll(kind, list)
        true
    }

    override suspend fun items(kind: Kind, categoryId: String): List<StreamItem> =
        withContext(Dispatchers.IO) {
            val key = "items_${kind}_$categoryId"
            locks.getOrPut(key) { Mutex() }.withLock { loadList(kind, categoryId, key) }
        }

    private fun loadList(kind: Kind, categoryId: String, key: String): List<StreamItem> {
            if (categoryId == CATEGORY_ALL && cache[key] == null) {
                readAll(kind)?.let {
                    cache[key] = it
                    fromDisk.add(key)
                    return it
                }
            }
            return cached<List<StreamItem>>(key) {
                val list = loadItems(kind, categoryId)
                if (categoryId == CATEGORY_ALL && list.isNotEmpty()) writeAll(kind, list)
                list
            }
    }

    /** Liste vom Anbieter laden (ohne Zwischenspeicher). */
    private fun loadItems(kind: Kind, categoryId: String): List<StreamItem> {
                val action = when (kind) {
                    Kind.LIVE -> "get_live_streams"
                    Kind.MOVIE -> "get_vod_streams"
                    Kind.SERIES -> "get_series"
                }
                val extra = if (categoryId == CATEGORY_ALL) "" else "&category_id=" + enc(categoryId)
                val wanted = setOf(
                    "name", "category_id", "stream_id", "series_id", "stream_icon", "cover", "container_extension", "rating", "is_adult",
                    "added", "last_modified", "year", "releaseDate", "release_date", "genre",
                )
                val list = ArrayList<StreamItem>()
                streamObjects(apiUrl(action, extra), wanted) { o ->
                    val name = o["name"] ?: ""
                    val cat = o["category_id"] ?: ""
                    val adult = o["is_adult"].let { it == "1" || it == "true" }
                    // Filme: „added“, Serien: „last_modified“ (zuletzt neue Folge) – jeweils Unix-Sekunden
                    val added = (o["added"] ?: o["last_modified"])?.toLongOrNull() ?: 0L
                    // Jahr: neuere Anbieter liefern „year“, Serien „releaseDate“ (JJJJ-MM-TT)
                    val year = (o["year"] ?: o["releaseDate"] ?: o["release_date"])?.take(4)?.toIntOrNull()
                        ?.takeIf { it in 1900..2100 } ?: 0
                    when (kind) {
                        Kind.LIVE -> list.add(
                            StreamItem(
                                Kind.LIVE, o["stream_id"] ?: "", name, o["stream_icon"] ?: "", group = cat, adult = adult,
                            )
                        )
                        Kind.MOVIE -> list.add(
                            StreamItem(
                                Kind.MOVIE, o["stream_id"] ?: "", name, o["stream_icon"] ?: "",
                                group = cat, ext = o["container_extension"] ?: "", rating = o["rating"] ?: "",
                                adult = adult, added = added, year = year, genre = o["genre"] ?: "",
                            )
                        )
                        Kind.SERIES -> list.add(
                            StreamItem(
                                Kind.SERIES, o["series_id"] ?: "", name, o["cover"] ?: "",
                                folder = true, group = cat, rating = o["rating"] ?: "",
                                adult = adult, added = added, year = year, genre = o["genre"] ?: "",
                            )
                        )
                    }
                }
                // Filme und Serien: zuletzt hinzugefügte zuerst (stabil – bei gleichem Datum bleibt die Anbieter-Reihenfolge)
                if (kind != Kind.LIVE) list.sortByDescending { it.added }
                list.trimToSize()
                return list
    }

    override suspend fun episodes(seriesId: String): Map<String, List<StreamItem>> =
        withContext(Dispatchers.IO) {
            cached<Map<String, List<StreamItem>>>("episodes_$seriesId") {
                val bySeason = TreeMap<Int, MutableList<StreamItem>>()
                val root = JSONObject(api("get_series_info", "&series_id=" + enc(seriesId)))
                val cover = root.optJSONObject("info")?.let { str(it, "cover") } ?: ""
                val eps = root.opt("episodes")
                if (eps is JSONObject) {
                    val keys = eps.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val arr = eps.optJSONArray(k) ?: continue
                        addEpisodes(bySeason, k.toIntOrNull() ?: 0, arr, cover)
                    }
                } else if (eps is JSONArray) {
                    for (i in 0 until eps.length()) {
                        val arr = eps.optJSONArray(i) ?: continue
                        addEpisodes(bySeason, i + 1, arr, cover)
                    }
                }
                val out = LinkedHashMap<String, List<StreamItem>>()
                for ((season, list) in bySeason) out[season.toString()] = list
                out
            }
        }

    private fun addEpisodes(
        target: TreeMap<Int, MutableList<StreamItem>>, season: Int, arr: JSONArray, cover: String
    ) {
        val list = target.getOrPut(season) { ArrayList() }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val num = str(o, "episode_num")
            val title = str(o, "title")
            val image = o.optJSONObject("info")?.let { str(it, "movie_image") }.orEmpty().ifBlank { cover }
            val name = if (num.isNotEmpty()) "S$season E$num – $title" else title
            list.add(
                StreamItem(Kind.SERIES, str(o, "id"), name, image, ext = str(o, "container_extension"))
            )
        }
    }

    override suspend fun epg(item: StreamItem, limit: Int): List<EpgEntry> = withContext(Dispatchers.IO) {
        val text = api("get_short_epg", "&stream_id=" + enc(item.id) + "&limit=" + limit).trim()
        val out = ArrayList<EpgEntry>()
        if (!text.startsWith("{")) return@withContext out
        val arr = JSONObject(text).optJSONArray("epg_listings") ?: return@withContext out
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val start = (str(o, "start_timestamp").toLongOrNull() ?: 0L) * 1000L
            val end = (str(o, "stop_timestamp").toLongOrNull() ?: 0L) * 1000L
            out.add(EpgEntry(b64(str(o, "title")), b64(str(o, "description")), start, end))
        }
        out.withoutOverlaps()
    }

    override suspend fun movieInfo(item: StreamItem): MovieInfo? = withContext(Dispatchers.IO) {
        if (item.kind != Kind.MOVIE || item.folder) return@withContext null
        cached<MovieInfo>("vodinfo_" + item.id) {
            val text = api("get_vod_info", "&vod_id=" + enc(item.id)).trim()
            if (!text.startsWith("{")) throw IOException("Keine Filmdaten")
            val root = JSONObject(text)
            val info = root.optJSONObject("info") ?: JSONObject()
            val data = root.optJSONObject("movie_data") ?: JSONObject()
            val backdrops = ArrayList<String>()
            when (val b = info.opt("backdrop_path")) {
                is JSONArray -> for (i in 0 until b.length()) b.optString(i).takeIf { it.isNotBlank() }?.let(backdrops::add)
                is String -> if (b.isNotBlank()) backdrops.add(b)
            }
            val year = str(info, "releasedate").ifBlank { str(info, "release_date") }.take(4)
                .ifBlank { str(info, "year") }
            var secs = str(info, "duration_secs").toLongOrNull() ?: 0L
            if (secs == 0L) {
                val parts = str(info, "duration").split(':').mapNotNull { it.trim().toLongOrNull() }
                if (parts.size == 3) secs = parts[0] * 3600 + parts[1] * 60 + parts[2]
            }
            val rating = str(info, "rating").toDoubleOrNull()?.takeIf { it > 0 }
                ?.let { String.format(java.util.Locale.GERMANY, "%.1f", it) } ?: ""
            MovieInfo(
                title = str(info, "name").ifBlank { str(data, "name") }.ifBlank { item.name },
                originalTitle = str(info, "o_name"),
                plot = str(info, "plot").ifBlank { str(info, "description") },
                genre = str(info, "genre"),
                director = str(info, "director"),
                cast = str(info, "cast").ifBlank { str(info, "actors") },
                country = str(info, "country"),
                year = year,
                rating = rating,
                age = ageLabel(str(info, "mpaa_rating").ifBlank { str(info, "age") }.ifBlank { str(info, "certification") }),
                durationSecs = secs,
                poster = str(info, "movie_image").ifBlank { str(info, "cover_big") }.ifBlank { item.icon },
                backdrops = backdrops,
                tech = techLine(info.optJSONObject("video"), info.optJSONObject("audio")),
                props = properties(info, str(data, "container_extension").ifBlank { item.ext }, secs),
            )
        }
    }

    /** „12“ → „FSK 12“, „FSK12“ → „FSK 12“; Angaben wie „PG-13“ bleiben, wie sie sind. */
    private fun ageLabel(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty() || t == "0" || t.equals("null", true)) return ""
        Regex("^(?:FSK\\s*)?(0|6|12|16|18)\\+?$", RegexOption.IGNORE_CASE).find(t)?.let { return "FSK " + it.groupValues[1] }
        return t
    }

    // ---- Kurzangaben (Genre, Freigabe, Jahr, Laufzeit) für Filme: einmal laden, auf dem Gerät merken ----

    private val infoFile: File? get() = cacheDir?.let { File(it, "xtinfo_${p.hash}.tsv") }

    /** Film-ID → Kurzangaben; wird beim ersten Zugriff aus der Datei gelesen */
    private val infoMap: MutableMap<String, QuickInfo> by lazy {
        val m = Collections.synchronizedMap(HashMap<String, QuickInfo>())
        try {
            infoFile?.takeIf { it.exists() }?.forEachLine { line ->
                val c = line.split('\t')
                if (c.size >= 5) m[c[0]] = QuickInfo(c[1], c[2], c[3], c[4].toLongOrNull() ?: 0L)
            }
        } catch (_: Exception) {
            // ohne Datei werden die Angaben einfach neu geholt
        }
        m
    }

    private fun rememberInfo(id: String, q: QuickInfo) {
        if (infoMap.put(id, q) == q) return
        try {
            infoFile?.appendText(listOf(id, q.genre, q.age, q.year, q.durationSecs.toString()).joinToString("\t") { clean(it) } + "\n")
        } catch (_: Exception) {
            // nur ein Zwischenspeicher
        }
    }

    override fun knownGenre(item: StreamItem): String =
        item.genre.ifBlank { if (item.kind == Kind.MOVIE && !item.folder) infoMap[item.id]?.genre ?: "" else "" }

    override fun knownInfo(item: StreamItem): QuickInfo? {
        if (item.kind != Kind.MOVIE || item.folder) return super.knownInfo(item)
        return infoMap[item.id] ?: super.knownInfo(item)
    }

    override suspend fun quickInfo(item: StreamItem): QuickInfo? {
        if (item.kind != Kind.MOVIE || item.folder || item.url.isNotEmpty()) return super.quickInfo(item)
        infoMap[item.id]?.let { return it }
        val i = movieInfo(item) ?: return super.quickInfo(item)
        val q = QuickInfo(i.genre, i.age, i.year, i.durationSecs)
        rememberInfo(item.id, q)
        return q
    }

    /** Alle technischen Angaben, die der Anbieter zum Film liefert, lesbar aufbereitet. */
    private fun properties(info: JSONObject, ext: String, secs: Long): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        if (secs > 0) {
            out += "Laufzeit" to String.format(java.util.Locale.ROOT, "%d:%02d:%02d Std.", secs / 3600, (secs / 60) % 60, secs % 60)
        }
        if (ext.isNotBlank()) out += "Dateiformat" to ext.uppercase()
        str(info, "bitrate").toLongOrNull()?.takeIf { it > 0 }?.let { out += "Gesamt-Bitrate" to "$it kbit/s" }
        info.optJSONObject("video")?.let { v ->
            val codec = listOf(str(v, "codec_long_name").ifBlank { str(v, "codec_name").uppercase() }, str(v, "profile"))
                .filter { it.isNotBlank() }.joinToString(", ")
            if (codec.isNotBlank()) out += "Video" to codec
            val w = v.optInt("width")
            val h = v.optInt("height")
            if (w > 0 && h > 0) {
                val ratio = str(v, "display_aspect_ratio").takeIf { it.isNotBlank() && it != "0:1" }
                out += "Auflösung" to "$w × $h" + (ratio?.let { "  ($it)" } ?: "")
            }
            fps(str(v, "avg_frame_rate").ifBlank { str(v, "r_frame_rate") })?.let { out += "Bildrate" to it }
            str(v, "pix_fmt").takeIf { it.isNotBlank() }?.let { pf ->
                out += "Farbtiefe" to (if (pf.contains("10")) "10 Bit" else if (pf.contains("12")) "12 Bit" else "8 Bit") +
                    (str(v, "color_transfer").let { t -> if (t == "smpte2084") ", HDR10" else if (t == "arib-std-b67") ", HLG" else "" })
            }
            kbit(str(v, "bit_rate"))?.let { out += "Video-Bitrate" to it }
        }
        info.optJSONObject("audio")?.let { a ->
            val codec = str(a, "codec_long_name").ifBlank { str(a, "codec_name").uppercase() }
            if (codec.isNotBlank()) out += "Audio" to codec
            val ch = a.optInt("channels")
            val layout = str(a, "channel_layout")
            if (ch > 0) out += "Kanäle" to (if (layout.isNotBlank()) "$ch ($layout)" else "$ch")
            str(a, "sample_rate").toIntOrNull()?.takeIf { it > 0 }?.let { out += "Abtastrate" to "${it / 1000.0} kHz".replace('.', ',') }
            kbit(str(a, "bit_rate"))?.let { out += "Audio-Bitrate" to it }
            a.optJSONObject("tags")?.let { t -> str(t, "language").takeIf { it.isNotBlank() } }
                ?.let { out += "Sprache" to java.util.Locale.forLanguageTag(it).displayLanguage.ifBlank { it } }
        }
        return out
    }

    /** "25/1" → "25 fps", "24000/1001" → "23,976 fps" */
    private fun fps(raw: String): String? {
        val p = raw.split('/')
        val n = p.getOrNull(0)?.toDoubleOrNull() ?: return null
        val d = p.getOrNull(1)?.toDoubleOrNull() ?: 1.0
        if (n <= 0 || d <= 0) return null
        val v = n / d
        return (if (v % 1.0 == 0.0) v.toInt().toString() else String.format(java.util.Locale.GERMANY, "%.3f", v)) + " fps"
    }

    private fun kbit(raw: String): String? = raw.toLongOrNull()?.takeIf { it > 0 }?.let { "${it / 1000} kbit/s" }

    private fun techLine(video: JSONObject?, audio: JSONObject?): String {
        val parts = ArrayList<String>()
        if (video != null) {
            val h = video.optInt("height")
            val w = video.optInt("width")
            when {
                w >= 3200 || h >= 1800 -> parts.add("4K")
                h > 0 -> parts.add("${if (w >= 1900) 1080 else h}p")
            }
            str(video, "codec_name").takeIf { it.isNotBlank() }?.let { parts.add(it.uppercase()) }
        }
        if (audio != null) {
            val codec = str(audio, "codec_name").uppercase()
            val ch = when (audio.optInt("channels")) {
                0 -> ""
                1 -> " Mono"
                2 -> " Stereo"
                6 -> " 5.1"
                8 -> " 7.1"
                else -> " ${audio.optInt("channels")}ch"
            }
            if (codec.isNotBlank()) parts.add(codec + ch)
        }
        return parts.joinToString("  ·  ")
    }

    /** Titel sind normalerweise Base64; manche Server schicken Klartext – der bleibt dann unverändert. */
    private fun b64(s: String): String {
        val t = s.trim()
        if (t.isEmpty() || t.length % 4 != 0 || !BASE64.matches(t)) return s
        return try {
            val decoded = String(Base64.decode(t, Base64.DEFAULT), Charsets.UTF_8)
            if (decoded.contains('�')) s else decoded
        } catch (_: Exception) {
            s
        }
    }

    override fun clearCache() {
        cache.clear()
        fromDisk.clear()
        for (k in Kind.entries) allFile(k)?.delete()
    }

    /** Älteste der gespeicherten Gesamtlisten – so alt ist die Bibliothek mindestens. */
    override fun libraryTime(): Long? =
        Kind.entries.mapNotNull { k -> allFile(k)?.takeIf { it.exists() }?.lastModified() }.minOrNull()

    companion object {
        private val BASE64 = Regex("^[A-Za-z0-9+/]+={0,2}$")
        private const val MAX_FILE_AGE_MS = 14L * 24 * 60 * 60 * 1000
    }
}
