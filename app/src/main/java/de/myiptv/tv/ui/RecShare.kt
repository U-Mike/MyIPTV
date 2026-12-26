package de.myiptv.tv.ui

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import de.myiptv.tv.data.Crypto
import de.myiptv.tv.data.Downloads
import de.myiptv.tv.data.Http
import de.myiptv.tv.data.Kind
import de.myiptv.tv.data.ProfileType
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.StreamItem
import de.myiptv.tv.data.XtreamSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Aufnahmen geräteübergreifend (Nutzerwunsch 18.12.2026). Der Zugang erlaubt nur EINEN Stream – schaut man auf
 * einem Gerät, während ein anderes aufnimmt, stört man die Aufnahme. Deshalb legt jedes MyIPTV-Gerät seine
 * geplanten und laufenden Aufnahmen als eigene Datei im privaten GitHub-Repo [REPO] ab (`geraete/<Kennung>.json`,
 * auch unterwegs erreichbar) und liest die Dateien der anderen:
 * - Senderlisten, Kategorien, Programmübersicht, Live-TV-Kachel und Downloads zeigen sie wie die eigenen (Punkte).
 * - Vor dem Abspielen bzw. kurz vor Beginn einer fremden Aufnahme fragt der Player; ohne Antwort hat die Aufnahme
 *   Vorrang. Die Antwort („auslassen“/„beenden“) steht in der Datei des fragenden Geräts – das aufnehmende liest sie
 *   beim Start der Aufnahme und währenddessen alle 30 s ([RecordingService]).
 * - Aufträge (Nutzerwunsch 18.12.2026): auf einem Gerät eine Aufnahme für ein anderes planen bzw. dort löschen.
 *   Welches Gerät aufnimmt, legt seine Rolle fest ([Role]: vorgegeben ist der Fire TV Stick 4K).
 *   Der Auftrag steht in der Datei des Auftraggebers; das Zielgerät holt ihn ab – im Heimnetz sofort über den
 *   Abgleich ([lanFile]/[mergeLan]), sonst über GitHub, im Standby alle [POLL_MS] ([RecSharePollReceiver]) –,
 *   führt ihn aus und meldet das Ergebnis in seiner Datei.
 * - Wird aus einer Aufnahme nichts (Nutzerwunsch 21.12.2026), steht der Grund in der Datei des Geräts und damit in
 *   „Downloads“ aller Geräte; meldet sich ein Gerät gar nicht, sagt [missed] das selbst.
 * - Downloads halten vor einer Aufnahme (auch einer eigenen) an und laufen danach weiter ([guard]).
 * Jedes Gerät schreibt nur seine eigene Datei (keine Schreibkonflikte). In den Dateien stehen KEINE Zugangsdaten:
 * Sender als Stream-Nummer, Zugang als Prüfsumme aus Server und Benutzer ([keyOf]); das Zielgerät baut die
 * Stream-Adresse aus seinen eigenen Profilen ([urlFor]).
 * Ohne Schlüssel ([token]) oder ohne Netz läuft alles wie bisher.
 */
object RecShare {
    /** privates Repo des Nutzers (angelegt am 18.12.2026) – Schlüssel: Fine-grained Token nur für dieses Repo */
    const val REPO = "U-Mike/MyIPTV-Daten"
    private const val DIR = "geraete"
    @JvmField internal var API = "https://api.github.com/repos/$REPO/contents/"
    private const val TAG = "MyIPTV-Share"

    /** Antwort an ein anderes Gerät: geplante Aufnahme auslassen bzw. laufende beenden */
    const val SKIP = "skip"
    const val STOP = "stop"

    /** Auftrag an ein anderes Gerät: Aufnahme planen bzw. geplante löschen */
    private const val ADD = "add"
    private const val DEL = "del"

    /** so oft holt ein Gerät, das Aufträge annimmt, sie im Standby ab */
    const val POLL_MS = 15L * 60 * 1000
    private const val POLL_REQUEST = 0x5EC0

    /** eigene Antworten so lange in der Datei behalten */
    private const val ANSWER_KEEP_MS = 24L * 60 * 60 * 1000

    /**
     * Ergebnisse ausgeführter Aufträge länger: Der Auftraggeber kann tagelang aus sein – fehlte das Ergebnis dann,
     * hielte er den Auftrag für nie abgeholt
     */
    private const val RESULT_KEEP_MS = 30L * 24 * 60 * 60 * 1000

    /** ausgeführte Aufträge so lange merken (nie doppelt ausführen, auch wenn der Auftraggeber lange aus ist) */
    private const val DONE_KEEP_MS = 60L * 24 * 60 * 60 * 1000

    /** so lange nach dem Ende einer Aufnahme darf ihr Gerät noch brauchen, das zu melden (mehr als einmal [POLL_MS]) */
    private const val REPORT_MS = 20L * 60 * 1000

    /** Pause zwischen zwei Kontakten, ab der sie als getrennt gelten ([lastOnline]) */
    private const val ONLINE_GAP_MS = 5L * 60 * 1000

    /** geplante Aufnahme ohne Lebenszeichen des Geräts gilt so lange nach ihrem Beginn als laufend */
    private const val START_GRACE_MS = 3L * 60 * 1000

    private const val PUB_OK = 0
    private const val PUB_RETRY = 1
    private const val PUB_FATAL = 2

    /** geplante oder laufende Aufnahme eines anderen Geräts (oder eigener, noch nicht angenommener Auftrag) */
    class Entry(
        val device: String,
        val deviceName: String,
        /** Zugang (Prüfsumme) – nur Aufnahmen desselben Zugangs stören sich */
        val acct: String,
        /** Sender: Stream-Nummer beim Anbieter */
        val sid: String,
        val channel: String,
        val title: String,
        val icon: String,
        /** Aufnahme von/bis (mit Vor- und Nachlauf) */
        val start: Long,
        val end: Long,
        /** Sendung von/bis (Programmübersicht) */
        val showStart: Long,
        val showEnd: Long,
        /** Kennung des Plans auf dem anderen Gerät, 0 = von Hand gestartet */
        val pid: Long,
        /** Kennung der laufenden Aufnahme, leer = noch nicht begonnen */
        val rk: String,
        val running: Boolean,
        /** eigener Auftrag an [device], noch nicht angenommen */
        val pending: Boolean = false,
        /** Kennung dieses Auftrags (nur [pending]) */
        val oid: String = "",
        private val own: String = "",
    ) {
        /** Profil, zu dem die Aufnahme gehört ([Owners]) – ältere Versionen schreiben nur den Zugang */
        val owner: String get() = own.ifEmpty { acct }

        /** eindeutig je Gerät und Plan bzw. Aufnahme bzw. Auftrag */
        val key: String
            get() = device + "|" + when {
                rk.isNotEmpty() -> "r:$rk"
                pending -> "o:$oid"
                else -> "p:$pid"
            }

        /** gleich für Auftrag, Plan und laufende Aufnahme derselben Sendung auf demselben Gerät */
        val showKey: String get() = "$device|$acct|$sid|$showStart"
    }

    private class Answer(val dev: String, val pid: Long, val rk: String, val action: String, val t: Long)

    /**
     * Auftrag an ein anderes Gerät ([ADD]: Sendung aufnehmen, [DEL]: Plan [pid] bzw. den Plan dieser Sendung
     * löschen). [ref] = zurückgezogener [ADD]-Auftrag: nie mehr ausführen, falls schon geschehen, Plan löschen.
     */
    private class Order(
        val oid: String, val dev: String, val devName: String, val action: String, val t: Long,
        val acct: String, val sid: String, val ch: String, val title: String, val icon: String,
        val show: Long, val showEnd: Long, val showTitle: String, val desc: String, val pid: Long,
        val ref: String = "",
        /** Ausweichsender desselben Zugangs ([RecordingPlans.Alt]): Stream-Nummer und Name */
        val alts: List<Pair<String, String>> = emptyList(),
    )

    /** Ergebnis eines ausgeführten Auftrags (in der Datei des Zielgeräts) */
    private class Outcome(val oid: String, val ok: Boolean, val why: String, val pid: Long, val t: Long)

    private class Device(
        val id: String, val name: String, val t: Long, val entries: List<Entry>, val answers: List<Answer>,
        /** nimmt Aufträge an */
        val accepts: Boolean,
        /** [Role.key]; leer = ältere Version, die noch keine Rollen kennt */
        val role: String,
        /** Zugänge, die dort eingerichtet sind (Prüfsummen) */
        val accts: Set<String>,
        val orders: List<Order>,
        val results: List<Outcome>,
        /** Aufnahmen, aus denen dort nichts wurde, mit Grund */
        val missed: List<MissedRecordings.Entry>,
        /** dort aus „Downloads“ entfernte Einträge */
        val dismissed: Set<String>,
        /** Profile der Dateien auf dem NAS, die dieses Gerät zugeordnet hat ([Owners]) */
        val files: JSONObject?,
    )

    @android.annotation.SuppressLint("StaticFieldLeak") // nur der Application-Context
    @Volatile private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val fetchLock = Any()
    private val publishLock = Any()
    private val ownLock = Any()
    private val processLock = Any()

