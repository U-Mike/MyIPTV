package de.myiptv.tv.ui

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import de.myiptv.tv.data.Crypto
import de.myiptv.tv.data.Downloads
import de.myiptv.tv.data.Http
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
 * - Programmübersicht und Downloads zeigen die Aufnahmen der anderen Geräte (Ringe statt Punkte).
 * - Vor dem Abspielen bzw. kurz vor Beginn einer fremden Aufnahme fragt der Player; ohne Antwort hat die Aufnahme
 *   Vorrang. Die Antwort („auslassen“/„beenden“) steht in der Datei des fragenden Geräts – das aufnehmende liest sie
 *   beim Start der Aufnahme und währenddessen alle 30 s ([RecordingService]).
 * - Downloads halten vor einer Aufnahme (auch einer eigenen) an und laufen danach weiter ([guard]).
 * Jedes Gerät schreibt nur seine eigene Datei (keine Schreibkonflikte). In den Dateien stehen KEINE Zugangsdaten:
 * Sender als Stream-Nummer, Zugang als Prüfsumme aus Server und Benutzer ([keyOf]).
 * Ohne Schlüssel ([token]) oder ohne Netz läuft alles wie bisher.
 */
object RecShare {
    /** privates Repo des Nutzers (angelegt am 18.12.2026) – Schlüssel: Fine-grained Token nur für dieses Repo */
    const val REPO = "U-Mike/MyIPTV-Daten"
    private const val DIR = "geraete"
    private const val API = "https://api.github.com/repos/$REPO/contents/"
    private const val TAG = "MyIPTV-Share"

    /** Antwort an ein anderes Gerät: geplante Aufnahme auslassen bzw. laufende beenden */
    const val SKIP = "skip"
    const val STOP = "stop"

    /** eigene Antworten so lange in der Datei behalten */
    private const val ANSWER_KEEP_MS = 24L * 60 * 60 * 1000

    /** geplante Aufnahme ohne Lebenszeichen des Geräts gilt so lange nach ihrem Beginn als laufend */
    private const val START_GRACE_MS = 3L * 60 * 1000

    private const val PUB_OK = 0
    private const val PUB_RETRY = 1
    private const val PUB_FATAL = 2

