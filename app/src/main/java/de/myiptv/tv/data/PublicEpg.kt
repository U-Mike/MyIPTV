package de.myiptv.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Öffentliche Programmdaten als Ersatz, wenn der Anbieter für einen Sender nichts liefert (z. B. alle
 * Sky-Sport-Sender). Quelle: der frei zugängliche Programmführer von MagentaTV (Gastzugang ohne Konto –
 * es werden keine Daten des Nutzers gesendet). Dort gibt es Sky Sport 1–10, Top Event, Bundesliga 1–10,
 * Mix, F1, RTL, Nitro, ProSieben Maxx u. v. m.
 *
 * Sender werden über einen vereinfachten Namen zugeordnet ([keyOf] – derselbe Schlüssel wie bei der
 * Zusammenfassung der Sender in der Programmübersicht).
 */
object PublicEpg {
    private const val BASE = "https://api.prod.sngtv.magentatv.de/EPG/JSON/"
    private const val CACHE_MS = 30 * 60_000L
    private const val FAIL_PAUSE_MS = 10 * 60_000L

    private val authLock = Mutex()
    private var cookie = ""
    private var token = ""

    /** vereinfachter Name → MagentaTV-Sender-ID (einmal je App-Start geladen) */
    @Volatile private var channels: Map<String, String>? = null
    private var failedAt = 0L

    /** Vorgabe: bis übermorgen – reicht für Tabelle, Senderliste und Player */
    private const val SHORT_DAYS = 2

    /** so weit voraus fragen die Sport-Reiter (so viel hat die Quelle meist gar nicht – sie liefert, was sie hat) */
    const val DEEP_DAYS = 14

    /** [days]: so viele Tage voraus wurde gefragt (ein längerer Zeitraum reicht auch für jede kürzere Anfrage) */
    private class Cached(val at: Long, val list: List<EpgEntry>, val days: Int)
    private val cache = ConcurrentHashMap<String, Cached>()

    /** Zusätze, die bei der Zuordnung nicht zählen: Paketnamen der Anbieter und „(SPIELZEIT)“ */
    private val EXTRA = Regex("^(WOW|VIP|AMZ|MAGENTA|PRIME)+|SPIELZEIT")

    private fun norm(key: String) = key.replace(EXTRA, "")

    /**
     * Programm des Senders [name] (von gestern Abend bis [days] Tage voraus, Vorgabe übermorgen), nach Beginn
     * sortiert – leer, wenn es den Sender in der öffentlichen Quelle nicht gibt oder sie nicht erreichbar ist.
     * [trim] kürzt ein langes Programm vor dem Speichern (die Sport-Reiter behalten die fernen Tage nur, wenn
     * darin Sport kommt – spart Speicher).
     */
    suspend fun epg(
        name: String,
        days: Int = SHORT_DAYS,
        trim: ((List<EpgEntry>) -> List<EpgEntry>)? = null,
        keyOf: (String) -> String,
    ): List<EpgEntry> = withContext(Dispatchers.IO) {
        val key = norm(keyOf(name))
        if (key.isEmpty()) return@withContext emptyList()
        val map = channelMap(keyOf) ?: return@withContext emptyList()
        val id = map[key] ?: return@withContext emptyList()
        cache[id]?.let { if (System.currentTimeMillis() - it.at < CACHE_MS && it.days >= days) return@withContext it.list }
        var got = days
        val list: List<EpgEntry> = try {
            playbill(id, days)
        } catch (_: Exception) {
            // langer Zeitraum nicht möglich: wenigstens das Programm bis übermorgen
            got = SHORT_DAYS
            if (days > SHORT_DAYS) runCatching { playbill(id, SHORT_DAYS) }.getOrDefault(emptyList()) else emptyList()
        }
        val kept = if (got > SHORT_DAYS && trim != null) trim(list) else list
        cache[id] = Cached(System.currentTimeMillis(), kept, got)
        kept
    }

