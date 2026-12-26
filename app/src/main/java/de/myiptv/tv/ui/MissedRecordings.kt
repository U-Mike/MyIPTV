package de.myiptv.tv.ui

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import de.myiptv.tv.data.Nas
import de.myiptv.tv.data.Sync
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Aufnahmen, aus denen nichts geworden ist – mit Grund (Nutzerwunsch 21.12.2026: eine geplante Sendung schien morgens
 * zu fehlen, und nirgends stand etwas dazu – sie war da, aber falsch einsortiert, siehe [RecTitles]). Vorher
 * verschwanden nicht abgeholte Aufträge und verpasste Pläne still, gescheiterte Aufnahmen standen nur auf dem Gerät
 * selbst, nur bis zum nächsten App-Start und oft mit falschem Grund („NAS nicht erreichbar“) in „Downloads“.
 *
 * Jetzt endet jede geplante oder begonnene Aufnahme als Datei oder als Eintrag hier. Einträge bleiben, bis der Nutzer
 * sie entfernt (höchstens [KEEP_MS] nach der Sendung), und gehen über [RecShare] an die anderen Geräte – der Grund
 * steht also auch dort in „Downloads“, wo die Aufnahme beauftragt wurde. Entfernen gilt auf allen Geräten ([dismiss]).
 */
object MissedRecordings {
    /** nie begonnen: Gerät aus bzw. nicht aufgewacht, Auftrag nicht abgeholt */
    const val MISSED = "missed"

    /** begonnen, aber nicht (oder nicht vollständig) gespeichert */
    const val FAILED = "failed"

    /** ausgelassen, weil auf einem anderen Gerät weitergeschaut wurde */
    const val SKIPPED = "skipped"

    /** Auftrag vom Zielgerät abgelehnt (z. B. Überschneidung) */
    const val REJECTED = "rejected"

    /** so lange nach dem Ende der Sendung stehen Einträge höchstens in „Downloads“ */
    const val KEEP_MS = 7L * 24 * 60 * 60 * 1000

    /** entfernte etwas länger merken, als sie auf einem anderen Gerät noch stehen können */
    private const val DISMISS_KEEP_MS = 9L * 24 * 60 * 60 * 1000
    private const val MAX_ENTRIES = 30

    /** Lebenszeichen einer laufenden Aufnahme höchstens so oft speichern */
    private const val ALIVE_MS = 60_000L
    private const val TAG = "MyIPTV-Rec"

    class Entry(
        /** auf allen Geräten gleich: „p:<Gerät>-<Plan>“, „r:<Gerät>-<Beginn>“ (ohne Plan), „o:<Auftrag>“ */
        val id: String,
        val kind: String,
        val title: String,
        val icon: String,
        /** Sendung von/bis */
        val start: Long,
        val end: Long,
        val reason: String,
        /** Teil-Datei auf dem NAS, die später noch fertig benannt wird – dann ist die Aufnahme da, der Eintrag geht */
        val part: String = "",
        /** Profil ([Owners]); leer = unbekannt (Einträge älterer Versionen) */
        val owner: String = "",
    ) {
        fun json(): JSONObject = JSONObject().put("id", id).put("kind", kind).put("title", title).put("icon", icon)
            .put("start", start).put("end", end).put("why", reason).put("part", part).put("own", owner)
    }

    /** Zeile in „Downloads“; [device] = Name des Geräts, das aufnehmen sollte, leer = dieses hier */
    class Item(val entry: Entry, val device: String = "")

    fun entryOf(o: JSONObject) = Entry(
        o.optString("id"), o.optString("kind"), o.optString("title"), o.optString("icon"),
        o.optLong("start"), o.optLong("end"), o.optString("why"), o.optString("part"), o.optString("own"),
    )

    /** Kennung zu einem Plan ([planId] ≠ 0) bzw. zu einer von Hand gestarteten Aufnahme auf Gerät [device] */
    fun idOf(device: String, planId: Long, start: Long): String =
        if (planId != 0L) "p:$device-$planId" else "r:$device-$start"

    /** kurz für die Kachel */
    fun label(kind: String): String = when (kind) {
        MISSED -> "Verpasst"
        SKIPPED -> "Ausgelassen"
        REJECTED -> "Abgelehnt"
        else -> "Fehler"
    }

    /** Überschrift über dem Grund */
    fun headline(kind: String): String = when (kind) {
        MISSED -> "Aufnahme verpasst"
        SKIPPED -> "Aufnahme ausgelassen"
        REJECTED -> "Aufnahme abgelehnt"
        else -> "Aufnahme fehlgeschlagen"
    }

    // ---------------------------------------------------------------- Speicher (eigene Prefs)

    private val lock = Any()
    @Volatile private var entryCache: List<Entry>? = null
    @Volatile private var dismissCache: Map<String, Long>? = null

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("missed", Context.MODE_PRIVATE)

