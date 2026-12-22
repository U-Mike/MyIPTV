package de.myiptv.tv.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import de.myiptv.tv.ui.GlassToast as Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnNextLayout
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import de.myiptv.tv.R
import de.myiptv.tv.data.CATEGORY_ALL
import de.myiptv.tv.data.Category
import de.myiptv.tv.data.EpgEntry
import de.myiptv.tv.data.Kind
import de.myiptv.tv.data.PlayerQueue
import de.myiptv.tv.data.Profile
import de.myiptv.tv.data.Session
import de.myiptv.tv.data.Source
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.StreamItem
import de.myiptv.tv.data.Titles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

/**
 * Zweispaltige Übersicht: links Kategorien (bzw. Staffeln), rechts Sender/Filme/Serien/Episoden.
 * Der Modus kommt per Intent: LIVE, MOVIE, SERIES, FAV oder EPISODES.
 */
class BrowseActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(ScreenCompat.wrap(newBase))
    // 3D-Modus: Dialoge dieser Seite doppelt zeichnen
    override fun getSystemService(name: String): Any? =
        if (name == WINDOW_SERVICE) Stereo.windowManager(this, super.getSystemService(name)) else super.getSystemService(name)

    companion object {
        /** Sortierung nach Platz in Ranglisten (nur dort wählbar) */
        private const val SORT_RANK = 3
        private val TOP_CATEGORY = Regex("(?i)\\btop\\s*\\d+")
        private val RANK_NUMBER = Regex("^\\s*#?(\\d{1,3})\\s*[-.):|]")

        const val EXTRA_MODE = "mode"
        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ICON = "icon"
        const val MODE_FAV = "FAV"
        const val MODE_EPISODES = "EPISODES"

        /**
         * Vereinfachte Schreibweise für die Suche: klein, ohne Akzente/Umlaut-Punkte, ß → ss und ohne
         * Leer-, Binde- und Satzzeichen. So findet „Olsenbande“ auch „Die Olsen-Bande fährt nach Jütland“.
         */
        private fun simplify(s: String): String {
            val noAccents = Normalizer.normalize(s.lowercase(Locale.GERMAN).replace("ß", "ss"), Normalizer.Form.NFD)
            val sb = StringBuilder(noAccents.length)
            for (ch in noAccents) if (Character.isLetterOrDigit(ch)) sb.append(ch)
            return sb.toString()
        }

        /** Suchbegriff in Wörter zerlegen; jedes Wort muss irgendwo im Titel vorkommen (Reihenfolge egal). */
        private fun searchWords(q: String): List<String> =
            q.split(Regex("\\s+")).map { simplify(it) }.filter { it.isNotEmpty() }

        private fun matches(name: String, words: List<String>): Boolean {
            val n = simplify(name)
            return words.all { n.contains(it) }
        }

        /** Kategorien für Erwachsene – werden bei der Suche über alle Kategorien übersprungen. */
        internal val ADULT = Regex(
            "(?i)(\\bxxx\\b|\\badult|18\\s*\\+|\\+\\s*18|\\bporn|erotik|erotic|\\bsex\\b|hentai|erwachsen)",
        )
        private const val COLUMNS = 5
        private const val CAT_ADULT = "__adult_folder__"
        private const val CAT_BACK = "__adult_back__"
        private const val CAT_RECENT = "__recent__"
        private const val COLUMNS_WIDE = 6

        /** Genre-/Freigabe-Filter: für höchstens so viele Filme die Details nachladen */
        private const val DETAILS_MAX = 400

        fun formatEpg(list: List<EpgEntry>, withDescription: Boolean): String {
            if (list.isEmpty()) return "Keine Programmdaten verfügbar"
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            val now = System.currentTimeMillis()
            val sb = StringBuilder()
            for ((title, _, startMs, endMs) in list) {
                // ▶ = läuft gerade
                if (now in startMs until endMs) sb.append("▶ ")
                sb.append(fmt.format(Date(startMs))).append("–").append(fmt.format(Date(endMs)))
                    .append("  ").append(title).append('\n')
            }
            if (withDescription && list[0].description.isNotBlank()) {
                sb.append('\n').append(list[0].description)
            }
            return sb.toString().trim()
        }
    }

    private lateinit var source: Source
    private lateinit var profile: Profile
    private var mode = Kind.LIVE.name
    private var kind = Kind.LIVE
    private var seriesId = ""
    private var seasons: Map<String, List<StreamItem>> = emptyMap()
    private var rawCats: List<Category> = emptyList()
    /** Kategorie-ID → Originalname vom Anbieter (mit Länderkürzel) */
    private var fullCatNames: Map<String, String> = emptyMap()
    private var hidden: MutableSet<String> = HashSet()
    private var allItems: List<StreamItem> = emptyList()
    private var currentCat: Category? = null
    private var favKeys: MutableSet<String> = HashSet()
    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var epgJob: Job? = null
    private var ready = false

    /** Filme/Serien: nach Wahl einer Kategorie wird die Liste links ausgeblendet (Zurück holt sie wieder). */
    private var collapsible = false
    private var focusItemsOnLoad = false

    /** nach dem Entfernen eines Eintrags: diese Stelle (der nachrückende Eintrag) bekommt den Fokus */
    private var focusPosOnLoad = RecyclerView.NO_POSITION

    private class Indexed(val item: StreamItem, val simple: String)

    private var searchIndex: Deferred<List<Indexed>>? = null

    /** Lupe gedrückt, während die Suche noch läuft: Fokus auf den ersten Treffer, sobald er da ist. */
    private var focusResultsPending = false

    /** true, während das Suchfeld per Programm geleert wird */
    private var suppressFilter = false
    private lateinit var showCategoriesOnBack: OnBackPressedCallback

    /** true, solange der geschützte Erwachsenen-Ordner geöffnet ist */
    private var adultMode = false
    private lateinit var leaveAdultOnBack: OnBackPressedCallback

    /** true für Live-TV/Filme/Serien – nur dort gibt es ausblendbare Kategorien und die Suche über alles. */
    private val kindMode: Boolean get() = mode !in setOf(MODE_FAV, MODE_EPISODES)

    private lateinit var catAdapter: CategoryAdapter
    private lateinit var itemAdapter: ItemAdapter
    private lateinit var rvCategories: RecyclerView
    private lateinit var catPanel: View
    private lateinit var btnFilter: TextView
    private lateinit var btnSort: TextView

    /** 0 = zuletzt hinzugefügt/aktualisiert, 1 = Jahr (neueste zuerst) – bei Filmen und Serien */
    private var sortMode = 0

    /** schon gesehene Filme/Folgen (Haken auf dem Plakat) */
    private var watchedKeys: Set<String> = emptySet()

    /** Weiterschauen: Eintrag → Anteil schon gesehen */
    private var progressMap: Map<String, Float> = emptyMap()

    // zusätzliche Filter (null = alle)
    private var genreFilter: String? = null
    private var ageFilter: String? = null

    /** Überschrift oben links; zeigt während der Vorschau Titel und Angaben des Plakats im Fokus */
    private lateinit var titleView: TextView
    private var pageTitle: CharSequence = ""
    private var previewJob: Job? = null

    /** zuletzt mit OK geöffneter Eintrag – nach der Rückkehr bekommt er wieder den Fokus */
    private var lastOpenedPos = RecyclerView.NO_POSITION

    /** Aufnahme beginnt/endet → Senderliste neu zeichnen (roter Punkt), Fokus bleibt */
    private val recChanged = Runnable {
        if (::itemAdapter.isInitialized && itemAdapter.itemCount > 0) {
            itemAdapter.notifyItemRangeChanged(0, itemAdapter.itemCount)
        }
        updateRecCategories()
    }

    /** Kategorien mit aufgenommenem (rot) bzw. geplantem (gelb) Sender markieren (nur Live-TV), egal auf welchem Gerät */
    private fun updateRecCategories() {
        if (!::catAdapter.isInitialized) return
        val recUrl = LiveRecorder.active?.url
        val planUrls = RecordingPlans.urls(this)
        val foreign = if (kind == Kind.LIVE) RecShare.foreignUrls(this) else null
        if (foreign == null || (recUrl == null && planUrls.isEmpty() && foreign.isEmpty)) {
            catAdapter.setMarked(emptyMap())
            return
        }
        lifecycleScope.launch {
            val states = try {
                // „Alle“-Liste ist zwischengespeichert; Sender über ihre Adresse finden
                withContext(Dispatchers.Default) {
                    val out = HashMap<String, Int>()
                    for (it in source.items(Kind.LIVE, CATEGORY_ALL)) {
                        if (it.group.isBlank()) continue
                        val url = source.streamUrl(it)
                        var s = 0
                        if (url == recUrl || url in foreign.running) s = s or RecDots.REC
                        if (url in planUrls || url in foreign.planned) s = s or RecDots.PLAN
                        if (s != 0) out[it.group] = (out[it.group] ?: 0) or s
                    }
                    out
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
            catAdapter.setMarked(states)
        }
    }

    private var shareJob: Job? = null

    override fun onPause() {
        shareJob?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        LiveRecorder.removeListener(recChanged)
        super.onDestroy()
    }

    /** zuletzt angezeigte Liste vor dem Filtern – Grundlage für die Filterauswahl */
    private var shownUnfiltered: List<StreamItem> = emptyList()
    private var minRating = 0
    private lateinit var rvItems: RecyclerView
    private lateinit var progress: ProgressBar
    private lateinit var empty: TextView
    private lateinit var search: EditText
    private lateinit var epgTitle: TextView
    private lateinit var epgText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val src = Session.source(this)
        val prof = Store.activeProfile(this)
        if (src == null || prof == null) {
            finish()
            return
        }
        source = src
        profile = prof
        setContentView(R.layout.activity_browse)

        mode = intent.getStringExtra(EXTRA_MODE) ?: Kind.LIVE.name
        seriesId = intent.getStringExtra(EXTRA_SERIES_ID) ?: ""
        kind = runCatching { Kind.valueOf(mode) }.getOrDefault(Kind.LIVE)
        val poster = mode == Kind.MOVIE.name || mode == Kind.SERIES.name
        collapsible = poster
        val showEpg = mode == Kind.LIVE.name

        titleView = findViewById(R.id.title)
        titleView.text = intent.getStringExtra(EXTRA_TITLE) ?: when (mode) {
            Kind.LIVE.name -> "Live-TV"
            Kind.MOVIE.name -> "Filme"
            Kind.SERIES.name -> "Serien"
            MODE_FAV -> "Favoriten"
            else -> "Episoden"
        }
        rvCategories = findViewById(R.id.rvCategories)
        catPanel = findViewById(R.id.catPanel)
        btnFilter = findViewById(R.id.btnFilter)
        btnFilter.visibility = if (poster) View.VISIBLE else View.GONE
        btnFilter.setOnClickListener { showFilterDialog() }
        updateFilterLabel()
        btnSort = findViewById(R.id.btnSort)
        pageTitle = titleView.text
        when (mode) {
            Kind.MOVIE.name, Kind.SERIES.name -> {
                sortMode = Store.sortMode(this, kind)
                btnSort.visibility = View.VISIBLE
                btnSort.setOnClickListener { showSortDialog() }
                updateSortLabel()
            }
            // Live-TV: Kalendersymbol zwischen Suche und Zahnrad öffnet die Programmübersicht
            Kind.LIVE.name -> findViewById<View>(R.id.btnGuide).apply {
                visibility = View.VISIBLE
                setOnClickListener { startActivity(Intent(this@BrowseActivity, GuideActivity::class.java)) }
            }
        }
        if (mode == MODE_EPISODES) setupSeriesFavorite()
        findViewById<View>(R.id.btnManage).apply {
            visibility = if (kindMode) View.VISIBLE else View.GONE
            setOnClickListener { showCategoryChooser() }
        }
        rvItems = findViewById(R.id.rvItems)
        progress = findViewById(R.id.progress)
        empty = findViewById(R.id.empty)
        search = findViewById(R.id.search)
        epgTitle = findViewById(R.id.epgTitle)
        epgText = findViewById(R.id.epgText)
        findViewById<View>(R.id.epgPanel).visibility = if (showEpg) View.VISIBLE else View.GONE
        // 3D-Modus: Fenster links (und rechts bei Live-TV) abgedunkelt wie auf der Wetterseite (Himmel scheint sonst zu stark durch)
        if (Stereo.enabled(this)) {
            catPanel.setBackgroundResource(R.drawable.glass_panel_dark)
            findViewById<View>(R.id.epgPanel).setBackgroundResource(R.drawable.glass_panel_dark)
        }

        favKeys = Store.favoriteKeys(this, profile)
        loadWatchState()

        catAdapter = CategoryAdapter(
            onClick = { onCategoryClick(it) },
            onLongClick = { onCategoryLongClick(it) },
            onFocus = { onCategoryFocus(it) },
        )
        rvCategories.layoutManager = LinearLayoutManager(this)
        rvCategories.itemAnimator = null
        rvCategories.setHasFixedSize(true) // Größe hängt nicht vom Inhalt ab – spart Layout-Durchgänge
        rvCategories.adapter = catAdapter

        itemAdapter = ItemAdapter(
            poster,
            isFav = { favKeys.contains(it.favKey) },
            onClick = { item, pos ->
                lastOpenedPos = pos
                openItem(item)
            },
            onLongClick = { item, _ -> onItemLongClick(item) },
            onFocus = { item -> if (showEpg) loadEpg(item) else schedulePreview(item) },
            isWatched = { watchedKeys.contains(it.favKey) },
            progressOf = { progressMap[it.favKey] },
            recState = { item ->
                if (item.kind != Kind.LIVE || RecDots.anyState(this) == 0) 0
                else RecDots.stateOf(this, listOf(source.streamUrl(item)))
            },
        )
        // Aufnahme beginnt/endet: roten Punkt in der Senderliste auffrischen
        LiveRecorder.addListener(recChanged)
        rvItems.layoutManager = if (poster) GridLayoutManager(this, COLUMNS) else LinearLayoutManager(this)
        // zuerst angemeldet = geringere Priorität: erst kommt die Kategorieliste zurück, dann geht es aus dem Ordner
        leaveAdultOnBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = leaveAdultFolder()
        }
        onBackPressedDispatcher.addCallback(this, leaveAdultOnBack)
        // Filme/Serien: ► aus der Kategorieliste blendet sie aus (mehr Platz für die Plakate).
        // Zurück oder ◄ am linken Rand holt sie wieder; bei sichtbarer Liste verlässt Zurück die Seite.
        showCategoriesOnBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = showCategoryList()
        }
        onBackPressedDispatcher.addCallback(this, showCategoriesOnBack)
        // Zurück aus der Liste (Sender/Episoden …) bei sichtbarer Kategorieliste: erst auf die gewählte
        // Kategorie bzw. Staffel, erst von dort verlässt Zurück die Seite (Nutzerwunsch 16.12.2026)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val f = currentFocus
                val inItems = f != null && (f === rvItems || f.parent === rvItems)
                if (inItems && catPanel.visibility == View.VISIBLE && focusSelectedCategory()) return
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
        rvItems.itemAnimator = null
        rvItems.setHasFixedSize(true)
        rvItems.adapter = itemAdapter
        // Plakat-Raster: Kachelhöhe = halbe Rasterhöhe, damit immer genau zwei ganze Reihen zu sehen sind
        val margin = (4 * resources.displayMetrics.density).toInt()
        rvItems.addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top == oldBottom - oldTop) return@addOnLayoutChangeListener
            val h = (bottom - top - v.paddingTop - v.paddingBottom) / 2 - 2 * margin
            if (h > 0 && h != itemAdapter.rowHeight) {
                itemAdapter.rowHeight = h
                v.post { itemAdapter.refreshAll() }
            }
        }

        // Die Tastatur soll nur erscheinen, wenn man das Suchfeld ausdrücklich mit OK anwählt –
        // nicht schon beim Öffnen der Seite oder beim bloßen Darüberwandern mit dem Fokus.
        // (Im Layout ist das Feld zunächst nicht fokussierbar; siehe enableTopControls().)
        search.showSoftInputOnFocus = false
        // Beim Öffnen soll der Fokus gleich auf „Alle“ stehen (Nutzerwunsch 18.12.2026). Bis die Kategorien da sind,
        // nehmen daher auch die Knöpfe oben keinen Fokus an – sonst gab Android ihn beim Öffnen dem ersten davon
        // (Live-TV: Kalendersymbol, Filme/Serien: „Sortieren“, Episoden: „Favorit“), und er sprang erst nach dem
        // Laden auf „Alle“. So bekommt die noch leere Kategorieliste den Anfangsfokus (unsichtbar) und gibt ihn an
        // „Alle“ weiter, sobald die Einträge stehen. Freigabe in enableTopControls().
        for (v in topButtons()) v.isFocusable = false
        search.setOnClickListener {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(search, 0)
        }
        search.doAfterTextChanged { if (!suppressFilter) applyFilter() }
        // Lupe/Enter auf der Tastatur: Tastatur schließen und zu den Treffern springen
        search.setOnEditorActionListener { _, _, _ ->
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(search.windowToken, 0)
            // läuft die Suche noch, springt der Fokus, sobald die Treffer da sind
            if (searchJob?.isActive == true) focusResultsPending = true else focusFirstItem()
            true
        }

        ready = true
        loadCategories()
    }

    /**
     * ▲▼ in den beiden Listen selbst steuern. Beim schnellen Blättern ist der nächste Eintrag oft noch
     * nicht aufgebaut – die normale Fokus-Suche sprang dann in die Nachbarliste. Hier bleibt der Fokus
     * immer in seiner Liste. ▲ auf der obersten Kategorie springt in die Suche (nicht auf das Zahnrad).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val up = event.keyCode == KeyEvent.KEYCODE_DPAD_UP
        val down = event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        if (!ready || event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        val focused = currentFocus ?: return super.dispatchKeyEvent(event)
        // ⏩ ⏪ (Fire-TV-Fernbedienung): in der Liste seitenweise blättern
        val ff = event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        if (ff || event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
            val rv = when {
                focused.parent === rvItems -> rvItems
                focused.parent === rvCategories -> rvCategories
                else -> null
            } ?: return true
            val pos = rv.getChildAdapterPosition(focused)
            val count = rv.adapter?.itemCount ?: 0
            if (pos != RecyclerView.NO_POSITION && count > 0) {
                val span = (rv.layoutManager as? GridLayoutManager)?.spanCount ?: 1
                val step = if (span > 1) span * 3 else 8
                moveFocus(rv, (pos + if (ff) step else -step).coerceIn(0, count - 1))
            }
            return true
        }
        // ◄ vom linken Knopf oben (Sortieren bzw. Filter): in die Suche (ist die Kategoriespalte ausgeblendet,
        // kommt sie dazu wieder)
        val leftButton = if (btnSort.visibility == View.VISIBLE) btnSort else btnFilter
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && focused === leftButton && search.isFocusable) {
            if (event.repeatCount == 0) {
                if (catPanel.visibility != View.VISIBLE) showCategoryList()
                search.post { search.requestFocus() }
            }
            return true
        }
        // ◄ aus der Liste (linke Spalte) bei sichtbarer Kategorieliste: auf die gewählte Kategorie/Staffel,
        // nicht auf die, die zufällig auf gleicher Höhe steht (Nutzerwunsch 16.12.2026)
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && catPanel.visibility == View.VISIBLE &&
            focused.parent === rvItems
        ) {
            val pos = rvItems.getChildAdapterPosition(focused)
            val span = (rvItems.layoutManager as? GridLayoutManager)?.spanCount ?: 1
            if (pos != RecyclerView.NO_POSITION && pos % span == 0) {
                if (event.repeatCount > 0 || focusSelectedCategory()) return true
            }
        }
        // ◄ in der linken Spalte des Rasters holt die ausgeblendete Kategorieliste zurück
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && collapsible && catPanel.visibility != View.VISIBLE &&
            (focused.parent === rvItems || focused === rvItems)
        ) {
            // leere Liste: der Fokus liegt auf dem Raster selbst
            val pos = if (focused === rvItems) 0 else rvItems.getChildAdapterPosition(focused)
            val span = (rvItems.layoutManager as? GridLayoutManager)?.spanCount ?: 1
            if (pos != RecyclerView.NO_POSITION && pos % span == 0) {
                if (event.repeatCount == 0) showCategoryList()
                return true
            }
        }
        // ► aus der Kategorieliste: Liste ausblenden und zu den Plakaten wechseln
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && collapsible && focused.parent === rvCategories) {
            if (event.repeatCount == 0) {
                loadFocusedCategoryNow()
                hideCategoryList()
            }
            return true
        }
        // ► aus der Kategorieliste (Live-TV, Favoriten): immer auf den ersten Eintrag (Nutzerwunsch 16.12.2026)
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && focused.parent === rvCategories) {
            if (event.repeatCount == 0) {
                loadFocusedCategoryNow()
                if (loadJob?.isActive == true) {
                    focusItemsOnLoad = true
                    rvItems.requestFocus() // bis die Liste da ist
                } else if (itemAdapter.itemCount > 0) focusItemAt(0)
                else return super.dispatchKeyEvent(event)
            }
            return true
        }
        if (!(up || down)) return super.dispatchKeyEvent(event)
        if (focused.parent === rvCategories) {
            val pos = rvCategories.getChildAdapterPosition(focused)
            if (pos == RecyclerView.NO_POSITION) return true
            if (up && pos == 0) {
                // Live-TV: zuerst das Kalendersymbol (Programmübersicht), sonst die Suche
                val guide = findViewById<View>(R.id.btnGuide)
                if (guide.visibility == View.VISIBLE) guide.requestFocus()
                else if (search.isFocusable) search.requestFocus()
                return true
            }
            val target = pos + if (up) -1 else 1
            if (target < catAdapter.itemCount) moveFocus(rvCategories, target)
            return true
        }
        if (focused.parent === rvItems) {
            val pos = rvItems.getChildAdapterPosition(focused)
            val count = itemAdapter.itemCount
            if (pos == RecyclerView.NO_POSITION || count == 0) return true
            val span = (rvItems.layoutManager as? GridLayoutManager)?.spanCount ?: 1
            if (up) {
                // oberste Reihe: zu den Knöpfen oben (Programm/Sortieren bzw. Filter)
                if (pos < span) {
                    val top = listOf(btnSort, btnFilter).firstOrNull { it.visibility == View.VISIBLE }
                    if (top != null) top.requestFocus() else return super.dispatchKeyEvent(event)
                    return true
                }
                moveFocus(rvItems, pos - span)
            } else {
                val lastRowStart = (count - 1) / span * span
                if (pos < lastRowStart) moveFocus(rvItems, minOf(pos + span, count - 1))
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun moveFocus(rv: RecyclerView, target: Int) {
        val lm = rv.layoutManager ?: return
        val view = lm.findViewByPosition(target)
        if (view != null) {
            view.requestFocus()
            return
        }
        rv.scrollToPosition(target)
        rv.doOnNextLayout { lm.findViewByPosition(target)?.requestFocus() }
    }

    override fun onResume() {
        super.onResume()
        updateRecCategories()
        if (kind == Kind.LIVE || mode == MODE_FAV) {
            // Aufnahmen der anderen Geräte nachladen; kommt etwas Neues, meldet es [recChanged]
            RecShare.start(this)
            shareJob?.cancel()
            shareJob = lifecycleScope.launch {
                while (true) {
                    RecShare.refreshAsync(this@BrowseActivity, 60_000L)
                    delay(2 * 60_000L)
                }
            }
        }
        if (!ready) return
        // nach einem Film: Haken und Fortschritt auf den Plakaten auffrischen – an Ort und Stelle, damit der
        // Fokus auf dem Film bleibt, der gerade geöffnet war (ein komplettes Neuaufbauen würde ihn verlieren)
        loadWatchState()
        val f = currentFocus
        val pos = if (f != null && f.parent === rvItems) rvItems.getChildAdapterPosition(f) else lastOpenedPos
        if (itemAdapter.itemCount > 0) itemAdapter.notifyItemRangeChanged(0, itemAdapter.itemCount)
        if (pos in 0 until itemAdapter.itemCount) {
            rvItems.post { (rvItems.layoutManager?.findViewByPosition(pos) ?: return@post).requestFocus() }
        }
        // In der Favoritenliste kann sich nach der Rückkehr etwas geändert haben – neu laden.
        val cat = currentCat
        if (mode == MODE_FAV && cat != null) {
            favKeys = Store.favoriteKeys(this, profile)
            selectCategory(cat)
        }
        // nach einem Film steht er in „Zuletzt“ oben
        if (cat?.id == CAT_RECENT) selectCategory(cat)
    }

    private fun loadWatchState() {
        watchedKeys = Store.watchedKeys(this, profile)
        progressMap = Store.continueList(this, profile)
            .filter { it.duration > 0 }
            .associate { it.item.favKey to it.position.toFloat() / it.duration }
    }

    // ---- Vorschau: Jahr, Länge, Genre, Freigabe, wenn der Fokus kurz auf einem Plakat bleibt ----

    /**
     * Sofort anzeigen, was schon bekannt ist (Titel, Jahr, gespeicherte Angaben). Fehlen Laufzeit oder Genre,
     * werden sie kurz danach beim Anbieter geholt und ergänzt – erst nach einer kleinen Pause, damit beim
     * schnellen Blättern nicht für jedes Plakat eine Anfrage rausgeht.
     */
    private fun schedulePreview(item: StreamItem) {
        previewJob?.cancel()
        if (!itemAdapter.poster) return
        val known = source.knownInfo(item)
        showPreview(item, known)
        if (known != null && known.durationSecs > 0 && known.genre.isNotBlank()) return
        previewJob = lifecycleScope.launch {
            delay(300.milliseconds)
            val q = try {
                source.quickInfo(item)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (q != null) showPreview(item, q)
        }
    }

    private fun showPreview(item: StreamItem, q: de.myiptv.tv.data.QuickInfo?) {
        run {
            val parts = ArrayList<String>()
            val year = q?.year?.ifBlank { null } ?: item.releaseYear.takeIf { it > 0 }?.toString()
            year?.let { parts += it }
            q?.durationSecs?.takeIf { it > 0 }?.let { s ->
                val h = s / 3600
                val m = (s / 60) % 60
                parts += if (h > 0) "$h Std. $m Min." else "$m Min."
            }
            q?.genre?.takeIf { it.isNotBlank() }?.let { parts += it }
            q?.age?.takeIf { it.isNotBlank() }?.let { parts += it }
            // groß der Titel, dahinter kleiner und gedimmt die Angaben (soweit schon bekannt)
            val sb = android.text.SpannableStringBuilder(item.displayName).append("     ")
            val start = sb.length
            sb.append(parts.joinToString("  ·  "))
            sb.setSpan(android.text.style.RelativeSizeSpan(0.72f), start, sb.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(android.text.style.ForegroundColorSpan(0xFFB8C2D0.toInt()), start, sb.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.NORMAL), start, sb.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            titleView.text = sb
        }
    }

    private fun hidePreview() {
        previewJob?.cancel()
        if (titleView.text != pageTitle) titleView.text = pageTitle
    }

    /** Knöpfe oben: Sortieren und Filter bzw. Favorit (rechts), Kalender (Live-TV) und Zahnrad (über den Kategorien) */
    private fun topButtons(): List<View> =
        listOf(btnSort, btnFilter, findViewById<View>(R.id.btnGuide), findViewById<View>(R.id.btnManage))

    /**
     * Suchfeld und Knöpfe oben dürfen den Fokus bekommen (nach dem Laden der Kategorien). Per post: läuft erst nach
     * dem Layout der Kategorieliste – der Fokus steht dann schon auf „Alle“. Kamen die Kategorien noch vor dem
     * ersten Bild, läuft es erst, nachdem Android den Anfangsfokus vergeben hat (sonst bekäme ihn wieder ein Knopf).
     */
    private fun enableTopControls() {
        rvCategories.post {
            search.isFocusable = true
            search.isFocusableInTouchMode = true
            for (v in topButtons()) v.isFocusable = true
        }
    }

    private fun loadCategories() {
        progress.visibility = View.VISIBLE
        empty.visibility = View.GONE
        lifecycleScope.launch {
            try {
                rawCats = when (mode) {
                    MODE_FAV -> listOf(
                        Category(Kind.LIVE.name, "Live-TV"),
                        Category(Kind.MOVIE.name, "Filme"),
                        Category(Kind.SERIES.name, "Serien")
                    )
                    MODE_EPISODES -> {
                        seasons = source.episodes(seriesId)
                        seasons.keys.map { Category(it, if (it == "0") "Specials" else "Staffel $it") }
                    }
                    // Filme/Serien: Kürzel wie „(V|DE)“ vor dem Kategorienamen ausblenden, die Jahreszahl bleibt
                    else -> source.categories(kind).also { list ->
                        // vollen Namen (mit Länderkürzel) für die Auswahl „Sichtbare Kategorien“ merken
                        fullCatNames = list.associate { it.id to it.name }
                    }.map {
                        it.copy(name = if (kind == Kind.LIVE) Titles.stripCountry(it.name) else Titles.stripPrefix(it.name))
                    }
                }
                if (kindMode) hidden = Store.hiddenCategories(this@BrowseActivity, profile, kind)
                if (rawCats.isEmpty()) {
                    progress.visibility = View.GONE
                    showEmpty("Keine Inhalte gefunden")
                } else {
                    refreshCategories()
                    preloadSearch()
                    // Live-TV: Programmübersicht (Sport-Reiter) im Hintergrund vorladen
                    if (kind == Kind.LIVE && mode == Kind.LIVE.name) GuideActivity.preload(this@BrowseActivity)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                progress.visibility = View.GONE
                showEmpty("Fehler beim Laden:\n" + (e.message ?: e.javaClass.simpleName))
            }
            enableTopControls()
        }
    }

    private fun selectCategory(cat: Category) {
        currentCat = cat
        // Filme/Serien: die für diese Kategorie zuletzt gewählte Sortierung
        if (mode == Kind.MOVIE.name || mode == Kind.SERIES.name) {
            // Ranglisten („IMDb Top 50“ …) beginnen immer mit Platz 1
            sortMode = if (isRanked(cat)) SORT_RANK else Store.categorySort(this, kind, cat.id).coerceAtMost(2)
            updateSortLabel()
        }
        loadJob?.cancel()
        // Favoriten: Filme und Serien als große Plakate wie in ihren Ordnern, Live-TV als Zeilen
        if (mode == MODE_FAV) {
            val wantPoster = cat.id != Kind.LIVE.name
            if (itemAdapter.poster != wantPoster) {
                itemAdapter.submit(emptyList())
                itemAdapter.poster = wantPoster
                rvItems.layoutManager =
                    if (wantPoster) GridLayoutManager(this, COLUMNS) else LinearLayoutManager(this)
            }
        }
        progress.visibility = View.VISIBLE
        empty.visibility = View.GONE
        loadJob = lifecycleScope.launch {
            try {
                allItems = when (mode) {
                    MODE_FAV -> Store.favorites(this@BrowseActivity, profile).filter { it.kind.name == cat.id }
                    MODE_EPISODES -> seasons[cat.id] ?: emptyList()
                    else -> if (cat.id == CAT_RECENT) recentItems() else {
                        val list = source.items(kind, cat.id)
                        // "Alle" zeigt nichts aus ausgeblendeten Kategorien und keine Erwachseneninhalte
                        if (cat.id == CATEGORY_ALL) {
                            val excluded = HashSet(hidden)
                            adultCategories().mapTo(excluded) { it.id }
                            list.filter { !it.adult && it.group !in excluded }
                        } else {
                            list
                        }
                    }
                }
                progress.visibility = View.GONE
                applyFilter()
                if (focusPosOnLoad != RecyclerView.NO_POSITION) {
                    val target = focusPosOnLoad.coerceAtMost(itemAdapter.itemCount - 1)
                    focusPosOnLoad = RecyclerView.NO_POSITION
                    if (target >= 0) focusItemAt(target) else rvCategories.requestFocus()
                } else if (focusItemsOnLoad) {
                    focusItemsOnLoad = false
                    if (itemAdapter.itemCount > 0) focusItemAt(0) else rvItems.post { rvItems.requestFocus() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                progress.visibility = View.GONE
                allItems = emptyList()
                itemAdapter.submit(emptyList())
                showEmpty("Fehler beim Laden:\n" + (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    /**
     * Ohne Suchtext: Inhalt der gewählten Kategorie.
     * Mit Suchtext (ab 2 Zeichen) in Live-TV/Filme/Serien: Treffer aus allen Unterkategorien dieses Bereichs,
     * die nicht ausgeblendet sind – Erotik-/Erwachsenenangebote ausgenommen.
     */
    private fun applyFilter() {
        val q = search.text.toString().trim()
        searchJob?.cancel()
        val words = searchWords(q)
        if (q.length >= 2 && kindMode && words.isNotEmpty()) {
            // nur sichtbare, nicht-erotische Unterkategorien (ohne den Sammeleintrag „Alle“)
            val cats = rawCats.filter {
                it.id != CATEGORY_ALL && it.id !in hidden && !ADULT.containsMatchIn(it.name)
            }
            val allowed = cats.mapTo(HashSet()) { it.id }
            searchJob = lifecycleScope.launch {
                delay(400.milliseconds) // kurz warten, bis nicht mehr getippt wird
                progress.visibility = View.VISIBLE
                // schneller Weg: fertiger Suchindex über die Gesamtliste (wird beim Öffnen der Seite vorgeladen)
                val index = ensureSearchIndex().await()
                val result = if (index.isNotEmpty()) {
                    withContext(Dispatchers.Default) {
                        index.asSequence()
                            .filter { e ->
                                !e.item.adult && e.item.group in allowed && words.all { e.simple.contains(it) }
                            }
                            .map { it.item }
                            .distinctBy { it.favKey }
                            .toList()
                    }
                } else {
                    // Anbieter liefert keine Gesamtliste: Kategorien einzeln laden
                    val pool = try {
                        searchPool(cats)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        allItems
                    }
                    withContext(Dispatchers.Default) {
                        pool.asSequence()
                            .filter { !it.adult && matches(it.name, words) }
                            .distinctBy { it.favKey }
                            .toList()
                    }
                }
                progress.visibility = View.GONE
                showItems(result)
            }
        } else {
            if (loadJob?.isActive != true) progress.visibility = View.GONE
            showItems(if (words.isEmpty()) allItems else allItems.filter { matches(it.name, words) })
        }
    }

    /**
     * Suchindex über die Gesamtliste dieses Bereichs: jeder Eintrag mit seiner vereinfachten Schreibweise.
     * Wird einmal gebaut und wiederverwendet – so muss nicht bei jedem Tastendruck alles neu umgerechnet werden.
     * Leer, wenn der Anbieter keine Gesamtliste liefert.
     */
    private fun ensureSearchIndex(): Deferred<List<Indexed>> {
        searchIndex?.let { return it }
        val job = lifecycleScope.async {
            val all = try {
                source.items(kind, CATEGORY_ALL)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            withContext(Dispatchers.Default) { all.map { Indexed(it, simplify(it.name)) } }
        }
        searchIndex = job
        return job
    }

    /**
     * Beim Öffnen der Seite: Suchindex schon im Hintergrund aufbauen. Kam die Liste nur aus dem
     * Zwischenspeicher auf dem Gerät, wird sie danach frisch vom Anbieter geholt und der Index erneuert.
     */
    private fun preloadSearch() {
        if (!kindMode) return
        lifecycleScope.launch {
            val first = ensureSearchIndex()
            first.await()
            val refreshed = try {
                source.refreshAll(kind)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (refreshed && searchIndex === first) {
                searchIndex = null
                ensureSearchIndex().start()
            }
        }
    }

    /** Ausweichweg ohne Gesamtliste: die Kategorien einzeln laden (höchstens 4 gleichzeitig). */
    private suspend fun searchPool(cats: List<Category>): List<StreamItem> {
        val gate = Semaphore(4)
        return coroutineScope {
            cats.map { c ->
                async {
                    gate.withPermit {
                        runCatching { source.items(kind, c.id) }.getOrElse {
                            if (it is CancellationException) throw it
                            emptyList()
                        }
                    }
                }
            }.awaitAll().flatten()
        }
    }

    private fun showItems(unfiltered: List<StreamItem>) {
        hidePreview()
        lastOpenedPos = RecyclerView.NO_POSITION // neue Liste – die alte Position gilt nicht mehr
        shownUnfiltered = unfiltered
        val filtered = if (filterActive) unfiltered.filter { passesFilter(it) } else unfiltered
        val list = sorted(filtered)
        itemAdapter.submit(list)
        rvItems.scrollToPosition(0)
        if (focusResultsPending) {
            focusResultsPending = false
            if (list.isNotEmpty()) {
                rvItems.doOnNextLayout { rvItems.layoutManager?.findViewByPosition(0)?.requestFocus() }
            }
        }
        when {
            list.isNotEmpty() -> empty.visibility = View.GONE
            unfiltered.isNotEmpty() -> showEmpty("Kein Eintrag passt zum Filter")
            else -> showEmpty("Keine Einträge")
        }
    }

    /** Eintrag an Stelle [pos] fokussieren (vorher hinscrollen, falls er nicht zu sehen ist) */
    private fun focusItemAt(pos: Int) {
        rvItems.scrollToPosition(pos)
        rvItems.post {
            val v = rvItems.layoutManager?.findViewByPosition(pos)
            if (v != null) v.requestFocus()
            else rvItems.doOnNextLayout { rvItems.layoutManager?.findViewByPosition(pos)?.requestFocus() }
        }
    }

    private fun focusFirstItem() {
        if (itemAdapter.itemCount == 0) return
        val first = rvItems.layoutManager?.findViewByPosition(0)
        if (first != null) first.requestFocus()
        else rvItems.doOnNextLayout { rvItems.layoutManager?.findViewByPosition(0)?.requestFocus() }
    }

    // ---- Sortierung (Filme) ----

    /** Rangliste wie „IMDb Top 50“ / „IMDb Top 50 Western“ (Titel beginnen mit „1- “, „2- “ …) */
    private fun isRanked(cat: Category) = TOP_CATEGORY.containsMatchIn(cat.name)

    /** Platznummer vorn im Titel, ohne = ans Ende */
    private fun rankOf(item: StreamItem): Int =
        RANK_NUMBER.find(item.displayName)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE

    private fun sorted(list: List<StreamItem>): List<StreamItem> = when {
        mode != Kind.MOVIE.name && mode != Kind.SERIES.name -> list
        // „Zuletzt“ bleibt in der Reihenfolge, in der geschaut wurde
        currentCat?.id == CAT_RECENT && search.text.isNullOrBlank() -> list
        // neuestes Jahr zuerst, gleiches Jahr: zuletzt hinzugefügte zuerst; ohne Jahr ans Ende
        // Rangliste: „1- …“, „2- …“ … der Reihe nach, Titel ohne Platz ans Ende
        sortMode == SORT_RANK -> list.sortedBy { rankOf(it) }
        sortMode == 1 -> list.sortedWith(compareByDescending<StreamItem> { it.releaseYear }.thenByDescending { it.added })
        // A–Z nach dem angezeigten Titel (deutsche Regeln: Ä bei A, Groß-/Kleinschreibung egal)
        sortMode == 2 -> {
            val collator = java.text.Collator.getInstance(Locale.GERMANY).apply { strength = java.text.Collator.PRIMARY }
            list.sortedWith { a, b -> collator.compare(a.displayName, b.displayName) }
        }
        else -> list.sortedByDescending { it.added }
    }

    /** Serien: „added“ ist dort der Zeitpunkt der letzten neuen Folge */
    private val recentLabel: String
        get() = if (kind == Kind.SERIES) "Neue Folgen zuerst" else "Zuletzt hinzugefügt"

    private fun updateSortLabel() {
        btnSort.text = when (sortMode) {
            1 -> "⇅ Jahr"
            2 -> "⇅ A–Z"
            SORT_RANK -> "⇅ Platz"
            else -> "⇅ $recentLabel"
        }
    }

    private fun showSortDialog() {
        val ranked = currentCat?.let { isRanked(it) } == true
        val labels = mutableListOf<CharSequence>(recentLabel, "Jahr (neueste zuerst)", "Alphabetisch (A–Z)")
        if (ranked) labels += "Platz (1, 2, 3 …)"
        AlertDialog.Builder(this)
            .setTitle("Sortieren")
            .setSingleChoiceItems(labels.toTypedArray(), sortMode.coerceIn(0, labels.size - 1)) { d, which ->
                sortMode = which
                // jede Kategorie merkt sich ihre Sortierung; neue Kategorien starten mit der zuletzt gewählten
                // („Platz“ gibt es nur in Ranglisten – nicht als Vorgabe für andere Kategorien)
                if (which != SORT_RANK) {
                    Store.setSortMode(this, kind, which)
                    currentCat?.let { Store.setCategorySort(this, kind, it.id, which) }
                }
                d.dismiss()
                updateSortLabel()
                showItems(shownUnfiltered)
            }
            .show3d()
    }

    // ---- Filter: Bewertung, Genre, Altersfreigabe ----

    private val filterActive: Boolean get() = minRating > 0 || genreFilter != null || ageFilter != null

    private fun genresOf(raw: String): List<String> =
        raw.split(',', '/', '|', ';', '&').map { it.trim() }.filter { it.length > 1 }

    private fun passesFilter(item: StreamItem): Boolean {
        if (minRating > 0 && (item.rating.replace(',', '.').toDoubleOrNull() ?: 0.0) < minRating) return false
        if (genreFilter == null && ageFilter == null) return true
        val q = source.knownInfo(item) ?: return false
        genreFilter?.let { g -> if (genresOf(q.genre).none { it.equals(g, ignoreCase = true) }) return false }
        ageFilter?.let { a -> if (!q.age.equals(a, ignoreCase = true)) return false }
        return true
    }

    private fun updateFilterLabel() {
        val parts = ArrayList<String>()
        if (minRating > 0) parts += "★ ab $minRating"
        genreFilter?.let { parts += it }
        ageFilter?.let { parts += it }
        btnFilter.text = if (parts.isEmpty()) "▽ Filter" else "▼ " + parts.joinToString(" · ")
    }

    private fun filterChanged() {
        updateFilterLabel()
        showItems(shownUnfiltered)
    }

    /** Filter-Menü: Bewertung, Genre, (bei Filmen) Altersfreigabe, Zurücksetzen */
    private fun showFilterDialog() {
        val entries = ArrayList<Pair<String, () -> Unit>>()
        entries += ("Bewertung: " + if (minRating > 0) "★ ab $minRating" else "Alle") to { showRatingDialog() }
        entries += ("Genre: " + (genreFilter ?: "Alle")) to { withDetails { showGenreDialog() } }
        if (kind == Kind.MOVIE) entries += ("Altersfreigabe: " + (ageFilter ?: "Alle")) to { withDetails { showAgeDialog() } }
        if (filterActive) entries += "Filter zurücksetzen" to {
            minRating = 0
            genreFilter = null
            ageFilter = null
            filterChanged()
        }
        AlertDialog.Builder(this)
            .setTitle("Filter")
            .setItems(entries.map { it.first }.toTypedArray()) { _, which -> entries[which].second() }
            .show3d()
    }

    /**
     * Genre und Freigabe stehen bei Filmen nur in den Details. Fehlende werden für die angezeigten Filme
     * (höchstens [DETAILS_MAX], in der angezeigten Reihenfolge) beim Anbieter geholt und auf dem Gerät gemerkt.
     */
    private fun withDetails(then: () -> Unit) {
        val missing = sorted(shownUnfiltered).take(DETAILS_MAX).filter {
            !it.folder && it.kind == Kind.MOVIE && source.knownInfo(it)?.genre.isNullOrBlank()
        }
        if (missing.isEmpty()) {
            then()
            return
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = missing.size
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Lade Genres und Freigaben …")
            .setView(bar)
            .setNegativeButton("Abbrechen", null)
            .create()
        val job = lifecycleScope.launch {
            val gate = Semaphore(6)
            var done = 0
            coroutineScope {
                for (item in missing) launch {
                    gate.withPermit {
                        try {
                            source.quickInfo(item)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                    done++
                    bar.progress = done
                }
            }
            dialog.dismiss()
            then()
        }
        dialog.setOnCancelListener { job.cancel() }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                job.cancel()
                dialog.dismiss()
            }
        }
        dialog.show3d()
    }

    private fun showGenreDialog() {
        val counts = HashMap<String, Int>()
        for (item in shownUnfiltered) {
            val g = source.knownInfo(item)?.genre ?: continue
            for (name in genresOf(g)) {
                val key = counts.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        if (counts.isEmpty()) {
            Toast.makeText(this, "Der Anbieter liefert hier keine Genres", Toast.LENGTH_SHORT).show()
            return
        }
        val genres = counts.entries.sortedByDescending { it.value }.map { it.key }
        val labels = listOf("Alle") + genres.map { "$it  (${counts[it]})" }
        AlertDialog.Builder(this)
            .setTitle("Genre")
            .setSingleChoiceItems(labels.toTypedArray(), genres.indexOf(genreFilter) + 1) { d, which ->
                genreFilter = if (which == 0) null else genres[which - 1]
                d.dismiss()
                filterChanged()
            }
            .show3d()
    }

    private fun showAgeDialog() {
        val counts = HashMap<String, Int>()
        for (item in shownUnfiltered) {
            val a = source.knownInfo(item)?.age?.takeIf { it.isNotBlank() } ?: continue
            counts[a] = (counts[a] ?: 0) + 1
        }
        if (counts.isEmpty()) {
            Toast.makeText(this, "Der Anbieter liefert hier keine Altersfreigaben", Toast.LENGTH_SHORT).show()
            return
        }
        // FSK nach Alter sortiert, andere Angaben dahinter
        val ages = counts.keys.sortedWith(compareBy({ it.filter(Char::isDigit).toIntOrNull() ?: 99 }, { it }))
        val labels = listOf("Alle") + ages.map { "$it  (${counts[it]})" }
        AlertDialog.Builder(this)
            .setTitle("Altersfreigabe")
            .setSingleChoiceItems(labels.toTypedArray(), ages.indexOf(ageFilter) + 1) { d, which ->
                ageFilter = if (which == 0) null else ages[which - 1]
                d.dismiss()
                filterChanged()
            }
            .show3d()
    }

    private fun showRatingDialog() {
        val steps = intArrayOf(0, 5, 6, 7, 8, 9)
        val labels = Array<CharSequence>(steps.size) { if (steps[it] == 0) "Alle" else "★ ab ${steps[it]}" }
        AlertDialog.Builder(this)
            .setTitle("Filter: Bewertung")
            .setSingleChoiceItems(labels, steps.indexOf(minRating).coerceAtLeast(0)) { d, which ->
                minRating = steps[which]
                d.dismiss()
                filterChanged()
            }
            .show3d()
    }

    private fun showEmpty(text: String) {
        empty.text = text
        empty.visibility = View.VISIBLE
    }

    private fun openItem(item: StreamItem) {
        if (item.folder) {
            startActivity(
                Intent(this, BrowseActivity::class.java)
                    .putExtra(EXTRA_MODE, MODE_EPISODES)
                    .putExtra(EXTRA_SERIES_ID, item.id)
                    .putExtra(EXTRA_TITLE, item.displayName)
                    .putExtra(EXTRA_ICON, item.icon)
            )
            return
        }
        // Episoden: ebenfalls erst die Übersicht (Fortsetzen, Speichern, Übertragen); die Staffel bleibt
        // als Warteschlange erhalten, damit danach automatisch die nächste Folge läuft.
        if (mode == MODE_EPISODES) {
            val queue = itemAdapter.data.filter { !it.folder }
            MovieInfoActivity.open(this, item, queue)
            return
        }
        // Filme zuerst auf die Infoseite (Inhalt, Bilder, Fortsetzen / Von vorn)
        if (item.kind == Kind.MOVIE) {
            MovieInfoActivity.open(this, item)
            return
        }
        // Live-TV und Episoden bekommen die ganze Liste (Zappen bzw. nächste Folge).
        val queue = itemAdapter.data.filter { !it.folder && it.kind == item.kind }
        PlayerQueue.items = queue
        PlayerQueue.index = queue.indexOf(item).coerceAtLeast(0)
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    // ---- Kategorien aus-/einblenden ----

    /** Kategorien mit Erotik-/Erwachseneninhalt – sie liegen im geschützten Ordner am Ende der Liste. */
    private fun adultCategories(): List<Category> =
        if (!kindMode) emptyList()
        else rawCats.filter { it.id != CATEGORY_ALL && ADULT.containsMatchIn(it.name) }

    /**
     * Reihenfolge: „Alle“ ganz oben, dann die sichtbaren Kategorien, ganz unten der Erwachsenen-Ordner.
     * Im geöffneten Ordner: „Zurück“ und nur dessen Kategorien.
     */
    private fun displayCategories(): List<Category> {
        if (!kindMode) return rawCats
        val adult = adultCategories()
        if (adultMode) return listOf(Category(CAT_BACK, "←  Zurück")) + adult
        val adultIds = adult.mapTo(HashSet()) { it.id }
        val out = ArrayList<Category>()
        rawCats.firstOrNull { it.id == CATEGORY_ALL }?.let { out.add(it) }
        if (kind == Kind.MOVIE) out.add(Category(CAT_RECENT, "🕒  Zuletzt"))
        for (c in rawCats) {
            if (c.id != CATEGORY_ALL && !hidden.contains(c.id) && c.id !in adultIds) out.add(c)
        }
        if (adult.isNotEmpty()) out.add(Category(CAT_ADULT, "🔒  Erwachsene (18+)"))
        return out
    }

    private fun isSpecial(cat: Category) = cat.id == CAT_ADULT || cat.id == CAT_BACK || cat.id == CAT_RECENT

    /** Zuletzt gesehene Filme – ohne Erotik-/Erwachseneninhalte und ohne ausgeblendete Kategorien. */
    private fun recentItems(): List<StreamItem> {
        val excluded = HashSet(hidden)
        adultCategories().mapTo(excluded) { it.id }
        return Store.recent(this, profile).filter {
            it.kind == Kind.MOVIE && !it.adult && it.group !in excluded && !ADULT.containsMatchIn(it.name)
        }
    }

    /** Langes OK in „Zuletzt“: Eintrag entfernen (oder den ganzen Verlauf). */
    private fun askRemoveRecent(item: StreamItem) {
        AlertDialog.Builder(this)
            .setTitle(item.displayName)
            .setMessage("Aus „Zuletzt“ entfernen?")
            .setPositiveButton("Entfernen") { _, _ ->
                val pos = itemAdapter.data.indexOf(item)
                Store.removeRecent(this, profile, item)
                if (pos >= 0) focusPosOnLoad = pos
                currentCat?.let { selectCategory(it) }
            }
            .setNeutralButton("Alle entfernen") { _, _ ->
                Store.clearRecent(this, profile)
                currentCat?.let { selectCategory(it) }
            }
            .setNegativeButton("Abbrechen", null)
            .showFocused()
    }

    /** Ordner öffnen: mit Code, falls einer festgelegt ist – sonst anbieten, einen festzulegen. */
    private fun openAdultFolder() {
        keepSelectionOnAdultFolder()
        if (Pin.isSet(this)) {
            Pin.verify(this) { enterAdultFolder() }
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Erwachsene (18+)")
            .setMessage("Dieser Ordner ist noch nicht mit einem Code gesichert.")
            .setPositiveButton("Code festlegen") { _, _ -> Pin.setup(this) { enterAdultFolder() } }
            .setNeutralButton("Ohne Code öffnen") { _, _ -> enterAdultFolder() }
            .setNegativeButton("Abbrechen", null)
            .showFocused()
    }

    private fun enterAdultFolder() {
        adultMode = true
        leaveAdultOnBack.isEnabled = true
        currentCat = null
        refreshCategories()
    }

    private fun leaveAdultFolder() {
        adultMode = false
        leaveAdultOnBack.isEnabled = false
        currentCat = null
        if (catPanel.visibility != View.VISIBLE) showCategoryList()
        refreshCategories()
    }

    /** Markierung bleibt auf der geladenen Kategorie, der Fokus auf dem Erwachsenen-Ordner. */
    private fun keepSelectionOnAdultFolder() {
        val list = displayCategories()
        catAdapter.submit(list, list.indexOfFirst { it.id == currentCat?.id })
        val f = list.indexOfFirst { it.id == CAT_ADULT }
        if (f >= 0) rvCategories.post { rvCategories.layoutManager?.findViewByPosition(f)?.requestFocus() }
    }

    /** Baut die Kategorieliste neu auf, behält die Auswahl (falls noch sichtbar) und setzt den Fokus darauf. */
    private fun refreshCategories() {
        val list = displayCategories()
        var sel = list.indexOfFirst { it.id == currentCat?.id }
        if (sel < 0) sel = list.indexOfFirst { !isSpecial(it) }
        catAdapter.submit(list, sel)
        if (sel >= 0) {
            val f = sel
            rvCategories.scrollToPosition(f)
            rvCategories.post {
                (rvCategories.layoutManager?.findViewByPosition(f) ?: rvCategories).requestFocus()
            }
        }
        if (sel >= 0) {
            selectCategory(list[sel])
        } else {
            currentCat = null
            allItems = emptyList()
            progress.visibility = View.GONE
            applyFilter()
        }
    }

    private var catFocusJob: Job? = null

    /**
     * Kategorie mit ▲ ▼ angesteuert: Inhalt gleich zeigen, ohne OK. Kurz warten, damit beim schnellen
     * Durchblättern nicht jede übersprungene Kategorie geladen wird. Nicht während einer Suche (die bleibt stehen)
     * und nicht für den Erwachsenen-Ordner (der fragt nach dem Code) bzw. „Zurück“.
     */
    private fun onCategoryFocus(cat: Category) {
        catFocusJob?.cancel()
        focusItemsOnLoad = false // zurück in den Kategorien: nicht mehr in die Liste springen
        if (cat.id == CAT_ADULT || cat.id == CAT_BACK) return
        if (!search.text.isNullOrEmpty()) return
        // graue Auswahl-Markierung sofort mit dem Fokus mitnehmen (liegt dann unter dem blauen Fokus) – vorher blieb
        // sie beim Blättern an der zuletzt geladenen Kategorie stehen, bis die neue nach 250 ms geladen war
        // (Nutzerhinweis 18.12.2026). Der Inhalt lädt weiter erst, wenn der Fokus kurz stehen bleibt.
        catAdapter.markSelected(cat)
        if (cat.id == currentCat?.id) return
        pendingFocusCat = cat
        catFocusJob = lifecycleScope.launch {
            delay(250.milliseconds)
            pendingFocusCat = null
            selectCategory(cat)
        }
    }

    private var pendingFocusCat: Category? = null

    /** ► vor Ablauf der 250 ms: die fokussierte Kategorie sofort laden statt die alte Liste zu betreten */
    private fun loadFocusedCategoryNow() {
        val cat = pendingFocusCat ?: return
        pendingFocusCat = null
        if (catFocusJob?.isActive != true) return
        catFocusJob?.cancel()
        catAdapter.markSelected(cat)
        selectCategory(cat)
    }

    private fun onCategoryClick(cat: Category) {
        catFocusJob?.cancel()
        when (cat.id) {
            CAT_ADULT -> openAdultFolder()
            CAT_BACK -> leaveAdultFolder()
            else -> {
                endSearch()
                selectCategory(cat)
            }
        }
    }

    /** Kategorie gewählt: laufende Suche beenden und das Suchwort löschen. */
    private fun endSearch() {
        if (search.text.isNullOrEmpty()) return
        searchJob?.cancel()
        focusResultsPending = false
        // ohne den Text-Wächter leeren – sonst würde die alte Kategorie kurz neu angezeigt
        suppressFilter = true
        search.text = null
        suppressFilter = false
    }

    private fun hideCategoryList() {
        hidePreview()
        if (catPanel.visibility != View.VISIBLE) return
        showCategoriesOnBack.isEnabled = true
        rvItems.requestFocus() // Fokus nicht im Nichts verlieren
        catPanel.visibility = View.GONE
        (rvItems.layoutManager as? GridLayoutManager)?.spanCount = COLUMNS_WIDE
        // lädt die Kategorie noch, springt der Fokus danach auf das erste Plakat
        if (loadJob?.isActive == true) focusItemsOnLoad = true
        else if (itemAdapter.itemCount > 0) rvItems.doOnNextLayout { focusItemAt(0) }
    }

    /** Fokus auf die gewählte Kategorie (bzw. Staffel); false, wenn keine gewählt ist */
    private fun focusSelectedCategory(): Boolean {
        val sel = displayCategories().indexOfFirst { it.id == currentCat?.id }
        if (sel < 0) return false
        moveFocus(rvCategories, sel)
        return true
    }

    private fun showCategoryList() {
        hidePreview()
        showCategoriesOnBack.isEnabled = false
        focusItemsOnLoad = false
        catPanel.visibility = View.VISIBLE
        (rvItems.layoutManager as? GridLayoutManager)?.spanCount = COLUMNS
        val sel = displayCategories().indexOfFirst { it.id == currentCat?.id }.coerceAtLeast(0)
        rvCategories.scrollToPosition(sel)
        rvCategories.post {
            (rvCategories.layoutManager?.findViewByPosition(sel) ?: rvCategories).requestFocus()
        }
    }

    /** Schnellweg: eine einzelne Kategorie direkt ausblenden. */
    private fun onCategoryLongClick(cat: Category) {
        if (!kindMode || cat.id == CATEGORY_ALL || isSpecial(cat) || adultMode) return
        // kurze Nachfrage – Fokus auf „Abbrechen“, damit ein versehentlich zu langer Druck nichts ausblendet
        AlertDialog.Builder(this)
            .setTitle("„" + cat.name + "“ ausblenden?")
            .setMessage("Die Kategorie verschwindet aus der Liste. Zurückholen kannst du sie jederzeit über ⚙.")
            .setPositiveButton("Ausblenden") { _, _ ->
                hidden.add(cat.id)
                Store.setHiddenCategories(this, profile, kind, hidden)
                Toast.makeText(
                    this, "„" + cat.name + "“ ausgeblendet – zurückholen über ⚙", Toast.LENGTH_LONG
                ).show()
                refreshCategories()
            }
            .setNegativeButton("Abbrechen", null)
            .showFocused(AlertDialog.BUTTON_NEGATIVE)
    }

    /** Liste aller Kategorien mit Häkchen: angehakt = sichtbar. Mehrere auf einmal umschaltbar. */
    private fun showCategoryChooser() {
        // Erwachsenen-Kategorien tauchen hier nicht auf – sie liegen immer im geschützten Ordner
        val cats = rawCats.filter { it.id != CATEGORY_ALL && !ADULT.containsMatchIn(it.name) }
        if (cats.isEmpty()) return
        // hier mit vollem Namen (z. B. „FR: Sport“), damit gleichnamige Gruppen verschiedener Länder unterscheidbar sind
        val names = Array<CharSequence>(cats.size) { fullCatNames[cats[it].id] ?: cats[it].name }
        val checked = BooleanArray(cats.size) { !hidden.contains(cats[it].id) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Sichtbare Kategorien")
            .setMultiChoiceItems(names, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Übernehmen") { _, _ ->
                val newHidden = HashSet<String>()
                for (i in cats.indices) if (!checked[i]) newHidden.add(cats[i].id)
                hidden = newHidden
                Store.setHiddenCategories(this, profile, kind, hidden)
                refreshCategories()
            }
            .setNegativeButton("Abbrechen", null)
            .setNeutralButton("Alle an/aus", null)
            .create()
        dialog.show3d()
        // ◄ in der Liste: sofort unten auf „Alle an/aus“ (statt durch alle Kategorien nach unten zu laufen)
        val toggleAll = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        dialog.listView.setOnKeyListener { _, keyCode, ev ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (ev.action == KeyEvent.ACTION_DOWN) toggleAll.requestFocus()
                true
            } else false
        }
        // eigener Listener, damit der Dialog bei "Alle an/aus" offen bleibt
        toggleAll.setOnClickListener {
            val target = checked.any { !it } // ist etwas abgewählt, alles anhaken – sonst alles abwählen
            val listView = dialog.listView
            for (i in checked.indices) {
                checked[i] = target
                listView.setItemChecked(i, target)
            }
        }
    }

    // ---- Favoriten / Download / Fernseher ----

    /**
     * Langes OK öffnet kein Menü mehr: Speichern, Übertragen und Favorit gibt es auf der Übersichtsseite
     * des Films bzw. der Serie. Nur bei Live-Sendern (ohne eigene Übersicht) schaltet es den Favoriten um.
     */
    private fun onItemLongClick(item: StreamItem) {
        when {
            currentCat?.id == CAT_RECENT -> askRemoveRecent(item)
            item.kind == Kind.LIVE -> toggleFavorite(item)
        }
    }

    /** Serien-Episodenliste: Favoriten-Knopf oben rechts für die ganze Serie. */
    private fun setupSeriesFavorite() {
        val series = StreamItem(
            Kind.SERIES, seriesId, intent.getStringExtra(EXTRA_TITLE) ?: "",
            intent.getStringExtra(EXTRA_ICON) ?: "", folder = true,
        )
        fun label() {
            btnFilter.text = if (favKeys.contains(series.favKey)) "★ Favorit" else "☆ Favorit"
        }
        btnFilter.visibility = View.VISIBLE
        label()
        btnFilter.setOnClickListener {
            val now = Store.toggleFavorite(this, profile, series)
            if (now) favKeys.add(series.favKey) else favKeys.remove(series.favKey)
            label()
        }
    }

    private fun toggleFavorite(item: StreamItem) {
        val pos = itemAdapter.data.indexOf(item)
        val now = Store.toggleFavorite(this, profile, item)
        if (now) favKeys.add(item.favKey) else favKeys.remove(item.favKey)
        Toast.makeText(
            this, if (now) "Zu Favoriten hinzugefügt" else "Aus Favoriten entfernt", Toast.LENGTH_SHORT
        ).show()
        val cat = currentCat
        if (mode == MODE_FAV && cat != null) {
            if (!now && pos >= 0) focusPosOnLoad = pos
            selectCategory(cat)
        }
        else if (pos >= 0) itemAdapter.notifyItemChanged(pos)
    }

    private fun loadEpg(item: StreamItem) {
        epgJob?.cancel()
        epgTitle.text = item.displayName
        epgText.text = ""
        epgJob = lifecycleScope.launch {
            delay(400.milliseconds) // erst laden, wenn der Fokus kurz stehen bleibt
            try {
                // nur laufende und kommende Sendungen; fehlen sie, aus derselben Sendung in anderen Kategorien
                epgText.text = formatEpg(GuideActivity.upcomingEpg(source, item).take(6), withDescription = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                epgText.setText(R.string.no_epg)
            }
        }
    }
}
