package de.myiptv.tv.ui

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import de.myiptv.tv.data.Downloads
import de.myiptv.tv.data.Kind
import de.myiptv.tv.data.Nas
import de.myiptv.tv.data.Profile
import de.myiptv.tv.data.ProfileType
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.StreamItem
import de.myiptv.tv.data.XtreamSource
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Zu welchem Profil gehören Aufnahmen und Downloads? (Nutzerwunsch 26.12.2026: „Downloads“ zeigt nur, was mit dem
 * gerade gewählten Profil aufgenommen oder geladen wurde – auf allen Geräten mit diesem Profil dasselbe.)
 *
 * Ein Profil ist hier sein Zugang als Prüfsumme ([RecShare.acctOf], ohne Zugangsdaten) – auf allen Geräten gleich,
 * auch wenn das Profil umbenannt wird. Geplante und laufende Aufnahmen tragen ihn schon in der Stream-Adresse; für
 * fertige Dateien steht er hier, für Dateien auf dem NAS auch in der geteilten Liste (Feld „files“, je Datei gilt der
 * jüngste Eintrag). Was keinem Profil zugeordnet ist, bleibt in allen sichtbar – nie still verstecken.
 *
 * Nur die ANZEIGE richtet sich danach: Überschneidungen, „Zugang belegt“ usw. ([RecShare]) prüfen weiter alles.
 */
object Owners {
    private const val TAG = "MyIPTV-Profil"

    /** Zeitstempel für nachträglich zugeordnete alte Dateien: jede echte Zuordnung ist jünger */
    private const val OLD = 1L

    /** so viele eigene Zuordnungen gehen an die anderen Geräte bzw. bleiben insgesamt gemerkt */
    private const val MAX_SHARED = 400
    private const val MAX_KEPT = 3000

    /** [mine]: von diesem Gerät zugeordnet – nur die schreibt es in seine Datei */
    private class Mark(val owner: String, val t: Long, val mine: Boolean)

    private val lock = Any()
    @Volatile private var cache: Map<String, Mark>? = null

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("owners", Context.MODE_PRIVATE)

    private fun sha(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }.take(12)

    // ---------------------------------------------------------------- Profile

    private val ids = ConcurrentHashMap<String, String>()

    /** Kennung eines Profils */
    fun of(p: Profile): String = ids.getOrPut(p.key) {
        if (p.type == ProfileType.XTREAM) RecShare.acctOf(XtreamSource(p).streamUrl(StreamItem(Kind.LIVE, "0", "")))
        else "m" + sha(p.key)
    }

    fun active(c: Context): String? = Store.activeProfile(c)?.let { of(it) }

    /** Profil, zu dem eine Stream-Adresse gehört (geplante Aufnahmen laufen auch, wenn ein anderes gewählt ist) */
    fun ofUrl(c: Context, url: String): String {
        val acct = RecShare.acctOf(url)
        val list = Store.profiles(c)
        if (list.any { it.type == ProfileType.XTREAM && of(it) == acct }) return acct
        // Server oder Benutzer inzwischen geändert
        resolve(c, acct).let { if (it != acct) return it }
        // Adressen aus einer M3U-Playlist verraten die Playlist nicht
        val m3u = Store.activeProfile(c)?.takeIf { it.type == ProfileType.M3U } ?: list.firstOrNull { it.type == ProfileType.M3U }
        return if (m3u != null) of(m3u) else acct
    }

    /** Server oder Benutzer des Profils geändert: Älteres steht noch unter der alten Kennung */
    fun moved(c: Context, old: Profile, new: Profile) {
        val from = of(old)
        val to = of(new)
        if (from == to) return
        synchronized(lock) {
            val alias = JSONObject(prefs(c).getString("alias", null) ?: "{}")
            alias.remove(to)
            alias.put(from, to)
            prefs(c).edit { putString("alias", alias.toString()) }
            // eigene Zuordnungen umschreiben: Geräte, die erst später dazukommen, kennen die alte Kennung nicht
            save(c, marks(c).mapValues { (_, m) -> if (m.mine && m.owner == from) Mark(to, m.t + 1, true) else m })
        }
        RecShare.publishSoon()
    }

    private fun resolve(c: Context, owner: String): String {
        if (Store.profiles(c).any { of(it) == owner }) return owner
        val alias = runCatching { JSONObject(prefs(c).getString("alias", null) ?: "{}") }.getOrNull() ?: return owner
        var o = owner
        for (i in 0 until 10) o = alias.optString(o).ifEmpty { return o }
        return o
    }

    /** im gewählten Profil zeigen? Leer = keinem zugeordnet → immer */
    fun visible(c: Context, owner: String): Boolean {
        if (owner.isEmpty()) return true
        val now = active(c) ?: return true
        return owner == now || resolve(c, owner) == now
    }

    /** Name des Profils, null = keinem (bekannten) zugeordnet */
    fun nameOf(c: Context, owner: String): String? {
        if (owner.isEmpty()) return null
        val o = resolve(c, owner)
        return Store.profiles(c).firstOrNull { of(it) == o }?.name
    }

    // ---------------------------------------------------------------- Dateien

