package de.myiptv.tv.ui

import android.content.Context
import android.util.Base64
import android.util.Log
import de.myiptv.tv.data.Kind
import de.myiptv.tv.data.Profile
import de.myiptv.tv.data.ProfileType
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.Sync
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Favoriten und ausgeblendete Kategorien auch unterwegs abgleichen (Nutzerwunsch 26.12.2026): je Profil EINE Datei
 * `listen/<Profil>.json` im privaten Repo der geteilten Aufnahmeliste ([RecShare.REPO], gleicher Schlüssel). Anders als
 * bei den Aufnahmen schreiben alle Geräte dieselbe Datei; das geht gut, weil je Eintrag die jüngere Änderung gilt
 * (gleiche Protokolle wie im Heimnetz, [Store.applySync]/[Store.applyHidden]): lesen, zusammenführen, nur bei
 * Unterschied schreiben, und bei gleichzeitigem Schreiben (409) noch einmal von vorn.
 *
 * Profil = Prüfsumme des Zugangs ([Owners.of]), Einträge ohne Adresse – keine Zugangsdaten in der Datei.
 * Abgeglichen wird das gewählte Profil, andere nur, wenn hier an ihnen etwas geändert wurde.
 */
object ListShare {
    private const val TAG = "MyIPTV-Listen"
    private const val DIR = "listen"

    /** ohne eigene Änderung höchstens so oft nachsehen (der Heimnetz-Abgleich meldet sich öfter) */
    private const val MIN_GAP_MS = 60_000L

    /** zuletzt gelesene bzw. geschriebene Fassung der Datei eines Profils */
    private class Seen(val etag: String?, val sha: String?, val body: JSONObject)

    private val seen = ConcurrentHashMap<String, Seen>()
    /** Profile mit eigenen, noch nicht hochgeladenen Änderungen */
    private val dirty: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val last = ConcurrentHashMap<String, Long>()
    private val io = Executors.newSingleThreadExecutor()
    private val queued = AtomicBoolean(false)

    /** Favorit oder Kategorien hier geändert – der gleich folgende Abgleich ([Sync.changed]) lädt es hoch */
    fun touched(p: Profile) {
        if (p.type == ProfileType.XTREAM) dirty += Owners.of(p)
    }

    /** im Hintergrund abgleichen; ohne Schlüssel oder Netz passiert nichts */
    fun sync(c: Context) {
        val a = c.applicationContext
        if (!RecShare.enabled(a) || !queued.compareAndSet(false, true)) return
        io.execute {
            queued.set(false)
            try {
                val active = Store.activeProfile(a)
                var changed = false
                for (p in Store.profiles(a)) {
                    if (p.type != ProfileType.XTREAM) continue
                    val id = Owners.of(p)
                    val own = id in dirty
                    val due = p.key == active?.key && System.currentTimeMillis() - (last[id] ?: 0L) >= MIN_GAP_MS
                    if ((own || due) && syncProfile(a, p, id)) changed = true
                }
                if (changed) Sync.listsChanged()
            } catch (e: Exception) {
                Log.w(TAG, "Abgleich: $e")
            }
        }
    }

    /** true = hier hat sich etwas geändert */
    private fun syncProfile(c: Context, p: Profile, id: String): Boolean {
        val token = RecShare.token(c) ?: return false
        val url = RecShare.API + "$DIR/$id.json"
        var changed = false
        for (attempt in 0 until 4) {
            val before = seen[id]
            val r = RecShare.request("GET", url, token, etag = before?.etag)
            val now = when (r.code) {
                304 -> before ?: return changed
                200 -> {
                    val o = JSONObject(r.text)
                    val text = o.optString("content")
                    // über 1 MB liefert GitHub hier keinen Inhalt – dann nichts überschreiben
                    if (text.isEmpty() && o.optLong("size") > 0L) return changed
                    val body = runCatching { JSONObject(String(Base64.decode(text, Base64.DEFAULT), Charsets.UTF_8)) }
                        .getOrDefault(JSONObject())
                    Seen(r.etag, o.optString("sha"), body)
                }
                404 -> Seen(null, null, JSONObject()) // noch kein Gerät hat geschrieben
                else -> {
                    Log.i(TAG, "Lesen: ${r.code}")
                    return changed
                }
            }
            seen[id] = now
            // erst abhaken, dann den eigenen Stand lesen: eine Änderung währenddessen kommt beim nächsten Mal mit
            dirty -= id
            if (merge(c, p, now.body)) changed = true
            val body = state(c, p)
            if (!newer(body, now.body)) {
                last[id] = System.currentTimeMillis()
                return changed
            }
            val req = JSONObject().put("message", RecShare.deviceName(c) + ": Favoriten und Kategorien")
                .put("content", Base64.encodeToString(body.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            now.sha?.let { req.put("sha", it) }
            val w = RecShare.request("PUT", url, token, body = req.toString())
            when (w.code) {
                200, 201 -> {
                    val sha = runCatching { JSONObject(w.text).optJSONObject("content")?.optString("sha") }.getOrNull()
                    seen[id] = Seen(null, sha, body)
                    last[id] = System.currentTimeMillis()
                    Log.i(TAG, "geschrieben")
                    return changed
                }
                // gleichzeitig hat ein anderes Gerät geschrieben: dessen Stand holen und noch einmal
                409, 422 -> {
                    dirty += id
                    seen.remove(id)
                    Thread.sleep(500L + (Math.random() * 1500).toLong())
                }
                else -> {
                    dirty += id
                    Log.i(TAG, "Schreiben: ${w.code}")
                    return changed
                }
            }
        }
        return changed
    }

    private fun merge(c: Context, p: Profile, o: JSONObject): Boolean {
        var changed = o.optJSONObject("fav")?.let { Store.applySync(c, p, Store.SYNC_FAV, it) } ?: false
        val hidden = o.optJSONObject("hidden") ?: return changed
        for (k in Kind.entries) {
            val h = hidden.optJSONObject(k.name) ?: continue
            val ids = h.optJSONArray("ids") ?: continue
            val set = (0 until ids.length()).mapTo(HashSet()) { ids.optString(it) }
            if (Store.applyHidden(c, p, k, set, h.optLong("t"))) changed = true
        }
        return changed
    }

    /** eigener Stand, gleiches Format wie im Heimnetz-Abgleich */
    private fun state(c: Context, p: Profile): JSONObject {
        val hidden = JSONObject()
        for (k in Kind.entries) {
            hidden.put(
                k.name,
                JSONObject().put("t", Store.hiddenStamp(c, p, k)).put("ids", JSONArray(Store.hiddenCategories(c, p, k).sorted())),
            )
        }
        return JSONObject().put("app", "MyIPTV").put("v", 1).put("fav", Store.syncLog(c, p, Store.SYNC_FAV)).put("hidden", hidden)
    }

    /** steht in [mine] etwas Jüngeres als in [there]? */
    private fun newer(mine: JSONObject, there: JSONObject): Boolean {
        for (part in listOf("fav", "hidden")) {
            val m = mine.optJSONObject(part) ?: continue
            val t = there.optJSONObject(part)
            for (k in m.keys()) if ((m.optJSONObject(k)?.optLong("t") ?: 0L) > (t?.optJSONObject(k)?.optLong("t") ?: 0L)) return true
        }
        return false
    }
}