    private fun array(c: Context, key: String): List<JSONObject> = runCatching {
        val a = JSONArray(prefs(c).getString(key, null) ?: "[]")
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }.getOrDefault(emptyList())

    private fun saveArray(c: Context, key: String, items: List<JSONObject>) {
        val a = JSONArray()
        items.forEach { a.put(it) }
        prefs(c).edit { putString(key, a.toString()) }
    }

    /** Einträge dieses Geräts, die noch nicht entfernt sind */
    fun own(c: Context): List<Entry> {
        val all = entryCache ?: synchronized(lock) {
            entryCache ?: array(c, "entries").map { entryOf(it) }.also { entryCache = it }
        }
        val now = System.currentTimeMillis()
        return all.filter { now - it.end < KEEP_MS }
    }

    private fun save(c: Context, list: List<Entry>) {
        val keep = list.sortedBy { it.start }.takeLast(MAX_ENTRIES)
        entryCache = keep
        saveArray(c, "entries", keep.map { it.json() })
    }

    /** hier entfernte Einträge (Kennung → wann) */
    private fun dismissedAt(c: Context): Map<String, Long> = dismissCache ?: synchronized(lock) {
        dismissCache ?: HashMap<String, Long>().also { m ->
            runCatching {
                val o = JSONObject(prefs(c).getString("dismissed", null) ?: "{}")
                for (k in o.keys()) m[k] = o.optLong(k)
            }
            dismissCache = m
        }
    }

    /** Kennungen der hier entfernten Einträge – gehen mit der geteilten Liste an die anderen Geräte */
    fun dismissed(c: Context): Set<String> {
        val now = System.currentTimeMillis()
        return dismissedAt(c).filterValues { now - it < DISMISS_KEEP_MS }.keys
    }

    // ---------------------------------------------------------------- Einträge

    fun add(c: Context, e: Entry) {
        synchronized(lock) {
            if (e.id in dismissed(c)) return
            save(c, own(c).filter { it.id != e.id } + e)
        }
        Log.i(TAG, "${headline(e.kind)}: „${e.title}“ – ${e.reason}")
        LiveRecorder.notifyChanged()
    }

    private fun add(c: Context, p: RecordingPlans.Plan, kind: String, reason: String) = add(
        c,
        Entry(
            idOf(RecShare.deviceId(c), p.id, p.showStart), kind, p.title, p.icon,
            p.showStart, p.end - LiveRecorder.POST_PAD_MS, reason, owner = Owners.ofUrl(c, p.url),
        ),
    )

    /** geplante Aufnahme konnte nicht beginnen */
    fun failed(c: Context, p: RecordingPlans.Plan, reason: String) = add(c, p, FAILED, reason)

    /** geplante Aufnahme auf Wunsch eines anderen Geräts ausgelassen */
    fun skipped(c: Context, p: RecordingPlans.Plan, by: String) = add(c, p, SKIPPED, "Auf „$by“ wurde weitergeschaut.")

    /** geplante Aufnahme nie begonnen: War das Gerät aus, oder ist es nur nicht aufgewacht? */
    fun missed(c: Context, p: RecordingPlans.Plan) {
        // Laufzeit seit dem Einschalten zählt auch im Standby → jetzt − Laufzeit = wann eingeschaltet
        val boot = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val why = if (boot > p.start) "Das Gerät war zur Sendezeit aus, es läuft erst wieder seit ${clock(boot, p.showStart)}."
        else "Das Gerät ist zur Sendezeit nicht aus dem Standby aufgewacht."
        val online = RecShare.lastOnline(c)
        add(c, p, MISSED, why + if (online > 0L) " Davor war es zuletzt online: ${clock(online, p.showStart)}." else "")
    }

    /** alles, was in „Downloads“ stehen soll: eigene Einträge und die der anderen Geräte, ohne entfernte */
    fun all(c: Context): List<Item> {
        // die Teil-Datei hat inzwischen ein anderes Gerät fertig benannt: dann ist die Aufnahme da
        val nas = Nas.cachedNames()
        own(c).filter { it.part.isNotEmpty() && it.part !in nas && it.part.removeSuffix(".part") in nas }.forEach { recovered(c, it.part) }
        val gone = dismissed(c) + RecShare.dismissedElsewhere()
        val out = LinkedHashMap<String, Item>()
        for (e in own(c)) out[e.id] = Item(e)
        // derselbe Auftrag kann hier und auf dem Zielgerät stehen – einmal genügt
        for (i in RecShare.missed(c)) if (i.entry.id !in out) out[i.entry.id] = i
        return out.values.filter { it.entry.id !in gone }
    }