    /** Dateien im Gerät („l…“) gehen nur dieses Gerät etwas an, die auf dem NAS („n…“) sehen alle */
    private fun keyOf(file: File) = (if (Nas.isNas(file)) "n" else "l") + sha(file.name)

    private fun marks(c: Context): Map<String, Mark> = cache ?: synchronized(lock) {
        cache ?: HashMap<String, Mark>().also { m ->
            runCatching {
                val o = JSONObject(prefs(c).getString("files", null) ?: "{}")
                for (k in o.keys()) {
                    val e = o.optJSONObject(k) ?: continue
                    m[k] = Mark(e.optString("a"), e.optLong("t"), e.optBoolean("m"))
                }
            }
            cache = m
        }
    }

    /** unter [lock] */
    private fun save(c: Context, all: Map<String, Mark>) {
        val keep = if (all.size <= MAX_KEPT) all
        else all.entries.sortedByDescending { it.value.t }.take(MAX_KEPT).associate { it.key to it.value }
        cache = keep
        val o = JSONObject()
        for ((k, m) in keep) o.put(k, JSONObject().put("a", m.owner).put("t", m.t).put("m", m.mine))
        prefs(c).edit { putString("files", o.toString()) }
    }

    /** Kennung des Profils, mit dem [file] aufgenommen bzw. geladen wurde; leer = unbekannt */
    fun ofFile(c: Context, file: File): String = marks(c)[keyOf(file)]?.owner ?: ""

    fun setFile(c: Context, file: File, owner: String) {
        if (owner.isEmpty()) return
        val key = keyOf(file)
        synchronized(lock) {
            if (marks(c)[key]?.owner == owner) return
            save(c, marks(c) + (key to Mark(owner, System.currentTimeMillis(), true)))
        }
        if (Nas.isNas(file)) {
            RecShare.publishSoon()
            de.myiptv.tv.data.Sync.changed()
        }
    }

    /** eigene Zuordnungen von NAS-Dateien für die geteilte Liste */
    fun shared(c: Context): JSONObject {
        val o = JSONObject()
        marks(c).entries.filter { it.value.mine && it.key.startsWith("n") }
            .sortedWith(compareByDescending<Map.Entry<String, Mark>> { it.value.t }.thenBy { it.key }).take(MAX_SHARED)
            .sortedBy { it.key }
            .forEach { (k, m) -> o.put(k, JSONObject().put("a", m.owner).put("t", m.t)) }
        return o
    }

    /** Zuordnungen anderer Geräte übernehmen; je Datei gilt die jüngste. true = etwas geändert */
    fun merge(c: Context, lists: List<JSONObject>): Boolean {
        synchronized(lock) {
            val all = HashMap(marks(c))
            var changed = false
            for (o in lists) for (k in o.keys()) {
                val e = o.optJSONObject(k) ?: continue
                val t = e.optLong("t")
                val owner = e.optString("a")
                if (!k.startsWith("n") || owner.isEmpty() || t <= (all[k]?.t ?: 0L)) continue
                all[k] = Mark(owner, t, false)
                changed = true
            }
            if (changed) save(c, all)
            return changed
        }
    }

    // ---------------------------------------------------------------- Dateien von vor dieser Version

    /**
     * Einmal je Gerät: Dateien von vor dieser Version einem Profil zuordnen. Dateien im Gerät dem hier gewählten; die
     * auf dem NAS ordnet nur das Aufnahmegerät zu – dem Profil, mit dem es aufnimmt (geplante Aufnahme), sonst dem
     * gewählten. Falsch geraten? In „Downloads“ lässt sich das Profil einer Aufnahme ändern.
     */
    fun adoptOld(c: Context) {
        val a = c.applicationContext
        val p = prefs(a)
        val active = active(a) ?: return
        val local = !p.getBoolean("old_local", false)
        val nas = !p.getBoolean("old_nas", false) && Nas.enabled(a) && RecShare.role(a) == RecShare.Role.ALL
        if (!local && !nas) return
        Thread({
            runCatching {
                // was andere Geräte schon zugeordnet haben, gilt
                if (nas && RecShare.enabled(a) && !RecShare.refresh(a, 60_000L)) return@runCatching
                val files = Downloads.files(a)
                val (onNas, here) = files.partition { Nas.isNas(it) }
                if (local) {
                    adopt(a, here, active)
                    p.edit { putBoolean("old_local", true) }
                }
                // (leere Liste: NAS gerade nicht erreichbar – beim nächsten Start noch einmal)
                if (nas && onNas.isNotEmpty()) {
                    adopt(a, onNas, RecordingPlans.plans(a).firstOrNull()?.let { ofUrl(a, it.url) } ?: active)
                    p.edit { putBoolean("old_nas", true) }
                    RecShare.publishSoon()
                    LiveRecorder.notifyChanged()
                }
            }.onFailure { Log.w(TAG, "Zuordnen: $it") }
        }, "Alte Dateien zuordnen").start()
    }

    private fun adopt(c: Context, files: List<File>, owner: String) {
        synchronized(lock) {
            val have = marks(c)
            val new = files.map { keyOf(it) }.filter { it !in have }
            if (new.isEmpty()) return
            save(c, have + new.associateWith { Mark(owner, OLD, true) })
            Log.i(TAG, "${new.size} ältere Dateien zugeordnet")
        }
    }
}
