package de.myiptv.tv.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Abgleich von Favoriten, „Zuletzt“ und Weiterschauen (samt Fortsetzen-Stelle) zwischen allen MyIPTV-Geräten im Heimnetz – ohne Konto und ohne Cloud.
 *
 * Jedes Gerät meldet sich per Netzwerkdiensterkennung (mDNS/NSD, wie Drucker oder Chromecast) als
 * `_myiptv._tcp` an und wartet auf einem freien Port. Findet es ein anderes Gerät, schickt es ihm seine
 * Protokolle (siehe [Store.applySync]) und bekommt dessen Protokolle zurück; beide übernehmen jeweils die
 * jüngeren Änderungen. Abgeglichen wird beim Start, beim Zurückkehren zur Startseite, kurz nach jeder Änderung
 * und alle 5 Minuten.
 *
 * Übertragen werden nur Xtream-Profile, und zwar nur Einträge ohne Adresse (also ohne Zugangsdaten). Ein Gerät
 * antwortet nur mit Profilen, die der Anfragende selbst auch hat (gleicher Profil-Bezeichner).
 * Dazu der GitHub-Schlüssel der geteilten Aufnahmeliste ([de.myiptv.tv.ui.RecShare]) – der zuletzt gesetzte gilt.
 */
object Sync {
    private const val TAG = "MyIPTV-Sync"
    private const val TYPE = "_myiptv._tcp."
    private const val PREFIX = "MyIPTV-"
    private const val PERIOD_MS = 5L * 60 * 1000
    private const val CHANGE_DELAY_MS = 2_000L
    private const val SLOW_DELAY_MS = 60_000L

    // nur der Application-Context – lebt ohnehin so lange wie der Prozess
    @android.annotation.SuppressLint("StaticFieldLeak")
    private lateinit var app: Context
    @Volatile private var started = false
    private var ownName = ""
    private var nsd: NsdManager? = null
    private val io = Executors.newCachedThreadPool()
    private val handler = Handler(Looper.getMainLooper())

    /** gefundene Geräte: Dienstname -> Adresse */
    private val peers = ConcurrentHashMap<String, InetSocketAddress>()

    /** NsdManager kann (vor Android 14) nur eine Auflösung gleichzeitig – der Rest wartet */
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    /** wird aufgerufen, wenn ein Abgleich hier etwas geändert hat (z. B. Startseite/Listen neu laden) */
    @Volatile var onChanged: (() -> Unit)? = null

    private val periodic = object : Runnable {
        override fun run() {
            syncNow()
            handler.postDelayed(this, PERIOD_MS)
        }
    }
    private val changedRunnable = Runnable {
        pending = false
        syncNow()
    }

    fun start(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        val prefs = app.getSharedPreferences("iptv", Context.MODE_PRIVATE)
        val id = prefs.getString("sync_id", null) ?: UUID.randomUUID().toString().take(8).also {
            prefs.edit().putString("sync_id", it).apply()
        }
        ownName = PREFIX + id
        nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
        io.execute {
            try {
                val server = ServerSocket(0)
                handler.post { register(server.localPort) }
                serve(server)
            } catch (e: Exception) {
                Log.w(TAG, "Server: ${e.message}")
            }
        }
        handler.post { discover() }
        handler.postDelayed(periodic, PERIOD_MS)
    }

    /**
     * nach einer Änderung hier: kurz warten (mehrere Änderungen sammeln), dann abgleichen. [soon] = false (Stelle
     * während der Wiedergabe): nur, wenn nicht ohnehin bald abgeglichen wird – spätestens nach einer Minute.
     */
    fun changed(soon: Boolean = true) {
        if (!started) return
        // (Handler.hasCallbacks gibt es erst ab Android 10 – daher ein eigener Merker)
        handler.post {
            if (soon) {
                handler.removeCallbacks(changedRunnable)
                handler.postDelayed(changedRunnable, CHANGE_DELAY_MS)
                pending = true
            } else if (!pending) {
                handler.postDelayed(changedRunnable, SLOW_DELAY_MS)
                pending = true
            }
        }
    }

    /** ein Abgleich ist schon eingeplant (nur im Main-Thread benutzt) */
    private var pending = false

