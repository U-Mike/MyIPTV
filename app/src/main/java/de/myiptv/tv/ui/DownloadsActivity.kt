package de.myiptv.tv.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import de.myiptv.tv.ui.GlassToast as Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import de.myiptv.tv.R
import de.myiptv.tv.data.Downloads
import de.myiptv.tv.data.Kind
import de.myiptv.tv.data.Nas
import de.myiptv.tv.data.PlayerQueue
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.StreamItem
import de.myiptv.tv.data.Titles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Laufende Downloads und fertig gespeicherte Dateien als Plakate über die ganze Breite. Das kleine Feld im
 * Bild zeigt bei laufenden Downloads den Fortschritt, bei fertigen Dateien die Größe.
 */
class DownloadsActivity : AppActivity() {
    companion object {
        private const val COLUMNS = 5
        /** Folge einer Serie (ältere Downloads ohne gemerkte Art): „S01E02“, „S1 E2“ */
        private val EPISODE = Regex("""\bS\d{1,2}\s?E\d{1,3}\b""", RegexOption.IGNORE_CASE)

        // Kategorien links (Reihenfolge wie bei den Favoriten: Live-TV, Filme, Serien)
        private const val CAT_MOVIE = "MOVIE"
        private const val CAT_SERIES = "SERIES"
        private const val CAT_REC = "REC"
        private val CATEGORIES = listOf(
            de.myiptv.tv.data.Category(CAT_REC, "TV-Sendungen"),
            de.myiptv.tv.data.Category(CAT_MOVIE, "Filme"),
            de.myiptv.tv.data.Category(CAT_SERIES, "Serien"),
        )
    }

    private class Row(
        val title: String,
        val badge: String,
        val icon: String,
        val task: Downloads.Task?,
        val file: File?,
        /** geplante Aufnahme (noch nicht begonnen) */
        val plan: RecordingPlans.Plan? = null,
        /** Kategorie: [CAT_MOVIE], [CAT_SERIES] oder [CAT_REC] */
        val cat: String = CAT_MOVIE,
        /** Sendungen: Sendezeit (chronologisch sortiert) */
        val time: Long = 0L,
        /** Aufnahme eines ANDEREN Geräts bzw. eigener Auftrag dorthin (geteilte Liste, [RecShare]) */
        val foreign: RecShare.Entry? = null,
        /** Aufnahme, aus der nichts wurde – hier oder auf einem anderen Gerät */
        val missed: MissedRecordings.Item? = null,
    ) {
        /** schon gesehener Anteil 0..1 (Balken wie bei Filmen), bei laufender Aufnahme der aufgenommene; null = keiner */
        var progress: Float? = null
        /** wird gerade aufgenommen (Balken rot) */
        var recording = false
        /** Aufnahme: zu Ende gesehen (Haken) */
        var watched = false

        /** ändert sich diese Zeile, wird die Kachel neu gezeichnet */
        val signature: String get() = title + "|" + badge + "|" + icon + "|" + progress?.let { (it * 200).toInt() } + "|" + watched
    }

    /** Stelle und „gesehen“ wie bei Filmen – der Player speichert Dateien (Aufnahmen, Filme, Folgen; auch NAS) unter MOVIE + Dateipfad */
    private fun addProgress(list: List<Row>) {
        for (r in list) {
            val until = when {
                r.foreign != null -> if (r.foreign.running) r.foreign.end else 0L
                r.task?.isRecording == true && r.task.state == Downloads.State.RUNNING -> r.task.recordUntil
                else -> 0L
            }
            if (until <= r.time || r.time <= 0L) continue
            r.recording = true
            r.progress = ((System.currentTimeMillis() - r.time).toFloat() / (until - r.time)).coerceIn(0f, 1f)
        }
        val prof = Store.activeProfile(this) ?: return
        val recs = list.filter { r -> r.file != null }
        if (recs.isEmpty()) return
        val watchedKeys = Store.watchedKeys(this, prof)
        val prog = Store.continueList(this, prof)
            .filter { it.duration > 0 }
            .associate { it.item.favKey to it.position.toFloat() / it.duration }
        for (r in recs) {
            val key = StreamItem(Kind.MOVIE, r.file!!.absolutePath, r.title).favKey
            r.watched = key in watchedKeys
            r.progress = if (r.watched) null else prog[key]
        }
    }

    private var rows: List<Row> = emptyList()
    private var ticker: Job? = null
    private var rowHeight = 0
    private lateinit var rv: RecyclerView
    private lateinit var empty: TextView
    private val adapter = RowAdapter()
    private lateinit var catAdapter: CategoryAdapter

    /** gewählte Kategorie links (gemerkt) */
    private var cat = CAT_MOVIE
    /** Startfokus auf die gemerkte Kategorie gesetzt – erst danach wählt der Fokus Kategorien aus */
    private var startFocusDone = false
    /** Kategorie, deren Zeilen gerade im Raster stehen */
    private var shownCat = ""
    private val recChanged = Runnable { markRecording() }