    private suspend fun channelMap(keyOf: (String) -> String): Map<String, String>? {
        channels?.let { return it }
        return authLock.withLock {
            channels?.let { return@withLock it }
            if (System.currentTimeMillis() - failedAt < FAIL_PAUSE_MS) return@withLock null
            try {
                val body = JSONObject()
                    .put("channelNamespace", 2)
                    .put("filterlist", JSONArray().put(JSONObject().put("key", "IsHide").put("value", "-1")))
                    .put("metaDataVer", "Channel/1.1")
                    .put(
                        "properties",
                        JSONArray().put(
                            JSONObject().put("name", "logicalChannel")
                                .put("include", "/channellist/logicalChannel/contentId,/channellist/logicalChannel/name"),
                        ),
                    )
                    .put("returnSatChannel", 0)
                val arr = JSONObject(call("AllChannel", body)).optJSONArray("channellist") ?: JSONArray()
                val out = HashMap<String, String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val k = norm(keyOf(o.optString("name")))
                    val id = o.optString("contentId")
                    if (k.isNotEmpty() && id.isNotEmpty()) {
                        if (!out.containsKey(k)) out[k] = id
                    }
                }
                if (out.isEmpty()) {
                    failedAt = System.currentTimeMillis()
                    null
                } else {
                    channels = out
                    out
                }
            } catch (_: Exception) {
                failedAt = System.currentTimeMillis()
                null
            }
        }
    }

    private fun playbill(id: String, days: Int): List<EpgEntry> {
        val utc = TimeZone.getTimeZone("UTC")
        val req = SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT).apply { timeZone = utc }
        val now = System.currentTimeMillis()
        val body = JSONObject()
            .put("count", -1)
            .put("isFillProgram", 1)
            .put("offset", 0)
            .put("properties", JSONArray().put(JSONObject().put("name", "playbill").put("include", "endtime,id,name,starttime,channelid,introduce")))
            .put("type", 2)
            .put("begintime", req.format(now - 12 * 3_600_000L))
            .put("channelid", id)
            .put("endtime", req.format(now + days * 24 * 3_600_000L))
        val arr = JSONObject(call("PlayBillList", body)).optJSONArray("playbilllist") ?: return emptyList()
        // „2026-11-29 17:55:00 UTC+00:00“
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { timeZone = utc }
        val out = ArrayList<EpgEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val start = runCatching { fmt.parse(o.optString("starttime").take(19))?.time }.getOrNull() ?: continue
            val end = runCatching { fmt.parse(o.optString("endtime").take(19))?.time }.getOrNull() ?: continue
            out += EpgEntry(o.optString("name"), o.optString("introduce"), start, end)
        }
        return out.withoutOverlaps()
    }

    /** Anfrage mit Gastzugang; ist er abgelaufen, wird einmal neu angemeldet */
    private fun call(method: String, body: JSONObject): String {
        if (token.isEmpty()) authenticate()
        return try {
            post(method, body.toString())
        } catch (_: Exception) {
            authenticate()
            post(method, body.toString())
        }
    }

    private fun authenticate() {
        val body = "{\"terminalid\":\"00:00:00:00:00:00\",\"mac\":\"00:00:00:00:00:00\",\"terminaltype\":\"WEBTV\"," +
            "\"utcEnable\":1,\"timezone\":\"Etc/GMT0\",\"userType\":3,\"terminalvendor\":\"Unknown\"}"
        val c = open("Authenticate?SID=firstup&T=Windows_chrome_118", body, auth = false)
        try {
            val text = c.inputStream.bufferedReader().use { it.readText() }
            val cookies = c.headerFields.entries.filter { it.key.equals("Set-Cookie", true) }.flatMap { it.value }
            cookie = cookies.map { it.substringBefore(';') }
                .filter { it.substringBefore('=') in setOf("JSESSIONID", "CSESSIONID", "CSRFSESSION") }
                .joinToString("; ")
            token = JSONObject(text).optString("csrfToken")
            if (token.isEmpty()) throw IllegalStateException("kein Token")
        } finally {
            c.disconnect()
        }
    }

    private fun post(method: String, body: String): String {
        val c = open(method, body, auth = true)
        return try {
            c.inputStream.bufferedReader().use { it.readText() }.also {
                // abgelaufene Sitzung meldet sich mit retcode statt Daten
                val o = runCatching { JSONObject(it) }.getOrNull()
                val ret = o?.optString("retcode").orEmpty()
                if (ret.isNotEmpty() && ret != "0") throw IllegalStateException("retcode $ret")
            }
        } finally {
            c.disconnect()
        }
    }

    private fun open(path: String, body: String, auth: Boolean): HttpURLConnection {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 20000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("User-Agent", Http.UA)
        if (auth) {
            c.setRequestProperty("X_CSRFTOKEN", token)
            if (cookie.isNotEmpty()) c.setRequestProperty("Cookie", cookie)
        }
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode !in 200..299) {
            val code = c.responseCode
            c.disconnect()
            throw HttpStatusException(code)
        }
        return c
    }
}
