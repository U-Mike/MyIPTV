package de.myiptv.tv.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/** Dauerhafte Daten (Profile, Favoriten, ausgeblendete Kategorien, Positionen) in SharedPreferences. */
object Store {
    private var profileCache: List<Profile>? = null

    private fun prefs(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences("iptv", Context.MODE_PRIVATE)

    // ---- Profile ----
    @Synchronized
    fun profiles(c: Context): List<Profile> {
        profileCache?.let { return it }
        val arr = runCatching { JSONArray(prefs(c).getString("profiles", "[]")) }.getOrDefault(JSONArray())
        val out = ArrayList<Profile>()
        var legacy = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("pass").isNotEmpty()) legacy = true // noch im Klartext gespeichert
            out.add(Profile.fromJson(o))
        }
        profileCache = out
        if (legacy) writeProfiles(c, out) // einmalig verschlüsselt neu schreiben
        return out
    }

    @Synchronized
    private fun writeProfiles(c: Context, list: List<Profile>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs(c).edit { putString("profiles", arr.toString()) }
        profileCache = ArrayList(list)
    }

    fun saveProfile(c: Context, p: Profile) {
        writeProfiles(c, profiles(c).filterNot { it.key == p.key } + p)
        // für den Abgleich: neu (bzw. wieder) angelegt – ein früheres Löschen gilt nicht mehr
        markAccount(c, ACCT_ADDED, p.hash, System.currentTimeMillis())
        unmarkAccount(c, ACCT_REMOVED, p.hash)
        Sync.changed()
    }

    /**
     * Profil bearbeitet: bleibt an seiner Stelle in der Liste. Ändern sich Server oder Benutzer (anderer Hash),
     * ziehen Favoriten, „Zuletzt“, Positionen, ausgeblendete Kategorien usw. mit um – alle Einstellungs-Schlüssel,
     * die den alten Hash als eigenes Stück enthalten. Für den Abgleich: neuer Hash → „verschoben“ (alt → neu,
     * die anderen Geräte ziehen ihre Daten genauso um), gleicher Hash → „bearbeitet“ (Name/Passwort).
     * [at] = Zeitpunkt der Änderung (vom Abgleich: der des anderen Geräts).
     */
    fun updateProfile(c: Context, old: Profile, new: Profile, at: Long = System.currentTimeMillis()) {
        if (old.hash == new.hash) {
            markAccount(c, ACCT_EDITED, new.hash, at)
            Sync.changed()
        } else {
            markMoved(c, old.hash, new.hash, at)
            markAccount(c, ACCT_EDITED, new.hash, at)
        }
        // Aufnahmen und Downloads dieses Profils bleiben bei ihm
        de.myiptv.tv.ui.Owners.moved(c, old, new)
        val wasActive = activeProfile(c)?.key == old.key
        val list = profiles(c).filterNot { it.key == new.key && it.key != old.key }
        val i = list.indexOfFirst { it.key == old.key }
        writeProfiles(c, if (i < 0) list + new else list.toMutableList().also { it[i] = new })
        if (old.hash != new.hash) {
            val token = Regex("(^|_)" + Regex.escape(old.hash) + "(_|$)")
            val all = prefs(c).all.filterKeys { token.containsMatchIn(it) }
            prefs(c).edit {
                for ((k, v) in all) {
                    val nk = token.replace(k) { m -> m.groupValues[1] + new.hash + m.groupValues[2] }
                    remove(k)
                    @Suppress("UNCHECKED_CAST")
                    when (v) {
                        is String -> putString(nk, v)
                        is Int -> putInt(nk, v)
                        is Long -> putLong(nk, v)
                        is Boolean -> putBoolean(nk, v)
                        is Float -> putFloat(nk, v)
                        is Set<*> -> putStringSet(nk, v as Set<String>)
                    }
                }
            }
            markAccount(c, ACCT_REMOVED, old.hash, at)
            markAccount(c, ACCT_ADDED, new.hash, at)
            unmarkAccount(c, ACCT_REMOVED, new.hash)
            Sync.changed()
        }
        if (wasActive) setActive(c, new)
    }

    // ---- Abgleich der Playlisten selbst (siehe [Sync]): wann angelegt bzw. gelöscht, je Profil-Hash ----

    const val ACCT_ADDED = "acct_added"
    /** hier gelöscht – Sperrliste nur für dieses Gerät, wird nicht weitergegeben */
    const val ACCT_REMOVED = "acct_removed"
    /** zuletzt bearbeitet (Name/Passwort/Server), je Hash – die jüngere Bearbeitung gewinnt beim Abgleich */
    const val ACCT_EDITED = "acct_edited"
    /** Server/Benutzer geändert: alter Hash → {"to": neuer Hash, "t": Zeit} */
    const val ACCT_MOVED = "acct_moved"

    @Synchronized
    fun markMoved(c: Context, from: String, to: String, t: Long) {
        val o = accountTimes(c, ACCT_MOVED)
        if ((o.optJSONObject(from)?.optLong("t") ?: 0L) >= t) return
        o.put(from, JSONObject().put("to", to).put("t", t))
        prefs(c).edit { putString(ACCT_MOVED, o.toString()) }
    }

    @Synchronized
    fun accountTimes(c: Context, which: String): JSONObject =
        runCatching { JSONObject(prefs(c).getString(which, "{}") ?: "{}") }.getOrDefault(JSONObject())

    @Synchronized
    fun markAccount(c: Context, which: String, hash: String, t: Long) {
        val o = accountTimes(c, which)
        if (o.optLong(hash) >= t) return
        o.put(hash, t)
        prefs(c).edit { putString(which, o.toString()) }
    }

    @Synchronized
    private fun unmarkAccount(c: Context, which: String, hash: String) {
        val o = accountTimes(c, which)
        if (o.remove(hash) != null) prefs(c).edit { putString(which, o.toString()) }
    }

    /** Playlist von einem anderen Gerät übernehmen – mit dessen Anlege-Zeitpunkt (kein neuer Zeitstempel) */
    @Synchronized
    fun addSyncedProfile(c: Context, p: Profile, addedAt: Long) {
        writeProfiles(c, profiles(c).filterNot { it.key == p.key } + p)
        markAccount(c, ACCT_ADDED, p.hash, addedAt)
    }

    /** Löscht das Profil samt Favoriten, ausgeblendeten Kategorien und gemerkten Positionen – nur auf diesem Gerät. */
    fun deleteProfile(c: Context, p: Profile) {
        // merken, damit der Abgleich mit den anderen Geräten es nicht zurückbringt
        markAccount(c, ACCT_REMOVED, p.hash, System.currentTimeMillis())
        val wasActive = activeProfile(c)?.key == p.key
        writeProfiles(c, profiles(c).filter { it.key != p.key })
        val posPrefix = "pos_" + p.hash + "_"
        val posKeys = prefs(c).all.keys.filter { it.startsWith(posPrefix) }
        prefs(c).edit {
            remove(favPref(p))
            remove(recentPref(p))
            remove(continuePref(p))
            remove(watchedPref(p))
            for (k in Kind.entries) remove(hiddenPref(p, k))
            for (name in posKeys) remove(name)
            if (wasActive) remove("active")
        }
    }

    fun activeProfile(c: Context): Profile? {
        val k = prefs(c).getString("active", null) ?: return null
        // ältere Versionen haben den vollen Schlüssel abgelegt, neue nur noch den Hash
        return profiles(c).firstOrNull { k in setOf(it.hash, it.key) }
    }

    fun setActive(c: Context, p: Profile?) {
        prefs(c).edit { putString("active", p?.hash) }
    }

    // ---- Favoriten (pro Profil) ----
    private fun favPref(p: Profile) = "fav_" + p.hash

    private fun writeFavorites(c: Context, p: Profile, list: List<StreamItem>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs(c).edit { putString(favPref(p), arr.toString()) }
    }

    fun favorites(c: Context, p: Profile): List<StreamItem> {
        val arr = runCatching { JSONArray(prefs(c).getString(favPref(p), "[]")) }.getOrDefault(JSONArray())
        val out = ArrayList<StreamItem>()
        var migrate = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            var item = StreamItem.fromJson(o)
            if ((p.type == ProfileType.XTREAM) && item.url.isNotEmpty()) {
                // alte Einträge enthielten die fertige Adresse samt Passwort – entfernen
                item = item.copy(url = "")
                migrate = true
            }
            out.add(item)
        }
        if (migrate) writeFavorites(c, p, out)
        return out
    }

    fun favoriteKeys(c: Context, p: Profile): MutableSet<String> =
        favorites(c, p).mapTo(HashSet()) { it.favKey }

    /** Schaltet den Favoriten um und liefert den neuen Zustand. */
    @Synchronized
    fun toggleFavorite(c: Context, p: Profile, item: StreamItem): Boolean {
        val list = favorites(c, p).toMutableList()
        val existed = list.removeAll { it.favKey == item.favKey }
        if (!existed) list.add(if (p.type == ProfileType.XTREAM) item.copy(url = "") else item)
        writeFavorites(c, p, list)
        logSync(c, p, SYNC_FAV, item, on = !existed)
        return !existed
    }

    // ---- Zuletzt gesehene Filme (pro Profil, neueste zuerst) ----
    private const val MAX_RECENT = 50

    private fun recentPref(p: Profile) = "recent_" + p.hash

    fun recent(c: Context, p: Profile): List<StreamItem> {
        val arr = runCatching { JSONArray(prefs(c).getString(recentPref(p), "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(StreamItem::fromJson) }
    }

    private fun writeRecent(c: Context, p: Profile, list: List<StreamItem>) {
        val arr = JSONArray()
        list.take(MAX_RECENT).forEach { arr.put(it.toJson()) }
        prefs(c).edit { putString(recentPref(p), arr.toString()) }
    }

    /** Film nach vorn setzen (bzw. neu aufnehmen). Bei Xtream ohne Adresse – dort stünde das Passwort drin. */
    @Synchronized
    fun addRecent(c: Context, p: Profile, item: StreamItem) {
        val clean = if (p.type == ProfileType.XTREAM) item.copy(url = "") else item
        writeRecent(c, p, listOf(clean) + recent(c, p).filter { it.favKey != item.favKey })
        logSync(c, p, SYNC_RECENT, clean, on = true)
    }

    @Synchronized
    fun removeRecent(c: Context, p: Profile, item: StreamItem) {
        writeRecent(c, p, recent(c, p).filter { it.favKey != item.favKey })
        logSync(c, p, SYNC_RECENT, item, on = false)
    }

    @Synchronized
    fun clearRecent(c: Context, p: Profile) {
        val old = recent(c, p)
        prefs(c).edit { remove(recentPref(p)) }
        for (item in old) logSync(c, p, SYNC_RECENT, item, on = false)
    }

    // ---- Abgleich zwischen den Geräten (siehe [Sync]) ----
    //
    // Je Profil und Liste ein Protokoll: favKey -> { t: Zeitpunkt der letzten Änderung, on: drin/entfernt,
    // item: Eintrag ohne Adresse }. Beim Abgleich gewinnt je Eintrag die jüngere Änderung – so geht nichts
    // verloren, und ein auf einem Gerät entfernter Favorit verschwindet auch auf den anderen.

    const val SYNC_FAV = "fav"
    const val SYNC_RECENT = "rec"

    /** Weiterschauen: Einträge mit Stelle (pos) und Länge (dur) in ms */
    const val SYNC_CONT = "cont"
    val SYNC_LISTS = listOf(SYNC_FAV, SYNC_RECENT, SYNC_CONT)
    private const val MAX_RECENT_LOG = 200

    private fun syncPref(p: Profile, list: String) = "sync_${list}_" + p.hash

    /** Protokoll einer Liste; beim ersten Mal aus der vorhandenen Liste angelegt (mit uralten Zeitpunkten). */
    @Synchronized
    fun syncLog(c: Context, p: Profile, list: String): JSONObject {
        prefs(c).getString(syncPref(p, list), null)?.let { s -> runCatching { return JSONObject(s) } }
        val log = JSONObject()
        if (list == SYNC_CONT) {
            val items = continueList(c, p).filterNot { it.item.url.startsWith("file:") }
            items.forEachIndexed { i, pr ->
                log.put(
                    pr.item.favKey,
                    JSONObject().put("t", (items.size - i).toLong()).put("on", true).put("item", pr.item.copy(url = "").toJson())
                        .put("pos", pr.position).put("dur", pr.duration),
                )
            }
            prefs(c).edit { putString(syncPref(p, list), log.toString()) }
            return log
        }
        val items = if (list == SYNC_FAV) favorites(c, p) else recent(c, p)
        items.forEachIndexed { i, item ->
            // „Zuletzt“: Reihenfolge erhalten (vorn = jünger), aber älter als jede echte Änderung
            val t = if (list == SYNC_FAV) 1L else (items.size - i).toLong()
            log.put(item.favKey, JSONObject().put("t", t).put("on", true).put("item", item.copy(url = "").toJson()))
        }
        prefs(c).edit { putString(syncPref(p, list), log.toString()) }
        return log
    }

    private fun logSync(c: Context, p: Profile, list: String, item: StreamItem, on: Boolean, pos: Long = 0L, dur: Long = 0L) {
        if (p.type != ProfileType.XTREAM) return
        // heruntergeladene Dateien liegen auf jedem Gerät anders – nicht abgleichen
        if (item.url.startsWith("file:")) return
        val log = syncLog(c, p, list)
        val e = JSONObject().put("t", System.currentTimeMillis()).put("on", on).put("item", item.copy(url = "").toJson())
        if (list == SYNC_CONT) e.put("pos", pos).put("dur", dur)
        log.put(item.favKey, e)
        prefs(c).edit { putString(syncPref(p, list), prune(log, list).toString()) }
        // die Stelle wird während der Wiedergabe alle 10 s gemerkt – dafür nicht jedes Mal abgleichen
        if (list == SYNC_FAV) de.myiptv.tv.ui.ListShare.touched(p)
        Sync.changed(soon = list != SYNC_CONT)
    }

    /** „Zuletzt“-Protokoll nicht endlos wachsen lassen: nur die jüngsten Einträge behalten */
    private fun prune(log: JSONObject, list: String): JSONObject {
        if (list == SYNC_FAV || log.length() <= MAX_RECENT_LOG) return log
        val keep = log.keys().asSequence().toList()
            .sortedByDescending { log.optJSONObject(it)?.optLong("t") ?: 0L }.take(MAX_RECENT_LOG).toSet()
        val out = JSONObject()
        for (k in keep) out.put(k, log.get(k))
        return out
    }

    /**
     * Protokoll eines anderen Geräts übernehmen: je Eintrag gewinnt die jüngere Änderung; danach wird die Liste
     * neu aufgebaut. Liefert true, wenn sich hier etwas geändert hat.
     */
    @Synchronized
    fun applySync(c: Context, p: Profile, list: String, remote: JSONObject): Boolean {
        val log = syncLog(c, p, list)
        val changedKeys = ArrayList<String>()
        for (k in remote.keys()) {
            val r = remote.optJSONObject(k) ?: continue
            val l = log.optJSONObject(k)
            if (l == null || r.optLong("t") > l.optLong("t")) {
                log.put(k, r)
                changedKeys += k
            }
        }
        if (changedKeys.isEmpty()) return false
        prefs(c).edit { putString(syncPref(p, list), prune(log, list).toString()) }
        val present = log.keys().asSequence().mapNotNull { k ->
            val e = log.optJSONObject(k) ?: return@mapNotNull null
            if (!e.optBoolean("on")) return@mapNotNull null
            val item = e.optJSONObject("item")?.let { runCatching { StreamItem.fromJson(it) }.getOrNull() } ?: return@mapNotNull null
            item to e.optLong("t")
        }.toList()
        if (list == SYNC_CONT) {
            // Weiterschauen-Liste (zuletzt geschaut zuerst) und die Stelle, an der der Player fortsetzt
            val byKey = HashMap<String, JSONObject>()
            for (k in log.keys()) log.optJSONObject(k)?.let { byKey[k] = it }
            val local = continueList(c, p).filter { it.item.url.startsWith("file:") }
            val synced = present.sortedByDescending { it.second }.map { (item, _) ->
                val e = byKey[item.favKey]
                Progress(item, e?.optLong("pos") ?: 0L, e?.optLong("dur") ?: 0L)
            }
            writeContinue(c, p, synced + local)
            prefs(c).edit {
                for (k in changedKeys) {
                    val e = byKey[k] ?: continue
                    val item = e.optJSONObject("item")?.let { runCatching { StreamItem.fromJson(it) }.getOrNull() } ?: continue
                    val pos = e.optLong("pos")
                    if (e.optBoolean("on") && pos > 0L) putLong(posPref(p, item), pos) else remove(posPref(p, item))
                }
            }
        } else if (list == SYNC_FAV) {
            // vorhandene Reihenfolge behalten, Neue hinten anhängen
            val keys = present.mapTo(HashSet()) { it.first.favKey }
            val local = favorites(c, p).filter { it.favKey in keys }
            val localKeys = local.mapTo(HashSet()) { it.favKey }
            writeFavorites(c, p, local + present.filter { it.first.favKey !in localKeys }.sortedBy { it.second }.map { it.first })
        } else {
            writeRecent(c, p, present.sortedByDescending { it.second }.map { it.first })
        }
        return true
    }

    // ---- Ausgeblendete Kategorien (pro Profil und Bereich) ----
    private fun hiddenPref(p: Profile, kind: Kind) = "hidden_" + p.hash + "_" + kind.name

    fun hiddenCategories(c: Context, p: Profile, kind: Kind): MutableSet<String> =
        HashSet(prefs(c).getStringSet(hiddenPref(p, kind), emptySet()) ?: emptySet())

    fun setHiddenCategories(c: Context, p: Profile, kind: Kind, ids: Set<String>) {
        prefs(c).edit {
            putStringSet(hiddenPref(p, kind), HashSet(ids))
            putLong(hiddenStampPref(p, kind), System.currentTimeMillis())
        }
        de.myiptv.tv.ui.ListShare.touched(p)
        Sync.changed()
    }

    // Abgleich (siehe [Sync]): je Profil und Bereich gilt die zuletzt geänderte Auswahl als Ganzes
    private fun hiddenStampPref(p: Profile, kind: Kind) = "hidden_t_" + p.hash + "_" + kind.name

    /** Zeitpunkt der letzten Änderung; ältere Auswahlen ohne Zeitpunkt zählen als 1 (schlägt „noch nichts“) */
    fun hiddenStamp(c: Context, p: Profile, kind: Kind): Long {
        val t = prefs(c).getLong(hiddenStampPref(p, kind), 0L)
        return if (t > 0L) t else if (hiddenCategories(c, p, kind).isNotEmpty()) 1L else 0L
    }

    /** Auswahl eines anderen Geräts übernehmen, wenn sie jünger ist; true = geändert */
    @Synchronized
    fun applyHidden(c: Context, p: Profile, kind: Kind, ids: Set<String>, t: Long): Boolean {
        if (t <= hiddenStamp(c, p, kind)) return false
        prefs(c).edit {
            putStringSet(hiddenPref(p, kind), HashSet(ids))
            putLong(hiddenStampPref(p, kind), t)
        }
        return true
    }

    // ---- Download-Ordner (gilt für alle Profile) ----
    fun downloadDir(c: Context): String? = prefs(c).getString("download_dir", null)

    fun setDownloadDir(c: Context, path: String?) {
        prefs(c).edit { if (path == null) remove("download_dir") else putString("download_dir", path) }
    }

    // ---- Plakate für heruntergeladene Filme (Titel -> Bildadresse) ----
    private fun iconPref(title: String) = "dl_icon_" + title.lowercase().filter { it.isLetterOrDigit() }

    fun downloadIcon(c: Context, title: String): String = prefs(c).getString(iconPref(title), "") ?: ""

    fun setDownloadIcon(c: Context, title: String, icon: String) {
        if (icon.isNotBlank()) prefs(c).edit { putString(iconPref(title), icon) }
    }

    // Originaltitel heruntergeladener Filme: im Dateinamen werden Zeichen wie ? : / durch _ ersetzt.
    // Schlüssel ist der Titel nur aus Buchstaben und Ziffern – der ist für Titel und Dateinamen gleich.
    private fun titlePref(title: String) = "dl_title_" + title.lowercase().filter { it.isLetterOrDigit() }

    // Art eines Downloads (MOVIE/SERIES) für die Kategorien in „Downloads“; ältere Downloads haben keine
    private fun kindPref(title: String) = "dl_kind_" + title.lowercase().filter { it.isLetterOrDigit() }

    // ---- Neue, noch nicht angeklickte Aufnahmen (Zahl auf der Downloads-Kachel) ----
    private const val NEW_REC = "new_recordings"

    /** Pfade fertiger Aufnahmen, die in Downloads noch nicht angeklickt wurden (nur noch vorhandene Dateien) */
    @Synchronized
    fun newRecordings(c: Context): Set<String> {
        val set = prefs(c).getStringSet(NEW_REC, emptySet()) ?: emptySet()
        // NAS-Aufnahmen: ohne Netz nur gegen die zuletzt gelesene Ordnerliste prüfen
        val alive = set.filterTo(HashSet()) {
            if (Nas.isNasPath(it)) Nas.mayExist(java.io.File(it).name) else java.io.File(it).exists()
        }
        if (alive.size != set.size) prefs(c).edit { putStringSet(NEW_REC, alive) }
        return alive
    }

    @Synchronized
    fun setNewRecording(c: Context, path: String, new: Boolean) {
        val set = HashSet(prefs(c).getStringSet(NEW_REC, emptySet()) ?: emptySet())
        // beim Anklicken über den Dateinamen vergleichen (derselbe Ordner kann als /sdcard/… oder /storage/… erscheinen)
        val name = java.io.File(path).name
        val changed = if (new) set.add(path) else set.removeAll { java.io.File(it).name == name }
        if (changed) prefs(c).edit { putStringSet(NEW_REC, set) }
    }

    fun downloadKind(c: Context, title: String): String? = prefs(c).getString(kindPref(title), null)

    fun setDownloadKind(c: Context, title: String, kind: String) {
        prefs(c).edit { putString(kindPref(title), kind) }
    }

    fun downloadTitle(c: Context, fileName: String): String? = prefs(c).getString(titlePref(fileName), null)

    /** [fileName]: Name der Datei, falls er für den Titel gekürzt werden musste */
    fun setDownloadTitle(c: Context, title: String, fileName: String = title) {
        prefs(c).edit { putString(titlePref(fileName), title) }
    }

    // ---- Aufnahmen: Sendung laut Programm (für „Details“ in Downloads), Schlüssel wie beim Titel ----
    class RecordingInfo(
        val show: String, val description: String, val start: Long, val end: Long,
        /** Ausweichsender, von dem die Aufnahme wirklich stammt; leer = vom gewählten */
        val source: String = "",
    )

    private fun recInfoPref(title: String) = "rec_info_" + title.lowercase().filter { it.isLetterOrDigit() }

    fun setRecordingInfo(c: Context, title: String, show: String, description: String, start: Long, end: Long) {
        val o = JSONObject().put("t", show).put("d", description).put("s", start).put("e", end)
        prefs(c).edit { putString(recInfoPref(title), o.toString()) }
    }

    /** Vom gewählten Sender kam nichts, aufgenommen wurde vom Ausweichsender [channel] */
    fun setRecordingSource(c: Context, title: String, channel: String) {
        val o = runCatching { JSONObject(prefs(c).getString(recInfoPref(title), null) ?: "{}") }.getOrDefault(JSONObject())
        prefs(c).edit { putString(recInfoPref(title), o.put("c", channel).toString()) }
    }

    fun recordingInfo(c: Context, title: String): RecordingInfo? {
        val raw = prefs(c).getString(recInfoPref(title), null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            RecordingInfo(o.optString("t"), o.optString("d"), o.optLong("s"), o.optLong("e"), o.optString("c"))
        }.getOrNull()
    }

    // ---- Code für den Erwachsenen-Ordner (nur als Prüfsumme gespeichert) ----
    /** Startseiten-Bild: fest gewählte Jahreszeit (spring/summer/autumn/winter) oder null = automatisch nach Datum */
    fun seasonOverride(c: Context): String? = prefs(c).getString("bg_season", null)

    fun setSeasonOverride(c: Context, season: String?) = prefs(c).edit {
        if (season == null) remove("bg_season") else putString("bg_season", season)
    }

    /** hier steckte schon einmal eine SD-Karte (Downloads.sdCard); nicht in der Sicherung */
    fun sdSeen(c: Context): Boolean = prefs(c).getBoolean("sd_seen", false)

    fun setSdSeen(c: Context) = prefs(c).edit { putBoolean("sd_seen", true) }

    /** gewähltes Feld der Farbskala (ui/Look.kt) für [kind], −1 = Vorgabe; nur dieses Gerät */
    fun lookColor(c: Context, kind: String): Int = prefs(c).getInt("look_$kind", -1)

    fun setLookColor(c: Context, kind: String, index: Int) = prefs(c).edit { putInt("look_$kind", index) }

    /** kleine Kachel [tile] der Startseite zeigen; nur dieses Gerät; Vorgabe an, Netflix und Paramount+ aus (zum Hinzufügen) */
    fun tileShown(c: Context, tile: String): Boolean = prefs(c).getBoolean("tile_$tile", tile != TILE_NETFLIX && tile != TILE_PARAMOUNT)

    const val TILE_NETFLIX = "netflix"
    const val TILE_PARAMOUNT = "paramount"

    fun setTileShown(c: Context, tile: String, on: Boolean) = prefs(c).edit { putBoolean("tile_$tile", on) }

    /** Sport-Reiter der Programmübersicht zeigen („nfl“, „cl“); nur dieses Gerät, Vorgabe an */
    fun sportShown(c: Context, key: String): Boolean = prefs(c).getBoolean("guide_$key", true)
    fun setSportShown(c: Context, key: String, on: Boolean) = prefs(c).edit { putBoolean("guide_$key", on) }

    /** Musikdienst der Musik-Kachel, null = noch nicht gewählt */
    fun musicService(c: Context): String? = prefs(c).getString("music_service", null)

    fun setMusicService(c: Context, id: String) = prefs(c).edit { putString("music_service", id) }

    /** Startseite in 3D für die Videobrille (Side-by-Side), nur dieses Gerät */
    fun stereo3d(c: Context): Boolean = prefs(c).getBoolean("stereo_3d", false)

    fun setStereo3d(c: Context, on: Boolean) = prefs(c).edit { putBoolean("stereo_3d", on) }

    /** Lautstärke aller Sender/Filme angleichen (LoudnessProcessor), nur dieses Gerät; Vorgabe an */
    fun loudnessNormalize(c: Context): Boolean = prefs(c).getBoolean("loudness_norm", true)

    fun setLoudnessNormalize(c: Context, on: Boolean) = prefs(c).edit { putBoolean("loudness_norm", on) }

    /** kleine Uhrzeit oben rechts während der Wiedergabe (Player), nur dieses Gerät; Vorgabe aus */
    fun playerClock(c: Context): Boolean = prefs(c).getBoolean("player_clock", false)

    fun setPlayerClock(c: Context, on: Boolean) = prefs(c).edit { putBoolean("player_clock", on) }

    /** Vorrat bei Live-TV in Sekunden gegen Abrisse der Verbindung (LiveWatch), 0 = aus; nur dieses Gerät */
    fun liveReserve(c: Context): Int = prefs(c).getInt("live_reserve", 8)

    fun setLiveReserve(c: Context, seconds: Int) = prefs(c).edit { putInt("live_reserve", seconds) }

    /** Tag (yyyy-MM-dd), an dem im Hochland um Dresden Schnee lag – Automatik zeigt dann das Hochland-Bild */
    fun snowDay(c: Context): String? = prefs(c).getString("snow_day", null)

    fun setSnowDay(c: Context, day: String) = prefs(c).edit { putString("snow_day", day) }

    /** Tag, an dem in der Stadt Dresden Schnee lag – Automatik zeigt dann das Winterbild */
    fun citySnowDay(c: Context): String? = prefs(c).getString("city_snow_day", null)

    fun setCitySnowDay(c: Context, day: String) = prefs(c).edit { putString("city_snow_day", day) }

    /** Ort für das Wetter, nur dieses Gerät; Vorgabe Dresden */
    fun weatherPlace(c: Context): WeatherPlace = WeatherPlace.fromJson(prefs(c).getString("weather_place", null)) ?: WeatherPlace.DRESDEN

    fun setWeatherPlace(c: Context, p: WeatherPlace) = prefs(c).edit {
        if (p.isDresden) remove("weather_place") else putString("weather_place", p.toJson())
        // der heutige Schnee gehörte zum alten Ort
        remove("snow_day")
        remove("city_snow_day")
    }

    fun pinHash(c: Context): String? = prefs(c).getString("adult_pin", null)

    fun setPinHash(c: Context, hash: String?) {
        prefs(c).edit {
            if (hash == null) remove("adult_pin") else putString("adult_pin", hash)
            putLong("adult_pin_t", System.currentTimeMillis())
        }
        Sync.changed()
    }

    /** Zeitpunkt der letzten Änderung des Codes; ein älterer Code ohne Zeitpunkt zählt als 1 (schlägt „kein Code“) */
    fun pinStamp(c: Context): Long {
        val t = prefs(c).getLong("adult_pin_t", 0L)
        return if (t > 0L) t else if (pinHash(c) != null) 1L else 0L
    }

    /** Code eines anderen Geräts übernehmen, wenn er jünger gesetzt wurde */
    @Synchronized
    fun applyPin(c: Context, hash: String?, t: Long) {
        if (t <= pinStamp(c)) return
        prefs(c).edit {
            if (hash == null) remove("adult_pin") else putString("adult_pin", hash)
            putLong("adult_pin_t", t)
        }
    }

    /** Sortierung der Film- bzw. Serienlisten: 0 = zuletzt hinzugefügt/aktualisiert, 1 = Jahr (neueste zuerst) */
    fun sortMode(c: Context, kind: Kind): Int =
        prefs(c).getInt(if (kind == Kind.SERIES) "series_sort" else "movie_sort", 0)

    fun setSortMode(c: Context, kind: Kind, value: Int) =
        prefs(c).edit { putInt(if (kind == Kind.SERIES) "series_sort" else "movie_sort", value) }

    /** Sortierung je Kategorie (0 = zuletzt hinzugefügt, 1 = Jahr, 2 = A–Z); ohne eigene: die zuletzt gewählte */
    fun categorySort(c: Context, kind: Kind, catId: String): Int =
        prefs(c).getInt("sort_${kind.name}_$catId", sortMode(c, kind))

    fun setCategorySort(c: Context, kind: Kind, catId: String, value: Int) =
        prefs(c).edit { putInt("sort_${kind.name}_$catId", value) }

    // ---- Wiedergabe-Vorlieben ----

    /** bevorzugte Tonsprache (ISO-Code), Standard Deutsch */
    fun audioLanguage(c: Context): String = prefs(c).getString("audio_lang", "de") ?: "de"

    fun setAudioLanguage(c: Context, lang: String) = prefs(c).edit { putString("audio_lang", lang) }

    /** Untertitelgröße: 0 = klein, 1 = normal, 2 = groß */
    fun subtitleSize(c: Context): Int = prefs(c).getInt("sub_size", 1)

    fun setSubtitleSize(c: Context, value: Int) = prefs(c).edit { putInt("sub_size", value) }

    // ---- Weiterschauen (pro Profil, zuletzt geschaut zuerst) ----
    private const val MAX_CONTINUE = 20

    private fun continuePref(p: Profile) = "cont_" + p.hash

    /** Angefangener Film bzw. Folge mit Stelle und Gesamtlänge (ms) */
    data class Progress(val item: StreamItem, val position: Long, val duration: Long)

    fun continueList(c: Context, p: Profile): List<Progress> {
        val arr = runCatching { JSONArray(prefs(c).getString(continuePref(p), "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Progress(StreamItem.fromJson(o), o.optLong("pos"), o.optLong("dur"))
        }
    }

    private fun writeContinue(c: Context, p: Profile, list: List<Progress>) {
        val arr = JSONArray()
        list.take(MAX_CONTINUE).forEach { arr.put(it.item.toJson().put("pos", it.position).put("dur", it.duration)) }
        prefs(c).edit { putString(continuePref(p), arr.toString()) }
    }

    /** Stelle merken (nach vorn); pos 0 = fertig bzw. nicht angefangen → aus der Liste nehmen. */
    @Synchronized
    fun updateContinue(c: Context, p: Profile, item: StreamItem, pos: Long, dur: Long) {
        val rest = continueList(c, p).filter { it.item.favKey != item.favKey }
        // Xtream: ohne Adresse (dort stünde das Passwort); heruntergeladene Dateien behalten ihren Pfad
        val clean = if (p.type == ProfileType.XTREAM && !item.url.startsWith("file:")) item.copy(url = "") else item
        writeContinue(c, p, if (pos > 0L) listOf(Progress(clean, pos, dur)) + rest else rest)
        logSync(c, p, SYNC_CONT, item, on = pos > 0L, pos = pos, dur = dur)
    }

    // ---- Gesehen-Markierung (pro Profil) ----
    private fun watchedPref(p: Profile) = "watched_" + p.hash

    fun watchedKeys(c: Context, p: Profile): MutableSet<String> =
        HashSet(prefs(c).getStringSet(watchedPref(p), emptySet()) ?: emptySet())

    fun setWatched(c: Context, p: Profile, item: StreamItem, watched: Boolean) {
        val set = watchedKeys(c, p)
        if (if (watched) set.add(item.favKey) else set.remove(item.favKey)) {
            prefs(c).edit { putStringSet(watchedPref(p), set) }
        }
    }

    // ---- Sicherung: Favoriten, Verläufe, Einstellungen (ohne Zugangsdaten) als JSON ----

    /** Zugangsdaten sind mit einem Geräteschlüssel verschlüsselt und lassen sich nicht übertragen. */
    // sync_id: Gerätekennung für den Abgleich – zwei Geräte mit derselben würden sich gegenseitig ignorieren
    private val NOT_EXPORTED = setOf("profiles", "active", "sync_id", "sd_seen", ACCT_ADDED, ACCT_REMOVED)

    fun exportJson(c: Context): String {
        val o = JSONObject()
        for ((k, v) in prefs(c).all) {
            if (k in NOT_EXPORTED) continue
            val e = JSONObject()
            when (v) {
                is String -> e.put("s", v)
                is Int -> e.put("i", v)
                is Long -> e.put("l", v)
                is Boolean -> e.put("b", v)
                is Float -> e.put("f", v.toDouble())
                is Set<*> -> e.put("set", JSONArray(v.map { it.toString() }))
                else -> continue
            }
            o.put(k, e)
        }
        return JSONObject().put("app", "MyIPTV").put("version", 1).put("prefs", o).toString(2)
    }

    /** Liefert die Zahl der übernommenen Einträge; wirft bei einer ungültigen Datei. */
    fun importJson(c: Context, text: String): Int {
        val root = JSONObject(text)
        require(root.optString("app") == "MyIPTV") { "Keine MyIPTV-Sicherung" }
        val o = root.getJSONObject("prefs")
        var n = 0
        prefs(c).edit {
            for (k in o.keys()) {
                if (k in NOT_EXPORTED) continue
                val e = o.optJSONObject(k) ?: continue
                when {
                    e.has("s") -> putString(k, e.getString("s"))
                    e.has("i") -> putInt(k, e.getInt("i"))
                    e.has("l") -> putLong(k, e.getLong("l"))
                    e.has("b") -> putBoolean(k, e.getBoolean("b"))
                    e.has("f") -> putFloat(k, e.getDouble("f").toFloat())
                    e.has("set") -> {
                        val a = e.getJSONArray("set")
                        putStringSet(k, (0 until a.length()).mapTo(HashSet()) { a.getString(it) })
                    }
                    else -> continue
                }
                n++
            }
        }
        return n
    }

    // ---- Wiedergabeposition für Filme/Episoden ----
    private fun posPref(p: Profile?, item: StreamItem): String {
        val local = item.url.startsWith("file:")
        val scope = if (local || p == null) "local" else p.hash
        return "pos_" + scope + "_" + item.url.ifEmpty { item.favKey }.hashCode()
    }

    fun position(c: Context, p: Profile?, item: StreamItem): Long = prefs(c).getLong(posPref(p, item), 0L)

    fun setPosition(c: Context, p: Profile?, item: StreamItem, pos: Long) {
        prefs(c).edit {
            if (pos <= 0L) remove(posPref(p, item)) else putLong(posPref(p, item), pos)
        }
    }
}