    @SuppressLint("NotifyDataSetChanged") // neue Kachelhöhe betrifft alle Kacheln
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_downloads)
        rv = findViewById(R.id.rvDownloads)
        empty = findViewById(R.id.empty)
        // beim Öffnen immer oben „TV-Sendungen“ (Nutzerwunsch 16.12.2026); die zuletzt gewählte Kategorie zählt
        // nur innerhalb der Seite (Zurück/◄ aus dem Raster)
        cat = CAT_REC
        // Kategorien links: Fokus darauf zeigt gleich den Inhalt, OK springt ins Raster
        val rvCats = findViewById<RecyclerView>(R.id.rvCategories)
        catAdapter = CategoryAdapter(
            onClick = { c ->
                selectCategory(c.id)
                rv.post { rv.getChildAt(0)?.requestFocus() }
            },
            onLongClick = {},
            // Fokus springt beim Neuaufbau des Rasters (gelöschte Kachel verschwindet) von selbst auf die erste
            // Kategorie – das ist dann keine Auswahl, sondern der Fokus gehört zurück ins Raster
            // vor dem Startfokus nichts auswählen: Android gibt den ersten Fokus selbst an „TV-Sendungen“
            onFocus = { c ->
                if (!startFocusDone) Unit
                else if (gridFocusTarget >= 0) focusGridTarget() else selectCategory(c.id)
            },
        )
        rvCats.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        rvCats.itemAnimator = null
        rvCats.adapter = catAdapter
        catAdapter.submit(CATEGORIES, CATEGORIES.indexOfFirst { it.id == cat })
        // Startfokus auf die gemerkte (grau hinterlegte) Kategorie – erst, wenn ihre Zeile wirklich gebaut ist;
        // vorher (post) fehlte sie teils, der Fokus blieb dann auf „TV-Sendungen“, obwohl „Filme“ gewählt war
        rvCats.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val v = rvCats.findViewHolderForAdapterPosition(CATEGORIES.indexOfFirst { it.id == cat })?.itemView
                    ?: return
                rvCats.viewTreeObserver.removeOnGlobalLayoutListener(this)
                v.requestFocus()
                startFocusDone = true
            }
        })
        if (Stereo.enabled(this)) findViewById<View>(R.id.catPanel).setBackgroundResource(R.drawable.glass_panel_dark)
        rv.layoutManager = GridLayoutManager(this, COLUMNS)
        rv.itemAnimator = null
        rv.adapter = adapter
        // wie in der Filmübersicht: Kachelhöhe = halbe Rasterhöhe, also immer genau zwei ganze Reihen
        val margin = (4 * resources.displayMetrics.density).toInt()
        rv.addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top == oldBottom - oldTop) return@addOnLayoutChangeListener
            val h = (bottom - top - v.paddingTop - v.paddingBottom) / 2 - 2 * margin
            if (h > 0 && h != rowHeight) {
                rowHeight = h
                v.post { adapter.notifyDataSetChanged() }
            }
        }
    }

    /**
     * Aus dem Raster zurück in die Kategorien (◄ in der linken Spalte oder Zurück): immer auf die gewählte
     * Kategorie – Android nähme sonst die, die gerade auf gleicher Höhe steht (meist „Serien“).
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val code = event.keyCode
        if (code == android.view.KeyEvent.KEYCODE_BACK || code == android.view.KeyEvent.KEYCODE_DPAD_LEFT) {
            // Loslassen der Taste, die eben den Fokus nach links gebracht hat: verschlucken (sonst schlösse Zurück die Seite)
            if (event.action == android.view.KeyEvent.ACTION_UP && swallowUp == code) {
                swallowUp = 0
                return true
            }
            val item = currentFocus?.let { rv.findContainingItemView(it) }
            if (item != null && event.action == android.view.KeyEvent.ACTION_DOWN) {
                val pos = rv.getChildAdapterPosition(item)
                if (code == android.view.KeyEvent.KEYCODE_BACK || (pos >= 0 && pos % COLUMNS == 0)) {
                    focusSelectedCategory()
                    swallowUp = code
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Taste, deren Loslassen noch verschluckt wird (0 = keine) */
    private var swallowUp = 0

    /** nach dem Neuaufbau des Rasters: diese Stelle bekommt den Fokus (-1 = keine) */
    private var gridFocusTarget = -1

    private fun focusGridTarget() {
        val t = gridFocusTarget
        if (t < 0) return
        if (t >= rows.size) {
            gridFocusTarget = -1
            return
        }
        rv.scrollToPosition(t)
        rv.post {
            val v = rv.findViewHolderForAdapterPosition(t)?.itemView
            if (v != null) {
                v.requestFocus()
                gridFocusTarget = -1
            } else {
                // Kachel noch nicht gebaut: nach dem nächsten Layout noch einmal
                rv.post { (rv.findViewHolderForAdapterPosition(t)?.itemView ?: rv.getChildAt(0))?.requestFocus(); gridFocusTarget = -1 }
            }
        }
    }

    private fun focusSelectedCategory() {
        val rvCats = findViewById<RecyclerView>(R.id.rvCategories)
        val i = CATEGORIES.indexOfFirst { it.id == cat }
        (rvCats.findViewHolderForAdapterPosition(i)?.itemView ?: rvCats.getChildAt(i))?.requestFocus()
    }

    /** Kategorie wechseln: Raster neu füllen (ohne auf den nächsten Takt zu warten) */
    private fun selectCategory(id: String) {
        if (id == cat) return
        cat = id
        catAdapter.markSelected(CATEGORIES.first { it.id == id })
        lifecycleScope.launch {
            refresh()
            rv.scrollToPosition(0)
        }
    }

    /** bei „Sendungen“: roter Punkt = Aufnahme läuft, gelber = Aufnahme geplant */
    private fun markRecording() {
        val s = RecDots.anyState(this)
        catAdapter.setMarked(if (s != 0) mapOf(CAT_REC to s) else emptyMap())
    }

    override fun onStart() {
        super.onStart()
        LiveRecorder.addListener(recChanged)
        markRecording()
        // Aufnahmen der anderen Geräte nachladen (erscheinen unter „TV-Sendungen“ mit Gerätename)
        RecShare.start(this)
        RecShare.refreshAsync(this, 60_000L)
        ticker = lifecycleScope.launch {
            while (isActive) {
                refresh()
                // läuft ein Download, jede Sekunde (Fortschritt), sonst nur gelegentlich nachsehen
                val busy = TsRepair.anyRunning() || Downloads.tasks.any {
                    it.state == Downloads.State.RUNNING || it.state == Downloads.State.QUEUED
                }
                delay(if (busy) 1.seconds else 5.seconds)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        LiveRecorder.removeListener(recChanged)
        ticker?.cancel()
    }

    // Kacheln kommen und gehen (Download fertig, gelöscht) – dann wird das kurze Raster komplett neu gebunden.
    @SuppressLint("NotifyDataSetChanged")
    private suspend fun refresh() {
        // Ordner durchsuchen und Einstellungen lesen im Hintergrund – nicht im Main-Thread
        val wanted = cat
        val visible = withContext(Dispatchers.IO) { buildRows().filter { it.cat == wanted }.also { addProgress(it) } }
        if (wanted != cat) return // inzwischen andere Kategorie gewählt – deren refresh() folgt
        val old = rows
        rows = visible
        if (visible.size != old.size || shownCat != wanted) {
            // stand der Fokus im Raster (gleiche Kategorie), bleibt er dort – auf derselben Stelle bzw. der letzten
            val focusPos = rv.focusedChild?.let { rv.getChildAdapterPosition(it) } ?: -1
            val keep = shownCat == wanted && rv.hasFocus() && visible.isNotEmpty()
            shownCat = wanted
            if (keep) gridFocusTarget = focusPos.coerceIn(0, visible.size - 1)
            adapter.notifyDataSetChanged()
            if (keep) rv.post { focusGridTarget() }
        } else {
            // nur geänderte Kacheln neu binden, damit Fokus und Bilder ruhig bleiben
            for (i in visible.indices) {
                if (visible[i].signature != old[i].signature) adapter.notifyItemChanged(i)
            }
        }
        empty.text = when (wanted) {
            CAT_REC -> "Keine Aufnahmen.\nAufnehmen: im Live-TV ▲ drücken oder in der Programmübersicht."
            CAT_SERIES -> "Keine heruntergeladenen Folgen"
            else -> getString(R.string.downloads_empty)
        }
        empty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        updateStorage()
        findMissingPosters(visible)
    }

    /** Titel, für die schon nach einem Plakat gesucht wurde (je Seitenaufruf nur einmal) */
    private val posterTried = HashSet<String>()
    private var posterJob: Job? = null

    /**
     * Plakate merkt sich nur das Gerät, das heruntergeladen hat – NAS-Dateien eines anderen Geräts (z. B. vom
     * 4K-Stick auf dem Beamer) stehen sonst ohne Bild da. Dann beim Anbieter nach demselben Titel suchen (Filme;
     * Folgen über den Seriennamen vor „S01E02“), Plakat merken und die Kacheln neu zeichnen.
     */
    private fun findMissingPosters(visible: List<Row>) {
        if (posterJob?.isActive == true) return
        val missing = visible.filter { it.icon.isBlank() && it.plan == null && it.foreign == null && it.missed == null && posterTried.add(it.title) }
        if (missing.isEmpty()) return
        val src = de.myiptv.tv.data.Session.source(this) ?: return
        posterJob = lifecycleScope.launch {
            var found = false
            for (kind in listOf(Kind.MOVIE, Kind.SERIES, Kind.LIVE)) {
                val wanted = missing.filter {
                    kind == when (it.cat) {
                        CAT_REC -> Kind.LIVE
                        CAT_SERIES -> Kind.SERIES
                        else -> Kind.MOVIE
                    }
                }
                if (wanted.isEmpty()) continue
                val all = try {
                    src.items(kind, de.myiptv.tv.data.CATEGORY_ALL)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    continue
                }
                val hits = withContext(Dispatchers.Default) {
                    val byTitle = HashMap<String, String>()
                    for (s in all) {
                        if (s.icon.isBlank()) continue
                        byTitle.putIfAbsent(MovieInfoActivity.matchTitle(s.displayName), s.icon)
                    }
                    wanted.mapNotNull { r ->
                        val name = if (kind == Kind.SERIES) {
                            EPISODE.find(r.title)?.let { r.title.substring(0, it.range.first).trimEnd(' ', '-', '–', '·', ':') }
                                ?: r.title
                        } else if (kind == Kind.LIVE) {
                            // Aufnahme eines anderen Geräts: das Logo des Senders („Sender – Sendung (Datum)“)
                            RecTitles.bare(RecTitles.display(r.title)).substringBefore(" – ").trim()
                        } else r.title
                        byTitle[MovieInfoActivity.matchTitle(name)]?.let { r.title to it }
                    }
                }
                for ((title, icon) in hits) {
                    Store.setDownloadIcon(this@DownloadsActivity, title, icon)
                    found = true
                }
            }
            if (found) refresh()
        }
    }

    /**
     * Nach dem Löschen eines Eintrags: Raster neu füllen und den Fokus in der Kategorie halten – auf den
     * nachrückenden Eintrag (bzw. den letzten), nur bei leerer Kategorie zurück auf die Kategorie links.
     */
    private fun refreshKeepFocus(index: Int) {
        val pos = index.coerceAtLeast(0)
        lifecycleScope.launch {
            refresh()
            if (rows.isEmpty()) {
                val rvCats = findViewById<RecyclerView>(R.id.rvCategories)
                rvCats.post { rvCats.getChildAt(CATEGORIES.indexOfFirst { it.id == cat })?.requestFocus() }
                return@launch
            }
            val target = pos.coerceAtMost(rows.size - 1)
            rv.scrollToPosition(target)
            rv.post {
                (rv.findViewHolderForAdapterPosition(target)?.itemView ?: rv.getChildAt(0))?.requestFocus()
            }
        }
    }

    /** oben rechts: freier Platz dort, wo der Download-Ordner liegt, z. B. „SD-Karte: 245 GB frei von 256 GB“ */
    @SuppressLint("UsableSpace") // reine Anzeige
    private fun updateStorage() {
        val view = findViewById<TextView>(R.id.storage)
        if (Nas.enabled(this)) {
            // Stand der letzten Ordnerliste (die liest refresh() im Hintergrund)
            view.text = when {
                Nas.unreachable -> "💾 NAS nicht erreichbar"
                Nas.freeBytes >= 0 -> "💾 NAS: " + Formatter.formatFileSize(this, Nas.freeBytes) + " frei"
                else -> "💾 NAS"
            }
            return
        }
        val path = de.myiptv.tv.data.Store.downloadDir(this)
        val dir = path?.let { java.io.File(it) }
        view.text = when {
            dir == null -> ""
            !dir.isDirectory -> "💾 ${Downloads.storageName(this, dir)} nicht erreichbar"
            else -> "💾 ${Downloads.storageName(this, dir)}: " + android.text.format.Formatter.formatFileSize(this, dir.usableSpace) +
                " frei von " + android.text.format.Formatter.formatFileSize(this, dir.totalSpace)
        }
    }

    /** nur, was zum gewählten Profil gehört (Nutzerwunsch 26.12.2026, [Owners]) */
    private fun buildRows(): List<Row> {
        val list = ArrayList<Row>()
        for (t in Downloads.tasks) {
            if (!Owners.visible(this, t.owner)) continue
            val badge = when (t.state) {
                Downloads.State.QUEUED -> "Wartet"
                Downloads.State.RUNNING ->
                    if (t.isRecording) "⏺ bis ${LiveRecorder.timeText(t.recordUntil)} · " +
                        Formatter.formatShortFileSize(this, t.done)
                    else if (t.total > 0) "⬇ ${(t.done * 100) / t.total} %"
                    else "⬇ " + Formatter.formatShortFileSize(this, t.done)
                // vor einer Aufnahme angehalten (läuft danach von selbst weiter)
                Downloads.State.PAUSED -> if (RecShare.isHeld(t)) "⏸ wartet: Aufnahme"
                    else if (t.total > 0) "⏸ ${(t.done * 100) / t.total} %" else "⏸ " + Formatter.formatShortFileSize(this, t.done)
                Downloads.State.FAILED -> "Fehler"
                Downloads.State.CANCELLED -> "Abgebrochen"
                Downloads.State.DONE -> continue // erscheint unten als Datei
            }
            val c = if (t.isRecording) CAT_REC else kindOf(t.name)
            list.add(Row(t.name, badge, Store.downloadIcon(this, t.name), t, null, cat = c, time = timeOf(t.name, 0L)))
        }
        // geplante Aufnahmen
        val day = java.text.SimpleDateFormat("dd.MM.", java.util.Locale.GERMANY)
        for (p in RecordingPlans.plans(this)) {
            if (!Owners.visible(this, Owners.ofUrl(this, p.url))) continue
            val badge = "🕒 " + day.format(java.util.Date(p.showStart)) + " " + LiveRecorder.timeText(p.showStart)
            list.add(Row(p.title, badge, p.icon, null, null, p, CAT_REC, p.showStart))
        }
        // geplante und laufende Aufnahmen der anderen Geräte (und eigene Aufträge dorthin), mit Gerätename
        for (f in RecShare.foreign()) {
            if (!Owners.visible(this, f.owner)) continue
            val badge = when {
                f.running -> "⏺ bis " + LiveRecorder.timeText(f.end)
                else -> (if (f.pending) "⏳ " else "🕒 ") + day.format(java.util.Date(f.showStart)) + " " +
                    LiveRecorder.timeText(f.showStart)
            } + " · " + f.deviceName
            list.add(Row(f.title, badge, f.icon, null, null, null, CAT_REC, f.showStart, foreign = f))
        }
        // verpasste und gescheiterte Aufnahmen aller Geräte – bleiben mit Grund stehen, bis sie entfernt werden
        for (m in MissedRecordings.all(this)) {
            if (!Owners.visible(this, m.entry.owner)) continue
            val badge = "⚠ " + MissedRecordings.label(m.entry.kind) + if (m.device.isEmpty()) "" else " · " + m.device
            list.add(Row(m.entry.title, badge, m.entry.icon, null, null, null, CAT_REC, m.entry.start, missed = m))
        }
        for (file in Downloads.files(this)) {
            if (!Owners.visible(this, Owners.ofFile(this, file))) continue
            // gemerkter Originaltitel (mit ? : usw.); ältere Downloads haben nur den Dateinamen
            val title = RecTitles.titleOf(this, file)
            // wird gerade repariert (Zeitstempel): Fortschritt statt Größe
            val badge = TsRepair.job(file)?.label ?: Formatter.formatShortFileSize(this, file.length())
            val c = if (RecTitles.isRecording(file, title)) CAT_REC else kindOf(title)
            list.add(Row(title, badge, Store.downloadIcon(this, title), null, file, cat = c, time = timeOf(title, file.lastModified())))
        }
        // Sendungen chronologisch nach Sendezeit (Aufnahmen, laufende und geplante zusammen); sonst wie bisher
        val recs = list.filter { it.cat == CAT_REC }.sortedBy { it.time }
        return list.filter { it.cat != CAT_REC } + recs
    }

    /** Film oder Folge: beim Download gemerkt, bei älteren Downloads am „S01E02“ im Titel erkannt */
    private fun kindOf(title: String): String {
        Store.downloadKind(this, title)?.let { return if (it == de.myiptv.tv.data.Kind.SERIES.name) CAT_SERIES else CAT_MOVIE }
        return if (EPISODE.containsMatchIn(title)) CAT_SERIES else CAT_MOVIE
    }

    /** Sendezeit aus dem Titel einer Aufnahme („… (15.12.2026, 20.15)“), sonst [fallback] */
    private fun timeOf(title: String, fallback: Long): Long = RecTitles.startOf(title) ?: fallback

    /** Aufnahme eines anderen Geräts: Info, dazu je nach Stand zurückziehen, beenden oder löschen lassen */
    private fun foreignClick(row: Row, f: RecShare.Entry, pos: Int) {
        val name = f.deviceName
        val time = java.text.SimpleDateFormat("EEEE, dd.MM., HH:mm", java.util.Locale.GERMANY).format(java.util.Date(f.showStart))
        val b = AlertDialog.Builder(this).setTitle(row.title).setPositiveButton("OK", null)
        when {
            f.pending -> b.setMessage(
                "Auftrag an „$name“: $time.\n\nNoch nicht angenommen – zu Hause holt „$name“ ihn gleich ab, " +
                    "sonst innerhalb von 15 Minuten.",
            ).setNegativeButton("Zurückziehen") { _, _ ->
                RecShare.withdraw(this, f)
                Toast.makeText(this, "Auftrag an „$name“ zurückgezogen", Toast.LENGTH_SHORT).show()
                refreshKeepFocus(pos)
            }
            f.running -> b.setMessage("Wird gerade auf „$name“ aufgenommen (bis ${LiveRecorder.timeText(f.end)}).")
                .setNegativeButton("Aufnahme beenden") { _, _ -> stopForeign(f) }
            RecShare.accepts(f.device) -> b.setMessage("Auf „$name“ geplant: $time.")
                .setNegativeButton("Löschen") { _, _ ->
                    RecShare.orderDelete(this, f)
                    Toast.makeText(this, "🗑 Geplante Aufnahme auf „$name“ gelöscht", Toast.LENGTH_SHORT).show()
                    refreshKeepFocus(pos)
                }
            else -> b.setMessage("Auf „$name“ geplant: $time.\n\nÄndern oder löschen geht nur auf „$name“.")
        }
        b.showFocused()
    }

    private fun onClick(row: Row) {
        val file = row.file
        val task = row.task
        val pos = rows.indexOf(row)
        row.foreign?.let { f ->
            foreignClick(row, f, pos)
            return
        }
        row.missed?.let { m ->
            AlertDialog.Builder(this)
                .setTitle(row.title)
                .setMessage(MissedRecordings.headline(m.entry.kind) + ":\n" + m.entry.reason + "\n\nEintrag entfernen?")
                .setPositiveButton("Entfernen") { _, _ ->
                    MissedRecordings.dismiss(this, m.entry.id)
                    refreshKeepFocus(pos)
                }
                .setNegativeButton("Abbrechen", null)
                .showFocused()
            return
        }
        row.plan?.let { plan ->
            AlertDialog.Builder(this)
                .setTitle(row.title)
                .setMessage(
                    (if (plan.alts.isEmpty()) "" else "Kommt vom Sender nichts, wird ersatzweise aufgenommen von: " +
                        plan.alts.joinToString { it.channel } + ".\n\n") + "Geplante Aufnahme löschen?",
                )
                .setPositiveButton("Löschen") { _, _ ->
                    RecordingPlans.remove(this, plan.id)
                    refreshKeepFocus(pos)
                }
                .setNegativeButton("Abbrechen", null)
                .showFocused()
            return
        }
        if (file == null) {
            if (task == null) return
            if (task.isRecording) {
                // laufende Aufnahme: beenden? Aufgenommenes bleibt als Datei (gescheiterte stehen in MissedRecordings)
                if (task.state != Downloads.State.RUNNING) return
                val note = (if (task.source.isBlank()) "" else "Vom gewählten Sender kam nichts oder ein falsches Programm, aufgenommen wird von „${task.source}“.\n\n") +
                    if (task.note.isBlank()) "" else "⚠ ${task.note}\n\n"
                AlertDialog.Builder(this)
                    .setTitle(row.title)
                    .setMessage("${note}Aufnahme läuft bis ${LiveRecorder.timeText(task.recordUntil)}. Jetzt beenden?\nDas bisher Aufgenommene bleibt gespeichert.")
                    .setPositiveButton("Beenden") { _, _ ->
                        task.cancel = true
                        Toast.makeText(this, "⏹ Aufnahme wird beendet", Toast.LENGTH_SHORT).show()
                        refreshKeepFocus(pos)
                    }
                    .setNegativeButton("Weiter aufnehmen", null)
                    .showFocused()
                return
            }
            taskMenu(row, task)
            return
        }
        lastFilePos = rows.indexOf(row)
        TsRepair.job(file)?.let { job ->
            repairRunning(row, job)
            return
        }
        // Live-Aufnahme: beim Anbieter gibt es keinen gleichnamigen Film → keine Infoseite, sondern ein Menü
        if (RecTitles.isRecording(file, row.title)) recordingMenu(row, file) else showDetails(row, file)
    }

    /** Aufnahme wird gerade repariert: Stand zeigen, abbrechen möglich (abspielen erst danach) */
    private fun repairRunning(row: Row, job: TsRepair.Job) {
        AlertDialog.Builder(this)
            .setTitle(row.title)
            .setMessage(
                (if (job.copying) "Der Ersatzfilm des Anbieters wird gerade entfernt" else if (job.writing) "Die Zeitstempel werden gerade korrigiert" else "Die Aufnahme wird gerade geprüft") +
                    " (${job.percent} %). Abspielen geht, sobald das fertig ist.",
            )
            .setPositiveButton("OK", null)
            .setNegativeButton("Reparatur abbrechen") { _, _ ->
                job.cancel = true
                Toast.makeText(this, "Reparatur wird abgebrochen", Toast.LENGTH_SHORT).show()
            }
            .showFocused()
    }

    /** Reparatur der Zeitstempel erklären und starten (Spulen/Länge falsch) */
    private fun confirmRepair(row: Row, file: File) {
        AlertDialog.Builder(this)
            .setTitle("🛠 Länge und Spulen reparieren")
            .setMessage(
                "Hilft, wenn die Aufnahme eine falsche Länge zeigt oder nach dem Spulen stehen bleibt. Ursache sind " +
                    "Unterbrechungen beim Anbieter: Die Zeitmarken springen, oder er schickte zwischendurch einen Ersatzfilm.\n\n" +
                    "Die Datei wird geprüft und korrigiert. Muss ein Ersatzfilm heraus, wird sie neu geschrieben: Das dauert " +
                    "bei mehreren GB länger und braucht so lange noch einmal so viel freien Platz. " +
                    "Der Fortschritt steht hier an der Kachel.",
            )
            .setPositiveButton("Reparieren") { _, _ ->
                if (TsRepair.start(this, file, row.title)) {
                    Toast.makeText(this, "🛠 Reparatur läuft – Fortschritt an der Kachel", Toast.LENGTH_LONG).show()
                }
                refreshKeepFocus(rows.indexOf(row))
            }
            .setNegativeButton("Abbrechen") { _, _ -> recordingMenu(row, file) }
            .setOnCancelListener { recordingMenu(row, file) }
            .showFocused()
    }

    /** Fertige Aufnahme: Abspielen, Löschen, Details. Zurück aus Nachfrage/Details führt hierher zurück. */
    private fun recordingMenu(row: Row, file: File) {
        Store.setNewRecording(this, file.absolutePath, false)
        val pos = rows.indexOf(row)
        val actions = ArrayList<Pair<CharSequence, () -> Unit>>()
        actions += "▶ Abspielen" to { playFile(row, file) }
        // DLNA nur auf dem Pocket TV (war vorher nur über langes Drücken erreichbar)
        if (TvCast.available(this)) actions += "📺 Auf Fernseher abspielen (DLNA)" to { castToTv(row, file) }
        actions += "🗑 Löschen" to { confirmDelete(row, file, pos) { recordingMenu(row, file) } }
        actions += "ℹ Details" to { recordingDetails(row, file) }
        actions += "🛠 Länge/Spulen reparieren" to { confirmRepair(row, file) }
        if (Store.profiles(this).size > 1) actions += "👤 Profil ändern" to { ownerMenu(row, file, pos) }
        AlertDialog.Builder(this)
            .setTitle(RecTitles.display(row.title))
            .glassItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show3d()
    }

    /** Aufnahme einem anderen Profil geben – sie steht dann nur noch dort (auf allen Geräten) */
    private fun ownerMenu(row: Row, file: File, pos: Int) {
        val profiles = Store.profiles(this)
        val now = Owners.nameOf(this, Owners.ofFile(this, file))
        AlertDialog.Builder(this)
            .setTitle("Aufnahme gehört zu Profil")
            .glassChoice(profiles.map { it.name }.toTypedArray(), profiles.indexOfFirst { it.name == now }) { d, which ->
                d.dismiss()
                val p = profiles[which]
                Owners.setFile(this, file, Owners.of(p))
                Toast.makeText(this, "Aufnahme gehört jetzt zu „${p.name}“", Toast.LENGTH_SHORT).show()
                refreshKeepFocus(pos)
            }
            .setOnCancelListener { recordingMenu(row, file) }
            .show3d()
    }

    /** Angaben zur Aufnahme: Sender, Sendung und Beschreibung (falls beim Aufnehmen bekannt), Zeit, Größe, Ort */
    private fun recordingDetails(row: Row, file: File) {
        val info = Store.recordingInfo(this, row.title)
        val day = java.text.SimpleDateFormat("EEEE, dd.MM.yyyy", java.util.Locale.GERMANY)
        // Titel: „Sender – Sendung (15.12.2026, 20.15)“ oder „Sender (15.12.2026, 20.15)“; Event-Sender heißen wie
        // das Spiel, da steht der Name nur einmal
        val bare = RecTitles.bare(RecTitles.display(row.title))
        val channel = bare.substringBefore(" – ").trim()
        val show = info?.show?.takeIf { it.isNotBlank() } ?: bare.substringAfter(" – ", "").trim()
        val start = info?.start?.takeIf { it > 0 } ?: timeOf(row.title, 0L)
        val lines = ArrayList<String>()
        if (show != channel) lines += "Sender: $channel"
        if (show.isNotEmpty()) lines += "Sendung: $show"
        info?.source?.takeIf { it.isNotBlank() }?.let { lines += "Aufgenommen von: $it – vom gewählten Sender kam nichts oder ein falsches Programm" }
        if (start > 0) {
            val end = info?.end?.takeIf { it > start }
            lines += "Sendezeit: " + day.format(java.util.Date(start)) + ", " + LiveRecorder.timeText(start) +
                (if (end != null) " – " + LiveRecorder.timeText(end) + " (${(end - start) / 60_000} Min.)" else "")
        }
        lines += "Größe: " + Formatter.formatFileSize(this, file.length())
        lines += "Gespeichert: " + if (Nas.isNas(file)) "NAS" else Downloads.describe(this, file.parentFile ?: file)
        lines += "Profil: " + (Owners.nameOf(this, Owners.ofFile(this, file)) ?: "keinem zugeordnet (in allen sichtbar)")
        row.progress?.let { lines += "Gesehen: ${(it * 100).toInt()} %" }
        if (row.watched) lines += "Gesehen: ganz"
        val desc = info?.description?.trim().orEmpty()
        val text = lines.joinToString("\n") + if (desc.isNotEmpty()) "\n\n$desc" else ""
        AlertDialog.Builder(this)
            .setTitle(RecTitles.display(row.title))
            .setMessage(text)
            .setPositiveButton("▶ Abspielen") { _, _ -> playFile(row, file) }
            .setOnCancelListener { recordingMenu(row, file) }
            .showFocused()
    }

    /** Stelle der zuletzt geöffneten Datei – wird sie auf der Infoseite gelöscht, bleibt der Fokus dort */
    private var lastFilePos = -1

    override fun onResume() {
        super.onResume()
        if (MovieInfoActivity.deletedFile != null) {
            MovieInfoActivity.deletedFile = null
            refreshKeepFocus(lastFilePos)
        }
    }

    /**
     * Laufender, wartender, angehaltener oder fehlgeschlagener Download: Pausieren bzw. Fortsetzen, Abbrechen.
     * Zurück schließt nur das Menü (Fokus bleibt auf der Kachel).
     */
    private fun taskMenu(row: Row, task: Downloads.Task) {
        val pos = rows.indexOf(row)
        val active = task.state == Downloads.State.RUNNING || task.state == Downloads.State.QUEUED
        val options = arrayOf<CharSequence>(if (active) "⏸ Pausieren" else "▶ Fortsetzen", "✖ Abbrechen")
        AlertDialog.Builder(this)
            .setTitle(row.title)
            .glassItems(options) { _, which ->
                if (which == 0) {
                    if (active) Downloads.pause(task) else Downloads.resume(this, task)
                    refreshKeepFocus(pos)
                } else {
                    confirmAbort(row, task, pos)
                }
            }
            .show3d()
    }

    /** „Abbrechen“ bestätigen; Zurück/„Nein“ führt zurück ins Menü */
    private fun confirmAbort(row: Row, task: Downloads.Task, pos: Int) {
        AlertDialog.Builder(this)
            .setTitle(row.title)
            .setMessage("Download abbrechen? Das bisher Geladene wird gelöscht.")
            .setPositiveButton("Abbrechen") { _, _ ->
                Downloads.abort(task)
                refreshKeepFocus(pos)
            }
            .setNegativeButton("Nein") { _, _ -> taskMenu(row, task) }
            .setOnCancelListener { taskMenu(row, task) }
            .showFocused()
    }

    /** direkt abspielen, an der gemerkten Stelle weiter */
    private fun playFile(row: Row, file: File) {
        Store.setNewRecording(this, file.absolutePath, false)
        PlayerQueue.items = listOf(
            StreamItem(Kind.MOVIE, file.absolutePath, row.title, Store.downloadIcon(this, row.title), url = Uri.fromFile(file).toString()),
        )
        PlayerQueue.index = 0
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    private fun showDetails(row: Row, file: File) {
        Store.setNewRecording(this, file.absolutePath, false)
        // Infoseite wie bei Filmen (Details und ähnliche Filme über den gleichnamigen Film beim Anbieter);
        // „Abspielen“ dort spielt die Datei auf dem Gerät
        MovieInfoActivity.open(
            this,
            StreamItem(
                Kind.MOVIE, file.absolutePath, row.title, Store.downloadIcon(this, row.title),
                url = Uri.fromFile(file).toString(),
            ),
        )
    }

    private fun castToTv(row: Row, file: File) {
        val item = StreamItem(Kind.MOVIE, file.absolutePath, row.title, url = Uri.fromFile(file).toString())
        TvCast.cast(this, row.title, item.url, live = false, startMs = Store.position(this, null, item))
    }

    /** [onBack]: aus einem Menü geöffnet → Abbrechen/Zurück führt dorthin zurück */
    private fun confirmDelete(row: Row, file: File, pos: Int, onBack: (() -> Unit)? = null) {
        AlertDialog.Builder(this)
            .setOnCancelListener { onBack?.invoke() }
            .setTitle(row.title)
            .setMessage("Datei wirklich löschen?")
            .setPositiveButton("Löschen") { _, _ ->
                lifecycleScope.launch {
                    // NAS-Datei: Löschen übers Netz, nicht im Main-Thread
                    val ok = withContext(Dispatchers.IO) { file.delete() }
                    if (!ok && Nas.isNas(file)) Toast.makeText(this@DownloadsActivity, "Nicht gelöscht – NAS nicht erreichbar oder Datei noch in Benutzung", Toast.LENGTH_LONG).show()
                    refreshKeepFocus(pos)
                }
            }
            .setNegativeButton("Abbrechen") { _, _ -> onBack?.invoke() }
            .show3d()
            // Fokus gleich auf „Löschen“ – ein Druck auf OK genügt
            .getButton(AlertDialog.BUTTON_POSITIVE).requestFocus()
    }

    /** Dieselben Plakat-Kacheln wie in der Filmübersicht. */
    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: ImageView = v.findViewById(R.id.icon)
            val name: TextView = v.findViewById(R.id.name)
            val badge: TextView = v.findViewById(R.id.rating)
            val watched: View = v.findViewById(R.id.watched)
            val progress: android.widget.ProgressBar = v.findViewById(R.id.watchProgress)
            /** Breite/Höhe des geladenen Plakats, 0 = unbekannt */
            var imageRatio = 0f
            /** Aufnahme: Senderlogo auf einer Plakatfläche im Filmformat */
            var card = false
        }

        /**
         * Aufnahmen haben nur das Senderlogo, meist breit und flach – es bekommt eine eigene Plakatfläche im
         * Filmformat (2:3), der Balken sitzt an deren Unterkante wie bei Filmen (Nutzerwunsch 22.12.2026).
         */
        private fun fitPoster(h: VH) {
            val box = h.icon.parent as View
            val d = resources.displayMetrics.density
            val cardW = if (h.card && box.height > 0) minOf(box.width, box.height * 2 / 3) else 0
            val lp = h.icon.layoutParams as android.widget.FrameLayout.LayoutParams
            val want = if (cardW > 0) cardW else ViewGroup.LayoutParams.MATCH_PARENT
            if (lp.width != want) {
                lp.width = want
                lp.gravity = android.view.Gravity.CENTER_HORIZONTAL
                h.icon.layoutParams = lp
            }
            val pad = if (h.card) (12 * d).toInt() else 0
            if (h.icon.paddingLeft != pad) h.icon.setPadding(pad, pad, pad, pad)
            h.icon.setBackgroundResource(if (h.card) R.drawable.rec_poster else 0)
            fitPosterProgress(box, h.progress, if (cardW > 0) cardW.toFloat() / box.height else h.imageRatio)
            // „✓ Gesehen“ ebenfalls auf der Plakatfläche statt am Kachelrand
            val side = if (cardW > 0) (box.width - cardW) / 2 else 0
            val wl = h.watched.layoutParams as android.widget.FrameLayout.LayoutParams
            val left = side + (4 * d).toInt()
            if (wl.leftMargin != left) {
                wl.leftMargin = left
                wl.marginStart = left
                h.watched.layoutParams = wl
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val h = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_poster, parent, false))
            // Balken nur so breit wie das Plakat (wie in der Filmübersicht)
            (h.icon.parent as View).addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if (r - l != or - ol || b - t != ob - ot) h.icon.post { fitPoster(h) }
            }
            return h
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val row = rows[position]
            if (rowHeight > 0 && h.itemView.layoutParams.height != rowHeight) {
                h.itemView.layoutParams = h.itemView.layoutParams.apply { height = rowHeight }
            }
            h.name.text = Titles.clean(RecTitles.display(row.title))
            h.badge.text = row.badge
            h.badge.visibility = View.VISIBLE
            h.watched.visibility = if (row.watched) View.VISIBLE else View.GONE
            val f = row.progress
            h.progress.visibility = if (f != null) View.VISIBLE else View.GONE
            if (f != null) h.progress.progress = (f * 1000).toInt().coerceIn(0, 1000)
            h.progress.progressTintList = android.content.res.ColorStateList.valueOf(
                if (row.recording) RecDots.RED else Look.color(this@DownloadsActivity, R.attr.selSolid),
            )
            h.imageRatio = 0f
            h.card = row.cat == CAT_REC
            fitPoster(h)
            h.icon.load(row.icon.ifBlank { null }) {
                placeholder(R.drawable.placeholder)
                error(R.drawable.placeholder)
                fallback(R.drawable.placeholder)
                listener(onSuccess = { _, result ->
                    val d = result.drawable
                    if (d.intrinsicWidth > 0 && d.intrinsicHeight > 0) {
                        h.imageRatio = d.intrinsicWidth.toFloat() / d.intrinsicHeight
                        fitPoster(h)
                    }
                })
            }
            h.itemView.setOnClickListener {
                val pos = h.bindingAdapterPosition
                if (pos >= 0 && pos < rows.size) onClick(rows[pos])
            }
            // Gedrückthalten: keine Aktion (Nutzerwunsch) – verschlucken, damit danach auch kein Klick ausgelöst wird
            h.itemView.setOnLongClickListener { true }
        }
    }
}