    fun syncNow() {
        if (!started) return
        // Favoriten und Kategorien auch über GitHub – für Geräte, die gerade nicht im Heimnetz sind
        de.myiptv.tv.ui.ListShare.sync(app)
        for ((name, addr) in peers) io.execute { exchange(name, addr) }
        // Geräte, die zwischendurch nicht erreichbar waren (aus, neu installiert, neuer Port), fallen aus der Liste
        // – deshalb jedes Mal neu im Netz suchen; Gefundene werden sofort abgeglichen
        handler.post { restartDiscovery() }
    }

    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private fun restartDiscovery() {
        discoveryListener?.let { l -> runCatching { nsd?.stopServiceDiscovery(l) } }
        discoveryListener = null
        // kurz warten, bis die alte Suche wirklich beendet ist
        handler.postDelayed({ if (discoveryListener == null) discover() }, 1_000L)
    }

    // ---------------------------------------------------------------- Netzwerkdiensterkennung

    private fun register(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = ownName
            serviceType = TYPE
            setPort(port)
        }
        nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {
                // das System kann den Namen ändern (z. B. „… (2)“), wenn er schon vergeben ist
                ownName = i.serviceName
            }
            override fun onRegistrationFailed(i: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Anmeldung: $errorCode")
            }
            override fun onServiceUnregistered(i: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(i: NsdServiceInfo, errorCode: Int) = Unit
        })
    }

    private fun discover() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) {
                if (!i.serviceName.startsWith(PREFIX) || i.serviceName == ownName) return
                handler.post {
                    resolveQueue.addLast(i)
                    resolveNext()
                }
            }
            override fun onServiceLost(i: NsdServiceInfo) {
                peers.remove(i.serviceName)
            }
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Suche: $errorCode")
                handler.post { if (discoveryListener === this) discoveryListener = null }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        runCatching { nsd?.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun resolveNext() {
        if (resolving) return
        val next = resolveQueue.removeFirstOrNull() ?: return
        resolving = true
        @Suppress("DEPRECATION")
        nsd?.resolveService(next, object : NsdManager.ResolveListener {
            override fun onServiceResolved(i: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                val host: InetAddress? = i.host
                if (host != null && i.serviceName != ownName) {
                    val addr = InetSocketAddress(host, i.port)
                    peers[i.serviceName] = addr
                    io.execute { exchange(i.serviceName, addr) }
                }
                handler.post {
                    resolving = false
                    resolveNext()
                }
            }
            override fun onResolveFailed(i: NsdServiceInfo, errorCode: Int) {
                handler.post {
                    resolving = false
                    resolveNext()
                }
            }
        })
    }

    // ---------------------------------------------------------------- Austausch

    /** eigene Protokolle aller Xtream-Profile (nur die, die [only] enthält, falls angegeben) */
    private fun localState(only: Set<String>? = null): JSONObject {
        val profiles = JSONObject()
        for (p in Store.profiles(app)) {
            if (p.type != ProfileType.XTREAM) continue
            if (only != null && p.hash !in only) continue
            val lists = JSONObject()
            for (list in Store.SYNC_LISTS) lists.put(list, Store.syncLog(app, p, list))
            // ausgeblendete Kategorien je Bereich, mit Zeitpunkt der letzten Änderung
            val hidden = JSONObject()
            for (k in Kind.entries) {
                hidden.put(
                    k.name,
                    JSONObject().put("t", Store.hiddenStamp(app, p, k))
                        .put("ids", JSONArray(Store.hiddenCategories(app, p, k).toList())),
                )
            }
            lists.put("hidden", hidden)
            profiles.put(p.hash, lists)
        }
        return JSONObject().put("app", "MyIPTV").put("v", 1).put("profiles", profiles)
            .put("accounts", accounts()).put("removed", JSONObject())
            .put("moved", Store.accountTimes(app, Store.ACCT_MOVED))
            // Code für den Erwachsenen-Ordner (nur als Prüfsumme), der zuletzt gesetzte gilt
            .put("pin", JSONObject().put("h", Store.pinHash(app) ?: "").put("t", Store.pinStamp(app)))
            // GitHub-Schlüssel der geteilten Aufnahmeliste (RecShare) – einmal eintragen, alle Geräte haben ihn
            .put(
                "share",
                JSONObject().put("k", de.myiptv.tv.ui.RecShare.token(app) ?: "")
                    .put("t", de.myiptv.tv.ui.RecShare.tokenStamp(app)),
            )
            .also { o ->
                // dazu die eigene Aufnahmeliste samt Aufträgen/Antworten: im Heimnetz sofort statt erst über GitHub
                runCatching { de.myiptv.tv.ui.RecShare.lanFile(app) }.getOrNull()?.let { o.put("shareFile", it) }
            }
    }

    /**
     * Die Playlisten selbst samt Zugangsdaten (auf Wunsch des Nutzers ohne Nachfrage an alle MyIPTV-Geräte im
     * Heimnetz) – damit sie auf neuen Geräten nicht jedes Mal eingetippt werden müssen.
     */
    private fun accounts(): JSONArray {
        val added = Store.accountTimes(app, Store.ACCT_ADDED)
        val edited = Store.accountTimes(app, Store.ACCT_EDITED)
        val out = JSONArray()
        for (p in Store.profiles(app)) {
            out.put(
                JSONObject().put("name", p.name).put("type", p.type.name).put("url", p.url).put("user", p.user)
                    .put("pass", p.pass).put("t", added.optLong(p.hash, 1L)).put("e", edited.optLong(p.hash, 0L)),
            )
        }
        return out
    }

    /**
     * Playlisten eines anderen Geräts übernehmen; true = neue hinzugekommen. Löschen gilt nur auf dem Gerät selbst
     * (Nutzerwunsch 25.12.2026): „removed“ anderer Geräte zählt nicht, und was hier gelöscht wurde
     * ([Store.ACCT_REMOVED]), kommt durch den Abgleich nie zurück – nur durch Eintippen.
     */
    private fun mergeAccounts(remote: JSONObject): Boolean {
        val accts = remote.optJSONArray("accounts")
        val remoteProfiles = HashMap<String, Pair<Profile, JSONObject>>()
        if (accts != null) for (i in 0 until accts.length()) {
            val o = accts.optJSONObject(i) ?: continue
            val type = runCatching { ProfileType.valueOf(o.optString("type")) }.getOrNull() ?: continue
            val p = Profile(o.optString("name"), type, o.optString("url"), o.optString("user"), o.optString("pass"))
            if (p.url.isNotBlank()) remoteProfiles[p.hash] = p to o
        }
        // dort Server/Benutzer geändert: hier dasselbe Profil umziehen (Favoriten usw. bleiben, auch wenn aktiv)
        var changedHere = false
        remote.optJSONObject("moved")?.let { moved ->
            // hier gelöscht und dort inzwischen unter anderem Server/Benutzer: bleibt hier trotzdem weg (auch über mehrere Umzüge)
            val here = Store.profiles(app).mapTo(HashSet()) { it.hash }
            repeat(moved.length()) {
                val gone = Store.accountTimes(app, Store.ACCT_REMOVED)
                for (from in moved.keys()) {
                    val to = moved.optJSONObject(from)?.optString("to").orEmpty()
                    if (gone.has(from) && to.isNotEmpty() && to !in here && !gone.has(to)) {
                        Store.markAccount(app, Store.ACCT_REMOVED, to, maxOf(1L, moved.optJSONObject(from)!!.optLong("t")))
                    }
                }
            }
            for (from in moved.keys()) {
                val m = moved.optJSONObject(from) ?: continue
                val to = m.optString("to")
                val t = m.optLong("t")
                val local = Store.profiles(app).firstOrNull { it.hash == from }
                val target = remoteProfiles[to]?.first
                Store.markMoved(app, from, to, t) // weitergeben an die nächsten Geräte
                if (local == null || target == null) continue
                // hier nach dem Umzug noch einmal geändert: unsere Fassung bleibt
                if (Store.accountTimes(app, Store.ACCT_EDITED).optLong(from) > t) continue
                Store.updateProfile(app, local, target, t)
                changedHere = true
            }
        }
        // dort Name/Passwort geändert (gleicher Hash): jüngere Bearbeitung gewinnt
        val editedHere = Store.accountTimes(app, Store.ACCT_EDITED)
        for ((hash, pair) in remoteProfiles) {
            val (rp, o) = pair
            val e = o.optLong("e", 0L)
            if (e <= editedHere.optLong(hash, 0L)) continue
            val local = Store.profiles(app).firstOrNull { it.hash == hash } ?: continue
            if (local == rp) { Store.markAccount(app, Store.ACCT_EDITED, hash, e); continue }
            Store.updateProfile(app, local, rp, e)
            changedHere = true
        }
        if (changedHere) handler.post { onActiveChanged?.invoke() }
        if (accts == null) return false
        val removedHere = Store.accountTimes(app, Store.ACCT_REMOVED)
        val have = Store.profiles(app).mapTo(HashSet()) { it.key }
        var newOnes = false
        for (i in 0 until accts.length()) {
            val o = accts.optJSONObject(i) ?: continue
            val type = runCatching { ProfileType.valueOf(o.optString("type")) }.getOrNull() ?: continue
            val p = Profile(o.optString("name"), type, o.optString("url"), o.optString("user"), o.optString("pass"))
            if (p.url.isBlank() || p.key in have) continue
            val t = o.optLong("t", 1L)
            // hier gelöscht – nicht wieder einschleppen
            if (removedHere.has(p.hash)) continue
            Store.addSyncedProfile(app, p, t)
            have += p.key
            newOnes = true
        }
        return newOnes
    }

    /** wird aufgerufen, wenn Playlisten von einem anderen Gerät angekommen sind (z. B. Anmeldeseite → weiter) */
    @Volatile var onProfilesAdded: (() -> Unit)? = null

    /** Profile wurden durch den Abgleich bearbeitet/umgezogen (z. B. Startseite: Anzeige unten links auffrischen) */
    @Volatile var onActiveChanged: (() -> Unit)? = null

    /** [de.myiptv.tv.ui.ListShare] hat Änderungen anderer Geräte übernommen */
    fun listsChanged() {
        handler.post { onChanged?.invoke() }
    }

    /** Protokolle eines anderen Geräts übernehmen (nur für Profile, die es hier auch gibt) */
    private fun merge(remote: JSONObject) {
        if (remote.optString("app") != "MyIPTV") return
        // zuerst die Playlisten selbst – danach gibt es ggf. neue Profile, deren Listen gleich mit abgeglichen werden
        if (mergeAccounts(remote)) handler.post { onProfilesAdded?.invoke() }
        remote.optJSONObject("pin")?.let { Store.applyPin(app, it.optString("h").ifEmpty { null }, it.optLong("t")) }
        remote.optJSONObject("share")?.let {
            de.myiptv.tv.ui.RecShare.applySyncedToken(app, it.optString("k").ifEmpty { null }, it.optLong("t"))
        }
        remote.optJSONObject("shareFile")?.let { runCatching { de.myiptv.tv.ui.RecShare.mergeLan(app, it) } }
        val profiles = remote.optJSONObject("profiles") ?: return
        var changed = false
        for (p in Store.profiles(app)) {
            val r = profiles.optJSONObject(p.hash) ?: continue
            for (list in Store.SYNC_LISTS) {
                r.optJSONObject(list)?.let { if (Store.applySync(app, p, list, it)) changed = true }
            }
            r.optJSONObject("hidden")?.let { hidden ->
                for (k in Kind.entries) {
                    val h = hidden.optJSONObject(k.name) ?: continue
                    val arr = h.optJSONArray("ids") ?: continue
                    val ids = (0 until arr.length()).mapTo(HashSet()) { arr.optString(it) }
                    if (Store.applyHidden(app, p, k, ids, h.optLong("t"))) changed = true
                }
            }
        }
        if (changed) handler.post { onChanged?.invoke() }
    }

    /** als Anfragender: eigenen Stand schicken, Stand des anderen empfangen und übernehmen */
    private fun exchange(name: String, addr: InetSocketAddress) {
        try {
            Socket().use { s ->
                s.connect(addr, 3_000)
                s.soTimeout = 8_000
                val out = s.getOutputStream().bufferedWriter(Charsets.UTF_8)
                out.write(localState().toString())
                out.write("\n")
                out.flush()
                val reply = s.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return
                merge(JSONObject(reply))
            }
        } catch (e: Exception) {
            // Gerät aus oder nicht mehr im Netz – wird bei der nächsten Erkennung wieder aufgenommen
            Log.i(TAG, "Abgleich mit $name: ${e.message}")
            peers.remove(name)
        }
    }

    /** als Angefragter: Stand empfangen, mit dem eigenen antworten (nur gemeinsame Profile), dann übernehmen */
    private fun serve(server: ServerSocket) {
        while (true) {
            val s = try {
                server.accept()
            } catch (e: Exception) {
                Log.w(TAG, "accept: ${e.message}")
                return
            }
            io.execute {
                try {
                    s.use {
                        it.soTimeout = 8_000
                        val line = it.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return@use
                        val req = JSONObject(line)
                        val asked = req.optJSONObject("profiles")?.keys()?.asSequence()?.toSet() ?: emptySet()
                        val out = it.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        out.write(localState(only = asked).toString())
                        out.write("\n")
                        out.flush()
                        merge(req)
                    }
                } catch (e: Exception) {
                    Log.i(TAG, "Anfrage: ${e.message}")
                }
            }
        }
    }
}