    /** „Entfernen“ in Downloads: hier und – über die geteilte Liste – auf allen anderen Geräten */
    fun dismiss(c: Context, id: String) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val m = dismissedAt(c).filterValues { now - it < DISMISS_KEEP_MS } + (id to now)
            dismissCache = m
            val o = JSONObject()
            for ((k, v) in m) o.put(k, v)
            prefs(c).edit { putString("dismissed", o.toString()) }
            save(c, own(c).filter { it.id != id })
        }
        // nicht bestätigter Auftrag: das Zielgerät muss auch nicht mehr antworten
        if (id.startsWith("o:")) RecShare.dropOrder(c, id.removePrefix("o:"))
        LiveRecorder.notifyChanged()
        Sync.changed()
    }

    /** Sendung nach einer Ablehnung neu geplant (hier oder auf einem anderen Gerät): die Ablehnung ist erledigt */
    fun replanned(c: Context, title: String) = drop(c) { it.kind == REJECTED && it.title == title }

    /** auf anderen Geräten entfernte Einträge hier auch löschen */
    fun dropDismissed(c: Context, ids: Set<String>) = drop(c) { it.id in ids }

    /** liegengebliebene Teil-Datei ist jetzt als Aufnahme da ([LiveRecorder.recoverParts]) */
    fun recovered(c: Context, part: String) = drop(c) { it.part == part }

    private fun drop(c: Context, which: (Entry) -> Boolean) {
        synchronized(lock) {
            val mine = own(c)
            val keep = mine.filterNot(which)
            if (keep.size == mine.size) return
            save(c, keep)
        }
        LiveRecorder.notifyChanged()
    }

    // ---------------------------------------------------------------- laufende Aufnahmen

    /** Aufnahmen, die in diesem Prozess laufen (bzw. noch fertig geschrieben werden) */
    private val running = HashMap<String, Entry>()
    private var aliveSaved = 0L

    /** Aufnahme beginnt: bis zum Ende in den Prefs vermerkt – stirbt die App vorher, meldet es [checkInterrupted] */
    fun begin(c: Context, id: String, title: String, icon: String, start: Long, end: Long, owner: String) {
        val e = Entry(id, FAILED, title, icon, start, end, "", owner = owner)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            running[id] = e
            aliveSaved = now
            saveArray(c, "running", array(c, "running").filter { it.optString("id") != id } + e.json().put("alive", now))
        }
    }

    /** Lebenszeichen aus der laufenden Aufnahme; [saved] = es ist schon etwas auf dem NAS */
    fun alive(c: Context, id: String, saved: Boolean) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (now - aliveSaved < ALIVE_MS) return
            aliveSaved = now
            val list = array(c, "running")
            list.firstOrNull { it.optString("id") == id }?.put("alive", now)?.put("saved", saved)
            saveArray(c, "running", list)
        }
    }

    private fun forget(c: Context, id: String): Entry? = synchronized(lock) {
        saveArray(c, "running", array(c, "running").filter { it.optString("id") != id })
        running.remove(id)
    }

    /** Aufnahme ist als Datei gespeichert */
    fun done(c: Context, id: String) {
        forget(c, id)
    }

    /** Aufnahme gescheitert; [part] = Teil-Datei, die auf dem NAS noch fertig benannt wird */
    fun fail(c: Context, id: String, end: Long, reason: String, part: String = "") {
        val e = forget(c, id) ?: return
        add(c, Entry(id, FAILED, e.title, e.icon, e.start, end, reason, part, e.owner))
    }

    /** noch als laufend vermerkt, aber nicht in diesem Prozess: App beendet oder Gerät ausgegangen */
    fun checkInterrupted(c: Context) {
        val dead = synchronized(lock) {
            val (here, dead) = array(c, "running").partition { it.optString("id") in running }
            if (dead.isEmpty()) return
            saveArray(c, "running", here)
            dead
        }
        val boot = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        for (o in dead) {
            val e = entryOf(o)
            val alive = o.optLong("alive")
            val why = (if (boot > alive) "Das Gerät ist während der Aufnahme ausgegangen" else "MyIPTV wurde während der Aufnahme beendet") +
                " (zuletzt aktiv: ${clock(alive, e.start)})." +
                if (o.optBoolean("saved")) " Was bis dahin auf dem NAS ankam, erscheint hier als eigene Aufnahme." else ""
            add(c, Entry(e.id, FAILED, e.title, e.icon, e.start, e.end, why, owner = e.owner))
        }
    }

    // ---------------------------------------------------------------- Zeiten

    /** „02:19 Uhr“ – an einem anderen Tag als die Sendung ([ref]) mit Datum: „20.12., 22:40 Uhr“ */
    fun clock(t: Long, ref: Long): String {
        val day = SimpleDateFormat("dd.MM.", Locale.GERMANY)
        val d = day.format(Date(t))
        return (if (d == day.format(Date(ref))) "" else "$d, ") + LiveRecorder.timeText(t) + " Uhr"
    }
}
