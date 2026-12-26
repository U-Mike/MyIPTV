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
        val p = if (intent.getStringExtra("profil") == "frank") frank else mike
        Store.setActive(this, p); Session.reset()
        val c = Class.forName("de.myiptv.tv.ui." + (intent.getStringExtra("page") ?: "HomeActivity"))
        startActivity(Intent(this, c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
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
        ok("umbenannt", mike.copy(name = "Michael").let { Owners.of(it) == Owners.of(mike) })
    }
}