    /**
     * eigene Aufträge/Antworten/Ergebnisse: Lesen-Ändern-Schreiben aus mehreren Threads (Oberfläche, Lesen und Hochladen
     * im Hintergrund). Auch das erste Laden: Sonst konnte beim App-Start ein eben erledigter Auftrag wieder auftauchen.
     */
    private val ordersLock = Any()

    /** Stand der anderen Geräte (Kennung → Datei): das Neuere aus GitHub und Heimnetz */
    @Volatile private var others: Map<String, Device> = emptyMap()
    private val files = HashMap<String, Pair<String, Device>>()
    private val lan = HashMap<String, Device>()
    private var dirEtag: String? = null
    @Volatile private var ownSha: String? = null
    @Volatile private var lastPublished: String? = null
    @Volatile private var tokenCache: String? = null
    @Volatile private var tokenLoaded = false

    /** eigener Inhalt (ohne Zeitstempel) und seit wann er so ist – gleicher Stempel auf GitHub und im Heimnetz */
    private var ownText: String? = null
    private var ownT = 0L

    /** wann zuletzt erfolgreich gelesen (System.currentTimeMillis), 0 = noch nie */
    @Volatile var lastFetch = 0L
        private set

    /** Problem mit dem Schlüssel (ungültig, abgelaufen, kein Zugriff) – Einstellungen/Startseite zeigen es */
    @Volatile var tokenProblem: String? = null
        private set

    /** letzter sonstiger Fehler (kein Netz …) */
    @Volatile var lastError: String? = null
        private set

    private val changeListener = Runnable { publishSoon() }

    /** einmal je Prozess: Änderungen an eigenen Aufnahmen (geplant/läuft) hochladen, Abholen der Aufträge stellen */
    fun start(c: Context) {
        if (app != null) return
        synchronized(this) {
            if (app != null) return
            app = c.applicationContext
        }
        LiveRecorder.addListener(changeListener)
        schedulePoll(c, keep = true)
        publishSoon()
    }

    // ---------------------------------------------------------------- Schlüssel, Gerät

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("share", Context.MODE_PRIVATE)

    fun token(c: Context): String? {
        if (tokenLoaded) return tokenCache
        val p = prefs(c)
        val t = p.getString("token_enc", null)?.let { Crypto.decrypt(it) }
            ?: p.getString("token", null)
        tokenCache = t?.trim()?.takeIf { it.isNotEmpty() }
        tokenLoaded = true
        return tokenCache
    }

    fun enabled(c: Context): Boolean = token(c) != null

    fun tokenStamp(c: Context): Long = prefs(c).getLong("token_t", 0L)

    /** Schlüssel setzen (null = entfernen); der Heimnetz-Abgleich gibt ihn an die anderen Geräte weiter */
    fun setToken(c: Context, value: String?, t: Long = System.currentTimeMillis()) {
        val clean = value?.trim()?.takeIf { it.isNotEmpty() }
        val enc = clean?.let { Crypto.encrypt(it) }
        prefs(c).edit {
            remove("token_enc")
            remove("token")
            if (clean != null) {
                if (enc != null) putString("token_enc", enc) else putString("token", clean)
            }
            putLong("token_t", t)
        }
        tokenCache = clean
        tokenLoaded = true
        tokenProblem = null
        lastError = null
        synchronized(fetchLock) {
            files.clear()
            lan.clear()
            dirEtag = null
        }
        others = emptyMap()
        ownSha = null
        lastPublished = null
        lastFetch = 0L
        schedulePoll(c)
    }

    /** vom Heimnetz-Abgleich: der zuletzt gesetzte Schlüssel gilt überall */
    fun applySyncedToken(c: Context, value: String?, t: Long) {
        if (t <= tokenStamp(c)) return
        val clean = value?.trim()?.takeIf { it.isNotEmpty() }
        if (clean == token(c)) {
            prefs(c).edit { putLong("token_t", t) }
            return
        }
        setToken(c, clean, t)
        Log.i(TAG, "Schlüssel per Heimnetz-Abgleich " + if (clean == null) "entfernt" else "übernommen")
        publishSoon()
    }

    /** Kennung dieses Geräts (dieselbe wie beim Heimnetz-Abgleich) */
    fun deviceId(c: Context): String {
        val p = c.applicationContext.getSharedPreferences("iptv", Context.MODE_PRIVATE)
        return p.getString("sync_id", null) ?: UUID.randomUUID().toString().take(8).also {
            p.edit { putString("sync_id", it) }
        }
    }

    /** Name in den Hinweisen der anderen Geräte, z. B. „Fire TV Stick 4K“ */
    fun deviceName(c: Context): String =
        prefs(c).getString("name", null)?.trim()?.takeIf { it.isNotEmpty() } ?: defaultName(c)

    fun setDeviceName(c: Context, name: String) {
        prefs(c).edit { putString("name", name.trim()) }
        publishSoon()
    }

    private fun defaultName(c: Context): String {
        val sys = runCatching { Settings.Global.getString(c.contentResolver, "device_name") }.getOrNull()?.trim()
        if (!sys.isNullOrEmpty()) return sys
        val model = Build.MODEL.orEmpty()
        return when {
            model.equals("AFTMM", ignoreCase = true) -> "Fire TV Stick 4K"
            model.startsWith("AFT", ignoreCase = true) -> "Fire TV Stick"
            TvCast.available(c) -> "Pocket TV"
            model.isNotBlank() -> model
            else -> "MyIPTV-Gerät"
        }
    }

    /** Was dieses Gerät aufnimmt */
    enum class Role(val key: String) {
        /** Aufnahmegerät: für sich und im Auftrag der anderen Geräte */
        ALL("all"),

        /** nur für sich selbst */
        OWN("own"),

        /** gar nicht – nur planen (Auftrag an das Aufnahmegerät) und abspielen */
        NONE("none"),
    }

    @Volatile private var defaultRole: Role? = null

    /**
     * Rolle dieses Geräts. Vorgabe (Nutzerwunsch 21.12.2026): Aufgenommen wird nur auf dem Fire TV Stick 4K (aufs NAS);
     * der Pocket TV darf für sich selbst aufnehmen, alle anderen sind nur zum Planen und Abspielen da.
     */
    fun role(c: Context): Role {
        val set = prefs(c).getString("role", null)
        Role.entries.firstOrNull { it.key == set }?.let { return it }
        return defaultRole ?: when {
            Build.MODEL.equals("AFTMM", ignoreCase = true) -> Role.ALL
            TvCast.available(c) -> Role.OWN
            else -> Role.NONE
        }.also { defaultRole = it }
    }

    /** nimmt dieses Gerät Aufträge anderer an (holt sie dann auch im Standby alle 15 Min. ab)? */
    fun acceptsOrders(c: Context): Boolean = role(c) == Role.ALL

    fun setRole(c: Context, role: Role) {
        prefs(c).edit { putString("role", role.key) }
        schedulePoll(c)
        publishSoon()
    }

    // ---------------------------------------------------------------- Sender und Zugang ohne Zugangsdaten

    private val keyCache = ConcurrentHashMap<String, String>()
    private val KINDS = setOf("live", "movie", "series")

    /** „Zugang|Sender“ einer Stream-Adresse: Zugang = Prüfsumme aus Server + Benutzer, Sender = Stream-Nummer */
    fun keyOf(url: String): String = keyCache.getOrPut(url) {
        val u = runCatching { URI(url) }.getOrNull()
        val host = u?.host?.lowercase()
        if (u == null || host == null) {
            "?|" + sha(url)
        } else {
            val port = if (u.port > 0) u.port else if (u.scheme.equals("https", ignoreCase = true)) 443 else 80
            val seg = (u.rawPath ?: "").split('/').filter { it.isNotEmpty() }
            val n = seg.size
            // Xtream: …/live/<Benutzer>/<Passwort>/<Nummer>.ts (auch movie/series) – Passwort bleibt außen vor
            if (n >= 4 && seg[n - 4] in KINDS) sha("$host:$port|${seg[n - 3]}") + "|" + seg[n - 1].substringBefore('.')
            else sha("$host:$port") + "|" + sha(url)
        }
    }

    fun acctOf(url: String): String = keyOf(url).substringBefore('|')

    private fun sidOf(url: String): String = keyOf(url).substringAfter('|')

    private fun sha(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(12)
    }

    /** Adresse beim Anbieter (nicht Datei/NAS) – nur die braucht die eine Verbindung */
    fun isProviderUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    /** Kennung einer laufenden Aufnahme (Sender + Beginn) */
    fun rkOf(r: LiveRecorder.Rec): String = sidOf(r.sharedUrl) + "@" + r.coreStart

    /** Live-Adresse eines Xtream-Profils für Stream [sid] (Zugangsdaten nur hier im Gerät) */
    private fun liveUrl(p: de.myiptv.tv.data.Profile, sid: String): String =
        XtreamSource(p).streamUrl(StreamItem(Kind.LIVE, sid, ""))

