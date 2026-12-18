package de.myiptv.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import coil.load
import de.myiptv.tv.R
import de.myiptv.tv.data.CATEGORY_ALL
import de.myiptv.tv.data.Kind
import de.myiptv.tv.data.MovieInfo
import de.myiptv.tv.data.PlayerQueue
import de.myiptv.tv.data.Profile
import de.myiptv.tv.data.Session
import de.myiptv.tv.data.Source
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.StreamItem
import de.myiptv.tv.data.Titles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.io.File
import org.json.JSONObject
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

/**
 * Infoseite vor der Filmwiedergabe: Hintergrundbilder, Plakat, Inhaltsangabe, Besetzung und
 * die Wahl zwischen „Fortsetzen“ (an der zuletzt beendeten Stelle) und „Von vorn abspielen“.
 */
class MovieInfoActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(ScreenCompat.wrap(newBase))
    // 3D-Modus: Dialoge dieser Seite doppelt zeichnen
    override fun getSystemService(name: String): Any? =
        if (name == WINDOW_SERVICE) Stereo.windowManager(this, super.getSystemService(name)) else super.getSystemService(name)

    /** ▼ aus dem oberen Bereich in die Empfehlungen: immer auf den ersten Film ganz links */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) {
            val rv = findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.similarList)
            val focused = currentFocus
            if (rv != null && rv.visibility == View.VISIBLE && focused != null && !isInside(focused, rv)) {
                val next = android.view.FocusFinder.getInstance()
                    .findNextFocus(window.decorView as android.view.ViewGroup, focused, View.FOCUS_DOWN)
                val first = rv.layoutManager?.findViewByPosition(0)
                if (next != null && isInside(next, rv) && first != null) {
                    rv.scrollToPosition(0)
                    first.requestFocus()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isInside(v: View, parent: View): Boolean {
        var p: android.view.ViewParent? = v.parent
        while (p != null) {
            if (p === parent) return true
            p = p.parent
        }
        return false
    }

    companion object {
        private const val EXTRA_ITEM = "item"

        /** von der Infoseite gelöschte Download-Datei: die Downloads-Seite hält danach den Fokus an derselben Stelle */
        @Volatile var deletedFile: String? = null

        /** Titelvergleich (auch für die Plakat-Nachsuche der Downloads-Seite), siehe [normTitle] */
        fun matchTitle(s: String) =
            Titles.clean(s).replace(RANK_PREFIX, "").replace(QUALITY_TAG, " ").lowercase(Locale.GERMANY)
                .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss")
                .filter { it.isLetterOrDigit() }

        /** so viele ähnliche Filme, gleichmäßig über die Breite verteilt */
        private const val SIMILAR_MAX = 8

        /** Platznummer vorn im Titel (Ranglisten-Kategorien): „5- “, „11. “, „#3 “, „7) “ */
        private val RANK_PREFIX = Regex("^\\s*#?\\d{1,3}\\s*[-.):|]\\s*")

        /** Qualitätsangabe im Titel („Film 4K“, „Film (4k)“, „[UHD]“) – derselbe Film in der 4K-Kategorie */
private val QUALITY_TAG = Regex("(?i)[(\\[]?\\b(?:4k|uhd|hdr10\\+?|hdr|2160p|1080p|720p|fhd|dolby vision)\\b[)\\]]?")

/** Breite eines Plakats in der Reihe (dp) */
        private const val SIMILAR_W = 92

        private val GENRE_DE = mapOf(
            "adventure" to "abenteuer", "comedy" to "komödie", "crime" to "krimi", "history" to "historie",
            "romance" to "liebesfilm", "family" to "familie", "documentary" to "dokumentarfilm", "war" to "kriegsfilm",
            "music" to "musik", "mystery" to "mystery", "animation" to "animation", "tv movie" to "tv-film",
            "sci-fi" to "science fiction", "scifi" to "science fiction", "action & adventure" to "abenteuer",
        )

        private var poolFor: List<StreamItem>? = null
        private var poolHidden: Set<String> = emptySet()
        private var poolCache: List<StreamItem> = emptyList()

        /** Filme der eingeblendeten Kategorien – gemerkt, solange Liste und ausgeblendete Kategorien gleich bleiben */
        @Synchronized
        private fun visiblePool(all: List<StreamItem>, hidden: Set<String>): List<StreamItem> {
            if (poolFor !== all || poolHidden != hidden) {
                poolCache = all.filter { !it.adult && it.group !in hidden }
                poolFor = all
                poolHidden = hidden
            }
            return poolCache
        }

        private var lowerFor: List<StreamItem>? = null
        private var lowerCache: Array<String> = emptyArray()

        /** alle Titel in Kleinbuchstaben – einmal je Filmliste berechnet und für weitere Infoseiten behalten */
        @Synchronized
        private fun lowerNames(all: List<StreamItem>): Array<String> {
            if (lowerFor !== all) {
                lowerCache = Array(all.size) { all[it].name.lowercase(Locale.GERMANY) }
                lowerFor = all
            }
            return lowerCache
        }

        /** häufige Titelwörter, die keine Filmreihe verbinden */
        private val STOP_WORDS = setOf(
            "teil", "part", "chapter", "kapitel", "movie", "filme", "films", "collection", "extended", "edition",
            "director", "directors", "remastered", "special", "return", "returns", "rueckkehr", "rückkehr",
            "night", "nacht", "world", "welt", "little", "great", "house", "haus", "black", "white", "story",
            "geschichte", "christmas", "weihnachten", "letzte", "letzten", "last", "first", "ersten", "zwei",
        )

        /** Warteschlange für den Player (z. B. die ganze Staffel); wird beim Öffnen der Seite übernommen. */
        private var pendingQueue: List<StreamItem>? = null

        fun open(c: Context, item: StreamItem, queue: List<StreamItem>? = null) {
            pendingQueue = queue
            c.startActivity(
                Intent(c, MovieInfoActivity::class.java).putExtra(EXTRA_ITEM, item.toJson().toString()),
            )
        }
    }

    private lateinit var item: StreamItem
    private var source: Source? = null
    private var profile: Profile? = null
    private var info: MovieInfo? = null

    /** Dateigröße in Byte: -2 = noch nicht abgefragt/läuft, -1 = unbekannt */
    private var fileSize = -2L
    /** warum die Größe fehlt (z. B. „Aufnahme läuft“), sonst null */
    private var sizeNote: String? = null
    private var sizeJob: kotlinx.coroutines.Deferred<Long>? = null
    private var slideJob: Job? = null
    private var queue: List<StreamItem>? = null

    private lateinit var backdrop: ImageView
    private lateinit var poster: ImageView
    private lateinit var title: TextView
    private lateinit var original: TextView
    private lateinit var meta: TextView
    private lateinit var tech: TextView
    private lateinit var plot: TextView
    private lateinit var people: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btnResume: Button
    private lateinit var btnStart: Button
    private lateinit var btnFav: Button
    private lateinit var btnMore: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val json = intent.getStringExtra(EXTRA_ITEM)
        val parsed = json?.let { runCatching { StreamItem.fromJson(JSONObject(it)) }.getOrNull() }
        if (parsed == null) {
            finish()
            return
        }
        item = parsed
        queue = pendingQueue?.takeIf { q -> q.any { it.favKey == parsed.favKey } }
        pendingQueue = null
        source = Session.source(this)
        profile = Store.activeProfile(this)
        setContentView(R.layout.activity_movie_info)
        backdrop = findViewById(R.id.backdrop)
        poster = findViewById(R.id.poster)
        title = findViewById(R.id.infoTitle)
        original = findViewById(R.id.infoOriginal)
        meta = findViewById(R.id.infoMeta)
        tech = findViewById(R.id.infoTech)
        plot = findViewById(R.id.infoPlot)
        people = findViewById(R.id.infoPeople)
        progress = findViewById(R.id.infoProgress)
        btnResume = findViewById(R.id.btnResume)
        btnStart = findViewById(R.id.btnStart)
        btnFav = findViewById(R.id.btnFav)
        btnMore = findViewById(R.id.btnMore)
        btnMore.setOnClickListener { showFullPlot() }

        btnResume.setOnClickListener { play(fromStart = false) }
        btnStart.setOnClickListener { play(fromStart = true) }
        btnFav.setOnClickListener { toggleFavorite() }
        findViewById<Button>(R.id.btnCast).apply {
            setOnClickListener { castToTv() }
            // DLNA nur auf dem Pocket TV
            if (!TvCast.available(this@MovieInfoActivity)) visibility = View.GONE
        }
        findViewById<Button>(R.id.btnProps).setOnClickListener { showProperties() }
        findViewById<Button>(R.id.btnDownload).setOnClickListener {
            DownloadPicker.start(this, item, source?.streamUrl(item) ?: item.url)
        }
        // heruntergeladene Datei: schon gespeichert, und als Favorit taugt sie nicht (gibt es nur auf diesem Gerät)
        if (item.url.startsWith("file:")) findViewById<Button>(R.id.btnDownload).visibility = View.GONE
        // heruntergeladene Datei: Löschen-Symbol neben dem Info-Symbol
        findViewById<Button>(R.id.btnDelete).apply {
            if (item.url.startsWith("file:")) {
                visibility = View.VISIBLE
                setOnClickListener { confirmDeleteFile() }
            }
        }

        // erst das, was die Liste schon kennt – die Details kommen nach
        title.text = item.displayName
        loadImage(poster, item.icon)
        loadImage(backdrop, item.icon)
        backdrop.alpha = 0.35f
        if (item.kind == Kind.MOVIE) source?.let { src ->
            allMovies = lifecycleScope.async(Dispatchers.IO) { runCatching { src.items(Kind.MOVIE, CATEGORY_ALL) }.getOrDefault(emptyList()) }
        }
        loadInfo()
        loadSize()
    }

    /** Technik-Zeile: Angaben des Anbieters (Video/Audio) und dahinter die Dateigröße, z. B. „… · AC3 · 2,1 GB“ */
    private fun updateTech() {
        val parts = ArrayList<String>()
        info?.tech?.takeIf { it.isNotBlank() }?.let { parts += it }
        if (fileSize > 0) parts += "💾 " + Formatter.formatShortFileSize(this, fileSize)
        tech.text = parts.joinToString("  ·  ")
        tech.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
        if (parts.isNotEmpty()) tech.post { fitInfoColumn() }
    }

    /**
     * Dateigröße ermitteln: Datei im Gerät/auf dem NAS direkt, beim Anbieter per 1-Byte-Anfrage. Der Zugang erlaubt
     * nur EINEN Stream – während einer Aufnahme oder eines Downloads wird der Anbieter deshalb nicht gefragt.
     */
    private fun loadSize() {
        val url = source?.streamUrl(item) ?: item.url
        val local = url.startsWith("file:")
        val busy = LiveRecorder.active != null ||
            de.myiptv.tv.data.Downloads.tasks.any { it.state == de.myiptv.tv.data.Downloads.State.RUNNING }
        if (!local && busy) {
            fileSize = -1L
            sizeNote = "nicht abgefragt – Aufnahme/Download läuft (nur ein Stream erlaubt)"
            return
        }
        sizeJob = lifecycleScope.async(Dispatchers.IO) {
            val path = url.toUri().path
            val size = when {
                local && de.myiptv.tv.data.Nas.isNasPath(path) ->
                    de.myiptv.tv.data.Nas.length(path!!.removePrefix(de.myiptv.tv.data.Nas.PREFIX))
                local -> File(path ?: "").length().takeIf { it > 0 } ?: -1L
                else -> DownloadPicker.probeSize(url).also {
                    // zählt als Verbindung: ein sofort gestarteter Film hält den Abstand zur Freigabe ein
                    PlayerActivity.lastStreamClosed = android.os.SystemClock.elapsedRealtime()
                }
            }
            size
        }
        lifecycleScope.launch {
            fileSize = sizeJob?.await() ?: -1L
            updateTech()
        }
    }

    /** Download-Datei löschen (Nachfrage, Fokus auf „Löschen“); danach zurück zur Downloads-Seite */
    private fun confirmDeleteFile() {
        val path = item.url.toUri().path ?: return
        val file = if (de.myiptv.tv.data.Nas.isNasPath(path)) {
            de.myiptv.tv.data.NasFile(path.removePrefix(de.myiptv.tv.data.Nas.PREFIX), 0L, 0L)
        } else {
            File(path)
        }
        AlertDialog.Builder(this)
            .setTitle(item.displayName)
            .setMessage("Datei wirklich löschen?")
            .setPositiveButton("Löschen") { _, _ ->
                lifecycleScope.launch {
                    // NAS-Datei: Löschen übers Netz, nicht im Main-Thread
                    val ok = withContext(Dispatchers.IO) { file.delete() || (!file.exists()) }
                    if (!ok) {
                        GlassToast.makeText(
                            this@MovieInfoActivity,
                            if (de.myiptv.tv.data.Nas.isNas(file)) "Nicht gelöscht – NAS nicht erreichbar oder Datei noch in Benutzung"
                            else "Datei konnte nicht gelöscht werden",
                            GlassToast.LENGTH_LONG,
                        ).show()
                        return@launch
                    }
                    deletedFile = file.absolutePath
                    finish()
                }
            }
            .setNegativeButton("Abbrechen", null)
            .showFocused()
    }

    override fun onResume() {
        super.onResume()
        if (!::item.isInitialized) return
        // nach der Wiedergabe hat sich die gemerkte Stelle geändert
        updateButtons()
    }

    override fun onDestroy() {
        slideJob?.cancel()
        super.onDestroy()
    }

    /**
     * Hintergrundbild weich wechseln: das bisherige Bild bleibt stehen, bis das neue geladen ist, und geht dann
     * langsam in das neue über (kein Aufblitzen des Platzhalters dazwischen)
     */
    private fun loadBackdrop(url: String) {
        val current = backdrop.drawable
        backdrop.load(url.ifBlank { null }) {
            crossfade(1500)
            if (current != null) placeholder(current) else placeholder(R.drawable.placeholder)
            error(current ?: getDrawable(R.drawable.placeholder))
        }
    }

    private fun loadImage(view: ImageView, url: String) {
        view.load(url.ifBlank { null }) {
            crossfade(enable = true)
            placeholder(R.drawable.placeholder)
            error(R.drawable.placeholder)
            fallback(R.drawable.placeholder)
        }
    }

    private fun loadInfo() {
        val src = source
        if (src == null) {
            progress.visibility = View.GONE
            return
        }
        lifecycleScope.launch {
            val i = try {
                // heruntergeladene Datei: Details vom gleichnamigen Film beim Anbieter
                val target = if (isLocal) providerMatch(src)?.also { m ->
                    if (item.icon.isBlank()) {
                        loadImage(poster, m.icon)
                        loadImage(backdrop, m.icon)
                        // Plakat merken – z. B. für NAS-Filme, die ein anderes Gerät heruntergeladen hat
                        Store.setDownloadIcon(this@MovieInfoActivity, item.name, m.icon)
                    }
                } else item
                target?.let { src.movieInfo(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            progress.visibility = View.GONE
            info = i
            if (i == null) {
                plot.text = getString(R.string.info_no_details)
            } else {
                show(i)
            }
            // erst jetzt: die Details liefern ggf. das Genre, falls die Liste keins kannte
            loadSimilar()
        }
    }

    // ---------------------------------------------------------------- Ähnliche Filme/Serien

    /**
     * Bis zu 10 ähnliche Titel aus dem ganzen Angebot: gleiche Genres zählen am meisten, dazu dieselbe Kategorie,
     * ähnliches Erscheinungsjahr und gute Bewertung. Nur Titel, die wirklich passen (mindestens ein gemeinsames
     * Genre und genug Punkte) – sonst weniger oder gar keine. Gleiche Filme in anderer Fassung nur einmal.
     */
    private fun loadSimilar() {
        val src = source ?: return
        // nur Filme (auch aus Favoriten und Downloads) – bei Serien nicht gebraucht
        if (item.kind != Kind.MOVIE) return
        lifecycleScope.launch {
            val all = try {
                allMovies?.await() ?: src.items(item.kind, CATEGORY_ALL)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            // nur Filme aus den eingeblendeten Kategorien (ohne ausgeblendete und Erwachsene) – schneller und
            // passender (z. B. keine Sprachen, die man ausgeblendet hat)
            val hidden = profile?.let { Store.hiddenCategories(this@MovieInfoActivity, it, Kind.MOVIE) } ?: emptySet()
            val adultCats = try {
                src.categories(Kind.MOVIE).filter { BrowseActivity.ADULT.containsMatchIn(it.name) }.mapTo(HashSet()) { it.id }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptySet()
            }
            val pool = withContext(Dispatchers.Default) { visiblePool(all, hidden + adultCats) }
            // erst die fehlenden Genres derselben Kategorie nachladen (einmalig, danach im Zwischenspeicher), dann
            // einmal bewerten und die besten 8 zeigen – nichts wird hinterher noch ausgetauscht oder ergänzt
            val missing = withContext(Dispatchers.Default) { withoutGenre(pool, all) }

            val gate = kotlinx.coroutines.sync.Semaphore(6)
            if (missing.isNotEmpty()) coroutineScope {
                missing.map { m ->
                    async {
                        gate.withPermit {
                            try {
                                src.quickInfo(m)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                }.awaitAll()
            }
            val best = withContext(Dispatchers.Default) { similar(pool, all) }
            if (best.isNotEmpty()) showSimilar(best)
        }
    }

    /** Filme derselben Kategorie ohne bekanntes Genre – die am besten bewerteten zuerst, höchstens 40 */
    private fun withoutGenre(pool: List<StreamItem>, all: List<StreamItem>): List<StreamItem> {
        val src = source ?: return emptyList()
        val myTitle = normTitle(item.name)
        val me = if (item.group.isEmpty()) all.firstOrNull { normTitle(it.name) == myTitle } ?: item else item
        if (me.group.isEmpty()) return emptyList()
        // genug Genres dieser Kategorie bekannt (gute Auswahl möglich) – dann nicht jedes Mal das Netz bemühen
        val known = pool.count { it.group == me.group && src.knownGenre(it).isNotBlank() }
        if (known >= 120) return emptyList()
        return pool.asSequence()
            .filter { it.group == me.group && !it.adult && it.favKey != me.favKey }
            .filter { src.knownGenre(it).isBlank() }
            .sortedByDescending { it.rating.replace(',', '.').toDoubleOrNull() ?: 0.0 }
            .take(40)
            .toList()
    }

    private val isLocal: Boolean get() = item.url.startsWith("file:")

    /** Filmliste schon beim Öffnen laden – parallel zu den Details, damit die Empfehlungen schneller kommen */
    private var allMovies: kotlinx.coroutines.Deferred<List<StreamItem>>? = null

    /** gleicher Film beim Anbieter (für Downloads), über den bereinigten Titel */
    private suspend fun providerMatch(src: Source): StreamItem? {
        val all = src.items(Kind.MOVIE, CATEGORY_ALL)
        val t = normTitle(item.name)
        return withContext(Dispatchers.Default) { all.firstOrNull { normTitle(it.name) == t } }
    }

    /** Genres einheitlich (der Anbieter mischt Englisch und Deutsch: „Adventure“ = „Abenteuer“) */
    private fun genresOf(s: String): Set<String> =
        s.split(',', '/', '|', '&', ';').map { it.trim().lowercase(Locale.GERMANY) }.filter { it.length > 1 }
            .map { GENRE_DE[it] ?: it }.toSet()

    /**
     * Titel zum Vergleichen: ohne Platznummer aus Ranglisten („5- …“, „11. …“), ohne Groß-/Kleinschreibung,
     * nur Buchstaben und Ziffern – so gilt „5- Der Herr Der Ringe“ = „Der Herr der Ringe“; ohne „4K“/„UHD“,
     * damit derselbe Film aus der 4K-Kategorie nicht ein zweites Mal vorgeschlagen wird
     */
    // „Rückkehr des Königs“ = „Rueckkehr des Koenigs“ (Anbieter schreiben Umlaute mal so, mal so)
    private fun normTitle(s: String) = matchTitle(s)

    /** Titelwörter ab 5 Buchstaben ohne Füllwörter – verbindet Filme einer Reihe */
    private fun titleWords(s: String): Set<String> =
        Titles.clean(s).lowercase(Locale.GERMANY).split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 5 && it !in STOP_WORDS }.toSet()

    private fun similar(pool: List<StreamItem>, all: List<StreamItem>): List<StreamItem> {
        val src = source ?: return emptyList()
        val myTitle = normTitle(item.name)
        // Downloads (Datei auf dem Gerät) kennen weder Kategorie noch Genre – über den Titel beim Anbieter suchen
        val me = if (item.group.isEmpty()) all.firstOrNull { normTitle(it.name) == myTitle } ?: item else item
        // Genres: aus der Liste (selten), sonst aus den schon geladenen Details (Infoseiten, Vorschau, Filter)
        fun genreOf(o: StreamItem) = src.knownGenre(o)
        val mine = genresOf(item.genre.ifBlank { info?.genre ?: "" }.ifBlank { genreOf(me) })
        val myGroup = me.group
        if (mine.isEmpty() && myGroup.isEmpty()) return emptyList()
        val myYear = item.releaseYear.takeIf { it > 0 } ?: me.releaseYear
        // markante Titelwörter (Reihen wie „Avengers“, „Marvel“, „Star Wars“)
        val myWords = titleWords(me.name)
        // Titel in Kleinbuchstaben einmal je Filmliste vorbereitet (siehe [lowerNames]) – der Vergleich ohne
        // Groß-/Kleinschreibung Buchstabe für Buchstabe wäre bei 72.000 Filmen auf dem Fire TV zu langsam
        val lower = if (myWords.isEmpty()) null else lowerNames(pool)
        val scored = pool.indices.asSequence()
            .mapNotNull { i ->
                val o = pool[i]
                if (o.adult || o.id == me.id || o.id == item.id) return@mapNotNull null
                val sameGroup = myGroup.isNotEmpty() && o.group == myGroup
                val g = genreOf(o)
                val theirs = if (g.isBlank()) emptySet() else genresOf(g)
                val shared = if (mine.isEmpty() || theirs.isEmpty()) 0 else (theirs intersect mine).size
                // schnell: nur nachsehen, ob das Wort im Titel vorkommt (72.000 Filme – kein Zerlegen je Titel)
                val sharedWord = lower != null && myWords.any { lower[i].contains(it) }
                // Genre muss passen (wenn wir unseres kennen); ohne eigenes Genre nur dieselbe Kategorie
                if (mine.isNotEmpty() && shared == 0 && !sharedWord) return@mapNotNull null
                if (mine.isEmpty() && !sameGroup) return@mapNotNull null
                // Übereinstimmung der Genres (Anteil an allen beteiligten) zählt am meisten; Jahr nur wenig
                val union = (theirs union mine).size.coerceAtLeast(1)
                var score = 4.0 * shared / union + 0.4 * shared
                if (sharedWord) score += 1.5
                if (sameGroup) score += 0.5
                if (myYear > 0 && o.releaseYear > 0) score += 0.3 * (1.0 - kotlin.math.abs(myYear - o.releaseYear) / 15.0).coerceAtLeast(0.0)
                o.rating.replace(',', '.').toDoubleOrNull()?.let { if (it in 0.0..10.0) score += it / 10.0 * 0.4 }
                o to score
            }
            .filter { it.second >= if (mine.isEmpty()) 0.8 else 2.4 }
            .sortedByDescending { it.second }
        val seen = HashSet<String>().apply { add(myTitle) }
        // höchstens 3 Filme derselben Reihe (gleicher Titelanfang), damit die Auswahl abwechslungsreich bleibt
        val perSeries = HashMap<String, Int>()
        val out = ArrayList<StreamItem>()
        for ((o, _) in scored) {
            val t = normTitle(o.name)
            if (t in seen) continue
            val series = t.take(12)
            if ((perSeries[series] ?: 0) >= 3) continue
            seen.add(t)
            perSeries[series] = (perSeries[series] ?: 0) + 1
            out += o
            if (out.size == SIMILAR_MAX) break
        }
        return out
    }

    private fun showSimilar(list: List<StreamItem>) {
        val title = findViewById<TextView>(R.id.similarTitle)
        val rv = findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.similarList)
        val firstTime = rv.visibility != View.VISIBLE
        if (firstTime) {
            title.text = "Ähnliche Filme"
            rv.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(
                this, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false,
            )
            rv.addItemDecoration(EvenSpacing(SIMILAR_MAX, (SIMILAR_W * resources.displayMetrics.density).toInt()))
            // vorher Platz schaffen: die Inhaltsangabe so weit kürzen, dass alles über die Reihe passt …
            title.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val rowH = title.measuredHeight + (4 + 136) * resources.displayMetrics.density
            fitInfoColumn(rowH.toInt())
            // … dann gleitet der Inhalt weich nach oben und die Reihe blendet ein
            android.transition.TransitionManager.beginDelayedTransition(
                plot.parent.parent.parent as android.view.ViewGroup,
                android.transition.AutoTransition().apply {
                    duration = 500
                    interpolator = android.view.animation.DecelerateInterpolator(1.5f)
                },
            )
            title.visibility = View.VISIBLE
            rv.visibility = View.VISIBLE
        }
        if (!firstTime) return
        // nachdem der Inhalt nach oben geglitten ist, die Plakate nacheinander einblenden
        val ad = SimilarAdapter(ArrayList()) { open(this, it) }
        similarAdapter = ad
        rv.adapter = ad
        lifecycleScope.launch {
            delay(350)
            for (n in list.take(SIMILAR_MAX)) {
                ad.add(n)
                delay(90)
            }
        }
    }

    private var similarAdapter: SimilarAdapter? = null

    /** 8 Plakate gleichmäßig über die ganze Breite verteilt (gleiche Abstände dazwischen) */
    private class EvenSpacing(private val count: Int, private val itemW: Int) :
        androidx.recyclerview.widget.RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            out: android.graphics.Rect, view: View, parent: androidx.recyclerview.widget.RecyclerView,
            state: androidx.recyclerview.widget.RecyclerView.State,
        ) {
            val pos = parent.getChildAdapterPosition(view)
            val avail = parent.width - parent.paddingStart - parent.paddingEnd
            val gap = ((avail - count * itemW) / (count - 1).coerceAtLeast(1)).coerceAtLeast(0)
            out.set(if (pos > 0) gap else 0, 0, 0, 0)
        }
    }

    /**
     * Rechte Spalte (Titel, Angaben, Inhalt, Besetzung, Knöpfe) muss in den Platz über der Ähnliche-Filme-Reihe
     * passen – sonst quetscht Android die Knopfreihe zusammen. Reicht er nicht, wird die Inhaltsangabe zeilenweise
     * gekürzt (der volle Text bleibt über „… mehr“ erreichbar).
     */
    private fun fitInfoColumn(reserve: Int = 0) {
        val col = plot.parent as View
        val block = col.parent as View
        // [reserve]: so viel Höhe wird gleich noch weggenommen (die Reihe, bevor sie eingeblendet wird)
        val avail = block.height - block.paddingTop - block.paddingBottom - reserve
        if (avail <= 0 || col.width <= 0) return
        fun measuredHeight(): Int {
            col.measure(
                View.MeasureSpec.makeMeasureSpec(col.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            return col.measuredHeight
        }
        var changed = false
        while (measuredHeight() > avail && plot.maxLines > 1) {
            plot.maxLines = plot.maxLines - 1
            if (btnMore.visibility != View.VISIBLE) btnMore.visibility = View.VISIBLE
            changed = true
        }
        if (changed) col.requestLayout()
    }

    /** Kleine Plakate in einer Reihe; OK öffnet deren Infoseite (Zurück führt hierher) */
    private class SimilarAdapter(
        val items: MutableList<StreamItem>,
        private val onClick: (StreamItem) -> Unit,
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
        override fun getItemCount() = items.size

        /** hinten anhängen – die Liste blendet das neue Plakat weich ein */
        fun add(item: StreamItem) {
            items.add(item)
            notifyItemInserted(items.size - 1)
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): androidx.recyclerview.widget.RecyclerView.ViewHolder {
            val d = parent.resources.displayMetrics.density
            val box = android.widget.LinearLayout(parent.context).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.item_bg)
                isFocusable = true
                isClickable = true
                val p = (4 * d).toInt()
                setPadding(p, p, p, p)
                layoutParams = android.view.ViewGroup.MarginLayoutParams((SIMILAR_W * d).toInt(), -1)
            }
            // Plakat mit Bewertung oben rechts – wie in den Listen (item_poster)
            val frame = android.widget.FrameLayout(parent.context)
            frame.addView(ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                id = android.R.id.icon
            }, android.widget.FrameLayout.LayoutParams(-1, -1))
            frame.addView(TextView(parent.context).apply {
                id = android.R.id.text2
                setBackgroundColor(0xB3000000.toInt())
                setTextColor(0xFFFFD54F.toInt())
                // klein und genau in der Ecke oben rechts (Nutzerwunsch)
                textSize = 8.5f
                includeFontPadding = false
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding((3 * d).toInt(), (1 * d).toInt(), (3 * d).toInt(), (1 * d).toInt())
                visibility = View.GONE
            }, android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.END or android.view.Gravity.TOP))
            box.addView(frame, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
            box.addView(TextView(parent.context).apply {
                id = android.R.id.text1
                textSize = 11f
                setTextColor(android.graphics.Color.WHITE)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER
            }, android.widget.LinearLayout.LayoutParams(-1, -2))
            return object : androidx.recyclerview.widget.RecyclerView.ViewHolder(box) {}
        }

        override fun onBindViewHolder(holder: androidx.recyclerview.widget.RecyclerView.ViewHolder, position: Int) {
            val it = items[position]
            holder.itemView.findViewById<ImageView>(android.R.id.icon).load(it.icon.ifBlank { null }) {
                placeholder(R.drawable.placeholder)
                error(R.drawable.placeholder)
                fallback(R.drawable.placeholder)
            }
            holder.itemView.findViewById<TextView>(android.R.id.text1).text = it.displayName.replace(RANK_PREFIX, "")
            // „★ 7,3“ wie in den Listen; ohne Bewertung kein Schild
            val label = ratingLabel(it.rating)
            holder.itemView.findViewById<TextView>(android.R.id.text2).apply {
                text = label
                visibility = if (label != null) View.VISIBLE else View.GONE
            }
            holder.itemView.setOnClickListener { _ -> onClick(it) }
        }
    }

    private fun show(i: MovieInfo) {
        title.text = Titles.clean(i.title.ifBlank { item.name })
        if (i.originalTitle.isNotBlank() && !i.originalTitle.equals(i.title, ignoreCase = true)) {
            original.text = i.originalTitle
            original.visibility = View.VISIBLE
        }
        val parts = ArrayList<String>()
        if (i.year.isNotBlank()) parts += i.year
        if (i.durationSecs > 0) parts += formatDuration(i.durationSecs)
        if (i.genre.isNotBlank()) parts += i.genre
        if (i.country.isNotBlank()) parts += i.country
        if (i.rating.isNotBlank()) parts += "★ " + i.rating
        meta.text = parts.joinToString("  ·  ")
        updateTech()
        plot.text = i.plot.ifBlank { getString(R.string.info_no_plot) }
        // erst nach dem Layout ist bekannt, ob der Text abgeschnitten wurde
        plot.post {
            val l = plot.layout ?: return@post
            val cut = l.lineCount > 0 && l.getEllipsisCount(l.lineCount - 1) > 0
            btnMore.visibility = if (cut || l.lineCount > plot.maxLines) View.VISIBLE else View.GONE
            fitInfoColumn()
        }
        val who = ArrayList<String>()
        if (i.director.isNotBlank()) who += getString(R.string.info_director, i.director)
        if (i.cast.isNotBlank()) who += getString(R.string.info_actors, i.cast)
        people.text = who.joinToString("\n")
        if (i.poster.isNotBlank() && (i.poster != item.icon)) loadImage(poster, i.poster)
        startSlideshow(i.backdrops)
    }

    /** Mehrere Hintergrundbilder wechseln sich alle 8 Sekunden ab. */
    private fun startSlideshow(images: List<String>) {
        slideJob?.cancel()
        if (images.isEmpty()) return
        backdrop.alpha = 1f
        slideJob = lifecycleScope.launch {
            var n = 0
            while (isActive) {
                loadBackdrop(images[n % images.size])
                if (images.size < 2) break
                delay(8.seconds)
                n++
            }
        }
    }

    /**
     * Eigenschaften: Laufzeit, Dateigröße, Format, Video- und Audio-Angaben. Die Größe wird beim Anbieter
     * nachgefragt und erscheint, sobald sie da ist.
     */
    private fun showProperties() {
        val props = ArrayList<Pair<String, String>>()
        props += "Titel" to item.name
        info?.props?.let { props.addAll(it) }
        if (props.none { it.first == "Dateiformat" } && item.ext.isNotBlank()) props += "Dateiformat" to item.ext.uppercase()
        val sizeIndex = props.size
        props += "Dateigröße" to "wird ermittelt …"
        if ((info?.props ?: emptyList()).none { it.first == "Video" }) {
            props += "Hinweis" to "Der Anbieter liefert zu diesem Titel keine weiteren technischen Angaben."
        }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            textSize = 16f
            setLineSpacing(0f, 1.25f)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        fun render() {
            val sb = SpannableStringBuilder()
            for ((label, value) in props) {
                val start = sb.length
                sb.append(label).append(":  ")
                sb.setSpan(ForegroundColorSpan(0xFF9AA4AF.toInt()), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append(value).append('\n')
            }
            tv.text = sb.trimEnd()
        }
        render()
        val scroll = ScrollView(this).apply {
            isFocusable = true
            addView(tv)
        }
        // ohne Schließen-Knopf: Zurück schließt, ▲▼ blättern im Text
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.info_props)
            .setView(scroll)
            .show3d()
        scroll.requestFocus()
        // dieselbe Abfrage wie für die Technik-Zeile (kein zweiter Zugriff beim Anbieter)
        lifecycleScope.launch {
            val size = sizeJob?.await() ?: fileSize
            if (!dialog.isShowing) return@launch
            props[sizeIndex] = "Dateigröße" to when {
                size > 0 -> Formatter.formatFileSize(this@MovieInfoActivity, size)
                sizeNote != null -> "unbekannt ($sizeNote)"
                else -> "unbekannt"
            }
            render()
        }
    }

    /** Ganze Inhaltsangabe in einem Fenster; mit ▲▼ lässt sich langer Text blättern. */
    private fun showFullPlot() {
        val text = info?.plot?.ifBlank { null } ?: return
        val pad = (24 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            this.text = text
            textSize = 17f
            setLineSpacing(0f, 1.15f)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val scroll = ScrollView(this).apply {
            isFocusable = true
            addView(tv)
        }
        // ohne Schließen-Knopf: Zurück schließt, ▲▼ blättern im Text
        AlertDialog.Builder(this)
            .setTitle(title.text)
            .setView(scroll)
            .show3d()
        scroll.requestFocus()
    }

    private fun formatDuration(secs: Long): String {
        val h = secs / 3600
        val m = (secs / 60) % 60
        return if (h > 0) "$h Std. $m Min." else "$m Min."
    }

    private fun formatTime(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
        else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }

    private fun updateButtons() {
        val pos = Store.position(this, profile, item)
        val hadFocus = currentFocus
        if (pos > 0) {
            btnResume.text = getString(R.string.info_resume, formatTime(pos))
            btnStart.text = getString(R.string.info_from_start)
            btnStart.visibility = View.VISIBLE
        } else {
            btnResume.text = getString(R.string.info_play)
            btnStart.visibility = View.GONE
        }
        val p = profile
        val fav = p != null && Store.favoriteKeys(this, p).contains(item.favKey)
        // Stern als Symbol in derselben Größe wie TV- und Download-Symbol (gefüllt/gelb = Favorit)
        btnFav.text = ""
        btnFav.contentDescription = getString(if (fav) R.string.info_fav_remove else R.string.info_fav_add)
        btnFav.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (fav) R.drawable.ic_star_filled else R.drawable.ic_star_outline, 0, 0, 0,
        )
        btnFav.visibility = if (p != null && !isLocal) View.VISIBLE else View.GONE
        if (hadFocus == null || hadFocus.visibility != View.VISIBLE) btnResume.requestFocus()
    }

    private fun play(fromStart: Boolean) {
        val q = queue ?: listOf(item)
        PlayerQueue.items = q
        PlayerQueue.index = q.indexOfFirst { it.favKey == item.favKey }.coerceAtLeast(0)
        PlayerQueue.fromStart = fromStart
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    private fun toggleFavorite() {
        val p = profile ?: return
        Store.toggleFavorite(this, p, item)
        updateButtons()
    }

    private fun castToTv() {
        val url = source?.streamUrl(item) ?: item.url
        if (url.isBlank()) return
        TvCast.cast(this, item.name, url, false, Store.position(this, profile, item))
    }
}