    /** geplante oder laufende Aufnahme eines anderen Geräts */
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
    ) {
        /** eindeutig je Gerät und Plan bzw. Aufnahme */
        val key: String get() = device + "|" + (if (rk.isNotEmpty()) "r:$rk" else "p:$pid")
    }

    private class Answer(val dev: String, val pid: Long, val rk: String, val action: String, val t: Long)

    private class Device(val id: String, val name: String, val t: Long, val entries: List<Entry>, val answers: List<Answer>)

    @android.annotation.SuppressLint("StaticFieldLeak") // nur der Application-Context
    @Volatile private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val fetchLock = Any()
    private val publishLock = Any()

    /** Stand der anderen Geräte (Kennung → Datei) */
    @Volatile private var others: Map<String, Device> = emptyMap()
    private val files = HashMap<String, Pair<String, Device>>()
    private var dirEtag: String? = null
    @Volatile private var ownSha: String? = null
    @Volatile private var lastPublished: String? = null
    @Volatile private var tokenCache: String? = null
    @Volatile private var tokenLoaded = false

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

    /** einmal je Prozess: Änderungen an eigenen Aufnahmen (geplant/läuft) hochladen */
    fun start(c: Context) {
        if (app != null) return
        synchronized(this) {
            if (app != null) return
            app = c.applicationContext
        }
        LiveRecorder.addListener(changeListener)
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
            dirEtag = null
        }
        others = emptyMap()
        ownSha = null
        lastPublished = null
        lastFetch = 0L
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
    fun rkOf(r: LiveRecorder.Rec): String = sidOf(r.url) + "@" + r.coreStart

    // ---------------------------------------------------------------- Abfragen (aus dem Zwischenstand, ohne Netz)

    /** Aufnahmen der anderen Geräte, die noch nicht vorbei sind */
    fun foreign(): List<Entry> {
        val now = System.currentTimeMillis()
        return others.values.flatMap { it.entries }.filter { it.end > now }
    }

    fun deviceCount(): Int = others.size

    /** gibt es Aufnahmen anderer Geräte: [RecDots.F_REC] = läuft, [RecDots.F_PLAN] = geplant (Live-TV-Kachel) */
    fun anyForeignState(): Int {
        var s = 0
        for (e in foreign()) s = s or (if (e.running) RecDots.F_REC else RecDots.F_PLAN)
        return s
    }

    private fun myAnswers(c: Context): List<Answer> {
        val raw = prefs(c).getString("answers", null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { i ->
                a.optJSONObject(i)?.let {
                    Answer(it.optString("dev"), it.optLong("pid"), it.optString("rk"), it.optString("do"), it.optLong("t"))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveAnswers(c: Context, list: List<Answer>) {
        val a = JSONArray()
        for (x in list) {
            a.put(JSONObject().put("dev", x.dev).put("pid", x.pid).put("rk", x.rk).put("do", x.action).put("t", x.t))
        }
        prefs(c).edit { putString("answers", a.toString()) }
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
                    if (now < e.start) continue
                    // Beginn längst vorbei, aber das Gerät hat sich seitdem nicht gemeldet: wohl aus
                    if (now - e.start > START_GRACE_MS && d.t < e.start) continue
                }
                if (answered(c, e)) continue
                return e
            }
        }
        return null
    }

    /** nächste geplante Aufnahme eines anderen Geräts über den Zugang von [url], die bis [until] beginnt */
    fun upcomingFor(c: Context, url: String, until: Long): Entry? {
        val acct = acctOf(url)
        val now = System.currentTimeMillis()
        return foreign().filter { !it.running && it.acct == acct && it.start > now && it.start <= until && !answered(c, it) }
            .minByOrNull { it.start }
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
     * Aufnahme eines anderen Geräts über den Zugang von [url], die sich mit [start]..[end] überschneidet – samt
     * Vor- und Nachlauf: zwei Geräte können sich den Nachlauf nicht wie ein Gerät teilen.
     */
    fun overlapping(url: String, start: Long, end: Long): Entry? {
        val acct = acctOf(url)
        return foreign().firstOrNull { it.acct == acct && it.start < end && it.end > start }
    }

    /** dieselbe Sendung auf demselben Sender? */
    fun sameShow(e: Entry, url: String, showStart: Long): Boolean = keyOf(url) == e.acct + "|" + e.sid && e.showStart == showStart

    // ---------------------------------------------------------------- Aufnehmendes Gerät

    /**
     * Vor dem Start einer geplanten Aufnahme (Dienst, blockierend, bis ~20 s): hat ein anderes Gerät sie auslassen
     * lassen? Name des Geräts, sonst null – auch wenn GitHub nicht erreichbar ist (dann wird wie geplant aufgenommen).
     */
    fun skippedBy(c: Context, p: RecordingPlans.Plan): String? {
        if (!enabled(c)) return null
        val until = SystemClock.elapsedRealtime() + 20_000L
        // nach dem Aufwachen ist das WLAN oft noch nicht da
        while (!refresh(c, 0L, 6_000)) {
            if (SystemClock.elapsedRealtime() > until || tokenProblem != null) return null
            Thread.sleep(3_000L)
        }
        val me = deviceId(c)
        return others.values.firstOrNull { d -> d.answers.any { it.dev == me && it.pid == p.id } }?.name
    }

    /** Während der Aufnahme (alle 30 s, blockierend): soll sie auf Wunsch eines anderen Geräts enden? */
    fun stopRequestedBy(c: Context, r: LiveRecorder.Rec): String? {
        if (!enabled(c) || !refresh(c, 0L)) return null
        val me = deviceId(c)
        val rk = rkOf(r)
        return others.values.firstOrNull { d ->
            d.answers.any { a ->
                a.dev == me && a.action == STOP && (a.rk == rk || (a.pid != 0L && a.pid == r.planId))
            }
        }?.name
    }

    // ---------------------------------------------------------------- Antworten

    /** Antwort an das Gerät von [e] speichern und gleich hochladen (blockierend). true = angekommen */
    fun answer(c: Context, e: Entry, action: String): Boolean {
        val now = System.currentTimeMillis()
        val list = myAnswers(c).filter { now - it.t < ANSWER_KEEP_MS }.toMutableList()
        list += Answer(e.device, e.pid, e.rk, action, now)
        saveAnswers(c, list)
        repeat(3) {
            if (publish(c) == PUB_OK) return true
            Thread.sleep(2_000L)
        }
        return false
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
        synchronized(fetchLock) {
            if (System.currentTimeMillis() - lastFetch < maxAgeMs) return true
            val me = deviceId(c)
            val list = request("GET", API + DIR, token, etag = dirEtag, timeoutMs = timeoutMs)
            if (!checkAuth(list.code)) return false
            val arr: JSONArray? = when (list.code) {
                304 -> null // nichts geändert
                200 -> runCatching { JSONArray(list.text) }.getOrNull() ?: return fail("Antwort von GitHub unlesbar")
                404 -> {
                    // Ordner fehlt (noch kein Gerät hat geschrieben) – oder das Repo ist nicht erreichbar
                    if (!repoReachable(token, timeoutMs)) return false
                    JSONArray()
                }
                -1 -> return fail("keine Verbindung zu GitHub")
                else -> return fail("GitHub antwortet mit ${list.code}")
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
                    if (r.code != 200) return fail("Datei $name: ${if (r.code < 0) "keine Verbindung" else "HTTP ${r.code}"}")
                    val dev = runCatching { parseDevice(id, JSONObject(r.text)) }.getOrNull() ?: continue
                    files[id] = sha to dev
                    changed = true
                }
                if (files.keys.retainAll(seen)) changed = true
                // erst nach allen Dateien merken – fehlt eine, wird beim nächsten Mal alles neu verglichen
                dirEtag = list.etag
                if (changed) others = files.mapValues { it.value.second }
            }
            lastFetch = System.currentTimeMillis()
            tokenProblem = null
            lastError = null
            // Programmübersicht, Downloads usw. neu zeichnen (wie bei eigenen Aufnahmen)
            if (changed) main.post { LiveRecorder.notifyChanged() }
            return true
        }
    }

    private fun fail(why: String): Boolean {
        lastError = why
        Log.i(TAG, why)
        return false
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
        val answers = ArrayList<Answer>()
        o.optJSONArray("answers")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let {
                answers += Answer(it.optString("dev"), it.optLong("pid"), it.optString("rk"), it.optString("do"), it.optLong("t"))
            }
        }
        return Device(id, name, o.optLong("t"), list, answers)
    }

    private fun entryOf(dev: String, devName: String, o: JSONObject, running: Boolean) = Entry(
        dev, devName, o.optString("acct"), o.optString("sid"), o.optString("ch"), o.optString("title"),
        o.optString("icon"), o.optLong("start"), o.optLong("end"), o.optLong("show"), o.optLong("showEnd"),
        o.optLong("pid"), if (running) o.optString("rk") else "", running,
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

    /** Inhalt der eigenen Datei (ohne Zeitstempel – zum Vergleich mit dem zuletzt geschriebenen) */
    private fun ownJson(c: Context): JSONObject {
        val now = System.currentTimeMillis()
        val plans = JSONArray()
        for (p in RecordingPlans.plans(c)) {
            if (p.end <= now) continue
            plans.put(
                entryJson(p.url, p.channel, p.title, p.icon, p.start, p.end, p.showStart, p.end - LiveRecorder.POST_PAD_MS)
                    .put("pid", p.id),
            )
        }
        val o = JSONObject().put("app", "MyIPTV").put("v", 1).put("id", deviceId(c)).put("name", deviceName(c))
            .put("plans", plans)
        LiveRecorder.active?.let { r ->
            o.put(
                "rec",
                entryJson(r.url, r.channel, r.title, de.myiptv.tv.data.Store.downloadIcon(c, r.title), r.coreStart,
                    r.endWall, r.coreStart, r.coreEnd)
                    .put("pid", r.planId).put("rk", rkOf(r)),
            )
        }
        val answers = JSONArray()
        for (a in myAnswers(c)) {
            if (now - a.t >= ANSWER_KEEP_MS) continue
            answers.put(JSONObject().put("dev", a.dev).put("pid", a.pid).put("rk", a.rk).put("do", a.action).put("t", a.t))
        }
        o.put("answers", answers)
        return o
    }

    /** eigene Datei schreiben, falls sich etwas geändert hat (blockierend) */
    private fun publish(c: Context): Int {
        synchronized(publishLock) {
            val token = token(c) ?: return PUB_FATAL
            val body = ownJson(c)
            val text = body.toString()
            if (text == lastPublished) return PUB_OK
            body.put("t", System.currentTimeMillis())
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

    // ---------------------------------------------------------------- HTTP

    private class Resp(val code: Int, val text: String, val etag: String?)

    private fun request(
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
