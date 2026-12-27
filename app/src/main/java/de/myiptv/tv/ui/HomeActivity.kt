package de.myiptv.tv.ui

import android.content.Intent
import android.graphics.LinearGradient
import android.graphics.Shader
import android.annotation.SuppressLint
import android.os.Bundle
import android.text.format.Formatter
import java.io.File
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.myiptv.tv.ui.GlassToast as Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import de.myiptv.tv.R
import de.myiptv.tv.data.Downloads
import de.myiptv.tv.data.Kind
import de.myiptv.tv.data.Nas
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import de.myiptv.tv.data.Profile
import de.myiptv.tv.data.Session
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.WeatherPlace
import de.myiptv.tv.data.WeatherService

class HomeActivity : AppActivity() {
    /** Musikdienst: [label] steht auf der Kachel (schmal); Pakete: TV-Fassungen zuerst, dann die Handy-Fassung */
    private class Music(val id: String, val name: String, val label: String, val pkgs: List<String>)

    companion object {
        private const val BACKUP_NAME = "MyIPTV-Sicherung.json"
        private const val EXTRA_RELOAD = "reload_library"
        /** Playliste automatisch aktualisieren, wenn sie beim Öffnen älter ist als das */
        private const val AUTO_SYNC_MS = 6L * 60 * 60 * 1000

        /** Ruheansicht nach so langer Untätigkeit: Vorgabe und Auswahl in den Einstellungen (0 = nie), je Gerät */
        private const val IDLE_MS = 30_000L
        private val IDLE_CHOICES = longArrayOf(
            30_000L, 60_000L, 2 * 60_000L, 5 * 60_000L, 10 * 60_000L, 15 * 60_000L, 30 * 60_000L, 0L,
        )
        /** Dauer: Ausblenden/Uhr in die Mitte gleiten bzw. langsames Wiederherstellen */
        private const val IDLE_IN_MS = 1800L
        private const val IDLE_OUT_MS = 1200L
        /** Unterkante der Ruhe-Uhr als Anteil der Bildhöhe (knapp über dem Horizont) */
        private const val IDLE_HORIZON = 0.47f
        private const val IDLE_CLOCK_ALPHA = 0.9f
        /** Helligkeitsstufen der Ruhe-Uhr über ▲/▼ (0 = unsichtbar) */
        private const val IDLE_LEVELS = 10
        /** nach dem Neuaufbau gleich das Einstellungsmenü mit diesem Eintrag im Fokus öffnen */
        private const val EXTRA_SETTINGS = "open_settings"

        // Einträge des Einstellungsmenüs
        private const val MENU_CODE = 0
        private const val MENU_BACKUP = 1
        private const val MENU_STORAGE = 2
        private const val MENU_PROFILE = 3
        private const val MENU_SEASON = 4
        private const val MENU_ANDROID = 5
        private const val MENU_3D = 6
        private const val MENU_LOUDNESS = 7
        private const val MENU_PLAYER_CLOCK = 8
        private const val MENU_IDLE = 9
        private const val MENU_UPDATE = 10
        private const val MENU_SHARE = 11
        private const val MENU_LIVE_RESERVE = 12
        private const val MENU_HELP = 13
        private const val MENU_SELECTION = 14
        private const val MENU_BACKGROUND = 15
        private const val MENU_TILES = 16
        private const val MENU_FRAME = 17
        private const val MENU_PLACE = 18
        private const val MENU_GUIDE = 19

        // Ortsmenü: hinter den Orten mit eigenem Bild (0, 1 …)
        private const val PLACE_FOUND = 100
        private const val PLACE_SEARCH = 101

        // Bereiche des Einstellungsmenüs (erste Ebene)
        private const val GROUP_PROFILE = 100
        private const val GROUP_PLAY = 101
        private const val GROUP_RECORD = 102
        private const val GROUP_LOOK = 103
        private const val GROUP_SYSTEM = 104

        /** in welchem Bereich ein Eintrag steht – Zurück aus seinem Untermenü führt dorthin */
        private val GROUP_OF = mapOf(
            MENU_PROFILE to GROUP_PROFILE, MENU_CODE to GROUP_PROFILE, MENU_BACKUP to GROUP_PROFILE,
            MENU_LOUDNESS to GROUP_PLAY, MENU_PLAYER_CLOCK to GROUP_PLAY, MENU_LIVE_RESERVE to GROUP_PLAY,
            MENU_SHARE to GROUP_RECORD, MENU_STORAGE to GROUP_RECORD,
            MENU_SEASON to GROUP_LOOK, MENU_IDLE to GROUP_LOOK, MENU_3D to GROUP_LOOK,
            MENU_SELECTION to GROUP_LOOK, MENU_BACKGROUND to GROUP_LOOK, MENU_TILES to GROUP_LOOK, MENU_FRAME to GROUP_LOOK,
            MENU_PLACE to GROUP_LOOK, MENU_GUIDE to GROUP_LOOK,
            MENU_UPDATE to GROUP_SYSTEM, MENU_ANDROID to GROUP_SYSTEM,
        )

        /** Pakete der beiden App-Kacheln: TV-Fassung für Google TV zuerst, dann die Fire-TV-Fassung */
        private val PKG_YOUTUBE = listOf("com.google.android.youtube.tv", "com.amazon.firetv.youtube")
        // Fire TV: die neue Prime-App („firebat“) hat keinen normalen Starteintrag – direkt ihre Start-Activity
        // aufrufen wie der Amazon-Startbildschirm; die alte App (avod) nur noch als Notlösung
        private val PKG_PRIME = listOf(
            "com.amazon.amazonvideo.livingroom",
            "com.amazon.firebat/com.amazon.pyrocore.IgnitionActivity",
            // Fire TV Stick 4K (Fire OS 6): dieselbe App, dort mit normalem Starteintrag
            "com.amazon.firebat",
            "com.amazon.avod/com.amazon.avod.client.activity.FireTvHomeScreenActivity",
        )

        /** Fernseher (Google TV und Fire TV) zuerst, dann die Handy-Fassung */
        private val PKG_NETFLIX = listOf("com.netflix.ninja", "com.netflix.mediaclient")

        /** US-Fassung (Google TV und Fire TV), internationale Fassung, Handy; andere findet [paramountPkgs] am Namen */
        private val PKG_PARAMOUNT = listOf("com.cbs.ott", "com.cbs.ca", "com.cbs.app")

        // kleine Kacheln, Kennung in Store.tileShown
        private const val TILE_YOUTUBE = "youtube"
        private const val TILE_PRIME = "prime"
        private const val TILE_NETFLIX = Store.TILE_NETFLIX
        private const val TILE_PARAMOUNT = Store.TILE_PARAMOUNT
        private const val TILE_WEATHER = "weather"
        private const val TILE_MUSIC = "music"

        private val MUSIC = listOf(
            Music("amazon", "Amazon Music", "Music", listOf("com.amazon.music.tv", "com.amazon.bueller.music", "com.amazon.mp3")),
            Music("spotify", "Spotify", "Spotify", listOf("com.spotify.tv.android", "com.spotify.music")),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 3D-Modus: Menüs mit verzögertem Einblenden (kein flaches Aufblitzen) – VOR dem Aufbau setzen, sonst
        // greift es bei den Einstellungen nicht sicher
        if (Stereo.enabled(this)) setTheme(R.style.AppTheme_Stereo)
        super.onCreate(savedInstanceState)
        val profile = Store.activeProfile(this)
        if (profile == null) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_home)
        findViewById<SkyView>(R.id.sky).showLines = idlePrefs.getBoolean("lines", true)
        showProfileLabel(profile)
        // Ruhe-Uhr/Temperatur gleich fertig gestalten: erst beim Einblenden gesetzte Polster änderten die Höhe
        // NACH dem Messen – die Uhr stand dann beim ersten Mal tiefer bzw. die Temperatur sprang
        styleIdleClock()
        findViewById<View>(R.id.idleClockBox).addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) placeIdleClock(v)
        }
        findViewById<View>(R.id.root).addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) placeIdleClock(findViewById(R.id.idleClockBox))
        }

        findViewById<View>(R.id.btnLive).setOnClickListener { open(Kind.LIVE.name) }
        findViewById<View>(R.id.btnMovies).setOnClickListener { open(Kind.MOVIE.name) }
        findViewById<View>(R.id.btnSeries).setOnClickListener { open(Kind.SERIES.name) }
        findViewById<View>(R.id.btnFav).setOnClickListener { open(BrowseActivity.MODE_FAV) }
        findViewById<View>(R.id.btnDownloads).setOnClickListener {
            startActivity(Intent(this, DownloadsActivity::class.java))
        }
        // Temperatur oben rechts (► von „Downloads“): OK öffnet die Wetterseite
        findViewById<View>(R.id.weather).setOnClickListener {
            startActivity(Intent(this, WeatherActivity::class.java))
        }
        findViewById<View>(R.id.btnYoutube).setOnClickListener { openApp(PKG_YOUTUBE, "YouTube") }
        findViewById<View>(R.id.btnPrime).setOnClickListener { openApp(PKG_PRIME, "Prime Video") }
        findViewById<View>(R.id.btnNetflix).setOnClickListener { openApp(PKG_NETFLIX, "Netflix") }
        findViewById<View>(R.id.btnParamount).setOnClickListener { openApp(paramountPkgs(), "Paramount+") }
        findViewById<View>(R.id.btnMusic).setOnClickListener { musicService().let { openApp(it.pkgs, it.name) } }
        applyTiles()
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        syncLabel = findViewById(R.id.syncLabel)
        styleFooter()
        btnSync = findViewById(R.id.btnSync)
        syncIcon = findViewById(R.id.syncIcon)
        btnSync.setOnClickListener { syncLibrary() }
        // Stand der Bibliothek anzeigen und jede halbe Minute auffrischen („vor 5 Min.“)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                // zurück auf der Startseite: Favoriten/„Zuletzt“ mit den anderen Geräten abgleichen
                de.myiptv.tv.data.Sync.syncNow()
                while (true) {
                    if (syncJob?.isActive != true) updateSyncLabel()
                    updateWeather()
                    delay(30.seconds)
                }
            }
        }
        // Statuszeile oben rechts (Akku, WLAN) alle 5 s auffrischen, solange die Startseite vorn ist
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    updateStatusBar()
                    delay(5.seconds)
                }
            }
        }
        setupSky()
        applyStereo()
        // 3D-Modus für alle danach geöffneten Seiten (Listen, Infoseiten, Player …)
        Stereo.register(application)        // Fire TV ohne Bedienungshilfe (Fire OS 6): Startbildschirm-Ersatz über Nutzungsdaten
        HomeWatchService.startIfNeeded(this)
        // geplante/laufende Aufnahmen mit den anderen Geräten teilen (GitHub, auch unterwegs) – vor dem Heimnetz-
        // Abgleich, der den Schlüssel mitbringen kann
        RecShare.start(this)
        Owners.adoptOld(this)
        // Favoriten und „Zuletzt“ mit den anderen MyIPTV-Geräten im Heimnetz abgleichen
        de.myiptv.tv.data.Sync.start(this)
        // geplante Aufnahmen: Wecker sicherheitshalber neu stellen
        RecordingPlans.rearmAll(this)
        // Uhr und Temperatur als „Glas“; vor hellem Himmel dunkel, vor dunklem hell
        styleClock(lightSky = false)
        findViewById<SkyView>(R.id.sky).onBrightness = { light -> styleClock(lightSky = light) }
        findViewById<View>(R.id.btnLive).requestFocus()
        // nach einem Profilwechsel: das Neuladen hat schon die Profil-Ansicht gestartet – läuft es noch,
        // hier mit drehenden Pfeilen darauf warten (nicht ein zweites Mal laden)
        intent.removeExtra(EXTRA_RELOAD)
        if (intent.hasExtra(EXTRA_SETTINGS)) {
            val entry = intent.getIntExtra(EXTRA_SETTINGS, MENU_PROFILE)
            intent.removeExtra(EXTRA_SETTINGS)
            showSettings(entry)
        }

        // Zurück auf dem Startbildschirm: keine Beenden-Frage mehr, der Fokus springt nur auf Live-TV
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // MyIPTV ist der Startbildschirm des Pocket TV – es gibt nichts zu beenden, Zurück bleibt hier
                findViewById<View>(R.id.btnLive).requestFocus()
            }
        })
    }

    /** Text unten links: vor den helleren Bildern anderer Orte (Wiese) weiß mit Schatten, sonst wie bei Dresden */
    private fun styleFooter() {
        val own = Store.weatherPlace(this).scene != null
        for (id in intArrayOf(R.id.syncLabel, R.id.profileName)) findViewById<TextView>(id).apply {
            setTextColor(if (own) 0xFFFFFFFF.toInt() else androidx.core.content.ContextCompat.getColor(context, R.color.dim))
            if (own) setShadowLayer(4f, 0f, 1f, 0xE6000000.toInt()) else setShadowLayer(0f, 0f, 0f, 0)
        }
    }

    /** zuletzt unten links angezeigtes Profil – weicht das aktive davon ab, wird die Anzeige erneuert */
    private var shownProfile: Profile? = null
    private var labelJob: Job? = null

    /** Unten links: „Playliste: Name · gültig bis …“ (Gültigkeit nur bei Xtream, wird nachgeladen) */
    private fun showProfileLabel(profile: Profile) {
        shownProfile = profile
        val label = findViewById<TextView>(R.id.profileName)
        label.text = getString(R.string.profile_label, profile.name)
        labelJob?.cancel()
        labelJob = lifecycleScope.launch {
            val exp = try {
                Session.source(this@HomeActivity)?.expiry()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch
            val date = DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.GERMANY).format(Date(exp))
            label.text = when {
                exp == 0L -> getString(R.string.profile_unlimited, profile.name)
                exp < System.currentTimeMillis() -> getString(R.string.profile_expired, profile.name, date)
                else -> getString(R.string.profile_valid, profile.name, date)
            }
        }
    }

    /** Anzeige unten links an das aktive Profil angleichen (nach Wechsel, Bearbeiten oder Abgleich) */
    private fun refreshProfileLabel() {
        val p = Store.activeProfile(this) ?: return
        if (p != shownProfile) {
            showProfileLabel(p)
            if (syncJob?.isActive != true) updateSyncLabel()
        }
    }

    /**
     * unten rechts auf der Live-TV-Kachel: roter Punkt = Aufnahme läuft, gelber = Aufnahme geplant – hier oder
     * auf einem anderen Gerät (geteilte Liste)
     */
    private val recChanged = Runnable {
        val state = RecDots.anyState(this)
        findViewById<View>(R.id.btnLive)?.foreground = if (state != 0) RecCornerMarks(this, state) else null
        updateDownloadsBadge()
    }

    /** unten rechts auf der Downloads-Kachel: Anzahl neuer, noch nicht angeklickter Aufnahmen */
    private fun updateDownloadsBadge() {
        val n = Store.newRecordings(this).count { Owners.visible(this, Owners.ofFile(this, java.io.File(it))) }
        findViewById<View>(R.id.btnDownloads)?.foreground = if (n > 0) CountBadge(this, n) else null
    }

    override fun onStart() {
        super.onStart()
        LiveRecorder.addListener(recChanged)
        recChanged.run()
    }

    override fun onStop() {
        LiveRecorder.removeListener(recChanged)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (shownProfile != null) {
            refreshProfileLabel()
            applyTiles() // Musikdienst inzwischen installiert oder entfernt
        }
        de.myiptv.tv.data.Sync.onActiveChanged = { refreshProfileLabel() }
        // lädt die Playlist noch (Profil-Seite vorzeitig verlassen): Pfeile drehen, bis sie wirklich fertig ist
        if (PlaylistReload.running && syncJob?.isActive != true) syncLibrary()
        // Playliste älter als 6 Stunden: beim Öffnen von MyIPTV automatisch aktualisieren
        else if (syncJob?.isActive != true) {
            val t = Session.source(this)?.libraryTime()
            if (t != null && System.currentTimeMillis() - t > AUTO_SYNC_MS) syncLibrary()
        }
        armIdle()
        // Aufnahmen der anderen Geräte im Hintergrund nachladen; Schlüssel ungültig/abgelaufen: einmal je Start melden
        RecShare.refreshAsync(this, 2 * 60_000L)
        RecShare.tokenProblem?.let { problem ->
            if (!shareProblemShown) {
                shareProblemShown = true
                Toast.makeText(this, "☁ Aufnahmen teilen: $problem – Einstellungen → Aufnahmen teilen", Toast.LENGTH_LONG).show()
            }
        }
        // zurück aus „Unbekannte Apps installieren“: das angefangene Update fortsetzen, sonst nach Updates fragen
        val pending = pendingUpdate
        if (pending != null) {
            pendingUpdate = null
            if (AppUpdate.canInstall(this)) startUpdate(pending)
            else Toast.makeText(this, "MyIPTV darf keine Apps installieren – Update abgebrochen", Toast.LENGTH_LONG).show()
        } else {
            autoCheckUpdate()
        }
    }

    /** Problem mit dem GitHub-Schlüssel schon gemeldet (je App-Start einmal) */
    private var shareProblemShown = false

    override fun onPause() {
        de.myiptv.tv.data.Sync.onActiveChanged = null
        idleHandler.removeCallbacks(idleRunnable)
        if (idle) leaveIdle(animate = false)
        super.onPause()
    }

    // ---- Ruheansicht: länger keine Taste → Kacheln ausblenden, Uhr groß in die Mitte ----

    private val idleHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val idleRunnable = Runnable { enterIdle() }
    private var idle = false
    /** die Taste, die die Ruheansicht beendet hat – auch ihr Loslassen wird verschluckt */
    private var wakeKey = -1

    /** Ruhe-Timer neu starten (nach jeder Taste) */
    private fun armIdle() {
        idleHandler.removeCallbacks(idleRunnable)
        val ms = idleDelay
        if (ms > 0) idleHandler.postDelayed(idleRunnable, ms)
    }

    /** Wartezeit bis zur Ruheansicht (Einstellungen, je Gerät; 0 = nie) */
    private var idleDelay: Long
        get() = idlePrefs.getLong("delay", IDLE_MS)
        set(v) = idlePrefs.edit().putLong("delay", v).apply()

    private fun idleDelayLabel(ms: Long) = when {
        ms <= 0 -> "nie"
        ms < 60_000L -> "${ms / 1000} Sekunden"
        ms == 60_000L -> "1 Minute"
        else -> "${ms / 60_000L} Minuten"
    }

    /** Auswahl der Wartezeit bis zur Ruheansicht; Wahl gilt sofort, zurück ins Einstellungsmenü */
    private fun idleMenu() {
        val current = IDLE_CHOICES.indexOf(idleDelay).coerceAtLeast(0)
        val rows = IDLE_CHOICES.mapIndexed { i, ms ->
            MenuRow(i, 0, if (ms <= 0) "Nie" else "Nach " + idleDelayLabel(ms)) {
                idleDelay = ms
                showSettings(MENU_IDLE)
            }
        }
        openDialog = glassMenu(
            "Ruheansicht", "Ohne Tastendruck bleiben nur Himmel, Uhr und Temperatur", rows, current, current,
        ) { showSettings(MENU_IDLE) }
    }

    private fun liveReserveLabel(seconds: Int) = if (seconds <= 0) "aus" else "$seconds Sekunden"

    /** Vorrat bei Live-TV gegen Abrisse der Verbindung (je Gerät); gilt ab dem nächsten Einschalten eines Senders */
    private fun liveReserveMenu() {
        val choices = listOf(0, 5, 8, 15)
        val current = choices.indexOf(Store.liveReserve(this)).coerceAtLeast(0)
        val rows = choices.mapIndexed { i, sec ->
            MenuRow(i, 0, liveReserveLabel(sec).replaceFirstChar(Char::uppercase)) {
                Store.setLiveReserve(this, sec)
                showSettings(MENU_LIVE_RESERVE)
            }
        }
        openDialog = glassMenu(
            "Vorrat bei Live-TV", "Überbrückt kurze Aussetzer; das Bild liegt entsprechend hinter live", rows, current, current,
        ) { showSettings(MENU_LIVE_RESERVE) }
    }

    /** alles außer Himmel und Ruhe-Uhr (wird ausgeblendet, auch die kleine Uhr) sowie die Ruhe-Uhr */
    private fun idleParts(): Pair<List<View>, View>? {
        val root = findViewById<android.view.ViewGroup>(R.id.root) ?: return null
        val box = findViewById<View>(R.id.idleClockBox) ?: return null
        val hide = (0 until root.childCount).map { root.getChildAt(it) }
            .filter { it.id != R.id.sky && it !== box && it.id != R.id.idleWeatherBox }
        return hide to box
    }

    private var idleStyled = false

    /**
     * Umriss-Schrift: nur der äußere Rand der Ziffern, innen durchsichtig (Himmel scheint durch) – über
     * [OutlineTextClock]/[OutlineTextView], damit überlappende Teile (4, 6, 9) keine inneren Linien zeigen.
     */
    private fun styleIdleClock() {
        if (idleStyled) return
        idleStyled = true
        val dp = resources.displayMetrics.density
        fun outline(tv: TextView, width: Float) {
            when (tv) {
                is OutlineTextClock -> tv.outlineWidth = width * dp
                is OutlineTextView -> tv.outlineWidth = width * dp
            }
            // Platz für den Rand außen und den Schein, sonst würde er abgeschnitten
            val pad = ((width + 4f) * dp).toInt()
            tv.setPadding(pad, pad, pad, pad)
            // zarter dunkler Schein, damit der Rand auch vor hellen Wolken erkennbar bleibt
            tv.setShadowLayer(4f * dp, 0f, 0f, 0x55000000)
        }
        // Temperatur oben rechts im selben Umriss-Stil (ohne Zentrier-Ausgleich)
        outline(findViewById(R.id.idleTemp), 1.3f)
        for ((id, stroke) in listOf(R.id.idleClock to 1.6f, R.id.idleDate to 1.0f)) {
            val tv = findViewById<TextView>(id)
            outline(tv, stroke)
            // nach der sichtbaren Schrift zentrieren: Ziffern sind gleich breit, eine „1“ hat viel Leerraum –
            // sonst steht „13:17“ scheinbar schief über dem Datum. Bei jedem Minutenwechsel neu.
            centerInk(tv)
            tv.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) = centerInk(tv)
            })
        }
    }

    private val inkBounds = android.graphics.Rect()

    /** verschiebt [tv] so, dass die Mitte der sichtbaren Zeichen (nicht der Zeichenbreiten) in der Mitte liegt */
    private fun centerInk(tv: TextView) {
        val s = tv.text?.toString().orEmpty()
        if (s.isEmpty()) return
        tv.paint.getTextBounds(s, 0, s.length, inkBounds)
        val advance = tv.paint.measureText(s)
        tv.translationX = advance / 2f - (inkBounds.left + inkBounds.right) / 2f
    }

    /**
     * Mittig, Unterkante (Datum) immer genau bei [IDLE_HORIZON] – zwischen Wolken und Horizont. Wird auch bei
     * jeder Größenänderung der Box neu gesetzt, damit die Uhr nie nach unten rutscht.
     */
    private fun placeIdleClock(box: View) {
        val h = findViewById<View>(R.id.root)?.height ?: 0
        if (h <= 0 || box.height <= 0) return
        box.translationY = h * IDLE_HORIZON - box.height
        if (idle) keepLabelsClear()
    }

    /** Sternbild-Namen weichen der großen Uhr und der Temperatur aus – außer die sind ganz weggeblendet */
    private fun keepLabelsClear() {
        val sky = findViewById<SkyView>(R.id.sky) ?: return
        sky.post {
            sky.labelAvoid = if (idleLevel == 0) emptyList() else listOf(R.id.idleClockBox, R.id.idleWeatherBox)
                .mapNotNull { findViewById<View>(it) }
                .filter { it.width > 0 && (it.id == R.id.idleClockBox || idleWeatherShown) }
                .map { android.graphics.RectF(it.x, it.y, it.x + it.width, it.y + it.height) }
        }
    }

    private fun enterIdle() {
        if (idle) return
        // ein Menü ist offen oder die Seite ist nicht vorn: später noch einmal prüfen
        if (!hasWindowFocus() || openDialog?.isShowing == true) { armIdle(); return }
        val (hide, box) = idleParts() ?: return
        idle = true
        styleIdleClock()
        placeIdleClock(box)
        val interp = android.view.animation.AccelerateDecelerateInterpolator()
        // alte Startseite (samt kleiner Uhr) ausblenden, die große Uhr erscheint langsam in der Mitte
        for (v in hide) v.animate().alpha(0f).setDuration(IDLE_IN_MS).setInterpolator(interp).start()
        box.animate().alpha(idleAlpha()).setStartDelay(IDLE_IN_MS / 2).setDuration(IDLE_IN_MS * 2)
            .setInterpolator(interp).start()
        // oben rechts: Temperatur und Wettersymbol (nur wenn Wetter bekannt)
        idleWeatherShown = showIdleWeather()
        if (idleWeatherShown) {
            findViewById<View>(R.id.idleWeatherBox).animate().alpha(idleAlpha()).setStartDelay(IDLE_IN_MS / 2)
                .setDuration(IDLE_IN_MS * 2).setInterpolator(interp).start()
        }
        keepLabelsClear()
    }

    private var idleWeatherShown = false

    /** Helligkeitsstufe der Ruhe-Uhr/-Temperatur (0 = unsichtbar … [IDLE_LEVELS] = volle Helligkeit), gemerkt */
    private val idlePrefs by lazy { getSharedPreferences("idle", MODE_PRIVATE) }
    private var idleLevel: Int
        get() = idlePrefs.getInt("level", IDLE_LEVELS).coerceIn(0, IDLE_LEVELS)
        set(v) = idlePrefs.edit().putInt("level", v).apply()

    private fun idleAlpha() = IDLE_CLOCK_ALPHA * idleLevel / IDLE_LEVELS

    /** ▲/▼ in der Ruheansicht: Uhr und Temperatur gleichmäßig heller/dunkler (bis unsichtbar), ohne aufzuwecken */
    private fun stepIdleBrightness(delta: Int) {
        val level = (idleLevel + delta).coerceIn(0, IDLE_LEVELS)
        if (level == idleLevel) return
        idleLevel = level
        keepLabelsClear()
        val a = idleAlpha()
        findViewById<View>(R.id.idleClockBox).animate().alpha(a).setStartDelay(0).setDuration(150).start()
        if (idleWeatherShown) {
            findViewById<View>(R.id.idleWeatherBox).animate().alpha(a).setStartDelay(0).setDuration(150).start()
        }
    }

    /** Temperatur und Wettersymbol der Ruheansicht füllen; false = noch kein Wetter bekannt */
    private fun showIdleWeather(): Boolean {
        val wx = WeatherService.cached ?: return false
        findViewById<TextView>(R.id.idleTemp).text = "${wx.temperature.roundToInt()}°"
        return true
    }

    /** Startseite wieder herstellen: Ruhe-Uhr ausblenden, alles andere langsam wieder einblenden */
    private fun leaveIdle(animate: Boolean = true) {
        idle = false
        findViewById<SkyView>(R.id.sky)?.showLabels = false
        val (hide, box) = idleParts() ?: return
        val d = if (animate) IDLE_OUT_MS else 0L
        val interp = android.view.animation.AccelerateDecelerateInterpolator()
        box.animate().alpha(0f).setStartDelay(0).setDuration(d / 2).setInterpolator(interp).start()
        findViewById<View>(R.id.idleWeatherBox).animate().alpha(0f).setStartDelay(0).setDuration(d / 2)
            .setInterpolator(interp).start()
        // Grund-Deckkraft aus dem Layout: „Playliste: …“ ist dort etwas blasser
        for (v in hide) v.animate().alpha(if (v.id == R.id.profileName) 0.7f else 1f).setDuration(d).setInterpolator(interp).start()
    }

    /**
     * Jede Taste setzt den Ruhe-Timer zurück. In der Ruheansicht weckt die erste Taste nur auf (wird verschluckt,
     * damit nichts Unsichtbares ausgelöst wird).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // ▲/▼ in der Ruheansicht regeln nur die Helligkeit von Uhr und Temperatur (gedrückt halten = weiter)
        if (idle && (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                stepIdleBrightness(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) 1 else -1)
            }
            return true
        }
        // ◄ schaltet die Namen der Sternbilder und Planeten ein/aus, ► die Linien der Sternbilder (gemerkt) –
        // ohne aufzuwecken (Nutzerwunsch 16.12.2026)
        if (idle && (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val sky = findViewById<SkyView>(R.id.sky)
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    sky.showLabels = !sky.showLabels
                } else {
                    sky.showLines = !sky.showLines
                    idlePrefs.edit().putBoolean("lines", sky.showLines).apply()
                }
            }
            return true
        }
        if (idle && event.action == KeyEvent.ACTION_DOWN) {
            wakeKey = event.keyCode
            leaveIdle()
            armIdle()
            return true
        }
        if (wakeKey == event.keyCode) {
            if (event.action == KeyEvent.ACTION_UP) wakeKey = -1
            return true
        }
        // ▲ ohne Ziel darüber (Kachelreihe) → sofort Ruheansicht (Nutzerwunsch 16.12.2026); Prime → YouTube
        // und ⚙/Sync → Kacheln bleiben normale Fokuswechsel
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 && currentFocus?.focusSearch(View.FOCUS_UP) == null &&
            hasWindowFocus() && openDialog?.isShowing != true
        ) {
            idleHandler.removeCallbacks(idleRunnable)
            enterIdle()   // Loslassen von ▲ fängt dann der Ruhe-Zweig oben ab
            return true
        }
        armIdle()
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (idle) {
            if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) { leaveIdle(); armIdle() }
            return true
        }
        armIdle()
        return super.dispatchTouchEvent(ev)
    }

    /** Startaufruf der ersten vorhandenen App aus [pkgs], null = keine installiert */
    private fun appIntent(pkgs: List<String>): Intent? {
        val pm = packageManager
        // Eintrag „Paket“ → Launcher-Intent der App; „Paket/Activity“ → genau diese Activity, falls vorhanden
        return pkgs.firstNotNullOfOrNull { entry ->
            val component = android.content.ComponentName.unflattenFromString(entry)
            if (component != null) {
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER).setComponent(component)
                    .takeIf { runCatching { pm.getActivityInfo(component, 0) }.isSuccess }
            } else {
                pm.getLeanbackLaunchIntentForPackage(entry) ?: pm.getLaunchIntentForPackage(entry)
            }
        }
    }

    /** andere App starten; erst beim Drücken nachsehen, damit eine gerade installierte gleich gefunden wird */
    private fun openApp(pkgs: List<String>, name: String) {
        val intent = appIntent(pkgs)
        if (intent == null) {
            Toast.makeText(this, "$name ist nicht installiert", Toast.LENGTH_SHORT).show()
        } else {
            runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { Toast.makeText(this, "$name lässt sich nicht öffnen", Toast.LENGTH_SHORT).show() }
        }
    }

    // ---- kleine Kacheln: ein-/ausblenden, Musikdienst (Einstellungen → Darstellung → Kacheln) ----

    /** gewählter Musikdienst; noch keiner gewählt: der installierte, sonst Amazon Music */
    private fun musicService(): Music {
        val id = Store.musicService(this)
        return MUSIC.firstOrNull { it.id == id } ?: MUSIC.firstOrNull { appIntent(it.pkgs) != null } ?: MUSIC[0]
    }

    /** Paramount+: bekannte Paketnamen, sonst eine installierte TV-App dieses Namens (der Paketname ist je Land verschieden) */
    private fun paramountPkgs(): List<String> {
        if (appIntent(PKG_PARAMOUNT) != null) return PKG_PARAMOUNT
        val tv = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        return runCatching {
            packageManager.queryIntentActivities(tv, 0)
                // erst am Paketnamen aussortieren: die Namen aller Apps zu laden dauert auf den Sticks
                .filter { r -> listOf("cbs", "paramount", "viacom").any { it in r.activityInfo.packageName } }
                .filter { it.loadLabel(packageManager).startsWith("Paramount", ignoreCase = true) }
                .map { it.activityInfo.packageName }
        }.getOrDefault(emptyList())
    }

    /**
     * Gewählte Kacheln zeigen. YouTube und Prime stehen links, alle anderen rechts – höchstens zwei übereinander, damit
     * keine tiefer reicht als die großen. Sind es rechts mehr, kommt innen eine zweite Spalte dazu, und die großen
     * Kacheln werden schmaler. Das Wetter ist immer die Kachel oben rechts.
     */
    private fun applyTiles() {
        fun shown(vararg tiles: Pair<Int, String>): List<Int> = tiles.mapNotNull { (id, key) ->
            val on = Store.tileShown(this, key)
            findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE
            id.takeIf { on }
        }
        fun show(box: Int, space: Int, on: Boolean) {
            for (id in listOf(box, space)) findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE
        }
        val left = shown(R.id.btnYoutube to TILE_YOUTUBE, R.id.btnPrime to TILE_PRIME)
        val right = shown(
            R.id.weather to TILE_WEATHER, R.id.btnNetflix to TILE_NETFLIX, R.id.btnParamount to TILE_PARAMOUNT, R.id.btnMusic to TILE_MUSIC,
        )
        // Netflix und Paramount+ beide an: zusammen in der inneren Spalte, Wetter und Musik außen (Nutzerwunsch)
        val pair = listOf(R.id.btnNetflix, R.id.btnParamount)
        val rest = right - pair.toSet()
        val together = right.containsAll(pair) && rest.isNotEmpty()
        val outer = if (together) rest else right.take(2)
        val inner = if (together) pair else right.drop(2)
        for ((box, tiles) in listOf(R.id.tilesRight to outer, R.id.tilesInner to inner)) {
            val column = findViewById<ViewGroup>(box)
            // nur umhängen, wenn sich etwas ändert: dabei ginge der Fokus verloren (Rückkehr aus einer App)
            if ((0 until column.childCount).map { column.getChildAt(it).id }.filter { it in right } == tiles) continue
            for (id in tiles) {
                val v = findViewById<View>(id)
                (v.parent as ViewGroup).removeView(v)
                column.addView(v)
            }
        }
        show(R.id.tilesLeft, R.id.spaceLeft, left.isNotEmpty())
        show(R.id.tilesRight, R.id.spaceRight, outer.isNotEmpty())
        show(R.id.tilesInner, R.id.spaceInner, inner.isNotEmpty())
        val big = listOf(R.id.btnLive, R.id.btnMovies, R.id.btnSeries, R.id.btnFav, R.id.btnDownloads)
        val width = bigTileWidth(listOf(left, inner, outer).count { it.isNotEmpty() })
        for (id in big) findViewById<View>(id).let { v ->
            if (v.layoutParams.width != width) v.layoutParams = v.layoutParams.apply { this.width = width }
        }

        findViewById<TextView>(R.id.btnMusic).text = musicService().label

        // ◄ von Live-TV und ► von Downloads: immer auf die obere kleine Kachel daneben
        findViewById<View>(R.id.btnLive).nextFocusLeftId = left.firstOrNull() ?: View.NO_ID
        findViewById<View>(R.id.btnDownloads).nextFocusRightId = (inner.ifEmpty { outer }).firstOrNull() ?: View.NO_ID
        // zwischen den beiden Spalten rechts in derselben Zeile bleiben; fehlt dort eine Kachel, die darüber
        outer.forEachIndexed { i, id -> findViewById<View>(id).nextFocusLeftId = inner.getOrNull(i) ?: inner.lastOrNull() ?: View.NO_ID }
        inner.forEachIndexed { i, id ->
            findViewById<View>(id).nextFocusLeftId = R.id.btnDownloads
            findViewById<View>(id).nextFocusRightId = outer.getOrNull(i) ?: outer.last()
        }
        for (id in outer) findViewById<View>(id).nextFocusRightId = View.NO_ID
        // ▲ von unten links: zur unteren Kachel darüber
        for (id in listOf(R.id.btnSettings, R.id.btnSync)) findViewById<View>(id).nextFocusUpId = left.lastOrNull() ?: R.id.btnLive
    }

    /** Breite der großen Kacheln in Pixeln: 138 dp, schmaler nur, wenn [columns] Spalten kleiner Kacheln (je 71 dp) es verlangen */
    private fun bigTileWidth(columns: Int): Int {
        val dm = resources.displayMetrics
        val room = dm.widthPixels / dm.density - 31 - columns * 71 - (columns + 4) * 6 // Ränder, kleine Spalten, Lücken
        return (minOf(138f, room / 5 - 10) * dm.density).toInt()
    }

    /** Menü-/Einstellungstaste der Fernbedienung (Fire TV): öffnet die Einstellungen von MyIPTV. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
            if (event.repeatCount == 0 && openDialog?.isShowing != true) showSettings()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Home-Taste, während MyIPTV schon vorn ist: offene Menüs schließen, Fokus auf die erste Kachel. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasCategory(Intent.CATEGORY_HOME)) {
            openDialog?.dismiss()
            findViewById<View>(R.id.btnLive)?.requestFocus()
        }
    }

    /** zuletzt geöffnetes Menü (wird bei der Home-Taste geschlossen) */
    private var openDialog: AlertDialog? = null


    // ---- Sicherung (Favoriten, Verläufe, Einstellungen) ----

    /** Sicherung liegt im Download-Ordner (SD-Karte), sonst im App-Ordner des Geräts. */
    private fun backupFile(): File? {
        val dir = Store.downloadDir(this)?.let(::File)?.takeIf { it.isDirectory } ?: getExternalFilesDir(null) ?: return null
        return File(dir, BACKUP_NAME)
    }

    private fun exportBackup() {
        val f = backupFile()
        val msg = try {
            f ?: throw IllegalStateException("kein Speicherort")
            f.writeText(Store.exportJson(this))
            "Sicherung gespeichert:\n${f.absolutePath}\n\nZugangsdaten sind nicht enthalten – sie lassen sich nur auf diesem Gerät entschlüsseln."
        } catch (e: Exception) {
            "Sicherung fehlgeschlagen: " + (e.message ?: e.javaClass.simpleName)
        }
        // nur eine Meldung: Zurück führt ins Sicherungsmenü
        AlertDialog.Builder(this).setTitle("Sicherung").setMessage(msg)
            .setOnCancelListener { backupMenu() }
            .show3d()
    }

    private fun importBackup() {
        val f = backupFile()
        if (f == null || !f.isFile) {
            AlertDialog.Builder(this)
                .setTitle("Sicherung einspielen")
                .setMessage("Keine Sicherung gefunden.\nErwartet wird: " + (f?.absolutePath ?: BACKUP_NAME))
                .setOnCancelListener { backupMenu() }
                .show3d()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Sicherung einspielen")
            .setMessage(
                "Favoriten, Verläufe und Einstellungen aus\n${f.absolutePath}\nübernehmen? Vorhandene Einträge werden überschrieben.",
            )
            .setPositiveButton("Einspielen") { _, _ ->
                val msg = try {
                    "${Store.importJson(this, f.readText())} Einträge übernommen."
                } catch (e: Exception) {
                    "Einspielen fehlgeschlagen: " + (e.message ?: e.javaClass.simpleName)
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                backupMenu()
            }
            // Abbrechen = Zurück: einen Schritt zurück ins Sicherungsmenü
            .setOnCancelListener { backupMenu() }
            .showFocused()
    }

    // ---- Wetter am eingestellten Ort (unter der Uhr und im Tageszeit-Himmel) ----

    /** Holt das Wetter höchstens alle 15 Minuten neu (siehe [WeatherService]) und zeigt es an. */
    private suspend fun updateWeather() {
        val wx = WeatherService.current(this) ?: return
        findViewById<TextView>(R.id.weather).apply {
            // kleine Kachel: Wettersymbol, darunter die Temperatur – weiß wie alle Kacheln (Nutzerwunsch)
            text = "${wx.temperature.roundToInt()}°"
            setShadowLayer(3f, 0f, 1f, 0x99000000.toInt()) // sonst vor weißen Wolken kaum lesbar
            setCompoundDrawablesWithIntrinsicBounds(0, WeatherActivity.icon(wx.code, wx.isDay), 0, 0)
            setPadding(paddingLeft, (8 * resources.displayMetrics.density).toInt(), paddingRight, paddingBottom)
        }
        // Ruheansicht offen: Temperatur und Symbol oben rechts mit auffrischen
        if (idle && showIdleWeather() && !idleWeatherShown) {
            idleWeatherShown = true
            findViewById<View>(R.id.idleWeatherBox).animate().alpha(idleAlpha()).setStartDelay(0).setDuration(IDLE_IN_MS).start()
        }
        // gleiches Wetter: trotzdem prüfen, ob das Jahreszeit-Bild noch passt (neuer Tag, Schnee im Hochland)
        findViewById<SkyView>(R.id.sky).let { if (it.weather != wx) it.weather = wx else it.checkSeason(wx) }
    }

    /**
     * Glas-Optik für Uhr und Temperatur: Ziffern oben kräftig, nach unten durchscheinend. Vor hellem Himmel
     * (Tag, Wolken) dunkelblau mit hellem Schein, vor dunklem Himmel weiß mit dunklem Schatten.
     */
    private fun styleClock(lightSky: Boolean) {
        for (id in intArrayOf(R.id.clock, R.id.date)) {
            val v = findViewById<TextView>(id)
            // immer hell; vor hellem Himmel weniger durchscheinend und mit weichem dunklem Schein, damit lesbar
            // Glas-Verlauf, aber nur leicht durchscheinend – sonst verschwindet die Schrift vor weißen Wolken
            val colors = intArrayOf(0xFFFFFFFF.toInt(), 0xF2E6EEFF.toInt(), 0xD9F2F6FF.toInt())
            // nur eine schmale, scharfe Kontur – ein weicher, breiter Schein würde am Rand des Textfelds
            // abgeschnitten und als viereckiger Schimmer sichtbar
            if (lightSky) v.setShadowLayer(3f, 0f, 1f, 0xCC0A1A3A.toInt()) else v.setShadowLayer(3f, 0f, 1f, 0x99000000.toInt())
            v.doOnLayout {
                v.paint.shader = LinearGradient(
                    0f, 0f, 0f, v.height.toFloat(), colors, floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP,
                )
                v.invalidate()
            }
        }
    }

    // ---- Bibliothek aktualisieren (Sync-Symbol unten links) ----

    private lateinit var syncLabel: TextView
    private lateinit var btnSync: View
    /** nur die beiden Pfeile drehen sich, nicht das Kästchen */
    private lateinit var syncIcon: View
    private var syncJob: Job? = null

    private fun updateSyncLabel() {
        val t = Session.source(this)?.libraryTime()
        syncLabel.text = if (t == null) "Playliste noch nicht geladen" else "Aktualisiert " + ago(t)
    }

    /** „gerade eben“, „vor 5 Min.“, „vor 3 Std.“, „vor 2 Tagen“ */
    private fun ago(time: Long): String {
        val min = (System.currentTimeMillis() - time).coerceAtLeast(0L) / 60_000L
        return when {
            min < 1 -> "gerade eben"
            min < 60 -> "vor $min Min."
            min < 24 * 60 -> "vor ${min / 60} Std."
            min < 48 * 60 -> "vor 1 Tag"
            else -> "vor ${min / (24 * 60)} Tagen"
        }
    }

    /** Alle Kategorien und Listen (Live-TV, Filme, Serien) neu vom Anbieter holen. */
    private fun syncLibrary() {
        if (syncJob?.isActive == true) return
        val src = Session.source(this) ?: return
        val spin = ObjectAnimator.ofFloat(syncIcon, View.ROTATION, 0f, -360f).apply {
            duration = 1000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
        syncLabel.text = "Aktualisiere Playliste …"
        syncJob = lifecycleScope.launch {
            try {
                // läuft schon ein Neuladen (Profilwechsel): nur darauf warten (die Profil-Ansicht ist zu, Meldung kommt hier)
                val reload = PlaylistReload.job
                if (reload?.isActive == true) {
                    reload.join()
                    PlaylistReload.error?.let { throw IllegalStateException(it) }
                } else {
                    src.syncAll()
                }
                Toast.makeText(this@HomeActivity, "Playliste aktualisiert", Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(
                    this@HomeActivity, "Aktualisierung fehlgeschlagen: " + (e.message ?: e.javaClass.simpleName),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                spin.cancel()
                syncIcon.rotation = 0f
                updateSyncLabel()
            }
        }
    }

    // ---- Einstellungen (Zahnrad) ----

    private val isFireTv get() = android.os.Build.MANUFACTURER.equals("Amazon", ignoreCase = true)

    /**
     * Einstellungen in zwei Ebenen (22.12.2026): fünf Bereiche und die Hilfe, darin die Einträge. [selected] = Eintrag
     * mit dem Fokus; ist es einer aus einem Bereich (MENU_*), öffnet sich gleich dieser Bereich.
     *
     * Jede Zeile „MenuRow(MENU_…, Symbol, "Name")“ muss mit ihrem Namen in der Hilfe stehen (assets/hilfe.txt) –
     * tools/hilfe-pruefen.py prüft das bei jedem Build.
     */
    private fun showSettings(selected: Int = GROUP_PROFILE) {
        GROUP_OF[selected]?.let {
            showSettingsGroup(it, selected)
            return
        }
        val rows = listOf(
            MenuRow(GROUP_PROFILE, R.drawable.ic_m_person, "Profil und Sicherheit", "Playliste, Code, Sicherung",
                value = { Store.activeProfile(this)?.name }, more = true) { showSettingsGroup(GROUP_PROFILE) },
            MenuRow(GROUP_PLAY, R.drawable.ic_m_play, "Wiedergabe", "Lautstärke, Uhrzeit, Vorrat bei Live-TV",
                more = true) { showSettingsGroup(GROUP_PLAY) },
            MenuRow(GROUP_RECORD, R.drawable.ic_m_record, "Aufnahmen und Speicher", "Geräte verbinden, NAS, freier Platz",
                value = { if (RecShare.enabled(this) && RecShare.tokenProblem != null) "Schlüssel prüfen" else null },
                more = true) { showSettingsGroup(GROUP_RECORD) },
            MenuRow(GROUP_LOOK, R.drawable.ic_m_season, "Darstellung",
                if (isFireTv) "Farben, Kacheln, Jahreszeit, Ruheansicht" else "Farben, Kacheln, Jahreszeit, Ruheansicht, 3D-Brille",
                more = true) { showSettingsGroup(GROUP_LOOK) },
            MenuRow(GROUP_SYSTEM, R.drawable.ic_m_settings, "System",
                if (isFireTv) "Updates, Fire-TV-Startseite" else "Updates, Android-Einstellungen",
                value = { "Version " + AppUpdate.installedName(this) }, more = true) { showSettingsGroup(GROUP_SYSTEM) },
            MenuRow(MENU_HELP, R.drawable.ic_m_help, "Hilfe", "Bedienung, Tasten, Neuerungen", more = true) {
                helpLauncher.launch(Intent(this, HelpActivity::class.java))
            },
        )
        openDialog = glassMenu("Einstellungen", null, rows, selected)
    }

    /** nach der Hilfe zurück ins Einstellungsmenü auf „Hilfe“ */
    private val helpLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { if (!isFinishing) showSettings(MENU_HELP) }

    /** Ein Bereich der Einstellungen; Zurück führt in die erste Ebene */
    private fun showSettingsGroup(group: Int, selected: Int = -1) {
        val title: String
        var nasFree: String? = null
        val nasOn = Nas.enabled(this)
        val rows = when (group) {
            GROUP_PROFILE -> {
                title = "Profil und Sicherheit"
                listOf(
                    MenuRow(MENU_PROFILE, R.drawable.ic_m_person, "Profil", "Playliste bearbeiten, wechseln, hinzufügen",
                        value = { Store.activeProfile(this)?.name }, more = true) { profileMenu() },
                    MenuRow(MENU_CODE, R.drawable.ic_m_lock, "Code", "Schützt den Erwachsenen-Ordner",
                        value = { if (Pin.isSet(this)) "festgelegt" else "nicht festgelegt" }, more = true) { codeMenu() },
                    MenuRow(MENU_BACKUP, R.drawable.ic_m_backup, "Sicherung", "Favoriten, Verläufe und Einstellungen",
                        more = true) { backupMenu() },
                )
            }
            GROUP_PLAY -> {
                title = "Wiedergabe"
                listOf(
                    MenuRow(MENU_LOUDNESS, R.drawable.ic_m_volume, "Lautstärke angleichen", "Leise und laute Sender gleich laut",
                        switch = { Store.loudnessNormalize(this) }) {
                        Store.setLoudnessNormalize(this, !Store.loudnessNormalize(this))
                    },
                    MenuRow(MENU_PLAYER_CLOCK, R.drawable.ic_m_clock, "Uhrzeit bei Wiedergabe", "Kleine Uhr oben rechts im Bild",
                        switch = { Store.playerClock(this) }) {
                        Store.setPlayerClock(this, !Store.playerClock(this))
                    },
                    MenuRow(MENU_LIVE_RESERVE, R.drawable.ic_m_reserve, "Vorrat bei Live-TV", "Überbrückt kurze Aussetzer",
                        value = { liveReserveLabel(Store.liveReserve(this)) }, more = true) { liveReserveMenu() },
                )
            }
            GROUP_RECORD -> {
                title = "Aufnahmen und Speicher"
                val list = ArrayList<MenuRow>()
                list += MenuRow(MENU_SHARE, R.drawable.ic_m_share, "Aufnahmen teilen", "Mit den anderen Geräten abstimmen",
                    value = {
                        when {
                            !RecShare.enabled(this) -> "aus"
                            RecShare.tokenProblem != null -> "Schlüssel prüfen"
                            else -> "an"
                        }
                    }, more = true) { shareMenu() }
                list += MenuRow(MENU_STORAGE, R.drawable.ic_m_nas, "NAS-Speicher",
                    Nas.stored(this)?.label ?: "Downloads und Aufnahmen im Netzwerk speichern",
                    value = { if (nasOn) nasFree ?: "wird ermittelt …" else "aus" }, more = true) { nasMenu() }
                // nur mit eingelegter Karte bzw. auf Geräten, die schon eine hatten (nicht Beamer und Fire TV)
                if (!isFireTv && (Downloads.sdCard(this) != null || Store.sdSeen(this))) list += MenuRow(-2, R.drawable.ic_m_sd, "SD-Karte", value = { sdCardLine() })
                list += MenuRow(-3, R.drawable.ic_m_device, "Gerätespeicher", value = { deviceStorageLine() })
                list
            }
            GROUP_LOOK -> {
                title = "Darstellung"
                val list = ArrayList<MenuRow>()
                fun chosen(kind: Look.Kind) = if (Store.lookColor(this, kind.name) < 0) "Standard" else "eigene"
                list += MenuRow(MENU_SELECTION, R.drawable.ic_m_color, "Farbe der Auswahl", "Ausgewählte Kacheln, Zeilen und Knöpfe",
                    value = { chosen(Look.Kind.SELECTION) }, more = true) { colorMenu(Look.Kind.SELECTION) }
                list += MenuRow(MENU_BACKGROUND, R.drawable.ic_m_color, "Hintergrundfarbe", "Seiten, Menüs und Infofelder",
                    value = { chosen(Look.Kind.BACKGROUND) }, more = true) { colorMenu(Look.Kind.BACKGROUND) }
                list += MenuRow(MENU_FRAME, R.drawable.ic_m_frame, "Rahmenfarbe", "Linien um Kacheln, Fenster und Felder",
                    value = { chosen(Look.Kind.FRAME) }, more = true) { colorMenu(Look.Kind.FRAME) }
                list += MenuRow(MENU_TILES, R.drawable.ic_m_tiles, "Kacheln", "YouTube, Prime Video, Wetter, Netflix, Paramount+, Musik",
                    more = true) { tilesMenu() }
                list += MenuRow(MENU_PLACE, R.drawable.ic_m_weather, "Ort und Hintergrundbild", "Bild, Wetter, Radar und Himmel",
                    value = { Store.weatherPlace(this).name }, more = true) { placeMenu() }
                list += MenuRow(MENU_SEASON, R.drawable.ic_m_season, "Jahreszeit", "Bild auf der Startseite",
                    value = { SEASONS.firstOrNull { it.first == Store.seasonOverride(this) }?.second }, more = true) { seasonMenu() }
                list += MenuRow(MENU_GUIDE, R.drawable.ic_m_tv, "Programmübersicht", "Reiter NFL und Champions League",
                    value = {
                        GuideActivity.SPORT_KEYS.filter { Store.sportShown(this, it.first) }.joinToString(", ") { it.second }.ifEmpty { "aus" }
                    }, more = true) { guideMenu() }
                list += MenuRow(MENU_IDLE, R.drawable.ic_m_moon, "Ruheansicht", "Nur Himmel, Uhr und Temperatur",
                    value = { if (idleDelay <= 0) "aus" else "nach " + idleDelayLabel(idleDelay) }, more = true) { idleMenu() }
                // 3D für die Videobrille nur am Pocket TV (Fire TV: keine Brille); das Menü baut sich danach neu auf
                if (!isFireTv) list += MenuRow(MENU_3D, R.drawable.ic_m_glasses, "3D-Ansicht", "Für die Videobrille (Side-by-Side)",
                    switch = { Store.stereo3d(this) }, stay = false) {
                    Store.setStereo3d(this, !Store.stereo3d(this))
                    applyStereo()
                    showSettings(MENU_3D)
                }
                list
            }
            else -> {
                title = "System"
                listOf(
                    MenuRow(MENU_UPDATE, R.drawable.ic_m_update, "Nach Updates suchen",
                        value = { "Version " + AppUpdate.installedName(this) }) { checkUpdateNow() },
                    // Fire TV: Android-Einstellungen gehen dort nicht – stattdessen zum Amazon-Startbildschirm; zurück zu
                    // MyIPTV geht es dort über das App-Symbol (Home kommt beim Fire TV nicht bei MyIPTV an)
                    if (isFireTv) MenuRow(MENU_ANDROID, R.drawable.ic_m_home, "Fire-TV-Startseite",
                        "Zurück über das App-Symbol von MyIPTV") { LauncherService.openSystemHome(this) }
                    else MenuRow(MENU_ANDROID, R.drawable.ic_m_settings, "Android-Einstellungen",
                        "Systemeinstellungen, anderer Startbildschirm", more = true) { androidMenu() },
                )
            }
        }
        val dialog = glassMenu(title, "Einstellungen", rows, selected) { showSettings(group) }
        openDialog = dialog
        // freier Platz auf dem NAS übers Netz – wird nachgetragen, sobald er da ist
        if (group == GROUP_RECORD && nasOn) lifecycleScope.launch {
            val free = withContext(Dispatchers.IO) { Nas.freeSpace(this@HomeActivity) }
            nasFree = if (free >= 0) Formatter.formatFileSize(this@HomeActivity, free) + " frei" else "nicht erreichbar"
            if (dialog.isShowing) dialog.refreshMenu()
        }
    }

    /**
     * 3D-Ansicht für die Videobrille (Side-by-Side) ein-/ausschalten: Himmel zeichnet je Auge eigene Tiefen,
     * die Bedienelemente schweben davor – Kacheln am weitesten, Uhr/Temperatur etwas, Leiste unten wenig.
     */
    private var dialogsWatched = false

    private fun applyStereo() {
        val on = Store.stereo3d(this) && !android.os.Build.MANUFACTURER.equals("Amazon", ignoreCase = true)
        val root = findViewById<StereoFrameLayout>(R.id.root) ?: return
        val clock = findViewById<View>(R.id.clock)
        val date = findViewById<View>(R.id.date)
        root.depthOf = { v ->
            when {
                v.id == R.id.idleClockBox || v.id == R.id.idleWeatherBox || v === clock || v === date -> 10f
                v.id == R.id.profileName -> 4f
                // Akku/WLAN oben rechts so weit vorn wie die Kacheln
                v.id == R.id.statusBar -> 18f
                // Kachelreihe oben (enthält Live-TV) am weitesten vorn, die Leiste unten links wenig
                v is android.view.ViewGroup && v.findViewById<View>(R.id.btnLive) != null -> 18f
                else -> 5f
            }
        }
        root.stereo = on
        findViewById<SkyView>(R.id.sky).stereo = on
        // Kacheln: im 3D-Modus als fertiges Bild (Hardware-Ebene) zeichnen – sonst wird die Schrift beim Fokus-
        // Zoom in jedem Bild neu auf das halbe Raster ausgerichtet und die Buchstaben wackeln (Nutzer)
        fun layer(v: View) {
            if (v is android.widget.TextView) v.setLayerType(if (on) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_NONE, null)
            else if (v is android.view.ViewGroup) for (i in 0 until v.childCount) layer(v.getChildAt(i))
        }
        findViewById<View>(R.id.btnLive)?.parent?.let { (it as? View)?.let(::layer) }
        (findViewById<View>(R.id.btnLive)?.parent?.parent as? View)?.let(::layer)
        // Dialoge der Startseite (Einstellungen …) sofort mit umstellen – auch wenn 3D erst jetzt eingeschaltet
        // wurde; die Überwachung prüft selbst, ob 3D gerade an ist
        if (on && !dialogsWatched) {
            dialogsWatched = true
            Stereo.watchDialogs(this)
            // Menüs der Startseite mit verzögertem Einblenden (kein flaches Aufblitzen)
            setTheme(R.style.AppTheme_Stereo)
        }
    }

    /**
     * Statuszeile oben rechts: Akku (nur Geräte mit Akku, nicht Fire TV) als Prozent + Symbol (beim Laden
     * animiert), WLAN-Empfang in 4 Stufen; per Kabel verbunden → kein WLAN-Symbol, ohne Netz → durchgestrichen.
     */
    @Suppress("DEPRECATION") // WifiManager.connectionInfo: reicht für die Empfangsstärke, läuft ab Android 6
    private fun updateStatusBar() {
        val text = findViewById<TextView>(R.id.batteryText) ?: return
        val icon = findViewById<BatteryIcon>(R.id.batteryIcon)
        val wifi = findViewById<WifiIcon>(R.id.wifiIcon)
        val fireTv = android.os.Build.MANUFACTURER.equals("Amazon", ignoreCase = true)
        val b = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        // Pocket TV: Android meldet „kein Akku“ (Platzhalter 50 %), der Hersteller legt den echten Stand in
        // Settings.Global ab („battery“ 0–100, „battery_discharging“ 1 = entlädt, 0 = lädt)
        val vendorPct = runCatching { android.provider.Settings.Global.getInt(contentResolver, "battery", -1) }.getOrDefault(-1)
        val present = !fireTv && (vendorPct in 0..100 ||
            (b != null && b.getBooleanExtra(android.os.BatteryManager.EXTRA_PRESENT, false)))
        if (present) {
            val pct: Int
            val charging: Boolean
            if (vendorPct in 0..100) {
                pct = vendorPct
                charging = runCatching {
                    android.provider.Settings.Global.getInt(contentResolver, "battery_discharging", 1) == 0
                }.getOrDefault(false)
            } else {
                val lvl = b!!.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                val scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                pct = (lvl * 100 / scale).coerceIn(0, 100)
                charging = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) == android.os.BatteryManager.BATTERY_STATUS_CHARGING
            }
            text.text = "$pct %"
            icon.level = pct / 100f
            icon.charging = charging
        }
        text.visibility = if (present) View.VISIBLE else View.GONE
        icon.visibility = if (present) View.VISIBLE else View.GONE
        // Netz: WLAN mit Empfangsstärke, Kabel ohne Symbol, gar keins durchgestrichen
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null -> { wifi.visibility = View.VISIBLE; wifi.level = -1 }
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> {
                val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                val rssi = wm?.connectionInfo?.rssi ?: -100
                wifi.visibility = View.VISIBLE
                wifi.level = android.net.wifi.WifiManager.calculateSignalLevel(rssi, 4)
            }
            else -> wifi.visibility = View.GONE
        }
    }



    /** Farbskala; nach der Wahl baut sich die Startseite neu auf und das Menü öffnet sich wieder an derselben Stelle */
    private fun colorMenu(kind: Look.Kind) {
        val (entry, title) = when (kind) {
            Look.Kind.SELECTION -> MENU_SELECTION to "Farbe der Auswahl"
            Look.Kind.BACKGROUND -> MENU_BACKGROUND to "Hintergrundfarbe"
            Look.Kind.FRAME -> MENU_FRAME to "Rahmenfarbe"
        }
        val current = Store.lookColor(this, kind.name)
        openDialog = colorPicker(
            title, "◄ ► Farbton   ▲ ▼ heller, dunkler   OK weiter zu „Übernehmen“",
            kind, current, onBack = { showSettings(entry) },
        ) { index ->
            if (index == current) {
                showSettings(entry)
            } else {
                Store.setLookColor(this, kind.name, index)
                intent.putExtra(EXTRA_SETTINGS, entry)
                recreate()
            }
        }
    }

    /** kleine Kacheln der Startseite ein-/ausblenden (gilt sofort hinter dem Menü) und Musikdienst wählen */
    private fun tilesMenu(selected: Int = 0) {
        fun tile(id: Int, icon: Int, name: String, key: String) = MenuRow(id, icon, name, switch = { Store.tileShown(this, key) }) {
            Store.setTileShown(this, key, !Store.tileShown(this, key))
            applyTiles()
        }
        val rows = listOf(
            tile(0, R.drawable.ic_tile_youtube, "YouTube", TILE_YOUTUBE),
            tile(1, R.drawable.ic_tile_prime, "Prime Video", TILE_PRIME),
            tile(2, R.drawable.ic_m_weather, "Wetter", TILE_WEATHER),
            tile(3, R.drawable.ic_tile_netflix, "Netflix", TILE_NETFLIX),
            tile(4, R.drawable.ic_tile_paramount, "Paramount+", TILE_PARAMOUNT),
            tile(5, R.drawable.ic_tile_music, "Musik", TILE_MUSIC),
            MenuRow(6, R.drawable.ic_m_play, "Musikdienst", "Öffnet sich über die Kachel „Musik“",
                value = { musicService().name }, more = true) { musicMenu() },
        )
        openDialog = glassMenu("Kacheln", "Einstellungen › Darstellung", rows, selected) { showSettings(MENU_TILES) }
    }

    /** Sport-Reiter der Programmübersicht ein-/ausblenden (Nutzerwunsch 27.12.2026) */
    private fun guideMenu() {
        val rows = GuideActivity.SPORT_KEYS.mapIndexed { i, (key, _, name) ->
            MenuRow(i, R.drawable.ic_m_tv, name, "Reiter mit allen Live-Übertragungen", switch = { Store.sportShown(this, key) }) {
                Store.setSportShown(this, key, !Store.sportShown(this, key))
            }
        }
        openDialog = glassMenu("Programmübersicht", "Einstellungen › Darstellung", rows, 0) { showSettings(MENU_GUIDE) }
    }

    private fun musicMenu() {
        val current = MUSIC.indexOf(musicService())
        val rows = MUSIC.mapIndexed { i, m ->
            MenuRow(i, 0, m.name, if (appIntent(m.pkgs) == null) "Auf diesem Gerät nicht installiert" else null) {
                Store.setMusicService(this, m.id)
                applyTiles()
                tilesMenu(6)
            }
        }
        openDialog = glassMenu("Musikdienst", "Einstellungen › Darstellung › Kacheln", rows, current, current) { tilesMenu(6) }
    }

    /** Android: Systemeinstellungen oder zum Startbildschirm des Geräts (Google TV bzw. Original) wechseln */
    private fun androidMenu() {
        val googleTv = runCatching { packageManager.getPackageInfo("com.google.android.apps.tv.launcherx", 0) }.isSuccess
        val rows = listOf(
            MenuRow(0, R.drawable.ic_m_settings, "Systemeinstellungen öffnen") {
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
            },
            MenuRow(1, R.drawable.ic_m_home, "Zum ${if (googleTv) "Google TV" else "Original"}-Startbildschirm") {
                LauncherService.openSystemHome(this)
            },
        )
        openDialog = glassMenu("Android-Einstellungen", "Einstellungen › System", rows, 0) { showSettings(MENU_ANDROID) }
    }

    /**
     * Profil: öffnet gleich das aktive Profil zum Bearbeiten (dort auch „Profil wechseln“ → Liste mit
     * „Profil hinzufügen“). Zurück von dort führt wieder ins Einstellungsmenü.
     */
    private fun profileMenu() {
        profileLauncher.launch(Intent(this, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_EDIT, true))
    }

    private val profileLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (isFinishing) return@registerForActivityResult
        if (result.data?.getBooleanExtra(LoginActivity.RESULT_CHANGED, false) == true) {
            // Profil gewechselt/geändert: Startseite neu aufbauen (Anzeige unten links), danach wie immer einen
            // Schritt zurück ins Einstellungsmenü auf „Profil“; das Neuladen läuft dahinter weiter
            intent.putExtra(EXTRA_RELOAD, true)
            intent.putExtra(EXTRA_SETTINGS, MENU_PROFILE)
            recreate()
        } else {
            showSettings(MENU_PROFILE)
        }
    }

    /** Auswahl des Dresden-Bildes: gespeicherter Wert und Name (null = automatisch) */
    private val SEASONS = listOf(
        null to "Automatisch", "spring" to "Frühling", "summer" to "Sommer", "autumn" to "Herbst",
        "highland" to "Schnee im Hochland", "winter" to "Winter",
    )

    /**
     * Jahreszeit des Dresden-Bildes: automatisch nach Datum oder fest gewählt. Die Wahl gilt sofort (das Bild
     * wechselt hinter dem Menü), das Menü bleibt offen; Zurück führt ins Einstellungsmenü.
     */
    private fun seasonMenu() {
        val current = SEASONS.indexOfFirst { it.first == Store.seasonOverride(this) }.coerceAtLeast(0)
        val rows = SEASONS.mapIndexed { i, (key, name) ->
            MenuRow(i, 0, name, if (key == null) "Nach Datum und Schnee" else null, stay = true) {
                if (key != Store.seasonOverride(this)) {
                    Store.setSeasonOverride(this, key)
                    findViewById<SkyView>(R.id.sky).reloadSeason()
                }
            }
        }
        openDialog = glassMenu("Jahreszeit", "Einstellungen › Darstellung", rows, current, current) { showSettings(MENU_SEASON) }
    }

    /** Ort: zuerst alle mit eigenem Hintergrundbild, darunter der gesuchte und die Suche; die Wahl gilt sofort */
    private fun placeMenu(selected: Int = 0) {
        val now = Store.weatherPlace(this)
        val rows = ArrayList<MenuRow>()
        var checked = PLACE_FOUND
        WeatherPlace.PICTURED.forEachIndexed { i, (p, scene) ->
            // derselbe Ort aus der Suche hat etwas andere Koordinaten
            val on = if (scene == null) now == p else now.scene == scene
            if (on) checked = i
            rows += MenuRow(i, 0, p.name, "Mit eigenem Hintergrundbild") { if (on) showSettings(MENU_PLACE) else choosePlace(p) }
        }
        if (checked == PLACE_FOUND) rows += MenuRow(PLACE_FOUND, 0, now.name, now.region.ifEmpty { "Bild von Dresden" }) { showSettings(MENU_PLACE) }
        rows += MenuRow(PLACE_SEARCH, 0, "Anderer Ort", "Nach dem Namen suchen, Bild von Dresden", more = true) { placeForm("") }
        openDialog = glassMenu(
            "Ort und Hintergrundbild", "Einstellungen › Darstellung", rows, if (selected == PLACE_SEARCH) selected else checked, checked,
        ) { showSettings(MENU_PLACE) }
    }

    private fun placeForm(text: String) {
        val box = shareBox()
        val field = shareField(box, "Name des Orts", text, secret = false)
        field.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        // zurück aus den Treffern: der alte Name ist markiert, Tippen ersetzt ihn
        field.selectAll()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Ort suchen")
            .setView(box)
            .setPositiveButton("Suchen", null)
            .setOnCancelListener { placeMenu(PLACE_SEARCH) }
            .create()
        openDialog = dialog
        dialog.show3d()
        val go = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun search() {
            val name = field.text.toString().trim()
            if (!go.isEnabled) return
            if (name.length < 2) {
                Toast.makeText(this, "Mindestens zwei Buchstaben eingeben", Toast.LENGTH_SHORT).show()
                return
            }
            // die Tastatur füllt beim Fire TV das ganze Bild und verdeckt sonst Meldung und Treffer
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(field.windowToken, 0)
            go.isEnabled = false
            go.text = "Suche …"
            lifecycleScope.launch {
                val hits = withContext(Dispatchers.IO) { runCatching { WeatherPlace.search(name) }.getOrNull() }
                // inzwischen mit Zurück verlassen
                if (isFinishing || !dialog.isShowing) return@launch
                go.isEnabled = true
                go.text = "Suchen"
                if (hits.isNullOrEmpty()) {
                    val why = if (hits == null) "Ortssuche gerade nicht erreichbar" else "Kein Ort „$name“ gefunden"
                    Toast.makeText(this@HomeActivity, why, Toast.LENGTH_LONG).show()
                    return@launch
                }
                dialog.dismiss()
                val rows = hits.mapIndexed { i, p -> MenuRow(i, 0, p.name, p.region) { choosePlace(p) } }
                openDialog = glassMenu("Ort auswählen", "Gefunden zu „$name“", rows, 0) { placeForm(name) }
            }
        }
        go.setOnClickListener { search() }
        field.setOnEditorActionListener { _, _, event ->
            if (event == null || event.action == KeyEvent.ACTION_DOWN) search()
            true
        }
    }

    private fun choosePlace(p: WeatherPlace) {
        if (p != Store.weatherPlace(this)) {
            Store.setWeatherPlace(this, p)
            findViewById<SkyView>(R.id.sky).reloadPlace()
            styleFooter()
            findViewById<TextView>(R.id.weather).apply {
                text = "…"
                setCompoundDrawables(null, null, null, null)
                setPadding(paddingLeft, paddingBottom, paddingRight, paddingBottom)
            }
            lifecycleScope.launch { updateWeather() }
        }
        showSettings(MENU_PLACE)
    }

    /**
     * NAS-Speicher (nur dieses Gerät): Downloads auf der Windows-Dateifreigabe speichern und von dort abspielen.
     * Noch nicht eingerichtet → gleich das Formular.
     */
    private fun nasMenu(selected: Int = 0) {
        val cfg = Nas.stored(this)
        if (cfg == null) {
            nasForm()
            return
        }
        val rows = listOf(
            MenuRow(0, R.drawable.ic_m_nas, "Auf dem NAS speichern", "Downloads und Aufnahmen dieses Geräts",
                switch = { Nas.enabled(this) }) { Nas.setEnabled(this, !Nas.enabled(this)) },
            MenuRow(1, R.drawable.ic_m_edit, "Zugang einrichten", cfg.label, more = true) { nasForm() },
        )
        openDialog = glassMenu("NAS-Speicher", "Einstellungen › Aufnahmen und Speicher", rows, selected) {
            showSettings(MENU_STORAGE)
        }
    }

    /** Formular: Server, Freigabe, Ordner, Benutzer, Passwort – Speichern prüft den Zugang (Schreibtest) */
    private fun nasForm() {
        val cfg = Nas.stored(this)
        val dp = resources.displayMetrics.density
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
        }
        fun field(hint: String, value: String, password: Boolean = false): android.widget.EditText {
            val label = TextView(this).apply {
                text = hint
                textSize = 13f
                alpha = 0.7f
            }
            val e = android.widget.EditText(this).apply {
                setText(value)
                isSingleLine = true
                inputType = if (password) {
                    android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                } else {
                    android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
            }
            box.addView(label)
            box.addView(e)
            return e
        }
        val host = field("Server (IP-Adresse)", cfg?.host ?: "192.168.178.50")
        val share = field("Freigabe", cfg?.share ?: "home")
        val folder = field("Ordner", cfg?.folder ?: "FireTV4K")
        val user = field("Benutzername", cfg?.user ?: "")
        val pass = field("Passwort", cfg?.password ?: "", password = true)
        val scroll = android.widget.ScrollView(this).apply { addView(box) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("NAS einrichten")
            .setView(scroll)
            .setPositiveButton("Speichern", null)
            .setOnCancelListener { if (Nas.stored(this) != null) nasMenu(1) else showSettings(MENU_STORAGE) }
            .create()
        openDialog = dialog
        dialog.show3d()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val c = Nas.Config(
                host.text.toString().trim(), share.text.toString().trim(),
                folder.text.toString().trim(), user.text.toString().trim(), pass.text.toString(),
            )
            if (c.host.isEmpty() || c.share.isEmpty()) {
                Toast.makeText(this, "Server und Freigabe angeben", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            save.isEnabled = false
            save.text = "Prüfe …"
            lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) { Nas.test(this@HomeActivity, c) }
                if (isFinishing) return@launch
                save.isEnabled = true
                save.text = "Speichern"
                if (error != null) {
                    Toast.makeText(this@HomeActivity, "NAS: $error", Toast.LENGTH_LONG).show()
                    return@launch
                }
                Nas.save(this@HomeActivity, c, enabled = true)
                Toast.makeText(this@HomeActivity, "NAS eingerichtet – Downloads landen jetzt in ${c.label}", Toast.LENGTH_LONG).show()
                dialog.setOnCancelListener(null)
                dialog.dismiss()
                nasMenu(0)
            }
        }
        host.requestFocus()
    }

    /** Sicherung: erstellen oder einspielen */
    private fun backupMenu() {
        val rows = listOf(
            MenuRow(0, R.drawable.ic_m_backup, "Sicherung erstellen", "Ohne Zugangsdaten") { exportBackup() },
            MenuRow(1, R.drawable.ic_m_restore, "Sicherung einspielen", "Überschreibt vorhandene Einträge") { importBackup() },
        )
        openDialog = glassMenu("Sicherung", "Einstellungen › Profil und Sicherheit", rows, 0) { showSettings(MENU_BACKUP) }
    }

    /** Freier Platz auf der SD-Karte, z. B. „45,2 GB frei von 119 GB“ */
    private fun sdCardLine(): String = Downloads.sdCard(this)?.let(::freeOf) ?: "nicht eingelegt"

    /** Freier Platz im internen Speicher des Pocket TV */
    private fun deviceStorageLine(): String =
        freeOf(android.os.Environment.getDataDirectory())

    @SuppressLint("UsableSpace") // reine Anzeige
    private fun freeOf(dir: File): String =
        Formatter.formatFileSize(this, dir.usableSpace) + " frei von " + Formatter.formatFileSize(this, dir.totalSpace)

    /** Code für den Erwachsenen-Ordner: festlegen, ändern oder entfernen (Ändern/Entfernen nur mit dem bisherigen) */
    private fun codeMenu() {
        // Zurück in einer Code-Abfrage und nach getaner Arbeit: wieder ins Code-Menü
        val back = { codeMenu() }
        val rows = if (!Pin.isSet(this)) listOf(
            MenuRow(0, R.drawable.ic_m_lock, "Code festlegen") { Pin.setup(this, back) { codeMenu() } },
        ) else listOf(
            // Code ändern: Zurück in der Neueingabe führt ins Code-Menü (der alte ist ja schon bestätigt)
            MenuRow(0, R.drawable.ic_m_edit, "Code ändern") {
                Pin.verify(this, back) { Pin.setup(this, back) { codeMenu() } }
            },
            MenuRow(1, R.drawable.ic_m_delete, "Code entfernen") {
                Pin.verify(this, back) {
                    Pin.clear(this)
                    Toast.makeText(this, "Code entfernt", Toast.LENGTH_SHORT).show()
                    codeMenu()
                }
            },
        )
        openDialog = glassMenu("Code", "Schützt den Erwachsenen-Ordner", rows, 0) { showSettings(MENU_CODE) }
    }

    // ---- Aufnahmen teilen (RecShare, seit 18.12.2026) ----

    /**
     * Aufnahmen mit den anderen Geräten teilen: GitHub-Schlüssel, Name dieses Geräts, Stand. Den Schlüssel braucht
     * nur ein Gerät – der Heimnetz-Abgleich bringt ihn auf die anderen.
     */
    private fun shareMenu(selected: Int = 4) {
        val on = RecShare.enabled(this)
        val problem = RecShare.tokenProblem
        val rows = ArrayList<MenuRow>()
        rows += MenuRow(4, R.drawable.ic_m_record, "Dieses Gerät nimmt auf", value = {
            when (RecShare.role(this)) {
                RecShare.Role.ALL -> "für alle Geräte"
                RecShare.Role.OWN -> "nur für sich"
                RecShare.Role.NONE -> "nein"
            }
        }, more = true) { shareRoleMenu() }
        rows += MenuRow(1, R.drawable.ic_m_edit, "Name dieses Geräts", value = { RecShare.deviceName(this) }, more = true) {
            shareNameForm()
        }
        rows += MenuRow(0, R.drawable.ic_m_key, "GitHub-Schlüssel", value = {
            when {
                !on -> "fehlt"
                problem != null -> problem
                else -> "eingetragen"
            }
        }, more = true) { shareTokenForm() }
        if (on) {
            rows += MenuRow(2, R.drawable.ic_m_sync, "Jetzt abgleichen", shareStatusLine()) { shareRefreshNow() }
            rows += MenuRow(3, R.drawable.ic_m_delete, "Schlüssel entfernen", "Schaltet das Teilen auf allen Geräten aus") {
                confirmShareRemove()
            }
        }
        // ohne Schlüssel geht nichts: gleich dort beginnen
        openDialog = glassMenu(
            "Aufnahmen teilen", "Einstellungen › Aufnahmen und Speicher", rows, if (!on && selected == 4) 0 else selected,
        ) { showSettings(MENU_SHARE) }
    }

    /** Welches Gerät aufnimmt ([RecShare.Role]); die Wahl gilt sofort, zurück ins Menü „Aufnahmen teilen“ */
    private fun shareRoleMenu() {
        val roles = listOf(
            Triple(RecShare.Role.ALL, "Für alle Geräte", "Nimmt auch die Aufträge der anderen an"),
            Triple(RecShare.Role.OWN, "Nur für sich selbst", null),
            Triple(RecShare.Role.NONE, "Nein", "Nur planen und abspielen"),
        )
        val current = roles.indexOfFirst { it.first == RecShare.role(this) }
        val rows = roles.mapIndexed { i, (role, name, desc) ->
            MenuRow(i, 0, name, desc) {
                RecShare.setRole(this, role)
                if (role == RecShare.Role.ALL) {
                    Toast.makeText(
                        this, "Im Standby sieht dieses Gerät jetzt alle 15 Minuten nach Aufträgen", Toast.LENGTH_LONG,
                    ).show()
                }
                shareMenu(4)
            }
        }
        openDialog = glassMenu("Dieses Gerät nimmt auf", "Aufnahmen teilen", rows, current, current) { shareMenu(4) }
    }

    /** z. B. „Stand 18:02: 1 anderes Gerät, 2 Aufnahmen“ */
    private fun shareStatusLine(): String {
        val t = RecShare.lastFetch
        if (t == 0L) return RecShare.lastError?.let { "Stand: $it" } ?: "noch nicht abgeglichen"
        val devices = RecShare.deviceCount()
        val recs = RecShare.foreign().size
        return "Stand ${LiveRecorder.timeText(t)}: " +
            (if (devices == 1) "1 anderes Gerät" else "$devices andere Geräte") + ", " +
            (if (recs == 1) "1 Aufnahme" else "$recs Aufnahmen")
    }

    private fun shareRefreshNow() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { RecShare.refresh(this@HomeActivity, 0L) } }
            if (isFinishing) return@launch
            shareMenu(2)
        }
    }

    /** einzeiliges Eingabefeld mit Überschrift für die kleinen Formulare unten */
    private fun shareField(box: android.widget.LinearLayout, hint: String, value: String, secret: Boolean): android.widget.EditText {
        box.addView(TextView(this).apply {
            text = hint
            textSize = 13f
            alpha = 0.7f
        })
        val e = android.widget.EditText(this).apply {
            setText(value)
            isSingleLine = true
            // Schlüssel sichtbar (zum Prüfen nach dem Einfügen), aber ohne Vorschläge/Autokorrektur
            val variation = if (secret) {
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            inputType = android.text.InputType.TYPE_CLASS_TEXT or variation
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        box.addView(e)
        return e
    }

    private fun shareBox(): android.widget.LinearLayout {
        val dp = resources.displayMetrics.density
        return android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
        }
    }

    /** Schlüssel eintragen: Speichern prüft ihn (schreibt gleich die Datei dieses Geräts) */
    private fun shareTokenForm() {
        val box = shareBox()
        box.addView(TextView(this).apply {
            text = "Fine-grained Token für das private Repo ${RecShare.REPO} (Contents: Read and write). " +
                "Einmal eintragen genügt – die anderen Geräte übernehmen ihn im Heimnetz."
            textSize = 13f
            alpha = 0.85f
            setPadding(0, 0, 0, (8 * resources.displayMetrics.density).toInt())
        })
        val field = shareField(box, "Schlüssel (beginnt mit github_pat_)", "", secret = true)
        val dialog = AlertDialog.Builder(this)
            .setTitle("GitHub-Schlüssel")
            .setView(box)
            .setPositiveButton("Speichern", null)
            .setOnCancelListener { shareMenu(0) }
            .create()
        openDialog = dialog
        dialog.show3d()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val token = field.text.toString().trim()
            if (token.isEmpty()) {
                Toast.makeText(this, "Schlüssel eingeben", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            save.isEnabled = false
            save.text = "Prüfe …"
            lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) {
                    runCatching { RecShare.testAndSave(this@HomeActivity, token) }.getOrElse { "Fehler: ${it.message}" }
                }
                if (isFinishing) return@launch
                save.isEnabled = true
                save.text = "Speichern"
                if (error != null) {
                    Toast.makeText(this@HomeActivity, "GitHub: $error", Toast.LENGTH_LONG).show()
                    return@launch
                }
                // an die anderen Geräte im Heimnetz weitergeben
                de.myiptv.tv.data.Sync.changed()
                Toast.makeText(this@HomeActivity, "☁ Aufnahmen teilen ist an", Toast.LENGTH_LONG).show()
                dialog.dismiss()
                shareMenu(0)
            }
        }
    }

    private fun shareNameForm() {
        val box = shareBox()
        val field = shareField(box, "So heißt dieses Gerät in den Hinweisen der anderen", RecShare.deviceName(this), secret = false)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Name dieses Geräts")
            .setView(box)
            .setPositiveButton("Speichern") { _, _ ->
                // leer = wieder der vorgegebene Name
                RecShare.setDeviceName(this, field.text.toString())
                shareMenu(1)
            }
            .setOnCancelListener { shareMenu(1) }
            .create()
        openDialog = dialog
        dialog.show3d()
    }

    private fun confirmShareRemove() {
        AlertDialog.Builder(this)
            .setTitle("Schlüssel entfernen?")
            .setMessage(
                "Aufnahmen teilen wird auf allen Geräten ausgeschaltet. Den Schlüssel selbst löschst du bei GitHub " +
                    "unter Settings → Developer settings → Fine-grained tokens.",
            )
            .setPositiveButton("Entfernen") { _, _ ->
                RecShare.setToken(this, null)
                de.myiptv.tv.data.Sync.changed()
                shareMenu(0)
            }
            .setNegativeButton("Abbrechen") { _, _ -> shareMenu(3) }
            .setOnCancelListener { shareMenu(3) }
            .showFocused(AlertDialog.BUTTON_NEGATIVE)
    }

    /** Zurück in einem Untermenü: einen Schritt zurück ins Hauptmenü der Einstellungen, Fokus auf dem Eintrag */
    private fun AlertDialog.Builder.backToSettings(entry: Int): AlertDialog.Builder = setOnCancelListener { showSettings(entry) }

    // ---- Updates von GitHub (AppUpdate, seit 18.12.2026) ----

    private var updateJob: Job? = null
    /** Update, das nach dem Erlauben von „Unbekannte Apps installieren“ weiterlaufen soll */
    private var pendingUpdate: AppUpdate.Info? = null

    /** beim Öffnen der Startseite: höchstens alle 6 h nach einer neuen Version fragen und sie anbieten */
    private fun autoCheckUpdate() {
        if (updateJob?.isActive == true || !AppUpdate.checkDue(this)) return
        updateJob = lifecycleScope.launch {
            val info = AppUpdate.fetch(this@HomeActivity) ?: return@launch
            if (info.code <= AppUpdate.installedCode(this@HomeActivity)) return@launch
            // nicht über ein offenes Menü oder die Ruheansicht legen – dann beim nächsten Öffnen
            if (openDialog?.isShowing == true || idle || !hasWindowFocus()) {
                AppUpdate.recheckSoon(this@HomeActivity)
                return@launch
            }
            offerUpdate(info, fromSettings = false)
        }
    }

    /** Einstellungen → „Nach Updates suchen“: sofort prüfen; Zurück führt ins Einstellungsmenü */
    private fun checkUpdateNow() {
        val wait = AlertDialog.Builder(this)
            .setTitle("Update")
            .setMessage("Suche nach einer neuen Version …")
            .backToSettings(MENU_UPDATE)
            .create()
        openDialog = wait
        wait.show3d()
        updateJob?.cancel()
        updateJob = lifecycleScope.launch {
            val info = AppUpdate.fetch(this@HomeActivity)
            if (!wait.isShowing) return@launch // mit Zurück verlassen
            wait.dismiss()
            when {
                info == null -> showUpdateNote(
                    "Keine Verbindung zu GitHub oder noch keine Version veröffentlicht. Bitte später noch einmal versuchen.",
                )
                info.code <= AppUpdate.installedCode(this@HomeActivity) ->
                    showUpdateNote("MyIPTV ist aktuell (Version " + AppUpdate.installedName(this@HomeActivity) + ").")
                else -> offerUpdate(info, fromSettings = true)
            }
        }
    }

    /** kurze Meldung zum Update; OK und Zurück führen ins Einstellungsmenü */
    private fun showUpdateNote(text: String) {
        openDialog = AlertDialog.Builder(this)
            .setTitle("Update")
            .setMessage(text)
            .setPositiveButton("OK") { _, _ -> showSettings(MENU_UPDATE) }
            .backToSettings(MENU_UPDATE)
            .showFocused()
    }

    /** Angebot „Update verfügbar“ mit den Änderungen; „Installieren“ lädt und installiert sofort */
    private fun offerUpdate(info: AppUpdate.Info, fromSettings: Boolean) {
        val text = buildString {
            append("Version ").append(info.name)
            append(" (installiert: ").append(AppUpdate.installedName(this@HomeActivity)).append(")")
            if (info.notes.isNotEmpty()) append("\n\n").append(info.notes.take(600))
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("Update verfügbar")
            .setMessage(text)
            .setPositiveButton("Installieren") { _, _ -> startUpdate(info, fromSettings) }
            .setNegativeButton("Später") { _, _ -> if (fromSettings) showSettings(MENU_UPDATE) }
        if (fromSettings) builder.backToSettings(MENU_UPDATE)
        openDialog = builder.showFocused()
    }

    /**
     * APK laden und dem System-Installer geben; vorher einmal „Unbekannte Apps installieren“ erlauben lassen.
     * Abbrechen/Zurück führt – wenn aus den Einstellungen gestartet – einen Schritt zurück ins Einstellungsmenü.
     */
    private fun startUpdate(info: AppUpdate.Info, fromSettings: Boolean = false) {
        if (!AppUpdate.canInstall(this)) {
            val builder = AlertDialog.Builder(this)
                .setTitle("Installieren erlauben")
                .setMessage(
                    "MyIPTV darf noch keine Updates installieren. Gleich öffnet sich die Einstellung " +
                        "„Unbekannte Apps installieren“: dort MyIPTV erlauben und mit Zurück hierher kommen – " +
                        "das Update startet dann von selbst.",
                )
                .setPositiveButton("Weiter") { _, _ ->
                    pendingUpdate = info
                    if (!AppUpdate.openInstallPermission(this)) {
                        pendingUpdate = null
                        Toast.makeText(
                            this,
                            "Einstellung nicht gefunden: Einstellungen → Apps → Unbekannte Apps installieren → MyIPTV",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
                .setNegativeButton("Abbrechen") { _, _ -> if (fromSettings) showSettings(MENU_UPDATE) }
            if (fromSettings) builder.backToSettings(MENU_UPDATE)
            openDialog = builder.showFocused()
            return
        }
        var finished = false
        val progress = AlertDialog.Builder(this)
            .setTitle("Update " + info.name)
            .setMessage("Wird geladen …")
            .setNegativeButton("Abbrechen", null)
            .create()
        openDialog = progress
        progress.show3d()
        updateJob?.cancel()
        val job = lifecycleScope.launch {
            try {
                val apk = AppUpdate.download(this@HomeActivity, info) { pct ->
                    progress.setMessage("Wird geladen … $pct %")
                }
                progress.setMessage("Wird installiert …")
                withContext(Dispatchers.IO) { AppUpdate.install(this@HomeActivity, apk) }
                // Android zeigt jetzt seine Bestätigung; danach wird MyIPTV ersetzt und neu geöffnet
                finished = true
                progress.dismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finished = true
                progress.dismiss()
                Toast.makeText(
                    this@HomeActivity,
                    "Update fehlgeschlagen: " + (e.message ?: e.javaClass.simpleName),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        updateJob = job
        // „Abbrechen“ oder Zurück während des Ladens: Download stoppen (aus den Einstellungen: dorthin zurück)
        progress.setOnDismissListener {
            if (!finished) {
                job.cancel()
                if (fromSettings) showSettings(MENU_UPDATE)
            }
        }
    }

    /** Tageszeit-Himmel hinter allem (der einzige Hintergrund des Startbildschirms) */
    private fun setupSky() {
        val sky = findViewById<SkyView>(R.id.sky)
        // zum Ausprobieren einer Uhrzeit: am start … --ef sky_hour 19.5
        val test = intent.getFloatExtra("sky_hour", -1f)
        sky.fixedHour = if (test >= 0f) test else null
        if (sky.weather == null) WeatherService.cached?.let { sky.weather = it }
    }

    private fun open(mode: String) {
        startActivity(Intent(this, BrowseActivity::class.java).putExtra(BrowseActivity.EXTRA_MODE, mode))
    }
}