    /** Zugänge dieses Geräts (Prüfsummen) – damit andere sehen, für welche Sender es aufnehmen kann */
    private fun ownAccts(c: Context): List<String> =
        Store.profiles(c).filter { it.type == ProfileType.XTREAM }.map { acctOf(liveUrl(it, "0")) }.distinct()

    /** Stream-Adresse für einen Auftrag: aus dem Profil mit diesem Zugang; null = hier nicht eingerichtet */
    private fun urlFor(c: Context, acct: String, sid: String): String? {
        for (p in Store.profiles(c)) {
            if (p.type != ProfileType.XTREAM) continue
            val url = liveUrl(p, sid)
            if (acctOf(url) == acct) return url
        }
        return null
    }

    // ---------------------------------------------------------------- eigene Listen (Prefs, zwischengespeichert)

    @Volatile private var answersCache: List<Answer>? = null
    @Volatile private var ordersCache: List<Order>? = null
    @Volatile private var resultsCache: List<Outcome>? = null

    private fun loadArray(c: Context, key: String): List<JSONObject> {
        val raw = prefs(c).getString(key, null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveArray(c: Context, key: String, items: List<JSONObject>) {
        val a = JSONArray()
        items.forEach { a.put(it) }
        prefs(c).edit { putString(key, a.toString()) }
    }

    private fun answerOf(o: JSONObject) =
        Answer(o.optString("dev"), o.optLong("pid"), o.optString("rk"), o.optString("do"), o.optLong("t"))

    private fun Answer.json(): JSONObject =
        JSONObject().put("dev", dev).put("pid", pid).put("rk", rk).put("do", action).put("t", t)

    private fun orderOf(o: JSONObject) = Order(
        o.optString("oid"), o.optString("dev"), o.optString("name"), o.optString("do"), o.optLong("t"),
        o.optString("acct"), o.optString("sid"), o.optString("ch"), o.optString("title"), o.optString("icon"),
        o.optLong("show"), o.optLong("showEnd"), o.optString("st"), o.optString("desc"), o.optLong("pid"),
        o.optString("ref"),
        o.optJSONArray("alts")?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { it.optString("sid") to it.optString("ch") }
        } ?: emptyList(),
    )

    private fun Order.json(): JSONObject {
        val a = JSONArray()
        for ((s, name) in alts) a.put(JSONObject().put("sid", s).put("ch", name))
        return JSONObject().put("oid", oid).put("dev", dev).put("name", devName)
            .put("do", action).put("t", t).put("acct", acct).put("sid", sid).put("ch", ch).put("title", title)
            .put("icon", icon).put("show", show).put("showEnd", showEnd).put("st", showTitle).put("desc", desc)
            .put("pid", pid).put("ref", ref).put("alts", a)
    }

    private fun resultOf(o: JSONObject) =
        Outcome(o.optString("oid"), o.optBoolean("ok"), o.optString("why"), o.optLong("pid"), o.optLong("t"))

    private fun Outcome.json(): JSONObject =
        JSONObject().put("oid", oid).put("ok", ok).put("why", why).put("pid", pid).put("t", t)

    private fun myAnswers(c: Context): List<Answer> = answersCache ?: synchronized(ordersLock) {
        answersCache ?: loadArray(c, "answers").map { answerOf(it) }.also { answersCache = it }
    }

    private fun saveAnswers(c: Context, list: List<Answer>) {
        answersCache = list
        saveArray(c, "answers", list.map { it.json() })
    }

    /** eigene, noch offene Aufträge an andere Geräte */
    private fun myOrders(c: Context): List<Order> = ordersCache ?: synchronized(ordersLock) {
        ordersCache ?: loadArray(c, "orders").map { orderOf(it) }.also { ordersCache = it }
    }

    private fun saveOrders(c: Context, list: List<Order>) {
        ordersCache = list
        saveArray(c, "orders", list.map { it.json() })
    }

    /** eigene Aufträge ändern, ohne gleichzeitige Änderungen anderer Threads zu verlieren */
    private inline fun editOrders(c: Context, change: (List<Order>) -> List<Order>) {
        synchronized(ordersLock) { saveOrders(c, change(myOrders(c))) }
    }

    /** Ergebnisse der Aufträge, die dieses Gerät ausgeführt hat */
    private fun myResults(c: Context): List<Outcome> = resultsCache ?: synchronized(ordersLock) {
        resultsCache ?: loadArray(c, "results").map { resultOf(it) }.also { resultsCache = it }
    }

    private fun saveResults(c: Context, list: List<Outcome>) = synchronized(ordersLock) {
        resultsCache = list
        saveArray(c, "results", list.map { it.json() })
    }

    /** schon ausgeführte Aufträge (Kennung → Zeit) */
    private fun doneOrders(c: Context): MutableMap<String, Long> {
        val out = HashMap<String, Long>()
        val raw = prefs(c).getString("done", null) ?: return out
        runCatching {
            val o = JSONObject(raw)
            for (k in o.keys()) out[k] = o.optLong(k)
        }
        return out
    }

    private fun saveDone(c: Context, done: Map<String, Long>) {
        val o = JSONObject()
        for ((k, v) in done) o.put(k, v)
        prefs(c).edit { putString("done", o.toString()) }
    }

    // ---------------------------------------------------------------- Abfragen (aus dem Zwischenstand, ohne Netz)

    /** dieses Gerät lässt den Plan [e] auf dessen Gerät gerade löschen (Auftrag unterwegs) */
    private fun deleting(c: Context?, e: Entry): Boolean = c != null && !e.running && myOrders(c).any {
        it.action == DEL && it.dev == e.device &&
            ((it.pid != 0L && it.pid == e.pid) || (it.acct == e.acct && it.sid == e.sid && it.show == e.showStart))
    }

    /**
     * Aufnahmen der anderen Geräte, die noch nicht vorbei sind – dazu eigene, noch nicht angenommene Aufträge
     * ([Entry.pending]); Pläne, deren Löschung unterwegs ist, fehlen schon.
     */
    fun foreign(): List<Entry> {
        val now = System.currentTimeMillis()
        val c = app
        val list = ArrayList<Entry>()
        for (d in others.values) {
            for (e in d.entries) {
                if (e.end <= now) continue
                if (deleting(c, e)) continue
                list += e
            }
        }
        if (c != null) {
            for (o in myOrders(c)) {
                if (o.action != ADD) continue
                val e = Entry(
                    o.dev, others[o.dev]?.name ?: o.devName, o.acct, o.sid, o.ch, o.title, o.icon,
                    o.show - LiveRecorder.PRE_PAD_MS, o.showEnd + LiveRecorder.POST_PAD_MS, o.show, o.showEnd,
                    0L, "", running = false, pending = true, oid = o.oid,
                )
                if (e.end > now) list += e
            }
        }
        return list
    }

    /** auf einem anderen Gerät aus „Downloads“ entfernt */
    fun dismissedElsewhere(): Set<String> = others.values.flatMapTo(HashSet()) { it.dismissed }

    /**
     * Aufnahmen, aus denen auf anderen Geräten nichts wurde ([MissedRecordings.all]): deren eigene Einträge – und was
     * sich nur von hier aus sehen lässt, weil das Gerät sich nicht (mehr) meldet: nicht bestätigte eigene Aufträge
     * und Aufnahmen, von denen seit ihrem Beginn bzw. Ende nichts zu hören war. Meldet es sich doch noch, gilt das.
     */
    fun missed(c: Context): List<MissedRecordings.Item> {
        val now = System.currentTimeMillis()
        val out = ArrayList<MissedRecordings.Item>()
        val old = now - MissedRecordings.KEEP_MS
        for (d in others.values) for (m in d.missed) if (m.end > old) out += MissedRecordings.Item(m, d.name)
        for (o in myOrders(c)) {
            if (o.action != ADD) continue
            val end = o.showEnd + LiveRecorder.POST_PAD_MS
            val target = others[o.dev]
            // erst behaupten, wenn seit dem Ende nachgesehen wurde (sonst könnte die Antwort nur noch nicht da sein)
            if (end > now || end <= old || (lastFetch < end && (target == null || target.t < end))) continue
            val name = target?.name ?: o.devName
            out += MissedRecordings.Item(
                MissedRecordings.Entry(
                    "o:" + o.oid, MissedRecordings.MISSED, o.title, o.icon, o.show, o.showEnd,
                    "„$name“ hat den Auftrag (${MissedRecordings.clock(o.t, o.show)}) nicht bestätigt. Vermutlich war das " +
                        "Gerät aus, ohne Internet oder ist im Standby nicht aufgewacht.",
                    owner = o.acct,
                ),
                name,
            )
        }
        for (d in others.values) for (e in d.entries) {
            if (e.end <= old || lastFetch < e.end + REPORT_MS || d.t >= (if (e.running) e.end else e.start)) continue
            val why = if (e.running) "„${d.name}“ hat die Aufnahme begonnen, ihr Ende aber nicht gemeldet. Vielleicht ist das " +
                "Gerät zwischendurch ausgegangen oder war ohne Internet."
            else "„${d.name}“ hatte die Aufnahme geplant, sich seitdem aber nicht gemeldet. Vermutlich war das Gerät aus, " +
                "ohne Internet oder ist im Standby nicht aufgewacht."
            out += MissedRecordings.Item(
                MissedRecordings.Entry(
                    MissedRecordings.idOf(d.id, e.pid, e.showStart),
                    if (e.running) MissedRecordings.FAILED else MissedRecordings.MISSED,
                    e.title, e.icon, e.showStart, e.showEnd, why, owner = e.owner,
                ),
                d.name,
            )
        }
        return out
    }

    /** Eintrag eines nicht bestätigten Auftrags ([missed]) wurde entfernt: Auftrag vergessen */
    fun dropOrder(c: Context, oid: String) {
        if (myOrders(c).none { it.oid == oid }) return
        editOrders(c) { list -> list.filter { it.oid != oid } }
        publishSoon()
    }

    fun deviceCount(): Int = others.size

    /** Sender-Adressen (wie `source.streamUrl`) der Aufnahmen anderer Geräte – für Senderlisten und Kategorien */
    class ForeignUrls(val running: Set<String>, val planned: Set<String>) {
        val isEmpty: Boolean get() = running.isEmpty() && planned.isEmpty()
    }

    private val noUrls = ForeignUrls(emptySet(), emptySet())

    /** „Zugang|Sender“ → Adresse; Profile lesen und Prüfsummen rechnen nicht bei jeder Zeile einer Liste */
    @Volatile private var urlsFor: Pair<List<Pair<String, Boolean>>, ForeignUrls>? = null
    @Volatile private var urlsAt = 0L

    fun foreignUrls(c: Context): ForeignUrls {
        val list = foreign()
        if (list.isEmpty()) return noUrls
        val key = list.map { it.acct + "|" + it.sid to it.running }
        // (hin und wieder neu: inzwischen kann ein Profil dazugekommen sein)
        val now = android.os.SystemClock.elapsedRealtime()
        urlsFor?.let { if (it.first == key && now - urlsAt < 30_000L) return it.second }
        val running = HashSet<String>()
        val planned = HashSet<String>()
        for (e in list) {
            val url = urlFor(c, e.acct, e.sid) ?: continue
            (if (e.running) running else planned) += url
        }
        return ForeignUrls(running, planned).also {
            urlsFor = key to it
            urlsAt = now
        }
    }

    /** gibt es Aufnahmen anderer Geräte für das gewählte Profil: [RecDots.REC] = läuft, [RecDots.PLAN] = geplant */
    fun anyForeignState(c: Context): Int {
        var s = 0
        for (e in foreign()) if (Owners.visible(c, e.owner)) s = s or (if (e.running) RecDots.REC else RecDots.PLAN)
        return s
    }

    /** nimmt das Gerät [dev] Aufträge an (Löschen/Planen von hier aus möglich)? */
    fun accepts(dev: String): Boolean = others[dev]?.accepts == true

    /** Geräte, die für den Zugang von [url] Aufträge annehmen: Kennung → Name (gleiche Namen mit Kennung unterschieden) */
    fun targetsFor(c: Context, url: String): List<Pair<String, String>> {
        val acct = acctOf(url)
        val fit = others.values.filter { it.accepts && acct in it.accts }
        // Bis v1.1.19 nahm fast jedes Gerät Aufträge an. Sobald ein Aufnahmegerät mit Rolle bekannt ist (oder dieses
        // Gerät selbst eines ist), zählen die nicht mehr, auch wenn sie noch nicht aktualisiert sind.
        val fixed = fit.filter { it.role == Role.ALL.key }
        val list = (if (fixed.isNotEmpty() || acceptsOrders(c)) fixed else fit).sortedBy { it.name.lowercase() }
        return list.map { d ->
            d.id to if (list.count { it.name == d.name } > 1) "${d.name} (${d.id.take(4)})" else d.name
        }
    }

    /** hat dieses Gerät [e] schon auslassen bzw. beenden lassen? */
    private fun answered(c: Context, e: Entry): Boolean = myAnswers(c).any { a ->
        a.dev == e.device && ((a.pid != 0L && a.pid == e.pid) || (a.rk.isNotEmpty() && a.rk == e.rk))
    }

    /**
     * Braucht ein anderes Gerät den Zugang von [url] gerade für eine Aufnahme? Auch eine geplante, deren Beginn
     * eben erreicht ist (das Gerät meldet den Start oft erst ein paar Sekunden später).
     */
    fun runningFor(c: Context, url: String): Entry? {
        val acct = acctOf(url)
        val now = System.currentTimeMillis()
        for (d in others.values) {
            for (e in d.entries) {
                if (e.acct != acct || now >= e.end) continue
                if (!e.running) {
                    if (now < e.start || deleting(c, e)) continue
                    // Beginn längst vorbei, aber das Gerät hat sich seitdem nicht gemeldet: wohl aus
                    if (now - e.start > START_GRACE_MS && d.t < e.start) continue
                }
                if (answered(c, e)) continue
                return e
            }
        }
        // eigener Auftrag, dessen Sendung schon läuft: das Ziel beginnt, sobald es ihn abholt
        return foreign().firstOrNull { it.pending && it.acct == acct && now >= it.start && now < it.end }
    }

    /** nächste geplante Aufnahme eines anderen Geräts über den Zugang von [url], die bis [until] beginnt */
    fun upcomingFor(c: Context, url: String, until: Long): Entry? {
        val acct = acctOf(url)
        val now = System.currentTimeMillis()
        return foreign().filter {
            !it.running && it.acct == acct && it.start > now && it.start <= until && !answered(c, it)
        }.minByOrNull { it.start }
    }

    /** nimmt das andere Gerät [f] noch auf bzw. hat es sie noch vor? */
    fun stillBusy(f: Entry): Boolean {
        val now = System.currentTimeMillis()
        val d = others[f.device] ?: return false
        return d.entries.any { e ->
            now < e.end && ((f.rk.isNotEmpty() && e.rk == f.rk) || (f.pid != 0L && e.pid == f.pid))
        }
    }

    /**
     * Aufnahme eines anderen Geräts (auch ein eigener Auftrag dorthin) über den Zugang von [url], die sich mit
     * [start]..[end] überschneidet – samt Vor- und Nachlauf: zwei Geräte können sich den Nachlauf nicht teilen.
     */
    fun overlapping(url: String, start: Long, end: Long): Entry? {
        val acct = acctOf(url)
        return foreign().firstOrNull { it.acct == acct && it.start < end && it.end > start }
    }

    /** dieselbe Sendung auf demselben Sender? */
    fun sameShow(e: Entry, url: String, showStart: Long): Boolean = keyOf(url) == e.acct + "|" + e.sid && e.showStart == showStart

    // ---------------------------------------------------------------- Aufnehmendes Gerät

    private fun skipFor(c: Context, p: RecordingPlans.Plan): String? {
        val me = deviceId(c)
        return others.values.firstOrNull { d -> d.answers.any { it.dev == me && it.pid == p.id } }?.name
    }

    /**
     * Vor dem Start einer geplanten Aufnahme (Dienst, blockierend, bis ~20 s): hat ein anderes Gerät sie auslassen
     * lassen? Name des Geräts, sonst null – auch wenn GitHub nicht erreichbar ist (dann wird wie geplant aufgenommen).
     */
    fun skippedBy(c: Context, p: RecordingPlans.Plan): String? {
        if (!enabled(c)) return null
        val until = SystemClock.elapsedRealtime() + 20_000L
        // nach dem Aufwachen ist das WLAN oft noch nicht da; über den Heimnetz-Abgleich kann es schon da sein
        while (true) {
            val ok = refresh(c, 0L, 6_000)
            skipFor(c, p)?.let { return it }
            if (ok || SystemClock.elapsedRealtime() > until || tokenProblem != null) return null
            Thread.sleep(3_000L)
        }
    }

    /** Während der Aufnahme (alle 30 s, blockierend): soll sie auf Wunsch eines anderen Geräts enden? */
    fun stopRequestedBy(c: Context, r: LiveRecorder.Rec): String? {
        if (!enabled(c)) return null
        refresh(c, 0L)
        val me = deviceId(c)
        val rk = rkOf(r)
        return others.values.firstOrNull { d ->
            d.answers.any { a ->
                a.dev == me && a.action == STOP && (a.rk == rk || (a.pid != 0L && a.pid == r.planId))
            }
        }?.name
    }

    // ---------------------------------------------------------------- Antworten und Aufträge (dieses Gerät fragt)

    /** Antwort an das Gerät von [e] speichern und gleich hochladen (blockierend). true = angekommen */
    fun answer(c: Context, e: Entry, action: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(ordersLock) {
            saveAnswers(c, myAnswers(c).filter { now - it.t < ANSWER_KEEP_MS } + Answer(e.device, e.pid, e.rk, action, now))
        }
        de.myiptv.tv.data.Sync.changed()
        repeat(3) {
            if (publish(c) == PUB_OK) return true
            Thread.sleep(2_000L)
        }
        return false
    }

    /**
     * Auftrag: Gerät [dev] soll die Sendung aufnehmen (Main-Thread). null = unterwegs, sonst der Grund, warum nicht
     * (Überschneidung – nur ein Stream je Zugang, über alle Geräte).
     */
    fun orderAdd(
        c: Context, dev: String, devName: String, url: String, channel: String, title: String, icon: String,
        showStart: Long, showEnd: Long, showTitle: String, desc: String,
        alts: List<RecordingPlans.Alt> = emptyList(),
    ): String? {
        val start = showStart - LiveRecorder.PRE_PAD_MS
        val end = showEnd + LiveRecorder.POST_PAD_MS
        val acct = acctOf(url)
        if (end <= System.currentTimeMillis()) return "Die Sendung ist schon vorbei."
        RecordingPlans.plans(c).firstOrNull { acctOf(it.url) == acct && it.start < end && it.end > start }?.let {
            return "Überschneidet sich mit der Aufnahme „${it.title}“ auf diesem Gerät.\n\n" +
                "Dein Zugang erlaubt nur einen Sender gleichzeitig."
        }
        LiveRecorder.active?.let { r ->
            if (acctOf(r.url) == acct && r.endWall > start) {
                return "Auf diesem Gerät läuft bis ${LiveRecorder.timeText(r.endWall)} die Aufnahme „${r.title}“.\n\n" +
                    "Dein Zugang erlaubt nur einen Sender gleichzeitig."
            }
        }
        overlapping(url, start, end)?.let { f ->
            return if (sameShow(f, url, showStart)) "„${f.title}“ wird schon auf „${f.deviceName}“ aufgenommen."
            else "Überschneidet sich mit der Aufnahme „${f.title}“ auf „${f.deviceName}“ " +
                "(${LiveRecorder.timeText(f.start)}–${LiveRecorder.timeText(f.end)} mit Vor- und Nachlauf).\n\n" +
                "Dein Zugang erlaubt nur einen Sender gleichzeitig."
        }
        val now = System.currentTimeMillis()
        val o = Order(
            deviceId(c) + "-" + now, dev, devName, ADD, now, acct, sidOf(url), channel, title, icon,
            showStart, showEnd, showTitle, desc, 0L,
            alts = alts.filter { acctOf(it.url) == acct }.map { sidOf(it.url) to it.channel },
        )
        editOrders(c) { it + o }
        MissedRecordings.replanned(c, title)
        sendOrders()
        return null
    }

    /** Auftrag: das Gerät von [e] soll den geplanten [e] löschen */
    fun orderDelete(c: Context, e: Entry) {
        if (e.running || e.pid == 0L) return
        val now = System.currentTimeMillis()
        val o = Order(
            deviceId(c) + "-" + now, e.device, e.deviceName, DEL, now, e.acct, e.sid, e.channel, e.title, e.icon,
            e.showStart, e.showEnd, "", "", e.pid,
        )
        editOrders(c) { it + o }
        sendOrders()
    }

    /**
     * Eigenen, noch nicht angenommenen Auftrag zurückziehen. Das Ziel kann ihn gerade eben angenommen haben – daher
     * statt seiner ein Löschauftrag für dieselbe Sendung, der den alten auch nie mehr ausführen lässt.
     */
    fun withdraw(c: Context, e: Entry) {
        if (!e.pending) return
        val me = deviceId(c)
        var found = false
        editOrders(c) { list ->
            val o = list.firstOrNull { it.oid == e.oid } ?: return@editOrders list
            found = true
            val now = System.currentTimeMillis()
            list.filter { it.oid != o.oid } + Order(
                "$me-$now", o.dev, o.devName, DEL, now, o.acct, o.sid, o.ch, o.title, o.icon,
                o.show, o.showEnd, "", "", 0L, ref = o.oid,
            )
        }
        if (found) sendOrders()
    }

    /** Aufträge gleich verschicken: Heimnetz (sofort, wenn das Ziel wach ist) und GitHub; Anzeige auffrischen */
    private fun sendOrders() {
        de.myiptv.tv.data.Sync.changed()
        publishSoon(0L)
        main.post { LiveRecorder.notifyChanged() }
    }

    // ---------------------------------------------------------------- Aufträge ausführen / Ergebnisse auswerten

    /**
     * Nach jedem Lesen: Aufträge an dieses Gerät ausführen (jeden nur einmal) und Ergebnisse der eigenen Aufträge
     * auswerten (angenommen → steht jetzt in der Liste des Ziels; abgelehnt → Meldung).
     */
    private fun processIncoming(c: Context) {
        var changed = Owners.merge(c, others.values.mapNotNull { it.files })
        synchronized(processLock) {
            val me = deviceId(c)
            val now = System.currentTimeMillis()
            val accepting = acceptsOrders(c)
            var done: MutableMap<String, Long>? = null
            var results: MutableList<Outcome>? = null
            for (d in others.values) {
                for (o in d.orders) {
                    if (o.dev != me) continue
                    // uralter Auftrag eines Geräts, das seitdem aus ist: nichts mehr zu tun, auch nichts zu melden
                    if (o.action == ADD && now - o.showEnd > MissedRecordings.KEEP_MS) continue
                    val doneMap = done ?: doneOrders(c).also { done = it }
                    if (o.oid in doneMap) continue
                    // zurückgezogen: den alten Auftrag nie mehr ausführen (falls noch nicht geschehen)
                    if (o.ref.isNotEmpty() && o.ref !in doneMap) doneMap[o.ref] = now
                    // Löschen geht immer (eigene, früher angenommene Aufträge), Planen nur, wenn eingeschaltet
                    val r = if (accepting || o.action == DEL) execute(c, o)
                    else Outcome(o.oid, false, "Dieses Gerät nimmt nicht für andere auf (Einstellungen → Aufnahmen teilen)", 0L, now)
                    Log.i(TAG, "Auftrag von „${d.name}“ (${o.action} „${o.title}“): " + if (r.ok) "ausgeführt" else "abgelehnt – ${r.why}")
                    if (r.ok && o.action == ADD) {
                        notifyUser("⏺ „${d.name}“ hat hier eine Aufnahme geplant: „${cleanTitle(o.title)}“")
                    }
                    doneMap[o.oid] = now
                    val list = results ?: myResults(c).filter { now - it.t < RESULT_KEEP_MS }.toMutableList().also { results = it }
                    list += r
                }
            }
            done?.let { m -> saveDone(c, m.filterValues { now - it < DONE_KEEP_MS }) }
            results?.let {
                saveResults(c, it)
                changed = true
            }
            // auf einem anderen Gerät aus „Downloads“ entfernt: hier auch
            MissedRecordings.dropDismissed(c, dismissedElsewhere())
            // eigene Aufträge: Ergebnis da (oder steht die Sendung schon in der Liste des Ziels)? Sonst stehen lassen,
            // auch nach der Sendung – „Downloads“ zeigt dann „nicht bestätigt“ ([missed]), und das Ziel kann noch antworten
            val finished = HashSet<String>()
            for (o in myOrders(c)) {
                val target = others[o.dev]
                val name = target?.name ?: o.devName
                val r = target?.results?.firstOrNull { it.oid == o.oid }
                val planned = o.action == ADD &&
                    target?.entries?.any { it.acct == o.acct && it.sid == o.sid && it.showStart == o.show } == true
                val end = o.showEnd + LiveRecorder.POST_PAD_MS
                when {
                    r != null && !r.ok -> {
                        // die Meldung ist schnell übersehen – der Grund bleibt in „Downloads“ stehen
                        if (o.action == ADD) MissedRecordings.add(
                            c,
                            MissedRecordings.Entry(
                                "o:" + o.oid, if (r.t >= end) MissedRecordings.MISSED else MissedRecordings.REJECTED,
                                o.title, o.icon, o.show, o.showEnd, "„$name“: " + r.why.trimEnd('.') + ".",
                                owner = o.acct,
                            ),
                        )
                        notifyUser(
                            if (o.action == ADD && r.t >= end) "⚠ „${cleanTitle(o.title)}“ wurde nicht aufgenommen – Grund in „Downloads“"
                            else "„$name“ hat " + (if (o.action == ADD) "die Aufnahme „${cleanTitle(o.title)}“ nicht angenommen"
                            else "„${cleanTitle(o.title)}“ nicht gelöscht") + ": " + r.why.trimEnd('.'),
                        )
                    }
                    r != null || planned -> {
                        // (nach der Sendung zählt nur noch, was daraus geworden ist)
                        if (o.action == ADD && end > now) notifyUser("✔ „$name“ hat die Aufnahme „${cleanTitle(o.title)}“ übernommen")
                    }
                    else -> {
                        val expired = if (o.action == ADD) now - end > MissedRecordings.KEEP_MS else now - o.t > ANSWER_KEEP_MS
                        if (!expired) continue
                    }
                }
                finished += o.oid
            }
            if (finished.isNotEmpty()) {
                editOrders(c) { list -> list.filter { it.oid !in finished } }
                changed = true
            }
        }
        if (changed) {
            de.myiptv.tv.data.Sync.changed()
            publishSoon(0L)
            main.post { LiveRecorder.notifyChanged() }
        }
    }

    private fun cleanTitle(t: String) = de.myiptv.tv.data.Titles.clean(t)

    /** einen Auftrag hier ausführen */
    private fun execute(c: Context, o: Order): Outcome {
        val now = System.currentTimeMillis()
        fun fail(why: String) = Outcome(o.oid, false, why, 0L, now)
        return when (o.action) {
            ADD -> {
                if (o.showEnd + LiveRecorder.POST_PAD_MS <= now) {
                    val online = lastOnline(c)
                    val why = "Der Auftrag (${MissedRecordings.clock(o.t, o.show)}) kam hier erst nach der Sendung an " +
                        "(${MissedRecordings.clock(now, o.show)})" +
                        if (online > 0L) ". Davor war das Gerät zuletzt online: ${MissedRecordings.clock(online, o.show)}" else ""
                    // auch hier in „Downloads“ – wer am Stick nachsieht, findet dort denselben Grund
                    MissedRecordings.add(
                        c,
                        MissedRecordings.Entry(
                            "o:" + o.oid, MissedRecordings.MISSED, o.title, o.icon, o.show, o.showEnd, "$why.", owner = o.acct,
                        ),
                    )
                    return fail(why)
                }
                val url = urlFor(c, o.acct, o.sid) ?: return fail("Dieser Zugang ist dort nicht eingerichtet")
                val alts = o.alts.mapNotNull { (sid, name) -> urlFor(c, o.acct, sid)?.let { RecordingPlans.Alt(name, it) } }
                val error = RecordingPlans.add(c, o.ch, o.title, o.icon, url, o.show, o.showEnd, alts)
                if (error != null) return fail(error.substringBefore("\n\n"))
                // Sendung laut Programm merken – „Details“ in Downloads zeigt sie
                if (o.showTitle.isNotEmpty()) Store.setRecordingInfo(c, o.title, o.showTitle, o.desc, o.show, o.showEnd)
                Outcome(o.oid, true, "", RecordingPlans.find(c, url, o.show)?.id ?: 0L, now)
            }
            DEL -> {
                val url = urlFor(c, o.acct, o.sid)
                val p = (if (o.pid != 0L) RecordingPlans.peek(c, o.pid) else null)
                    ?: url?.let { RecordingPlans.find(c, it, o.show) }
                if (p != null) {
                    RecordingPlans.remove(c, p.id)
                    return Outcome(o.oid, true, "", p.id, now)
                }
                // schon begonnen: dann ist es kein Plan mehr – beenden geht über „Aufnahme beenden“
                val r = LiveRecorder.active
                if (r != null && url != null && r.isOn(listOf(url)) && r.coreStart == o.show) {
                    return fail("Die Aufnahme läuft schon")
                }
                Outcome(o.oid, true, "", 0L, now) // nicht (mehr) geplant: auch gut
            }
            else -> fail("Unbekannter Auftrag")
        }
    }

    /** Meldung im Vordergrund (Glas-Look) */
    private fun notifyUser(text: String) {
        val c = app ?: return
        Log.i(TAG, text)
        main.post { runCatching { GlassToast.makeText(c, text, GlassToast.LENGTH_LONG).show() } }
    }

    // ---------------------------------------------------------------- Heimnetz (über den Abgleich, data/Sync)

    /** eigene Datei für den Heimnetz-Abgleich (null = Teilen aus) */
    fun lanFile(c: Context): JSONObject? = if (enabled(c)) ownFile(c) else null

    /** Datei eines anderen Geräts aus dem Heimnetz-Abgleich übernehmen, wenn sie neuer ist als die von GitHub */
    fun mergeLan(c: Context, o: JSONObject) {
        if (!enabled(c)) return
        val id = o.optString("id")
        if (id.isEmpty() || id == deviceId(c)) return
        val dev = runCatching { parseDevice(id, o) }.getOrNull() ?: return
        synchronized(fetchLock) {
            val cur = others[id]
            if (cur != null && cur.t >= dev.t) return
            lan[id] = dev
            rebuildOthers()
        }
        processIncoming(c)
        main.post { LiveRecorder.notifyChanged() }
    }

    /** others = je Gerät die neuere Datei aus GitHub und Heimnetz (unter [fetchLock]) */
    private fun rebuildOthers() {
        val m = HashMap<String, Device>()
        for ((id, v) in files) m[id] = v.second
        for ((id, d) in lan) {
            val g = m[id]
            if (g == null || d.t > g.t) m[id] = d
        }
        others = m
    }

    // ---------------------------------------------------------------- Lesen

    /** im Hintergrund lesen, wenn der Stand älter als [maxAgeMs] ist */
    fun refreshAsync(c: Context, maxAgeMs: Long = 60_000L) {
        val a = c.applicationContext
        if (!enabled(a) || System.currentTimeMillis() - lastFetch < maxAgeMs) return
        Thread({ safely { refresh(a, maxAgeMs) } }, "Aufnahmen lesen").start()
    }

    /** Hintergrund-Aufgaben: ein unerwarteter Fehler darf die App nicht beenden (nur protokollieren) */
    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.w(TAG, "Fehler: $e")
        }
    }

    /** Stand der anderen Geräte von GitHub holen (blockierend, nicht im Main-Thread). true = aktuell */
    fun refresh(c: Context, maxAgeMs: Long = 0L, timeoutMs: Int = 8_000): Boolean {
        val token = token(c) ?: return false
        if (System.currentTimeMillis() - lastFetch < maxAgeMs) return true
        val changed = synchronized(fetchLock) {
            if (System.currentTimeMillis() - lastFetch < maxAgeMs) return true
            fetchLocked(c, token, timeoutMs) ?: return false
        }
        processIncoming(c)
        // Programmübersicht, Downloads usw. neu zeichnen (wie bei eigenen Aufnahmen)
        if (changed) main.post { LiveRecorder.notifyChanged() }
        return true
    }

    /** Ordnerliste und geänderte Dateien holen (unter [fetchLock]). null = fehlgeschlagen, sonst „etwas geändert“ */
    private fun fetchLocked(c: Context, token: String, timeoutMs: Int): Boolean? {
        val me = deviceId(c)
        val list = request("GET", API + DIR, token, etag = dirEtag, timeoutMs = timeoutMs)
        if (!checkAuth(list.code)) return null
        val arr: JSONArray? = when (list.code) {
            304 -> null // nichts geändert
            200 -> runCatching { JSONArray(list.text) }.getOrNull() ?: return failNull("Antwort von GitHub unlesbar")
            404 -> {
                // Ordner fehlt (noch kein Gerät hat geschrieben) – oder das Repo ist nicht erreichbar
                if (!repoReachable(token, timeoutMs)) return null
                JSONArray()
            }
            -1 -> return failNull("keine Verbindung zu GitHub")
            else -> return failNull("GitHub antwortet mit ${list.code}")
        }
        var changed = false
        if (arr != null) {
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val name = f.optString("name")
                if (f.optString("type") != "file" || !name.endsWith(".json")) continue
                val id = name.removeSuffix(".json")
                val sha = f.optString("sha")
                if (id == me) {
                    ownSha = sha
                    continue
                }
                seen += id
                if (files[id]?.first == sha) continue
                val r = request("GET", API + "$DIR/$name", token, raw = true, timeoutMs = timeoutMs)
                if (r.code != 200) return failNull("Datei $name: ${if (r.code < 0) "keine Verbindung" else "HTTP ${r.code}"}")
                val dev = runCatching { parseDevice(id, JSONObject(r.text)) }.getOrNull() ?: continue
                files[id] = sha to dev
                changed = true
            }
            if (files.keys.retainAll(seen)) changed = true
            // erst nach allen Dateien merken – fehlt eine, wird beim nächsten Mal alles neu verglichen
            dirEtag = list.etag
            if (changed) rebuildOthers()
        }
        lastFetch = System.currentTimeMillis()
        noteOnline(c, lastFetch)
        tokenProblem = null
        lastError = null
        return changed
    }

    /** gelungenen Kontakt merken – auch über Neustarts, für [lastOnline] */
    private fun noteOnline(c: Context, now: Long) {
        val p = prefs(c)
        val last = p.getLong("online", 0L)
        p.edit {
            if (now - last > ONLINE_GAP_MS) putLong("online_before", last)
            putLong("online", now)
        }
    }

    /**
     * Wann hatte dieses Gerät vor der jetzigen Wachphase zuletzt Kontakt zu GitHub (0 = unbekannt)? Zeigt bei einer
     * verpassten Aufnahme, ob es im Standby noch alle 15 Min. nachgesehen hat.
     */
    fun lastOnline(c: Context): Long {
        val p = prefs(c)
        val last = p.getLong("online", 0L)
        return if (System.currentTimeMillis() - last > ONLINE_GAP_MS) last else p.getLong("online_before", 0L)
    }

    private fun failNull(why: String): Boolean? {
        lastError = why
        Log.i(TAG, why)
        return null
    }

    /** 401/403: Schlüssel ungültig, abgelaufen oder ohne Rechte – false = abbrechen */
    private fun checkAuth(code: Int): Boolean {
        when (code) {
            401 -> tokenProblem = "Schlüssel ungültig oder abgelaufen"
            403 -> tokenProblem = "Schlüssel hat keine Berechtigung für $REPO"
            else -> return true
        }
        return false
    }

    @Volatile private var repoOk = false

    private fun repoReachable(token: String, timeoutMs: Int): Boolean {
        if (repoOk) return true
        val r = request("GET", "https://api.github.com/repos/$REPO", token, timeoutMs = timeoutMs)
        when {
            r.code == 200 -> {
                repoOk = true
                return true
            }
            r.code == 404 -> tokenProblem = "Repo $REPO nicht gefunden oder der Schlüssel hat keinen Zugriff darauf"
            !checkAuth(r.code) -> {}
            else -> lastError = if (r.code < 0) "keine Verbindung zu GitHub" else "GitHub antwortet mit ${r.code}"
        }
        return false
    }

    private fun parseDevice(id: String, o: JSONObject): Device {
        val name = o.optString("name").ifBlank { id }
        val list = ArrayList<Entry>()
        o.optJSONArray("plans")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { list += entryOf(id, name, it, running = false) }
        }
        o.optJSONObject("rec")?.let { list += entryOf(id, name, it, running = true) }
        fun <T : Any> array(key: String, parse: (JSONObject) -> T): List<T> {
            val a = o.optJSONArray(key) ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(parse) }
        }
        fun strings(key: String): Set<String> {
            val a = o.optJSONArray(key) ?: return emptySet()
            return (0 until a.length()).mapTo(HashSet()) { a.optString(it) }
        }
        return Device(
            id, name, o.optLong("t"), list, array("answers") { answerOf(it) },
            o.optBoolean("accepts"), o.optString("role"), strings("accts"), array("orders") { orderOf(it) },
            array("results") { resultOf(it) },
            array("missed") { MissedRecordings.entryOf(it) }, strings("dismissed"), o.optJSONObject("files"),
        )
    }

    private fun entryOf(dev: String, devName: String, o: JSONObject, running: Boolean) = Entry(
        dev, devName, o.optString("acct"), o.optString("sid"), o.optString("ch"), o.optString("title"),
        o.optString("icon"), o.optLong("start"), o.optLong("end"), o.optLong("show"), o.optLong("showEnd"),
        o.optLong("pid"), if (running) o.optString("rk") else "", running, own = o.optString("own"),
    )

    // ---------------------------------------------------------------- Schreiben

    /** eigene Datei bald neu schreiben (mehrere Änderungen sammeln); bei Fehlern später erneut */
    fun publishSoon(delayMs: Long = 2_000L) {
        val c = app ?: return
        if (!enabled(c)) return
        main.removeCallbacks(publishRunnable)
        main.postDelayed(publishRunnable, delayMs)
    }

    private val publishRunnable = Runnable { io.execute { safely { publishWithRetry() } } }

    /** eigenen Stand sofort schreiben (blockierend, höchstens drei Versuche) – solange das Gerät wach gehalten wird */
    fun publishNow(c: Context) {
        for (i in 0 until 3) {
            if (publish(c) != PUB_RETRY) return
            Thread.sleep(3_000L)
        }
    }

    private fun publishWithRetry() {
        val c = app ?: return
        var wait = 10_000L
        repeat(5) {
            if (publish(c) != PUB_RETRY) return
            Thread.sleep(wait)
            wait *= 2
        }
    }

    private fun entryJson(url: String, channel: String, title: String, icon: String, start: Long, end: Long, show: Long, showEnd: Long): JSONObject {
        val k = keyOf(url)
        return JSONObject().put("acct", k.substringBefore('|')).put("sid", k.substringAfter('|'))
            .put("ch", channel).put("title", title).put("icon", icon)
            .put("start", start).put("end", end).put("show", show).put("showEnd", showEnd)
    }

    /** Inhalt der eigenen Datei ohne Zeitstempel */
    private fun ownJson(c: Context): JSONObject {
        val now = System.currentTimeMillis()
        val plans = JSONArray()
        for (p in RecordingPlans.plans(c)) {
            if (p.end <= now) continue
            plans.put(
                entryJson(p.url, p.channel, p.title, p.icon, p.start, p.end, p.showStart, p.end - LiveRecorder.POST_PAD_MS)
                    .put("pid", p.id).put("own", Owners.ofUrl(c, p.url)),
            )
        }
        val o = JSONObject().put("app", "MyIPTV").put("v", 2).put("id", deviceId(c)).put("name", deviceName(c))
            .put("accepts", acceptsOrders(c)).put("role", role(c).key).put("accts", JSONArray(ownAccts(c)))
            .put("plans", plans)
        LiveRecorder.active?.let { r ->
            o.put(
                "rec",
                entryJson(r.sharedUrl, r.sharedChannel, r.title, Store.downloadIcon(c, r.title), r.coreStart,
                    r.endWall, r.coreStart, r.coreEnd)
                    .put("pid", r.planId).put("rk", rkOf(r)).put("own", r.task.owner),
            )
        }
        o.put("answers", JSONArray().also { a -> myAnswers(c).filter { now - it.t < ANSWER_KEEP_MS }.forEach { a.put(it.json()) } })
        o.put("orders", JSONArray().also { a -> myOrders(c).forEach { a.put(it.json()) } })
        o.put("results", JSONArray().also { a -> myResults(c).filter { now - it.t < RESULT_KEEP_MS }.forEach { a.put(it.json()) } })
        // (eigene Aufträge an andere Geräte nicht: Warum daraus nichts wurde, geht nur dieses Gerät etwas an)
        val myOrder = "o:" + deviceId(c) + "-"
        o.put("missed", JSONArray().also { a -> MissedRecordings.own(c).filter { !it.id.startsWith(myOrder) }.forEach { a.put(it.json()) } })
        o.put("dismissed", JSONArray().also { a -> MissedRecordings.dismissed(c).sorted().forEach { a.put(it) } })
        // zu welchem Profil gehören die Aufnahmen und Downloads auf dem NAS?
        o.put("files", Owners.shared(c))
        return o
    }

    /** eigene Datei mit dem Zeitpunkt der letzten inhaltlichen Änderung (gleich auf GitHub und im Heimnetz) */
    private fun ownFile(c: Context): JSONObject = synchronized(ownLock) {
        val body = ownJson(c)
        val text = body.toString()
        if (text != ownText) {
            ownText = text
            ownT = System.currentTimeMillis()
        }
        body.put("t", ownT)
    }

    /** eigene Datei schreiben, falls sich etwas geändert hat (blockierend) */
    private fun publish(c: Context): Int {
        synchronized(publishLock) {
            val token = token(c) ?: return PUB_FATAL
            val body = ownFile(c)
            val text = body.toString()
            if (text == lastPublished) return PUB_OK
            val content = Base64.encodeToString(body.toString(1).toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val path = "$DIR/${deviceId(c)}.json"
            for (attempt in 0..1) {
                val req = JSONObject().put("message", deviceName(c) + ": Aufnahmen").put("content", content)
                ownSha?.let { req.put("sha", it) }
                val r = request("PUT", API + path, token, body = req.toString())
                when (r.code) {
                    200, 201 -> {
                        ownSha = runCatching { JSONObject(r.text).optJSONObject("content")?.optString("sha") }.getOrNull()
                        lastPublished = text
                        tokenProblem = null
                        Log.i(TAG, "eigene Aufnahmen geschrieben")
                        return PUB_OK
                    }
                    // Datei auf GitHub anders als gedacht (z. B. App neu installiert): aktuellen Stand holen, noch einmal
                    409, 422 -> ownSha = shaOf(token, path)
                    401 -> {
                        checkAuth(r.code)
                        return PUB_FATAL
                    }
                    403 -> {
                        tokenProblem = "Schlüssel darf nicht schreiben – bei „Contents“ „Read and write“ wählen"
                        return PUB_FATAL
                    }
                    404 -> {
                        tokenProblem = "Repo $REPO nicht gefunden oder der Schlüssel hat keinen Zugriff darauf"
                        return PUB_FATAL
                    }
                    else -> {
                        lastError = if (r.code < 0) "keine Verbindung zu GitHub" else "GitHub antwortet mit ${r.code}"
                        return PUB_RETRY
                    }
                }
            }
            return PUB_RETRY
        }
    }

    /** Prüfbericht einer Aufnahme ([TsRepair]) unter „berichte/“ ablegen (blockierend); ohne Schlüssel nichts */
    fun putReport(c: Context, name: String, text: String) {
        val token = token(c) ?: return
        val path = "berichte/" + sha(name) + ".txt"
        val req = JSONObject().put("message", deviceName(c) + ": Prüfbericht")
            .put("content", Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        shaOf(token, path)?.let { req.put("sha", it) }
        val r = request("PUT", API + path, token, body = req.toString())
        Log.i(TAG, "Prüfbericht gespeichert: ${r.code}")
    }

    private fun shaOf(token: String, path: String): String? {
        val r = request("GET", API + path, token)
        return if (r.code == 200) runCatching { JSONObject(r.text).optString("sha").ifEmpty { null } }.getOrNull() else null
    }

    /**
     * Schlüssel prüfen und gleich die eigene Datei schreiben (Einstellungen, blockierend). null = in Ordnung,
     * sonst der Grund. Klappt es nicht, bleibt der vorige Schlüssel.
     */
    fun testAndSave(c: Context, value: String): String? {
        val old = token(c)
        val oldStamp = tokenStamp(c)
        setToken(c, value)
        val result = publish(c)
        if (result == PUB_OK) {
            refresh(c, 0L)
            return null
        }
        val why = tokenProblem ?: lastError ?: "unbekannter Fehler"
        // vorigen Stand wiederherstellen (auch dessen Zeitstempel – sonst gewänne er beim Abgleich)
        setToken(c, old, oldStamp)
        return why
    }

    // ---------------------------------------------------------------- Aufträge im Standby abholen

    /**
     * Wecker fürs Abholen stellen (bzw. löschen, wenn dieses Gerät keine Aufträge annimmt). [keep]: einen schon
     * gestellten Zeitpunkt beibehalten (App-Start, Neustart) – sonst schöbe jeder Start das Abholen hinaus.
     */
    fun schedulePoll(c: Context, keep: Boolean = false) {
        val a = c.applicationContext
        val am = a.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            a, POLL_REQUEST, Intent(a, RecSharePollReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (!enabled(a) || !acceptsOrders(a)) {
            am.cancel(pi)
            return
        }
        val now = System.currentTimeMillis()
        val prev = prefs(a).getLong("poll_at", 0L)
        val at = if (keep && prev > now && prev <= now + POLL_MS) prev else now + POLL_MS
        prefs(a).edit { putLong("poll_at", at) }
        try {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (_: Exception) {
            am.set(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    /**
     * Vom Wecker (blockierend, höchstens ~45 s – ein Broadcast darf nicht länger als 60 s dauern): lesen, Aufträge
     * ausführen, Ergebnis gleich schreiben.
     */
    fun pollNow(c: Context) {
        if (!enabled(c) || !acceptsOrders(c)) return
        start(c)
        val deadline = SystemClock.elapsedRealtime() + 45_000L
        // nach dem Aufwachen ist das WLAN oft noch nicht da
        while (!refresh(c, 0L, 6_000)) {
            if (SystemClock.elapsedRealtime() > deadline - 20_000L || tokenProblem != null) return
            Thread.sleep(3_000L)
        }
        // neue Pläne und Ergebnisse jetzt schreiben – danach schläft das Gerät wieder
        while (publish(c) == PUB_RETRY && SystemClock.elapsedRealtime() < deadline - 13_000L) Thread.sleep(3_000L)
    }

    // ---------------------------------------------------------------- HTTP

    internal class Resp(val code: Int, val text: String, val etag: String?)

    internal fun request(
        method: String, url: String, token: String, body: String? = null, raw: Boolean = false,
        etag: String? = null, timeoutMs: Int = 10_000,
    ): Resp {
        var opened: HttpURLConnection? = null
        try {
            val conn = URL(url).openConnection() as HttpURLConnection
            opened = conn
            conn.requestMethod = method
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", Http.UA)
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", if (raw) "application/vnd.github.raw+json" else "application/vnd.github+json")
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (etag != null) conn.setRequestProperty("If-None-Match", etag)
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Resp(code, text, conn.getHeaderField("ETag"))
        } catch (e: IOException) {
            // ältere Android-Fassungen werfen bei 401 ohne „WWW-Authenticate“
            if (e.message?.contains("authentication challenge", ignoreCase = true) == true) return Resp(401, "", null)
            Log.i(TAG, "$method $url: ${e.message}")
            return Resp(-1, "", null)
        } catch (e: Exception) {
            Log.w(TAG, "$method $url: $e")
            return Resp(-1, "", null)
        } finally {
            opened?.disconnect()
        }
    }

    // ---------------------------------------------------------------- Downloads vor Aufnahmen anhalten

    private val held: MutableSet<Downloads.Task> = Collections.newSetFromMap(ConcurrentHashMap())
    @Volatile private var guardOn = false

    /** wegen einer Aufnahme angehalten (läuft danach von selbst weiter) */
    fun isHeld(t: Downloads.Task): Boolean = t in held

    /** Grund, warum ein Download über [url] jetzt (bzw. bis [aheadMs]) die Verbindung nicht bekommen soll */
    private fun downloadConflict(c: Context, url: String, aheadMs: Long): String? {
        if (!isProviderUrl(url)) return null
        val now = System.currentTimeMillis()
        val acct = acctOf(url)
        LiveRecorder.active?.let { r ->
            if (acctOf(r.url) == acct) return "Aufnahme bis ${LiveRecorder.timeText(r.endWall)}"
        }
        RecordingPlans.plans(c).firstOrNull { acctOf(it.url) == acct && it.start <= now + aheadMs && it.end > now }?.let {
            return "Aufnahme ab ${LiveRecorder.timeText(it.start)}"
        }
        runningFor(c, url)?.let { return "Aufnahme auf ${it.deviceName}" }
        upcomingFor(c, url, now + aheadMs)?.let { return "Aufnahme auf ${it.deviceName}" }
        return null
    }

    private fun hold(t: Downloads.Task, why: String) {
        held += t
        t.note = why
        Downloads.pause(t)
        Log.i(TAG, "Download „${t.name}“ angehalten: $why")
    }

    /** vor dem Start eines Downloads (Dienst-Thread): kollidiert er mit einer Aufnahme → anhalten. true = angehalten */
    fun holdIfNeeded(c: Context, task: Downloads.Task): Boolean {
        if (task.isRecording) return false
        refresh(c, 60_000L, 5_000)
        val why = downloadConflict(c, task.url, 2 * 60_000L) ?: return false
        hold(task, why)
        guard(c)
        return true
    }

    /**
     * Wächter, solange Downloads laufen oder angehalten warten: hält sie kurz vor einer Aufnahme an und setzt sie
     * fort, wenn keine mehr die Verbindung braucht.
     */
    fun guard(c: Context) {
        val a = c.applicationContext
        synchronized(held) {
            if (guardOn) return
            guardOn = true
        }
        Thread({
            try {
                while (true) {
                    val tasks = Downloads.tasks.filter { !it.isRecording }
                    held.retainAll(tasks.toSet())
                    val active = tasks.filter { it.state == Downloads.State.RUNNING || it.state == Downloads.State.QUEUED }
                    if (active.isEmpty() && held.isEmpty()) break
                    refresh(a, 30_000L)
                    for (t in active) downloadConflict(a, t.url, 90_000L)?.let { hold(t, it) }
                    for (t in held.toList()) {
                        // abgebrochen/fertig oder von Hand fortgesetzt: nicht mehr festhalten
                        if (t.cancel || !t.pause || t.state == Downloads.State.DONE || t.state == Downloads.State.FAILED ||
                            t.state == Downloads.State.CANCELLED
                        ) {
                            held.remove(t)
                            continue
                        }
                        if (t.state != Downloads.State.PAUSED) continue // hält gerade an (nächster Block)
                        if (downloadConflict(a, t.url, 0L) == null) {
                            held.remove(t)
                            t.note = ""
                            Log.i(TAG, "Download „${t.name}“ läuft weiter")
                            Downloads.resume(a, t)
                        }
                    }
                    Thread.sleep(20_000L)
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Log.w(TAG, "Wächter: $e")
            } finally {
                synchronized(held) { guardOn = false }
            }
        }, "Aufnahme-Wächter").start()
    }
}

/**
 * Wecker alle [RecShare.POLL_MS] (nur auf Geräten, die Aufträge annehmen): Gerät kurz wach halten, Aufträge anderer
 * Geräte abholen und ausführen, Ergebnis schreiben, nächsten Wecker stellen.
 */
class RecSharePollReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        val wake = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyIPTV:Auftraege")
        wake.acquire(55_000L)
        @Suppress("DEPRECATION")
        val wifi = runCatching {
            (app.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MyIPTV:Auftraege").apply { acquire() }
        }.getOrNull()
        Thread({
            try {
                // Sicherheitsnetz: Wecker geplanter Aufnahmen neu stellen – ging einer verloren, beginnt die Aufnahme
                // jetzt, und eine verpasste steht gleich mit Grund in der geteilten Liste
                runCatching { RecordingPlans.rearmAll(app) }
                RecShare.pollNow(app)
            } catch (e: Exception) {
                Log.w("MyIPTV-Share", "Abholen: $e")
            } finally {
                runCatching { if (wifi?.isHeld == true) wifi.release() }
                runCatching { if (wake.isHeld) wake.release() }
                runCatching { RecShare.schedulePoll(app) }
                pending.finish()
            }
        }, "Aufträge abholen").start()
    }
}
