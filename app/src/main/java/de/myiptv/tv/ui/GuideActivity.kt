package de.myiptv.tv.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.TextPaint
import android.text.TextUtils
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import de.myiptv.tv.ui.GlassToast as Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.imageLoader
import coil.request.ImageRequest
import de.myiptv.tv.R
import de.myiptv.tv.data.CATEGORY_ALL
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.seconds

/**
 * Programmübersicht als Tabelle: links untereinander die Sender (nach Kategorien gruppiert), oben quer die
 * Uhrzeit. Gleiche Sender in mehreren Auflösungen (HD, FHD, …) erscheinen nur einmal. Die gerade laufende
 * Sendung ist farbig hinterlegt. ◄ ► wählen die Sendung, ▲ ▼ den Sender, OK spielt den Sender ab;
 * Zurück aus dem Player führt wieder hierher.
 */
class GuideActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(ScreenCompat.wrap(newBase))
    // 3D-Modus: Dialoge dieser Seite doppelt zeichnen
    override fun getSystemService(name: String): Any? =
        if (name == WINDOW_SERVICE) Stereo.windowManager(this, super.getSystemService(name)) else super.getSystemService(name)

    companion object {
        /** sichtbarer Zeitraum in Minuten */
        private const val WINDOW_MIN = 180L
        private const val STEP_MS = 30L * 60_000L
        private const val MIN_MS = 60_000L

        /** so viele Sendungen je Sender (reicht für einige Stunden) */
        private const val EPG_LIMIT = 40

        /** höchstens so viel Zukunft */
        private const val MAX_AHEAD_MS = 24L * 60 * MIN_MS

        /** Auflösungs- und Technikzusätze, an denen sich Doppelte unterscheiden */
        private val QUALITY = Regex(
            "(?i)\\b(UHD|FHD|HD|SD|4K|8K|HEVC|H\\.?26[45]|2160P?|1080P?|720P?|576P?|50\\s?FPS|60\\s?FPS|RAW|HQ|LQ|BACKUP)\\b",
        )

        /** Schlüssel, unter dem gleiche Sender zusammengefasst werden: „DAS ERSTE HD“ = „Das Erste FHD“ */
        fun channelKey(name: String): String {
            val base = Titles.stripCountry(name).replace(PACKAGE, "").replace(QUALITY, " ")
                .uppercase(Locale.ROOT).filter { it.isLetterOrDigit() }
            // gleiche Sender, verschieden geschrieben: „PROSIEBEN“ = „PRO 7“, „RTLZWEI“ = „RTL 2“ …
            var k = base
            for ((from, to) in ALIASES) k = k.replace(from, to)
            return k
        }

        /** Paket-/Anbieterwort vor dem Sendernamen, z. B. „VIP RTL HD“, „AMZ ARTE“ */
        private val PACKAGE = Regex("(?i)^\\s*\\|?(VIP|AMZ|MAGENTA|WOW|PRIME)\\|?\\s+")

        private val ALIASES = listOf(
            "PROSIEBEN" to "PRO7", "RTLZWEI" to "RTL2", "KABEL1" to "KABELEINS", "RTLTELEVISION" to "RTL",
            "SUPERRTLTOGGO" to "SUPERRTL", "TOGGOPLUS" to "TOGGO", "DASERSTE" to "ARD",
        )

        /** Bevorzugte Fassung, wenn ein Sender mehrfach vorkommt: FHD, dann HD, dann ohne Angabe, 4K, SD */
        private fun qualityRank(name: String): Int {
            val n = name.uppercase(Locale.ROOT)
            return when {
                Regex("\\bFHD\\b|1080").containsMatchIn(n) -> 0
                Regex("\\bHD\\b|720").containsMatchIn(n) -> 1
                Regex("\\bUHD\\b|\\b4K\\b|2160").containsMatchIn(n) -> 3
                Regex("\\bSD\\b").containsMatchIn(n) -> 4
                else -> 2
            }
        }

        /** Trennzeilen der Anbieter wie „-- DEUTSCHLAND --“ oder „##### SPORT #####“ sind keine Sender */
        private fun isSeparator(name: String): Boolean {
            val t = Titles.stripCountry(name).trim()
            val decor = "-=#*~_|•─═▬★"
            return t.length >= 2 && (t.take(2).all { it in decor } || t.takeLast(2).all { it in decor })
        }

        private fun floorStep(t: Long): Long = t - t % STEP_MS

        // ------------------------------------------------ Reiter „NFL“ (ganz links, nur auf Wunsch)
        private const val NFL_TAB = "🏈 NFL"

        /** höchstens so viele Sender werden nach NFL-Sendungen durchsucht */
        private const val NFL_MAX = 400

        /** Programmdaten für die Sport-Reiter, über mehrere Aufrufe der Seite (Schlüssel Profil|Sender) */
        private val epgCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<EpgEntry>>>()
        private const val EPG_CACHE_MS = 20L * 60 * 1000

        private val preloadScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        @Volatile private var preloadJob: Job? = null
        @Volatile private var preloadedAt = 0L
        @Volatile private var preloadedFor = ""

        /**
         * Programmübersicht vorladen (beim Öffnen von Live-TV): das Programm der Sender, die die Sport-Reiter
         * (CL, NFL) durchsuchen, schon im Hintergrund in [epgCache] holen – dieselbe Auswahl und Reihenfolge wie
         * dort (nur sichtbare Kategorien, Sport-Sender zuerst, je Sender die bevorzugte Fassung). Öffnet man dann
         * die Übersicht, liegen die Daten schon bereit. Höchstens alle 15 Minuten.
         */
        fun preload(context: Context) {
            val app = context.applicationContext
            val profile = Store.activeProfile(app) ?: return
            if (preloadJob?.isActive == true) return
            if (preloadedFor == profile.hash && System.currentTimeMillis() - preloadedAt < 15 * 60 * 1000L) return
            preloadJob = preloadScope.launch {
                try {
                    val source = Session.source(app) ?: return@launch
                    val cats = source.categories(Kind.LIVE)
                    val hidden = Store.hiddenCategories(app, profile, Kind.LIVE)
                    val catName = cats.associate { it.id to it.name }
                    val shown = cats.filter {
                        it.id != CATEGORY_ALL && it.id !in hidden && !BrowseActivity.ADULT.containsMatchIn(it.name)
                    }.mapTo(HashSet()) { it.id }
                    val all = source.items(Kind.LIVE, CATEGORY_ALL)
                    val byKey = HashMap<String, MutableList<StreamItem>>()
                    for (item in all) {
                        if (item.adult || item.folder || isSeparator(item.name) || item.group !in shown) continue
                        byKey.getOrPut(channelKey(item.name).ifEmpty { item.id }) { ArrayList() }.add(item)
                    }
                    fun sport(v: List<StreamItem>) = v.any { i ->
                        val c = catName[i.group] ?: ""
                        NFL_NAME.containsMatchIn(i.name) || CL_NAME.containsMatchIn(i.name) ||
                            NFL_BROADCASTER.containsMatchIn(i.name) || CL_BROADCASTER.containsMatchIn(i.name) ||
                            NFL_CATEGORY.containsMatchIn(c) || CL_CATEGORY.containsMatchIn(c)
                    }
                    fun order(v: List<StreamItem>) = when {
                        v.any { NFL_NAME.containsMatchIn(it.name) || CL_NAME.containsMatchIn(it.name) } -> 0
                        v.any { NFL_MAIN.containsMatchIn(it.name) || CL_MAIN.containsMatchIn(it.name) } -> 1
                        else -> 2
                    }
                    val list = byKey.values.filter { sport(it) }.sortedBy { order(it) }.take(NFL_MAX)
                        .map { v -> v.sortedBy { qualityRank(it.name) } }
                    val sem = Semaphore(8)
                    list.map { variants ->
                        launch {
                            sem.withPermit {
                                // Event-Sender brauchen kein Programm (Anstoss steht im Namen)
                                if (eventStart(variants.first().name) != null) return@withPermit
                                var any = false
                                for (v in variants.take(3)) {
                                    val key = profile.hash + "|" + v.id
                                    val cached = epgCache[key]
                                    val got = if (cached != null && System.currentTimeMillis() - cached.first < EPG_CACHE_MS) {
                                        cached.second
                                    } else {
                                        runCatching { source.epg(v, EPG_LIMIT).sortedBy { it.startMs } }.getOrNull()
                                            ?.also { epgCache[key] = System.currentTimeMillis() to it }
                                            ?: emptyList()
                                    }
                                    if (got.any { it.endMs > System.currentTimeMillis() }) { any = true; break }
                                }
                                // Anbieter ohne Programm (Sky Sport): öffentliche Daten vorladen (eigener Cache)
                                if (!any) runCatching { publicEpg(variants.first().name) }
                            }
                        }
                    }.joinAll()
                    preloadedAt = System.currentTimeMillis()
                    preloadedFor = profile.hash
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Vorladen ist nur ein Bonus – Fehler hier stören nicht
                }
            }
        }

        /** Sender, die schon dem Namen nach NFL zeigen (NFL Network, RedZone, Game Pass) */
        private val NFL_NAME = Regex("(?i)\\bNFL\\b|RED\\s?ZONE|GAME\\s?PASS")

        /** Sender, die NFL übertragen könnten – nur deren Programm wird durchsucht */
        private val NFL_BROADCASTER = Regex(
            "(?i)NFL|ESPN|DAZN|NITRO|\\bRTL\\b|PRO\\s?7\\s?MAXX|PROSIEBEN\\s?MAXX|\\bRAN\\b|SPORT|\\bFOX\\b|\\bCBS\\b|" +
                "\\bNBC\\b|\\bABC\\b|PRIME|AMAZON|PEACOCK|PARAMOUNT|NETFLIX|YOUTUBE",
        )
        /** die Sender, die in Deutschland NFL zeigen – werden vor allen anderen durchsucht */
        private val NFL_MAIN = Regex("(?i)SKY\\s?SPORT|DAZN|\\bRTL\\b|NITRO|\\bRAN\\b|PRO\\s?7\\s?MAXX|PROSIEBEN\\s?MAXX|ESPN")
        private val NFL_CATEGORY = Regex("(?i)SPORT|NFL|USA|\\bUS\\b|DAZN|ESPN|PPV|EVENT")

        /** Inhalte mit NFL-Bezug (Titel oder Beschreibung der Sendung) */
        private val NFL_CONTENT = Regex(
            "(?i)\\bNFL\\b|SUPER\\s?BOWL|AMERICAN\\s?FOOTBALL|RED\\s?ZONE|NIGHT\\s?FOOTBALL|TOUCHDOWN|\\bRAN\\s?FOOTBALL",
        )
        private val NFL_TEAMS = Regex(
            "(?i)\\b(Chiefs|Eagles|Patriots|Packers|Cowboys|49ers|Steelers|Ravens|Bills|Bengals|Broncos|Raiders|" +
                "Chargers|Dolphins|Jets|Giants|Commanders|Bears|Lions|Vikings|Saints|Buccaneers|Falcons|Panthers|" +
                "Seahawks|Rams|Cardinals|Texans|Colts|Jaguars|Titans|Browns)\\b",
        )

        /** Anstoss im Namen eines Event-Senders: „(26.11 18:57)“ oder „(26.11.2026 18:30)“, deutsche Zeit */
        private val EVENT_TIME = Regex("\\((\\d{1,2})\\.(\\d{1,2})\\.?(\\d{4})?\\s+(\\d{1,2}):(\\d{2})\\)\\s*$")

        /** andere Schreibweise: „(2026-11-26 18:15:00)“ */
        private val EVENT_TIME_ISO = Regex("\\((\\d{4})-(\\d{2})-(\\d{2})\\s+(\\d{1,2}):(\\d{2})(?::\\d{2})?\\)\\s*$")

        private fun eventStart(name: String): Long? {
            val n = name.trim()
            val iso = EVENT_TIME_ISO.find(n)
            val m = EVENT_TIME.find(n)
            val (d, mo, y, h, mi) = when {
                iso != null -> iso.destructured.let { (yy, mm, dd, hh, mn) -> listOf(dd, mm, yy, hh, mn) }
                m != null -> m.destructured.toList()
                else -> return null
            }
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Europe/Berlin"))
            val now = cal.timeInMillis
            cal.set(java.util.Calendar.SECOND, 0)
            cal.set(java.util.Calendar.MILLISECOND, 0)
            cal.set(java.util.Calendar.MONTH, (mo.toIntOrNull() ?: return null) - 1)
            cal.set(java.util.Calendar.DAY_OF_MONTH, d.toIntOrNull() ?: return null)
            cal.set(java.util.Calendar.HOUR_OF_DAY, h.toIntOrNull() ?: return null)
            cal.set(java.util.Calendar.MINUTE, mi.toIntOrNull() ?: return null)
            if (y.isNotEmpty()) cal.set(java.util.Calendar.YEAR, y.toInt())
            // ohne Jahr: zum Jahreswechsel liegt „02.01“ im nächsten Jahr
            else if (cal.timeInMillis < now - 180L * 24 * 60 * MIN_MS) cal.add(java.util.Calendar.YEAR, 1)
            return cal.timeInMillis
        }

        /** Teamnamen allein sind mehrdeutig (Baseball, Eishockey) – nur zusammen mit „Football“ */
        /** Live-Übertragung: „LIVE“ bzw. „(L)“ in Titel oder Beschreibung, aber keine Wiederholung/Zusammenfassung */
        private val LIVE_MARK = Regex("(?i)\\bLIVE\\b|\\(L\\)|\\bLive-|\\bLIVE:")
        private val NOT_LIVE = Regex(
            "(?i)Highlights?|Wiederholung|Replay|Re-?Live|Zusammenfassung|Rückblick|Classics?|Best of|" +
                "Magazin|Vorbericht|Recap|Rewind|\\(WH\\)|\\(W\\)",
        )

        private fun isLiveShow(e: EpgEntry): Boolean =
            LIVE_MARK.containsMatchIn(e.title + " " + e.description) && !NOT_LIVE.containsMatchIn(e.title)

        private fun isNfl(e: EpgEntry): Boolean {
            val t = e.title + " " + e.description
            return NFL_CONTENT.containsMatchIn(t) || (t.contains("Football", ignoreCase = true) && NFL_TEAMS.containsMatchIn(t))
        }

        // ------------------------------------------------ Reiter „Champions League“ (Fußball, Herren)
        private const val CL_TAB = "⚽ CL"
        private val CL_NAME = Regex("(?i)CHAMPIONS\\s?LEAGUE|\\bUCL\\b")
        private val CL_BROADCASTER = Regex(
            "(?i)DAZN|PRIME|AMAZON|SKY\\s?SPORT|SPORT|CHAMPIONS|UEFA|\\bZDF\\b|PARAMOUNT|CANAL|BEIN|TNT",
        )
        /** in Deutschland: DAZN (fast alle Spiele) und Prime Video (Dienstags-Topspiel) */
        private val CL_MAIN = Regex("(?i)DAZN|PRIME|AMAZON|CHAMPIONS\\s?LEAGUE")
        private val CL_CATEGORY = Regex("(?i)SPORT|DAZN|CHAMPIONS|PPV|EVENT|FUSSBALL|FUßBALL|FOOTBALL|SOCCER|PRIME|AMAZON")
        private val CL_CONTENT = Regex("(?i)CHAMPIONS\\s?LEAGUE|\\bUCL\\b|KÖNIGSKLASSE")

        /** gleiche Wettbewerbsnamen anderer Sportarten / Jugend / Frauen und Begleitsendungen */
        private val CL_NOT = Regex(
            "(?i)YOUTH|WOMEN|FRAUEN|\\bU\\s?19\\b|MAGAZIN|MAGAZINE|\\bSHOW\\b|HIGHLIGHT|GOALS|\\bTORE\\b|RÜCKBLICK|" +
                "COUNTDOWN|PRESSEKONFERENZ|AUSLOSUNG|\\bDRAW\\b|HANDBALL|BASKETBALL|EISHOCKEY|HOCKEY|VOLLEY|FUTSAL|" +
                "DARTS|TISCHTENNIS|ESPORTS?|KONFERENZ-?ANALYSE",
        )

        private fun isChampionsLeague(e: EpgEntry): Boolean =
            CL_CONTENT.containsMatchIn(e.title + " " + e.description) && !CL_NOT.containsMatchIn(e.title)

        /**
         * Live-Spiel: mit Live-Kennzeichen – oder (DAZN schreibt kein „Live“ dazu) lang genug für ein Spiel
         * (ab 100 Min.) und keine Wiederholung/Zusammenfassung
         */
        private fun isLiveMatch(e: EpgEntry): Boolean =
            isLiveShow(e) || (e.endMs - e.startMs >= 100 * MIN_MS && !NOT_LIVE.containsMatchIn(e.title + " " + e.description))

        /** Regionalfassungen (RTL Bayern, RTL Nord …) – der Hauptsender hat Vorrang */
        private val REGIONAL = Regex(
            "(?i)BAYERN|\\bNORD\\b|HESSEN|\\bNRW\\b|NORDRHEIN|WESTFALEN|HAMBURG|NIEDERSACHSEN|BREMEN|RHEIN|NECKAR|" +
                "SCHLESWIG|HOLSTEIN|\\bHH\\b|\\bHB\\b|\\bNDS\\b|SACHSEN|THÜRINGEN|BERLIN|BRANDENBURG|BADEN|WÜRTTEMBERG|" +
                "AUSTRIA|ÖSTERREICH|SCHWEIZ",
        )

        /**
         * Laufende und kommende Sendungen eines Senders (vergangene fallen weg), nach Zeit sortiert.
         * Liefert der Anbieter für diesen Eintrag nichts, werden die Daten desselben Senders aus einer anderen
         * Kategorie bzw. Fassung genommen.
         */
        // der Anbieter liefert ab dem frühen Morgen – genug anfragen, damit nach dem Wegfiltern noch Kommendes bleibt
        suspend fun upcomingEpg(source: Source, item: StreamItem, limit: Int = EPG_LIMIT): List<EpgEntry> {
            suspend fun load(i: StreamItem): List<EpgEntry> {
                val now = System.currentTimeMillis()
                return try {
                    source.epg(i, limit).filter { it.endMs > now }.sortedBy { it.startMs }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            load(item).let { if (it.isNotEmpty()) return it }
            val key = channelKey(item.name)
            if (key.isEmpty()) return emptyList()
            val all = try {
                source.items(Kind.LIVE, CATEGORY_ALL)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val others = withContext(Dispatchers.Default) {
                all.filter { it.id != item.id && !it.adult && channelKey(it.name) == key }.sortedBy { qualityRank(it.name) }
            }
            for (o in others.take(8)) load(o).let { if (it.isNotEmpty()) return it }
            val now = System.currentTimeMillis()
            return publicEpg(item.name).filter { it.endMs > now }
        }

        /** öffentliche Programmdaten (MagentaTV) für Sender, zu denen der Anbieter nichts liefert, z. B. Sky Sport */
        suspend fun publicEpg(name: String): List<EpgEntry> = de.myiptv.tv.data.PublicEpg.epg(name) { channelKey(it) }
    }

    /** Zeile der Tabelle (die Kategorie steht in den Reitern oben) */
    private sealed class Row {
        /** [variants]: alle Fassungen des Senders (FHD, HD, …), die bevorzugte zuerst – für die Programmdaten */
        class Channel(
            val item: StreamItem,
            val queue: List<StreamItem>,
            val queueIndex: Int,
            val variants: List<StreamItem>,
        ) : Row()
    }

    private lateinit var source: Source
    private lateinit var profile: Profile
    private lateinit var rv: RecyclerView
    private lateinit var header: TimeHeader
    private lateinit var infoTitle: TextView
    private lateinit var infoTime: TextView
    private lateinit var infoDesc: TextView

    private var rows: List<Row> = emptyList()

    /** alle Kategorien mit ihren Sendern; angezeigt wird immer eine (Reiter oben) */
    private var categories: List<Pair<String, List<Row.Channel>>> = emptyList()
    private var catIndex = 0

    /**
     * Sport-Reiter ganz links (NFL, Champions League): zeigen nur Live-Übertragungen, die heute laufen oder
     * noch kommen, nach Startzeit sortiert. Je Reiter: Kandidaten (je Sender alle Fassungen), Treffer, Suchstand.
     */
    private class SportTab(
        val label: String,
        val noun: String,
        /** Sender, die schon dem Namen nach diesen Sport zeigen (NFL Network, „Champions League 1“, Event-Sender) */
        val nameRe: Regex,
        /** mögliche Überträger – nur deren Programm wird durchsucht */
        val broadcasterRe: Regex,
        /** Hauptüberträger in Deutschland – werden zuerst durchsucht */
        val mainRe: Regex,
        val categoryRe: Regex,
        /** passt die Sendung inhaltlich? */
        val isContent: (EpgEntry) -> Boolean,
        /** ist es eine Live-Übertragung (keine Wiederholung, Magazin …)? */
        val isLive: (EpgEntry) -> Boolean,
        /** Mannschaften – erkennen dasselbe Spiel auf verschiedenen Event-Sendern (null = über den Namen) */
        val teamsRe: Regex?,
        /** so lange gilt ein Spiel eines Event-Senders ab Anstoss als laufend */
        val eventMs: Long,
    ) {
        var candidates: List<List<StreamItem>> = emptyList()
        val found = ArrayList<Pair<Long, List<StreamItem>>>()
        val keys = HashMap<String, Pair<Long, List<StreamItem>>>()
        val startOf = HashMap<String, Long>()
        var rows: List<Row.Channel> = emptyList()
        var job: Job? = null
        var checked = 0
        var done = false
    }

    private val sportTabs = listOf(
        SportTab(
            CL_TAB, "CL", CL_NAME, CL_BROADCASTER, CL_MAIN, CL_CATEGORY,
            { isChampionsLeague(it) }, { isLiveMatch(it) }, null, 150 * MIN_MS,
        ),
        SportTab(
            NFL_TAB, "NFL", NFL_NAME, NFL_BROADCASTER, NFL_MAIN, NFL_CATEGORY,
            { isNfl(it) }, { isLiveShow(it) }, NFL_TEAMS, 4 * 60 * MIN_MS,
        ),
    )

    /** sichtbare (nicht versteckte) Kategorien */
    private var shownIds: Set<String> = emptySet()

    private fun hiddenRank(variants: List<StreamItem>): Int = if (variants.any { it.group in shownIds }) 0 else 1

    /** der gerade gezeigte Sport-Reiter oder null */
    private val currentSport: SportTab? get() = sportTabs.getOrNull(catIndex)
    private lateinit var tabs: android.widget.LinearLayout
    private val epg = HashMap<String, List<EpgEntry>>()
    private val loading = HashSet<String>()

    /** Sender ohne Programmdaten → Zeitpunkt der Anfrage; nach einer Minute wird erneut gefragt */
    private val emptyAt = HashMap<String, Long>()
    private val logos = HashMap<String, Drawable?>()
    private val gate = Semaphore(4)

    // Zeitfenster und gewählter Zeitpunkt (die Sendung, die ihn enthält, ist ausgewählt)
    private var now = System.currentTimeMillis()
    private var windowStart = floorStep(now)
    private var cursor = now
    private val windowEnd: Long get() = windowStart + WINDOW_MIN * MIN_MS

    private val timeFmt = SimpleDateFormat("HH:mm", Locale.GERMANY)

    /** „HH:mm“ ohne bei jedem Zeichnen ein neues Datum anzulegen */
    private val tmpDate = Date()

    private fun clock(t: Long): String {
        tmpDate.time = t
        return timeFmt.format(tmpDate)
    }
    private val dayFmt = SimpleDateFormat("EE dd.MM.", Locale.GERMANY)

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
        setContentView(R.layout.activity_guide)
        infoTitle = findViewById(R.id.guideTitle)
        infoTime = findViewById(R.id.guideTime)
        infoDesc = findViewById(R.id.guideDesc)
        infoTitle.text = getString(R.string.epg_guide)
        header = TimeHeader(this)
        findViewById<FrameLayout>(R.id.timeHeader).addView(header, ViewGroup.LayoutParams(-1, -1))
        tabs = findViewById(R.id.guideTabs)
        rv = findViewById(R.id.guideRows)
        rv.layoutManager = LinearLayoutManager(this)
        rv.itemAnimator = null
        rv.setHasFixedSize(true)
        rv.adapter = adapter
        load()
        // Uhrzeit-Linie und „läuft gerade“ jede halbe Minute nachziehen
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    tick()
                    delay(30.seconds)
                }
            }
        }
    }

    // ---------------------------------------------------------------- Aufnahme

    /** geplante Aufnahmen als „Adresse|Sendungsbeginn“ (gelber Punkt im Raster) */
    private var planKeys: Set<String> = emptySet()
    private val urlCache = HashMap<String, String>()
    private val recChanged = Runnable { reloadPlans() }

    private fun urlOf(item: StreamItem): String = urlCache.getOrPut(item.id) { source.streamUrl(item) }

    /** Adressen aller Fassungen eines Senders – aufgenommen/geplant kann jede davon sein */
    private fun urlsOf(variants: List<StreamItem>): List<String> = variants.map { urlOf(it) }

    private fun reloadPlans() {
        planKeys = RecordingPlans.plans(this).map { it.url + "|" + it.showStart }.toSet()
        if (::rv.isInitialized) refreshAll()
        updateTabDots()
    }

    /** Sendung: [RecDots.REC] wird gerade aufgenommen, [RecDots.PLAN] Aufnahme geplant */
    private fun showState(urls: List<String>, e: EpgEntry): Int {
        var s = 0
        if (urls.any { "$it|${e.startMs}" in planKeys }) s = s or RecDots.PLAN
        val r = LiveRecorder.active
        // nur die aufgenommene Sendung selbst – Vor-/Nachlauf ragt in die Nachbarsendungen, die zählen nicht
        if (r != null && r.url in urls && r.covers(e.startMs, e.endMs) && e.endMs > now) s = s or RecDots.REC
        return s
    }

    /** Reiter: Punkte, wenn darin ein Sender aufgenommen wird (rot) bzw. geplant ist (gelb) */
    private fun updateTabDots() {
        if (!::tabs.isInitialized) return
        val recUrl = LiveRecorder.active?.url
        val planUrls = RecordingPlans.urls(this)
        val d = density
        val rec = LiveRecorder.active
        for (k in 0 until tabs.childCount) {
            val tab = tabs.getChildAt(k) as? TextView ?: continue
            var s = 0
            if (recUrl != null || planUrls.isNotEmpty()) {
                if (k < sportTabs.size) {
                    // Sport-Reiter: nur wenn genau das Spiel aufgenommen wird bzw. geplant ist (nicht irgendeine
                    // andere Sendung desselben Senders)
                    val sport = sportTabs[k]
                    for (row in sport.rows) {
                        val start = sport.startOf[row.item.id] ?: continue
                        val urls = urlsOf(row.variants)
                        if (urls.any { "$it|$start" in planKeys }) s = s or RecDots.PLAN
                        if (rec != null && rec.url in urls && rec.covers(start, start + 60_000L)) s = s or RecDots.REC
                    }
                } else {
                    // Kategorie: nur Sender, die wirklich in dieser Kategorie stehen – die Fassungen aus anderen
                    // Kategorien (nur fürs Programm angehängt) zählen nicht, sonst leuchten mehrere Reiter
                    for (row in categories.getOrNull(k)?.second ?: emptyList()) {
                        for (v in row.variants) {
                            if (v.group != row.item.group) continue
                            val u = urlOf(v)
                            if (u == recUrl) s = s or RecDots.REC
                            if (u in planUrls) s = s or RecDots.PLAN
                        }
                        if (s == RecDots.REC or RecDots.PLAN) break
                    }
                }
            }
            tab.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, RecDots.drawable(s), 0)
            tab.compoundDrawablePadding = (8 * d).toInt()
        }
    }

    /** Punkte nebeneinander zeichnen (gelb geplant, rot läuft), rechtsbündig an [right] */
    private fun drawDots(canvas: Canvas, paint: Paint, state: Int, right: Float, cy: Float) {
        val r = 4.5f * density
        var x = right - r
        if (state and RecDots.REC != 0) {
            paint.color = RecDots.RED
            canvas.drawCircle(x, cy, r, paint)
            x -= 3 * r
        }
        if (state and RecDots.PLAN != 0) {
            paint.color = RecDots.YELLOW
            canvas.drawCircle(x, cy, r, paint)
        }
    }

    override fun onStart() {
        super.onStart()
        LiveRecorder.addListener(recChanged)
    }

    override fun onStop() {
        super.onStop()
        LiveRecorder.removeListener(recChanged)
    }

    /** OK lang auf einer Sendung: aufnehmen (jetzt oder geplant), geplante löschen, laufende beenden */
    private fun recordMenu(pos: Int) {
        val row = rows.getOrNull(pos) as? Row.Channel ?: return
        val e = epg[row.item.id]?.firstOrNull { cursor >= it.startMs && cursor < it.endMs }
        if (e == null) {
            Toast.makeText(this, "Keine Sendung gewählt – für diesen Zeitpunkt gibt es keine Programmdaten", Toast.LENGTH_LONG).show()
            return
        }
        val url = urlOf(row.item)
        if (url.isBlank() || url.contains(".m3u8", ignoreCase = true)) {
            Toast.makeText(this, "Bei diesem Sender ist keine Aufnahme möglich", Toast.LENGTH_LONG).show()
            return
        }
        val channel = row.item.displayName
        val running = now >= e.startMs && now < e.endMs
        // geplant/aufgenommen kann auch eine andere Fassung desselben Senders sein
        val urls = urlsOf(row.variants)
        val plan = urls.firstNotNullOfOrNull { RecordingPlans.find(this, it, e.startMs) }
        val active = LiveRecorder.active?.takeIf { it.url in urls && it.covers(e.startMs, e.endMs) && e.endMs > now }
        val options = ArrayList<Pair<String, () -> Unit>>()
        when {
            plan != null -> options += "🗑  Geplante Aufnahme löschen" to {
                RecordingPlans.remove(this, plan.id)
                Toast.makeText(this, "Geplante Aufnahme gelöscht", Toast.LENGTH_SHORT).show()
                reloadPlans()
            }
            active != null -> options += "⏹  Aufnahme beenden (läuft bis ${LiveRecorder.timeText(active.endWall)})" to {
                LiveRecorder.stop()
                Toast.makeText(this, "⏹ Aufnahme beendet – gespeichert in „Downloads“", Toast.LENGTH_LONG).show()
                reloadPlans()
            }
            else -> options += (if (running) "⏺  Jetzt aufnehmen (bis ${clock(e.endMs)})" else "⏺  Aufnahme planen") to {
                planRecording(row.item, channel, url, e, running)
            }
        }
        options += "▶  $channel ansehen" to { play(pos) }
        val time = (if (running) "läuft" else dayLabel(e.startMs)) + ", " + clock(e.startMs) + " – " + clock(e.endMs)
        AlertDialog.Builder(this)
            .setTitle(e.title + "  ·  " + time)
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .show3d()
    }

    private fun planRecording(item: StreamItem, channel: String, url: String, e: EpgEntry, running: Boolean) {
        DownloadPicker.withTargetDir(this, "Es wurde keine Aufnahme geplant.") {
            val stamp = java.text.SimpleDateFormat("dd.MM.yyyy, HH.mm", java.util.Locale.GERMANY).format(Date(e.startMs))
            val recTitle = "$channel – ${e.title} ($stamp)"
            val error = RecordingPlans.add(this, channel, recTitle, item.icon, url, e.startMs, e.endMs)
            // Sendung laut Programm merken – „Details“ in Downloads zeigt sie
            if (error == null) Store.setRecordingInfo(this, recTitle, e.title, e.description, e.startMs, e.endMs)
            if (error != null) {
                AlertDialog.Builder(this)
                    .setTitle("Aufnahme nicht möglich")
                    .setMessage(error)
                    .setPositiveButton("OK", null)
                    .showFocused()
                return@withTargetDir
            }
            val msg = if (running) "⏺ Aufnahme startet – „${e.title}“ bis ${clock(e.endMs + LiveRecorder.POST_PAD_MS)}"
            else "⏺ Aufnahme geplant: „${e.title}“, ${dayLabel(e.startMs)} ${clock(e.startMs)}"
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            reloadPlans()
        }
    }

    override fun onResume() {
        super.onResume()
        reloadPlans()
        // zurück aus dem Player: Sender ohne Daten gleich noch einmal versuchen
        if (emptyAt.isNotEmpty()) {
            emptyAt.clear()
            for (i in 0 until rv.childCount) {
                val pos = rv.getChildAdapterPosition(rv.getChildAt(i))
                (rows.getOrNull(pos) as? Row.Channel)?.let { ensureEpg(it) }
            }
        }
    }

    private fun tick() {
        val old = now
        now = System.currentTimeMillis()
        // läuft die Zeit über den gewählten Zeitpunkt hinaus, wandert er mit
        if (cursor < now && cursor >= old - MIN_MS) cursor = now
        if (windowStart < floorStep(now) && cursor >= floorStep(now)) windowStart = floorStep(now)
        // sichtbare Sender ohne Daten erneut anfragen (höchstens einmal pro Minute)
        if (::rv.isInitialized) for (i in 0 until rv.childCount) {
            val pos = rv.getChildAdapterPosition(rv.getChildAt(i))
            (rows.getOrNull(pos) as? Row.Channel)?.let { ensureEpg(it) }
        }
        refreshAll()
    }

    // ---------------------------------------------------------------- Daten

    private fun load() {
        val progress = findViewById<ProgressBar>(R.id.guideProgress)
        lifecycleScope.launch {
            val built = try {
                buildRows()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                progress.visibility = View.GONE
                showEmpty("Fehler beim Laden:\n" + (e.message ?: e.javaClass.simpleName))
                return@launch
            }
            progress.visibility = View.GONE
            if (built.isEmpty()) {
                showEmpty("Keine Sender gefunden")
                return@launch
            }
            // ganz links die Sport-Reiter – die Seite öffnet mit dem Fokus auf dem ersten (CL)
            categories = sportTabs.map { it.label to emptyList<Row.Channel>() } + built
            buildTabs()
            updateTabDots()
            selectCategory(0)
            tabs.post { focusTab() }
        }
    }

    /** Reiter für die Kategorien; schon das Darüberwandern mit ◄ ► zeigt die Kategorie an */
    private fun buildTabs() {
        tabs.removeAllViews()
        val d = density
        categories.forEachIndexed { i, (name, _) ->
            val tab = TextView(this).apply {
                text = name
                textSize = 15f
                setTextColor(Color.WHITE)
                textSize = 17f
                setPadding((14 * d).toInt(), (6 * d).toInt(), (14 * d).toInt(), (6 * d).toInt())
                setBackgroundResource(R.drawable.item_bg)
                isFocusable = true
                isClickable = true
                setOnFocusChangeListener { _, has -> if (has && i != catIndex) selectCategory(i) }
                setOnClickListener { focusRow(0) }
            }
            val lp = android.widget.LinearLayout.LayoutParams(-2, -2)
            lp.marginEnd = (6 * d).toInt()
            tabs.addView(tab, lp)
        }
    }

    private fun selectCategory(i: Int) {
        catIndex = i
        val sport = currentSport
        if (sport != null) startScan(sport)
        rows = sport?.rows ?: categories[i].second
        @SuppressLint("NotifyDataSetChanged")
        adapter.notifyDataSetChanged()
        rv.scrollToPosition(0)
        // oben: welche Kategorie gerade gezeigt wird
        infoTitle.text = categories[i].first
        infoTime.text = if (sport != null) status(sport) else "${rows.size} Sender  ·  ▼ zur Tabelle  ·  ◄ ► andere Kategorie"
        infoDesc.text = ""
        for (k in 0 until tabs.childCount) {
            val t = tabs.getChildAt(k) as TextView
            val sel = k == i
            t.setTextColor(if (sel) 0xFF8FB8FF.toInt() else Color.WHITE)
            t.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun showEmpty(text: String) {
        findViewById<TextView>(R.id.guideEmpty).apply {
            this.text = text
            visibility = View.VISIBLE
        }
    }

    /** Kategorien in der Reihenfolge des Anbieters (ohne ausgeblendete und Erwachsene), je Sender nur einmal. */
    private suspend fun buildRows(): List<Pair<String, List<Row.Channel>>> {
        val cats = source.categories(Kind.LIVE)
        val hidden = Store.hiddenCategories(this, profile, Kind.LIVE)
        val shownCats = cats.filter {
            it.id != CATEGORY_ALL && it.id !in hidden && !BrowseActivity.ADULT.containsMatchIn(it.name)
        }
        val all = try {
            source.items(Kind.LIVE, CATEGORY_ALL)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        val byGroup: Map<String, List<StreamItem>> = if (all.isNotEmpty()) {
            all.groupBy { it.group }
        } else {
            // Anbieter ohne Gesamtliste: Kategorien einzeln laden
            shownCats.associate { c ->
                c.id to try {
                    source.items(Kind.LIVE, c.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }
        return withContext(Dispatchers.Default) {
            // derselbe Sender in allen Kategorien (z. B. ARTE in DEUTSCHLAND und AMZ DEUTSCHLAND) – hat er in
            // einer Kategorie keine Programmdaten, werden die aus einer anderen genommen
            val everywhere = HashMap<String, MutableList<StreamItem>>()
            for (item in byGroup.values.flatten()) {
                if (item.adult || item.folder || isSeparator(item.name)) continue
                everywhere.getOrPut(channelKey(item.name).ifEmpty { item.id }) { ArrayList() }.add(item)
            }
            for (s in sportTabs) s.candidates = candidates(s, cats, shownCats, everywhere)
            val out = ArrayList<Pair<String, List<Row.Channel>>>()
            for (c in shownCats) {
                val list = byGroup[c.id] ?: continue
                // gleiche Sender zusammenfassen; Position bleibt die des ersten Vorkommens
                val groups = LinkedHashMap<String, MutableList<StreamItem>>()
                for (item in list) {
                    if (item.adult || item.folder || isSeparator(item.name)) continue
                    groups.getOrPut(channelKey(item.name).ifEmpty { item.id }) { ArrayList() }.add(item)
                }
                if (groups.isEmpty()) continue
                val variants = groups.map { (key, v) ->
                    val local = v.sortedBy { qualityRank(it.name) }
                    val localIds = local.mapTo(HashSet()) { it.id }
                    local + (everywhere[key] ?: emptyList()).filter { it.id !in localIds }.sortedBy { qualityRank(it.name) }
                }
                val queue = variants.map { it.first() }
                out += Titles.stripCountry(c.name) to queue.mapIndexed { i, item -> Row.Channel(item, queue, i, variants[i]) }
            }
            out
        }
    }

    /**
     * Sender, deren Programm für den NFL-Reiter durchsucht wird – nur aus sichtbaren (nicht versteckten)
     * Kategorien, ohne Erwachsene: alle mit „NFL“ im Namen und die möglichen Überträger (Sky Sport, RTL,
     * DAZN, ESPN …). NFL-Sender zuerst, dann die deutschen Hauptüberträger.
     */
    private fun candidates(
        s: SportTab,
        cats: List<de.myiptv.tv.data.Category>,
        shownCats: List<de.myiptv.tv.data.Category>,
        everywhere: Map<String, List<StreamItem>>,
    ): List<List<StreamItem>> {
        val shown = shownCats.mapTo(HashSet()) { it.id }
        shownIds = shown
        val catName = cats.associate { it.id to it.name }
        val out = ArrayList<List<StreamItem>>()
        for (list in everywhere.values) {
            // nur Sender aus nicht versteckten Kategorien (Nutzerwunsch)
            val usable = list.filter { it.group in shown && !BrowseActivity.ADULT.containsMatchIn(catName[it.group] ?: "") }
            if (usable.isEmpty()) continue
            val named = usable.any { s.nameRe.containsMatchIn(it.name) }
            val likely = usable.any {
                s.broadcasterRe.containsMatchIn(it.name) || s.categoryRe.containsMatchIn(catName[it.group] ?: "")
            }
            if (named || likely) out += usable.sortedBy { qualityRank(it.name) }
        }
        // zuerst durchsuchen: Sender dieses Sports, dann die deutschen Hauptüberträger – so fallen sie nie
        // unter die Höchstzahl
        return out.sortedWith(
            compareBy { v ->
                if (v.any { s.nameRe.containsMatchIn(it.name) }) 0 else if (v.any { s.mainRe.containsMatchIn(it.name) }) 1 else 2
            },
        ).take(NFL_MAX)
    }

    /**
     * Programm einer Fassung – beide Sport-Reiter nutzen es. Bleibt 20 Min. über den Seitenaufruf hinaus
     * gespeichert ([epgCache]): wer die Übersicht erneut öffnet, muss nicht wieder Hunderte Sender abfragen.
     */
    private suspend fun rawEpgOf(v: StreamItem): List<EpgEntry> {
        val key = profile.hash + "|" + v.id
        val now = System.currentTimeMillis()
        epgCache[key]?.let { (t, list) -> if (now - t < EPG_CACHE_MS) return list }
        val list = try {
            source.epg(v, EPG_LIMIT).sortedBy { it.startMs }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        epgCache[key] = now to list
        return list
    }

    /** Durchsucht die Kandidaten (einmal pro Aufruf der Seite, erst wenn der Reiter gewählt wird). */
    private fun startScan(s: SportTab) {
        if (s.job != null) return
        // „heute“ reicht bis 6 Uhr früh – die Nachtspiele (z. B. 02:15) gehören noch zum Abend
        val dayEnd = floorDay(System.currentTimeMillis()) + 30 * 60 * MIN_MS
        s.job = lifecycleScope.launch {
            val sem = Semaphore(12)
            s.candidates.map { variants ->
                launch {
                    val hit = sem.withPermit { check(s, variants, dayEnd) }
                    s.checked++
                    if (hit != null) addHit(s, hit, variants) else updateStatus(s)
                }
            }.joinAll()
            s.done = true
            updateStatus(s)
        }
    }

    /**
     * Erste NFL-Live-Sendung, die heute noch läuft oder kommt – oder null. Bei NFL-Sendern zählt jede
     * Live-Sendung; Event-Sender über die Anstosszeit im Namen.
     */
    private suspend fun check(s: SportTab, variants: List<StreamItem>, dayEnd: Long): EpgEntry? {
        val named = variants.any { s.nameRe.containsMatchIn(it.name) }
        fun pick(list: List<EpgEntry>) = list.firstOrNull { (named || s.isContent(it)) && s.isLive(it) }
        // Event-Sender: Spiel und Anstoss stehen im Namen („NFL GAME PASS - BEARS @ LIONS (26.11 18:57)“)
        if (named) {
            val first = variants.first()
            val start = eventStart(first.name)
            if (start != null) {
                val now = System.currentTimeMillis()
                if (start + s.eventMs <= now || start >= dayEnd) return null
                val title = eventTitle(first.name)
                val entry = EpgEntry(title, "Live-Übertragung (Zeit laut Sendername)", start, start + s.eventMs)
                epg[first.id] = listOf(entry)
                return entry
            }
        }
        for (v in variants.take(3)) {
            val list = rawEpgOf(v)
            val now = System.currentTimeMillis()
            val today = list.filter { it.endMs > now && it.startMs < dayEnd }
            if (today.isEmpty()) continue
            // gleich für die Tabelle merken, dann muss nicht noch einmal gefragt werden
            epg[variants.first().id] = list
            // nur Live-Übertragungen (keine Wiederholungen, Magazine, Zusammenfassungen)
            return pick(today)
        }
        // Anbieter liefert nichts (z. B. alle Sky-Sport-Sender): öffentliche Programmdaten
        val pub = publicEpg(variants.first().name)
        val now = System.currentTimeMillis()
        val pubToday = pub.filter { it.endMs > now && it.startMs < dayEnd }
        if (pubToday.isNotEmpty()) {
            epg[variants.first().id] = pub
            pick(pubToday)?.let { return it }
        }
        // ohne Programmdaten ist keine Live-Sendung erkennbar – nur echte Live-Übertragungen zeigen (Nutzerwunsch)
        return null
    }


    /** Fassung mit deutschem Kommentar zuerst, fremdsprachige Fassungen zuletzt */
    private fun eventRank(name: String): Int = when {
        name.contains("GERMAN", true) || name.contains("DEUTSCH", true) -> 0
        Regex("(?i)SPANISH|FRENCH BROADCAST|PRIME VISION|ESPAÑOL").containsMatchIn(name) -> 2
        else -> 1
    }

    /**
     * Welche Fassung bleibt, wenn dieselbe Übertragung mehrfach vorkommt: deutscher Kommentar vor
     * fremdsprachigem, Hauptsender vor Regionalfassung (RTL vor RTL Bayern), sonst der kürzere Name.
     */
    private fun showRank(name: String): Int =
        eventRank(name) * 1000 + (if (REGIONAL.containsMatchIn(Titles.stripCountry(name))) 500 else 0) +
            channelKey(name).length

    /** Event-Sender: Titel ohne Länderkennung und Anstosszeit */
    private fun eventTitle(name: String): String =
        Titles.stripCountry(name).replace(EVENT_TIME, "").replace(EVENT_TIME_ISO, "").trim()

    /**
     * Treffer einsortieren (nach Startzeit – laufende damit oben); dieselbe Übertragung nur einmal.
     * Der Fokus bleibt auf seinem Sender.
     */
    private fun addHit(s: SportTab, hit: EpgEntry, variants: List<StreamItem>) {
        val start = hit.startMs
        val name = variants.first().name
        val key = if (eventStart(name) != null) {
            val teams = s.teamsRe?.findAll(name)?.map { it.value.uppercase(Locale.ROOT) }?.toList().orEmpty()
            val match = if (teams.size >= 2) {
                teams.joinToString("-")
            } else {
                // ohne Teamliste: Name ohne Zusätze in Klammern (Sprache, Kamera …)
                eventTitle(name).replace(Regex("\\([^)]*\\)"), "").uppercase(Locale.ROOT).filter { it.isLetterOrDigit() }
            }
            match + "|" + floorDay(start)
        } else {
            hit.title.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() } + "|" + start
        }
        val old = s.keys[key]
        if (old != null) {
            if (showRank(name) >= showRank(old.second.first().name)) return
            s.found.remove(old)
        }
        s.keys[key] = start to variants
        s.startOf[variants.first().id] = start
        s.found += start to variants
        s.found.sortWith(compareBy({ it.first }, { hiddenRank(it.second) }))
        val queue = s.found.map { it.second.first() }
        s.rows = s.found.mapIndexed { i, (_, v) -> Row.Channel(v.first(), queue, i, v) }
        updateTabDots()
        if (currentSport !== s) return
        val focusedId = (rows.getOrNull(focusedPosition()) as? Row.Channel)?.item?.id
        rows = s.rows
        @SuppressLint("NotifyDataSetChanged")
        adapter.notifyDataSetChanged()
        if (focusedId != null) focusRow(s.rows.indexOfFirst { it.item.id == focusedId }.coerceAtLeast(0))
        updateStatus(s)
    }

    private fun status(s: SportTab): String = when {
        !s.done -> "${s.rows.size} Live-Übertragungen heute  ·  Suche läuft … (${s.checked} von ${s.candidates.size})"
        s.rows.isEmpty() -> "Heute keine ${s.noun}-Live-Übertragungen gefunden"
        else -> "${s.rows.size} Live-Übertragungen heute  ·  ▼ zur Tabelle"
    }

    /** Suchstand oben anzeigen – nur solange man auf den Reitern steht (sonst steht dort die gewählte Sendung) */
    private fun updateStatus(s: SportTab) {
        if (currentSport === s && focusedPosition() == RecyclerView.NO_POSITION) infoTime.text = status(s)
    }

    /**
     * Programmdaten eines Senders laden. Hat die bevorzugte Fassung keine aktuellen Daten (bei manchen
     * Anbietern nur eine der Fassungen), werden die der nächsten Fassung genommen – der Inhalt ist derselbe.
     */
    private fun ensureEpg(row: Row.Channel) {
        val item = row.item
        if (epg.containsKey(item.id)) return
        val tried = emptyAt[item.id]
        if (tried != null && System.currentTimeMillis() - tried < 60_000L) return
        if (!loading.add(item.id)) return
        lifecycleScope.launch {
            var list: List<EpgEntry> = emptyList()
            // höchstens 10 Fassungen probieren, damit ein Sender ohne Daten nicht ewig Anfragen verursacht
            for (v in row.variants.take(10)) {
                // über den gemeinsamen Zwischenspeicher: schon vorgeladene/früher geholte Programme sofort da
                val got = gate.withPermit { rawEpgOf(v) }
                if (got.any { it.endMs > System.currentTimeMillis() }) {
                    list = got
                    break
                }
            }
            if (list.isEmpty()) {
                val pub = publicEpg(item.name)
                if (pub.any { it.endMs > System.currentTimeMillis() }) list = pub
            }
            // leere Antworten nicht dauerhaft merken – der Anbieter antwortet nicht immer auf jede Anfrage
            if (list.isEmpty()) emptyAt[item.id] = System.currentTimeMillis() else epg[item.id] = list
            loading.remove(item.id)
            notifyRow(item.id)
        }
    }

    /**
     * Zeile des Senders [itemId] neu zeichnen – über seine Position in den *aktuellen* Zeilen (nach einem
     * Reiterwechsel stimmt die alte Position nicht mehr). Liegen die Daten schon im Zwischenspeicher, kommt
     * das Ergebnis noch während die Liste aufgebaut wird (aus onBindViewHolder); ein notify dort lässt die
     * App abstürzen – dann erst nach dem Aufbau.
     */
    private fun notifyRow(itemId: String) {
        val update = Runnable {
            val pos = rows.indexOfFirst { (it as? Row.Channel)?.item?.id == itemId }
            if (pos < 0) return@Runnable
            adapter.notifyItemChanged(pos)
            if (pos == focusedPosition()) updateInfo()
        }
        if (rv.isComputingLayout) rv.post(update) else update.run()
    }

    private fun ensureLogo(item: StreamItem) {
        if (item.icon.isBlank() || logos.containsKey(item.icon)) return
        logos[item.icon] = null
        val size = (40 * resources.displayMetrics.density).toInt()
        val req = ImageRequest.Builder(this).data(item.icon).size(size).target(
            onSuccess = { d ->
                logos[item.icon] = d
                notifyRow(item.id)
            },
        ).build()
        imageLoader.enqueue(req)
    }

    // ---------------------------------------------------------------- Bedienung

    private fun focusedPosition(): Int {
        val f = currentFocus ?: return RecyclerView.NO_POSITION
        if (f.parent !== rv) return RecyclerView.NO_POSITION
        return rv.getChildAdapterPosition(f)
    }

    private fun focusRow(pos: Int) {
        if (pos !in rows.indices) return
        // Sport-Reiter: Auswahl gleich auf das Spiel dieses Senders setzen
        currentSport?.let { s ->
            (rows[pos] as? Row.Channel)?.let { r -> s.startOf[r.item.id]?.let { setCursor(max(it, now)) } }
        }
        val lm = rv.layoutManager as LinearLayoutManager
        val v = lm.findViewByPosition(pos)
        if (v != null) {
            v.requestFocus()
            return
        }
        rv.scrollToPosition(pos)
        rv.doOnNextLayout { lm.findViewByPosition(pos)?.requestFocus() }
    }

    private fun entriesAt(pos: Int): List<EpgEntry> =
        (rows.getOrNull(pos) as? Row.Channel)?.let { epg[it.item.id] } ?: emptyList()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        // auf den Reitern: ▼ in die Tabelle, ▲ bleibt
        if (currentFocus?.parent === tabs) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    focusRow(0)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> return true
            }
            return super.dispatchKeyEvent(event)
        }
        val pos = focusedPosition()
        if (pos == RecyclerView.NO_POSITION) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                var t = pos + dir
                while (t in rows.indices && rows[t] !is Row.Channel) t += dir
                when {
                    t in rows.indices -> focusRow(t)
                    // ▲ in der obersten Zeile: zu den Reitern
                    dir < 0 -> focusTab()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                moveCursor(entriesAt(pos), event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_RECORD -> {
                if (event.repeatCount == 0) recordMenu(pos)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun focusTab() {
        val t = tabs.getChildAt(catIndex) ?: return
        t.requestFocus()
        findViewById<android.widget.HorizontalScrollView>(R.id.guideTabsScroll)
            .smoothScrollTo(max(0, t.left - (40 * density).toInt()), 0)
    }

    /** Auswahl auf Zeitpunkt [t] setzen und das Zeitfenster mitführen */
    private fun setCursor(t: Long) {
        cursor = t.coerceIn(now, now + MAX_AHEAD_MS)
        while (cursor < windowStart) windowStart -= STEP_MS
        while (cursor >= windowEnd - STEP_MS / 2) windowStart += STEP_MS
        windowStart = max(windowStart, floorStep(now))
        refreshAll()
    }

    /** ◄ ►: zur vorigen bzw. nächsten Sendung dieses Senders; ohne Programmdaten in halben Stunden */
    private fun moveCursor(list: List<EpgEntry>, forward: Boolean) {
        val current = list.firstOrNull { cursor >= it.startMs && cursor < it.endMs }
        cursor = if (forward) {
            list.firstOrNull { it.startMs > cursor }?.startMs ?: (cursor + STEP_MS)
        } else {
            val before = current?.startMs ?: cursor
            list.lastOrNull { it.endMs <= before && it.endMs > now }?.startMs
                ?: if (current == null) cursor - STEP_MS else cursor
        }
        // vorbei ist vorbei: links endet die Auswahl bei der laufenden Sendung
        cursor = cursor.coerceIn(now, now + MAX_AHEAD_MS)
        // Zeitfenster mitführen
        while (cursor < windowStart) windowStart -= STEP_MS
        while (cursor >= windowEnd - STEP_MS / 2) windowStart += STEP_MS
        windowStart = max(windowStart, floorStep(now))
        refreshAll()
    }

    private fun refreshAll() {
        header.invalidate()
        for (i in 0 until rv.childCount) rv.getChildAt(i).invalidate()
        updateInfo()
    }

    /** Oben: Titel, Zeit, Sender und Inhalt der gewählten Sendung */
    private fun updateInfo() {
        val pos = focusedPosition()
        val row = rows.getOrNull(pos) as? Row.Channel ?: return
        val channel = row.item.displayName
        val list = epg[row.item.id]
        val e = list?.firstOrNull { cursor >= it.startMs && cursor < it.endMs }
        when {
            e != null -> {
                infoTitle.text = e.title
                val running = now >= e.startMs && now < e.endMs
                val extra = if (running) {
                    "  ·  läuft – noch ${max(1L, (e.endMs - now) / MIN_MS)} Min."
                } else {
                    "  ·  " + dayLabel(e.startMs)
                }
                infoTime.text = timeFmt.format(Date(e.startMs)) + " – " + timeFmt.format(Date(e.endMs)) + "  ·  " + channel + extra
                infoDesc.text = e.description
            }
            list == null && row.item.id !in emptyAt -> {
                infoTitle.text = channel
                infoTime.text = "Programmdaten werden geladen …"
                infoDesc.text = ""
            }
            else -> {
                infoTitle.text = channel
                infoTime.text = "Keine Programmdaten für diese Zeit"
                infoDesc.text = ""
            }
        }
    }

    private fun dayLabel(t: Long): String {
        val today = floorDay(now)
        return when (floorDay(t)) {
            today -> "heute"
            today + 24 * 60 * MIN_MS -> "morgen"
            else -> dayFmt.format(Date(t))
        }
    }

    private fun floorDay(t: Long): Long {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = t
        c.set(java.util.Calendar.HOUR_OF_DAY, 0)
        c.set(java.util.Calendar.MINUTE, 0)
        c.set(java.util.Calendar.SECOND, 0)
        c.set(java.util.Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    private fun play(pos: Int) {
        val row = rows.getOrNull(pos) as? Row.Channel ?: return
        PlayerQueue.items = row.queue
        PlayerQueue.index = row.queueIndex
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    // ---------------------------------------------------------------- Darstellung

    private val density get() = resources.displayMetrics.density
    private val nameWidth get() = 165 * density
    private val gap get() = 3 * density

    private fun xOf(t: Long, width: Int): Float {
        val x0 = nameWidth + gap
        return x0 + (t - windowStart).toFloat() / (windowEnd - windowStart) * (width - x0)
    }

    private val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = RowView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, (68 * density).toInt())
            }
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Channel -> {
                    val v = holder.itemView as RowView
                    v.item = row.item
                    v.variants = row.variants
                    v.setOnClickListener { play(holder.bindingAdapterPosition) }
                    // OK lang: Sendung aufnehmen / Aufnahme planen
                    v.setOnLongClickListener {
                        recordMenu(holder.bindingAdapterPosition)
                        true
                    }
                    v.invalidate()
                    ensureEpg(row)
                    ensureLogo(row.item)
                }
            }
        }
    }

    /** Eine Senderzeile: links Logo und Name, rechts die Sendungen als Kästchen im Zeitraster. */
    private inner class RowView(ctx: Context) : View(ctx) {
        var item: StreamItem? = null
        /** alle Fassungen des Senders (für die Aufnahme-Punkte) */
        var variants: List<StreamItem> = emptyList()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2 * density
            color = Color.WHITE
        }
        private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 18 * density
        }
        private val smallPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB8C2D0.toInt()
            textSize = 14.5f * density
        }
        private val r = RectF()

        init {
            isFocusable = true
            isClickable = true
        }

        override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
            invalidate()
            if (gainFocus) updateInfo()
        }

        override fun onDraw(canvas: Canvas) {
            val it = item ?: return
            val w = width
            val h = height.toFloat()
            val top = gap
            val bottom = h - gap
            val radius = 6 * density
            val focused = isFocused

            // Sendername (mit Logo)
            r.set(0f, top, nameWidth, bottom)
            fill.color = if (focused) 0xFF2F80ED.toInt() else 0x33FFFFFF
            canvas.drawRoundRect(r, radius, radius, fill)
            var textX = 10 * density
            logos[it.icon]?.let { d ->
                val s = (bottom - top - 12 * density).toInt()
                val l = textX.toInt()
                val t = (top + 6 * density).toInt()
                val ratio = if (d.intrinsicHeight > 0) d.intrinsicWidth.toFloat() / d.intrinsicHeight else 1f
                val lw = min((s * ratio).toInt(), (s * 1.6f).toInt())
                d.setBounds(l, t, l + lw, t + s)
                d.draw(canvas)
                textX += lw + 8 * density
            }
            titlePaint.typeface = Typeface.DEFAULT_BOLD
            val name = TextUtils.ellipsize(it.displayName, titlePaint, nameWidth - textX - 6 * density, TextUtils.TruncateAt.END)
            canvas.drawText(name, 0, name.length, textX, h / 2 + titlePaint.textSize / 3, titlePaint)
            titlePaint.typeface = Typeface.DEFAULT
            // Sendername oben rechts: rot = wird aufgenommen, gelb = Aufnahme geplant
            val urls = urlsOf(variants.ifEmpty { listOf(it) })
            val chState = RecDots.stateOf(context, urls)
            if (chState != 0) drawDots(canvas, fill, chState, nameWidth - 4.5f * density, top + 9 * density)

            // Sendungen
            val list = epg[it.id]
            val x0 = nameWidth + gap
            if (list.isNullOrEmpty() || list.none { e -> e.endMs > windowStart && e.startMs < windowEnd }) {
                r.set(x0, top, w.toFloat(), bottom)
                fill.color = if (focused) 0x40FFFFFF else 0x1AFFFFFF
                canvas.drawRoundRect(r, radius, radius, fill)
                val msg = if (list == null && it.id !in emptyAt) "Programm wird geladen …" else "Keine Programmdaten"
                canvas.drawText(msg, x0 + 10 * density, h / 2 + smallPaint.textSize / 3, smallPaint)
            } else {
                // erst alle Kästchen, dann die Zeitlinie, zuletzt die Schrift – so liegt die Linie unter dem Text
                for (pass in 0..1) {
                    if (pass == 1) drawNowLine(canvas, w, top, bottom)
                    for (e in list) {
                    if (e.endMs <= windowStart || e.startMs >= windowEnd) continue
                    val left = max(xOf(e.startMs, w), x0)
                    val right = min(xOf(e.endMs, w), w.toFloat()) - gap
                    if (right - left < 2) continue
                    if (pass == 0) {
                        r.set(left, top, right, bottom)
                        val running = now >= e.startMs && now < e.endMs
                        val selected = focused && cursor >= e.startMs && cursor < e.endMs
                        fill.color = when {
                            selected -> 0xFF2F80ED.toInt()
                            running -> if (focused) 0x992F80ED.toInt() else 0x662F80ED
                            focused -> 0x40FFFFFF
                            else -> 0x1FFFFFFF
                        }
                        canvas.drawRoundRect(r, radius, radius, fill)
                        if (selected) canvas.drawRoundRect(r, radius, radius, stroke)
                        // oben rechts in der Sendung: rot = wird aufgenommen, gelb = Aufnahme geplant
                        if (right - left > 16 * density) {
                            val s = showState(urls, e)
                            if (s != 0) drawDots(canvas, fill, s, right - 4.5f * density, top + 9 * density)
                        }
                        continue
                    }
                    val pad = 8 * density
                    val avail = right - left - 2 * pad
                    if (avail > 12 * density) {
                        val title = TextUtils.ellipsize(e.title, titlePaint, avail, TextUtils.TruncateAt.END)
                        canvas.drawText(title, 0, title.length, left + pad, top + 26 * density, titlePaint)
                        val time = clock(e.startMs) + " – " + clock(e.endMs)
                        val t2 = TextUtils.ellipsize(time, smallPaint, avail, TextUtils.TruncateAt.END)
                        canvas.drawText(t2, 0, t2.length, left + pad, bottom - 8 * density, smallPaint)
                    }
                    }
                }
                return
            }
            drawNowLine(canvas, w, top, bottom)
        }

        /** aktuelle Uhrzeit als rote Linie */
        private fun drawNowLine(canvas: Canvas, w: Int, top: Float, bottom: Float) {
            if (now !in windowStart until windowEnd) return
            // schmal und halb durchsichtig – soll nur dezent die Uhrzeit zeigen
            val x = xOf(now, w)
            fill.color = 0x99FF6B6B.toInt()
            canvas.drawRect(x - density * 0.5f, top, x + density * 0.5f, bottom, fill)
        }
    }

    /** Zeitleiste: Tag links über den Sendernamen, rechts alle halbe Stunde die Uhrzeit. */
    private inner class TimeHeader(ctx: Context) : View(ctx) {
        private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFDDE6F0.toInt()
            textSize = 16 * density
        }
        private val line = Paint().apply { color = 0x55FFFFFF }

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height.toFloat()
            paint.typeface = Typeface.DEFAULT_BOLD
            tmpDate.time = windowStart
            canvas.drawText(dayLabel(windowStart).replaceFirstChar { it.uppercase() } + ", " + dayFmt.format(tmpDate),
                10 * density, h - 9 * density, paint)
            paint.typeface = Typeface.DEFAULT
            var t = windowStart
            while (t < windowEnd) {
                val x = xOf(t, w)
                canvas.drawRect(x, h - 8 * density, x + density, h, line)
                canvas.drawText(clock(t), x + 6 * density, h - 9 * density, paint)
                t += STEP_MS
            }
            if (now in windowStart until windowEnd) {
                val x = xOf(now, w)
                line.color = 0xCCFF6B6B.toInt()
                canvas.drawRect(x - density * 0.75f, h - 10 * density, x + density * 0.75f, h, line)
                line.color = 0x55FFFFFF
            }
        }
    }
}
