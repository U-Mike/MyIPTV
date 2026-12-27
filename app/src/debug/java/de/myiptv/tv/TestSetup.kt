package de.myiptv.tv
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import de.myiptv.tv.data.*
import de.myiptv.tv.ui.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
class TestSetup : Activity() {
    private fun ok(name: String, v: Boolean) { Log.i("PROFILTEST", (if (v) "ok   " else "FEHLER ") + name) }
    private val mike = Profile("Mike", ProfileType.XTREAM, "http://127.0.0.1:1", "mike", "p")
    private val frank = Profile("Frank", ProfileType.XTREAM, "http://127.0.0.1:1", "frank", "p")
    private fun url(p: Profile, id: String) = XtreamSource(p).streamUrl(StreamItem(Kind.LIVE, id, ""))
    private fun call(name: String, o: JSONObject) { Sync::class.java.getDeclaredMethod(name, JSONObject::class.java).apply { isAccessible = true }.invoke(Sync, o) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        getSharedPreferences("idle", 0).edit().putLong("delay", 0).commit()
        if (Store.profiles(this).isEmpty()) try { setup() } catch (e: Throwable) { Log.e("PROFILTEST", "FEHLER Absturz", e) }
        val p = when (intent.getStringExtra("profil")) { "frank" -> frank; "probe" -> Profile("Probe", ProfileType.XTREAM, "http://127.0.0.1:8099", "test", "test").also { Store.saveProfile(this, it) }; else -> mike }
        Store.setActive(this, p); Session.reset()
        if (intent.getBooleanExtra("netflix", false)) Store.setTileShown(this, "netflix", true)
        if (intent.getBooleanExtra("paramount", false)) Store.setTileShown(this, "paramount", true)
        intent.getStringExtra("aus")?.split(",")?.forEach { Store.setTileShown(this, it, false) }
        intent.getStringExtra("an")?.split(",")?.forEach { Store.setTileShown(this, it, true) }
        intent.getStringExtra("sportaus")?.split(",")?.forEach { Store.setSportShown(this, it, false) }
        getSharedPreferences("probe", 0).edit().putFloat("hour", intent.getFloatExtra("hour", -1f)).commit()
        intent.getStringExtra("season")?.let { Store.setSeasonOverride(this, it) }
        if (intent.getBooleanExtra("wehrsdorf", false)) Store.setWeatherPlace(this, WeatherPlace.PICTURED[1].first)
        val c = Class.forName("de.myiptv.tv.ui." + (intent.getStringExtra("page") ?: "HomeActivity"))
        startActivity(Intent(this, c).also { if (intent.hasExtra("menu")) it.putExtra("open_settings", intent.getIntExtra("menu", 0)) }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    // nachgebildetes GitHub: eine Datei je Profil, ETag, sha, einmal Kollision
    private val files = HashMap<String, String>(); private var puts = 0; private var not = 0; private var kollision = true
    private fun sha(s: String) = "s" + s.hashCode()
    private fun serve(s: java.net.Socket) = s.use {
        val r = it.getInputStream().bufferedReader(); val first = r.readLine().split(" "); var len = 0; var tag = ""
        while (true) { val l = r.readLine(); if (l.isNullOrEmpty()) break
            if (l.startsWith("Content-Length:", true)) len = l.substringAfter(":").trim().toInt()
            if (l.startsWith("If-None-Match:", true)) tag = l.substringAfter(":").trim() }
        val path = first[1].substringAfter("/x/"); var code = 404; var out = "{}"; var etag = ""
        synchronized(files) {
            val cur = files[path]
            if (first[0] == "PUT") {
                val b = CharArray(len); var n = 0; while (n < len) { val x = r.read(b, n, len - n); if (x < 0) break; n += x }
                val o = JSONObject(String(b))
                if (path.startsWith("listen/")) {
                    if (cur != null && kollision) { kollision = false; val j = JSONObject(cur); j.getJSONObject("fav").put("LIVE:E:71", fav("71", "Dazwischen", System.currentTimeMillis())); files[path] = j.toString(); code = 409 }
                    else if (cur != null && o.optString("sha") != sha(cur)) code = 409
                    else { files[path] = String(android.util.Base64.decode(o.getString("content"), 0)); puts++; code = 200; out = JSONObject().put("content", JSONObject().put("sha", sha(files[path]!!))).toString() }
                }
            } else if (cur != null) {
                etag = "\"" + sha(cur) + "\""
                if (tag == etag) { code = 304; not++; out = "" }
                else { code = 200; out = JSONObject().put("sha", sha(cur)).put("size", cur.length).put("content", android.util.Base64.encodeToString(cur.toByteArray(), 0)).toString() }
            }
        }
        val b = out.toByteArray()
        it.getOutputStream().apply { write(("HTTP/1.1 $code X\r\n" + (if (etag.isEmpty()) "" else "ETag: $etag\r\n") + "Content-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray()); write(b); flush() }
    }
    private fun fav(id: String, n: String, t: Long, on: Boolean = true) = JSONObject().put("t", t).put("on", on).put("item", StreamItem(Kind.LIVE, id, n).toJson())
    private fun names(p: Profile) = Store.favorites(this, p).map { it.name }.toSet()
    private fun again() { ListShare::class.java.getDeclaredField("last").apply { isAccessible = true }.get(ListShare).let { (it as MutableMap<*, *>).clear() }; ListShare.sync(this); Thread.sleep(4500) }

    private fun github() {
        val c = this
        val srv = java.net.ServerSocket(0); Thread { while (true) { val s = srv.accept(); Thread { runCatching { serve(s) } }.start() } }.start()
        RecShare.API = "http://127.0.0.1:${srv.localPort}/x/"
        Store.setActive(c, mike)
        val f = "listen/" + Owners.of(mike) + ".json"; val ff = "listen/" + Owners.of(frank) + ".json"
        val t = System.currentTimeMillis() + 1000
        files[f] = JSONObject().put("fav", JSONObject().put("LIVE:E:70", fav("70", "Unterwegs", t))).put("hidden", JSONObject().put("MOVIE", JSONObject().put("t", t).put("ids", JSONArray(listOf("99"))))).toString()
        RecShare.setToken(c, "probe"); again()
        ok("GitHub: Favorit geholt " + names(mike), names(mike) == setOf("Mikes Sender", "Unterwegs", "Dazwischen"))
        ok("GitHub: Kategorie geholt", Store.hiddenCategories(c, mike, Kind.MOVIE) == setOf("99") && Store.hiddenCategories(c, mike, Kind.LIVE) == setOf("11", "12"))
        fun there() = JSONObject(files[f]!!)
        ok("GitHub: eigener Favorit und Kategorien hochgeladen, trotz Kollision", !kollision && there().getJSONObject("fav").has("LIVE:E:7") && there().getJSONObject("fav").has("LIVE:E:71") && there().getJSONObject("hidden").getJSONObject("LIVE").getJSONArray("ids").length() == 2)
        ok("GitHub: nur Mikes Favoriten in Mikes Datei", !files[f]!!.contains("Franks Sender"))
        ok("GitHub: keine Zugangsdaten", !files[f]!!.contains("127.0.0.1") && !files[f]!!.contains("mike"))
        val n = puts; again(); again()
        ok("GitHub: ohne Änderung kein Schreiben ($puts), 304 ($not)", puts == n && not > 0)
        Store.toggleFavorite(c, mike, StreamItem(Kind.LIVE, "70", "Unterwegs")); Thread.sleep(6000)
        ok("GitHub: Entfernen kommt an", !there().getJSONObject("fav").getJSONObject("LIVE:E:70").getBoolean("on") || "Unterwegs" in names(mike))
        ok("GitHub: hier entfernt", "Unterwegs" !in names(mike))
        ok("GitHub: Frank unberührt", names(frank) == setOf("Franks Sender"))
        Store.toggleFavorite(c, frank, StreamItem(Kind.LIVE, "8", "Frank zwei")); Thread.sleep(6000)
        ok("GitHub: Änderung bei nicht gewähltem Profil", files[ff]?.contains("Frank zwei") == true && files[ff]?.contains("Mikes") == false)
        RecShare.setToken(c, null)
        Log.i("PROFILTEST", "GitHub fertig")
    }

    private fun setup() {
        val c = this
        val dir = getExternalFilesDir("Movies")!!.also { it.mkdirs() }
        fun file(n: String) = File(dir, n).also { it.writeBytes(ByteArray(300_000)) }
        Store.saveProfile(c, mike); Store.saveProfile(c, frank); Store.setActive(c, mike)
        // Altbestand -> gewähltes Profil
        val alt = file("RTL HD – Alte Sendung (20.12.2026, 20.15).ts")
        Owners.adoptOld(c); Thread.sleep(2500)
        ok("alte Datei gehört Mike", Owners.ofFile(c, alt) == Owners.of(mike))
        val a = file("ZDF HD – Krimi Mike (25.12.2026, 20.15).ts"); Owners.setFile(c, a, Owners.of(mike))
        val f = file("ARD HD – Tatort Frank (25.12.2026, 21.45).ts"); Owners.setFile(c, f, Owners.of(frank))
        file("VOX HD – Ohne Profil (24.12.2026, 18.00).ts")
        val film = file("Film Frank.mp4"); Owners.setFile(c, film, Owners.of(frank)); Store.setDownloadKind(c, "Film Frank", "MOVIE")
        val film2 = file("Film Mike.mp4"); Owners.setFile(c, film2, Owners.of(mike)); Store.setDownloadKind(c, "Film Mike", "MOVIE")
        // Pläne beider Profile
        val t = System.currentTimeMillis() + 86_400_000L
        ok("Plan Mike", RecordingPlans.add(c, "Sender", "Plan Mike (27.12.2026, 20.15)", "", url(mike, "5"), t, t + 3_600_000L) == null)
        ok("Plan Frank", RecordingPlans.add(c, "Sender", "Plan Frank (28.12.2026, 20.15)", "", url(frank, "6"), t + 86_400_000L, t + 90_000_000L) == null)
        // Fehleintrag
        MissedRecordings.add(c, MissedRecordings.Entry("p:x-1", MissedRecordings.MISSED, "Verpasst Frank (25.12.2026, 10.00)", "", t - 2 * 86_400_000L, t - 2 * 86_400_000L + 1000, "Test", owner = Owners.of(frank)))
        Store.setNewRecording(c, a.absolutePath, true); Store.setNewRecording(c, f.absolutePath, true)
        ok("Punkt Mike", RecDots.anyState(c) == RecDots.PLAN)
        // NAS-Zuordnung zwischen Geräten
        val nas = File(Nas.ROOT, "Spiel (21.12.2026, 02.00).ts")
        Owners.setFile(c, nas, Owners.of(mike))
        val sent = Owners.shared(c); ok("nur NAS-Dateien geteilt", sent.length() == 1)
        val k = sent.keys().next()
        ok("älterer Eintrag zählt nicht", !Owners.merge(c, listOf(JSONObject().put(k, JSONObject().put("a", Owners.of(frank)).put("t", 5)))))
        ok("jüngerer Eintrag gilt", Owners.merge(c, listOf(JSONObject().put(k, JSONObject().put("a", Owners.of(frank)).put("t", System.currentTimeMillis() + 9)))) && Owners.ofFile(c, nas) == Owners.of(frank))
        ok("Echo ändert nichts", !Owners.merge(c, listOf(JSONObject().put(k, JSONObject().put("a", Owners.of(frank)).put("t", 7)))))
        ok("gleiche Kennung wie geteilte Liste", RecShare.acctOf(url(mike, "5")) == Owners.of(mike))
        // Heimnetz-Abgleich: Favorit und Kategorien von einem anderen Gerät mit Profil Mike
        Sync.start(c)
        fun item(id: String, n: String) = StreamItem(Kind.LIVE, id, n)
        Store.toggleFavorite(c, frank, item("9", "Franks Sender"))
        val now = System.currentTimeMillis()
        val lists = JSONObject().put("fav", JSONObject().put(item("7", "x").favKey, JSONObject().put("t", now).put("on", true).put("item", item("7", "Mikes Sender").toJson())))
            .put("hidden", JSONObject().put("LIVE", JSONObject().put("t", now).put("ids", JSONArray(listOf("11", "12")))).put("MOVIE", JSONObject().put("t", now).put("ids", JSONArray(listOf("21"))))
                .put("SERIES", JSONObject().put("t", now).put("ids", JSONArray(listOf("31")))))
        call("merge", JSONObject().put("app", "MyIPTV").put("profiles", JSONObject().put(mike.hash, lists)))
        ok("Favorit bei Mike", Store.favorites(c, mike).map { it.id } == listOf("7"))
        ok("Favorit nicht bei Frank", Store.favorites(c, frank).map { it.id } == listOf("9"))
        ok("Kategorien bei Mike", Store.hiddenCategories(c, mike, Kind.LIVE) == setOf("11", "12") && Store.hiddenCategories(c, mike, Kind.MOVIE) == setOf("21") && Store.hiddenCategories(c, mike, Kind.SERIES) == setOf("31"))
        ok("Kategorien nicht bei Frank", Kind.entries.all { Store.hiddenCategories(c, frank, it).isEmpty() })
        // Server geändert: alles bleibt beim Profil; zurück geht auch
        val neu = mike.copy(url = "http://127.0.0.1:2")
        Store.updateProfile(c, mike, neu)
        ok("nach Serverwechsel sichtbar", Store.activeProfile(c) == neu && Owners.visible(c, Owners.ofFile(c, a)) && Owners.visible(c, Owners.ofUrl(c, url(mike, "5"))) && !Owners.visible(c, Owners.ofFile(c, f)))
        ok("Favorit nach Serverwechsel", Store.favorites(c, neu).size == 1)
        Store.updateProfile(c, neu, mike)
        ok("zurück gewechselt", Owners.visible(c, Owners.ofFile(c, a)) && !Owners.visible(c, Owners.ofFile(c, f)))
        Thread { try { github() } catch (e: Throwable) { Log.e("PROFILTEST", "FEHLER Absturz GitHub", e) } }.start()
        ok("umbenannt", mike.copy(name = "Michael").let { Owners.of(it) == Owners.of(mike) })
    }
}
