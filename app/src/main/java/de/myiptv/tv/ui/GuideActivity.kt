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

        /**
         * Sport-Reiter: so viele Sendungen je Sender – praktisch alles, was der Anbieter an Programm hat (mehrere
         * Tage). Nur für die Sender, auf denen der Sport zu erwarten ist ([sportEpgOf]).
         */
        private const val DEEP_LIMIT = 400

        /** höchstens so viel Zukunft (Kategorie-Reiter) */
        private const val MAX_AHEAD_MS = 24L * 60 * MIN_MS

        /** so weit voraus braucht die Tabelle das Programm; was danach kommt, bleibt nur bei Sport ([keepFar]) */
        private const val NEAR_MS = 48L * 60 * MIN_MS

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

        /** höchstens so viele Ausweichsender je Aufnahme, zunächst je Sender so viele Fassungen ([alternatives]) */
        private const val MAX_ALTS = 6
        private const val ALT_VARIANTS = 2

        // ------------------------------------------------ Reiter „NFL“ (ganz links, nur auf Wunsch)
        private const val NFL_TAB = "🏈 NFL"

        /** höchstens so viele Sender werden nach NFL-Sendungen durchsucht */
        private const val NFL_MAX = 400

        /** Programm einer Fassung; [deep] = mit [DEEP_LIMIT] geholt (reicht dann auch für jede kürzere Anfrage) */
        private class CachedEpg(val at: Long, val list: List<EpgEntry>, val deep: Boolean)

        /** Programmdaten für die Sport-Reiter, über mehrere Aufrufe der Seite (Schlüssel Profil|Sender) */
        private val epgCache = java.util.concurrent.ConcurrentHashMap<String, CachedEpg>()
        private const val EPG_CACHE_MS = 20L * 60 * 1000

        /**
         * Programm einer Fassung, 20 Min. prozessweit gespeichert ([epgCache]) – Tabelle, Sport-Reiter und Vorladen
         * nutzen es gemeinsam: wer die Übersicht erneut öffnet, muss nicht wieder Hunderte Sender abfragen.
         * [deep]: so weit voraus, wie der Anbieter Daten hat ([DEEP_LIMIT]), sonst die nächsten [EPG_LIMIT] Sendungen.
         */
        private suspend fun epgOf(source: Source, profileHash: String, v: StreamItem, deep: Boolean): List<EpgEntry> {
            val key = profileHash + "|" + v.id
            val now = System.currentTimeMillis()
            val cached = epgCache[key]?.takeIf { now - it.at < EPG_CACHE_MS }
            if (cached != null && (cached.deep || !deep)) return cached.list
            val list = try {
                withContext(Dispatchers.Default) {
                    var got: List<EpgEntry> = try {
                        source.epg(v, if (deep) DEEP_LIMIT else EPG_LIMIT)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!deep) throw e
                        emptyList()
                    }
                    // manche Anbieter lehnen große Abfragen ab – dann wenigstens das kurze Programm
                    if (deep && got.none { it.endMs > now }) got = source.epg(v, EPG_LIMIT)
                    got = got.sortedBy { it.startMs }
                    if (deep) keepFar(v.name, got, now) else got
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return cached?.list ?: emptyList()
            }
            epgCache[key] = CachedEpg(now, list, deep)
            return list
        }

        /**
         * Langes Programm kürzen (Speicher, v. a. 4K-Stick): was nach den nächsten zwei Tagen kommt, bleibt nur, wenn
         * darin Sport der Reiter vorkommt oder der Sender schon dem Namen nach diesen Sport zeigt.
         */
        private fun keepFar(name: String, list: List<EpgEntry>, now: Long): List<EpgEntry> {
            val near = now + NEAR_MS
            if (list.none { it.startMs >= near }) return list
            if (NFL_NAME.containsMatchIn(name) || clNamed(name)) return list
            if (list.any { it.startMs >= near && (isNfl(it) || isChampionsLeague(it)) }) return list
            return list.filter { it.startMs < near }
        }

        /** Sender, die schon dem Namen nach einen der Sports zeigen (NFL Network, „Champions League 1“ …) */
        private fun namedSport(variants: List<StreamItem>): Boolean =
            variants.any { NFL_NAME.containsMatchIn(it.name) || clNamed(it.name) }

        /** kommt im Programm CL oder NFL vor? (Textsuche über alle Sendungen – nicht im Hauptthread) */
        private suspend fun hasSport(list: List<EpgEntry>): Boolean =
            withContext(Dispatchers.Default) { list.any { isNfl(it) || isChampionsLeague(it) } }

        /**
         * Programm einer Fassung für die Sport-Reiter: bei den Sendern des Sports und den Hauptüberträgern (DAZN,
         * Prime, RTL, Nitro …) alle Tage, die der Anbieter hat; bei den übrigen erst, wenn im kurzen Programm schon
         * Sport vorkommt – sonst reicht das kurze (Datenmenge).
         */
        private suspend fun sportEpgOf(
            source: Source,
            profileHash: String,
            v: StreamItem,
            variants: List<StreamItem>,
        ): List<EpgEntry> {
            val deep = namedSport(variants) ||
                variants.any { NFL_MAIN.containsMatchIn(it.name) || CL_MAIN.containsMatchIn(it.name) }
            val list = epgOf(source, profileHash, v, deep)
            return if (deep || !hasSport(list)) list else epgOf(source, profileHash, v, true)
        }

        /**
         * Öffentliches Programm für die Sport-Reiter (Sender, zu denen der Anbieter nichts liefert): alle Tage nur bei
         * Sendern des Sports oder wenn bis übermorgen schon Sport kommt – Sky Sport zeigt hier weder CL noch NFL.
         */
        private suspend fun sportPublicEpg(variants: List<StreamItem>): List<EpgEntry> {
            val name = variants.first().name
            val deep = namedSport(variants)
            val list = publicEpg(name, deep)
            return if (deep || !hasSport(list)) list else publicEpg(name, true)
        }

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
                        // Game Pass lässt sich nicht abspielen – die Sport-Reiter durchsuchen ihn nicht
                        if (GAME_PASS.containsMatchIn(item.name)) continue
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
                                    // wie die Sport-Reiter: bei Sport-Sendern und Hauptüberträgern alle Tage
                                    val got = sportEpgOf(source, profile.hash, v, variants)
                                    if (got.any { it.endMs > System.currentTimeMillis() }) { any = true; break }
                                }
                                // Anbieter ohne Programm (Sky Sport): öffentliche Daten vorladen (eigener Cache)
                                if (!any) runCatching { sportPublicEpg(variants) }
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

        /** Sender, die schon dem Namen nach NFL zeigen (NFL Network, RedZone) */
        private val NFL_NAME = Regex("(?i)\\bNFL\\b|RED\\s?ZONE")

        /**
         * NFL Game Pass lässt sich nicht abspielen (Nutzer 20.12.2026): Sender mit „Game Pass“ im Namen werden in den
         * Sport-Reitern nicht durchsucht (auch nicht vorgeladen), Sendungen mit „Game Pass“ im Titel nicht vorgeschlagen.
         */
        private val GAME_PASS = Regex("(?i)GAME[\\s-]?PASS")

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
        private val CL_NAME = Regex("(?i)CHAMPIONS[\\s-]?LEAGUE|\\bUCL\\b")
        private val CL_BROADCASTER = Regex(
            "(?i)DAZN|PRIME|AMAZON|SKY\\s?SPORT|SPORT|CHAMPIONS|UEFA|\\bZDF\\b|PARAMOUNT|CANAL|BEIN|TNT",
        )
        /** in Deutschland: DAZN (fast alle Spiele) und Prime Video (Dienstags-Topspiel) */
        private val CL_MAIN = Regex("(?i)DAZN|PRIME|AMAZON|CHAMPIONS\\s?LEAGUE")
        private val CL_CATEGORY = Regex("(?i)SPORT|DAZN|CHAMPIONS|PPV|EVENT|FUSSBALL|FUßBALL|FOOTBALL|SOCCER|PRIME|AMAZON")
        private val CL_CONTENT = Regex("(?i)CHAMPIONS[\\s-]?LEAGUE|\\bUCL\\b|KÖNIGSKLASSE")

        /**
         * Wort direkt vor „Champions League“, das einen anderen Wettbewerb meint: andere Kontinente (CAF = Afrika,
         * AFC = Asien, CONCACAF, OFC), andere Sportarten (EHF = Handball, CEV = Volleyball, FIBA = Basketball),
         * Frauen und Futsal. Gemeint ist nur die europäische Champions League der Männer (UEFA, Nutzerwunsch).
         */
        private val CL_OTHER = Regex(
            "(?i)(\\bCAF|\\bAFC|CONCACAF|\\bOFC|\\bEHF|\\bCEV|\\bFIBA|AFRI[CK]A\\w*|ASIA\\w*|ASIEN|ARAB\\w*|AMERI[CK]A\\w*|" +
                "OZEANI\\w*|OCEANIA\\w*|BASKETBALL|HANDBALL|VOLLEY\\w*|HOCKEY|FUTSAL|DARTS?|WOMEN'?S?|FRAUEN)\\W{0,3}$",
        )

        /**
         * Nennt [text] die europäische Champions League? „UCL“ und „Königsklasse“ meinen immer sie; bei „Champions
         * League“ zählt eine Stelle nur, wenn davor kein anderer Verband bzw. Sport steht („CAF Champions League“).
         */
        private fun mentionsUefaCl(text: String): Boolean =
            CL_CONTENT.findAll(text).any { m ->
                !m.value.startsWith("CHAMPIONS", ignoreCase = true) ||
                    !CL_OTHER.containsMatchIn(text.substring(max(0, m.range.first - 30), m.range.first))
            }

        /** gleiche Wettbewerbsnamen anderer Sportarten / Jugend / Frauen und Begleitsendungen */
        private val CL_NOT = Regex(
            "(?i)YOUTH|WOMEN|FRAUEN|\\bU\\s?19\\b|MAGAZIN|MAGAZINE|\\bSHOW\\b|HIGHLIGHT|GOALS|\\bTORE\\b|RÜCKBLICK|" +
                "COUNTDOWN|PRESSEKONFERENZ|AUSLOSUNG|\\bDRAW\\b|HANDBALL|BASKETBALL|EISHOCKEY|HOCKEY|VOLLEY|FUTSAL|" +
                "DARTS|TISCHTENNIS|ESPORTS?|KONFERENZ-?ANALYSE",
        )

        private fun isChampionsLeague(e: EpgEntry): Boolean =
            !CL_NOT.containsMatchIn(e.title) && mentionsUefaCl(e.title + " " + e.description)

        /** Sender, der schon dem Namen nach die (europäische) Champions League zeigt */
        private fun clNamed(name: String): Boolean = CL_NAME.containsMatchIn(name) && mentionsUefaCl(name)

        /**
         * Live-Spiel: mit Live-Kennzeichen – oder (DAZN schreibt kein „Live“ dazu) lang genug für ein Spiel
         * (ab 100 Min.) und keine Wiederholung/Zusammenfassung
         */
        private fun isLiveMatch(e: EpgEntry): Boolean =
            isLiveShow(e) || (e.endMs - e.startMs >= 100 * MIN_MS && !NOT_LIVE.containsMatchIn(e.title + " " + e.description))

        /**
         * Regionalfenster deutscher Sender (RTL Bayern, RTL Nord, SAT.1 NRW …): bis auf kurze Regionalsendungen das
         * Programm des Hauptsenders. Österreich/Schweiz nicht – das sind eigene Programme.
         */
        private val REGION_WINDOW = Regex(
            "(?i)\\b(BAYERN|NORD|HESSEN|NRW|NORDRHEIN|WESTFALEN|HAMBURG|NIEDERSACHSEN|BREMEN|SCHLESWIG|HOLSTEIN|HH|HB|NDS|" +
                "SACHSEN|THÜRINGEN|BERLIN|BRANDENBURG|BADEN|WÜRTTEMBERG|RHEINLAND|PFALZ)\\b",
        )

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

        /**
         * öffentliche Programmdaten (MagentaTV) für Sender, zu denen der Anbieter nichts liefert, z. B. Sky Sport.
         * [deep]: alle Tage, die die Quelle hat (Sport-Reiter), sonst bis übermorgen.
         */
        suspend fun publicEpg(name: String, deep: Boolean = false): List<EpgEntry> =
            if (!deep) {
                de.myiptv.tv.data.PublicEpg.epg(name) { channelKey(it) }
            } else {
                de.myiptv.tv.data.PublicEpg.epg(
                    name,
                    de.myiptv.tv.data.PublicEpg.DEEP_DAYS,
                    { keepFar(name, it, System.currentTimeMillis()) },
                ) { channelKey(it) }
            }
    }

    /** Zeile der Tabelle (die Kategorie steht in den Reitern oben) */
    private sealed class Row {
        /**
         * [variants]: alle Fassungen des Senders (FHD, HD, …), die bevorzugte zuerst – für die Programmdaten.
         * Sport-Reiter: je Tag und Sender EINE Zeile ([day]); rechts stehen statt des Zeitrasters die gefundenen
         * Übertragungen dieses Tages als Liste ([hits], nach Beginn), einzeln wählbar (Nutzerwunsch 18.12.2026).
         */
        class Channel(
            val item: StreamItem,
            val queue: List<StreamItem>,
            val queueIndex: Int,
            val variants: List<StreamItem>,
            val hits: List<EpgEntry> = emptyList(),
            val day: Long = 0L,
        ) : Row()

        /** Sport-Reiter: Überschrift eines Tages über dessen Übertragungen */
        class Day(val title: CharSequence) : Row()
    }

    /** Treffer eines Sport-Reiters: die Übertragung [entry] auf dem Sender mit den Fassungen [variants] */
    private class Found(val entry: EpgEntry, val variants: List<StreamItem>) {
        val start: Long get() = entry.startMs
        val end: Long get() = entry.endMs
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
     * Sport-Reiter ganz links (NFL, Champions League): zeigen alle Live-Übertragungen, die laufen oder noch kommen –
     * so weit das Programm reicht –, nach Tagen gruppiert, darin nach Startzeit. Je Reiter: Kandidaten (je Sender
     * alle Fassungen), Treffer, Suchstand.
     */
    private class SportTab(
        val label: String,
        val noun: String,
        /** Sender, die schon dem Namen nach diesen Sport zeigen (NFL Network, „Champions League 1“, Event-Sender) */
        val isNamed: (String) -> Boolean,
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

        /** alle Treffer, auch dasselbe Spiel auf weiteren Sendern (in [found] steht es nur einmal) – für [alternatives] */
        val all = ArrayList<Found>()
        val found = ArrayList<Found>()
        val keys = HashMap<String, Found>()

        /** Zeilen der Tabelle: je Tag eine Überschrift ([Row.Day]), darunter seine Übertragungen */
        var rows: List<Row> = emptyList()

        /** Zahl der Übertragungen und der Tage, an denen sie laufen */
        var count = 0
        var days = 0
        var job: Job? = null
        var checked = 0
        var done = false
    }

    // Reihenfolge = Reiter von links; der erste wird beim Öffnen gezeigt und zuerst durchsucht (NFL, Nutzerwunsch)
    private val sportTabs = listOf(
        SportTab(
            NFL_TAB, "NFL", { NFL_NAME.containsMatchIn(it) }, NFL_BROADCASTER, NFL_MAIN, NFL_CATEGORY,
            { isNfl(it) }, { isLiveShow(it) }, NFL_TEAMS, 4 * 60 * MIN_MS,
        ),
        SportTab(
            CL_TAB, "CL", { clNamed(it) }, CL_BROADCASTER, CL_MAIN, CL_CATEGORY,
            { isChampionsLeague(it) }, { isLiveMatch(it) }, null, 150 * MIN_MS,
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
        // Aufnahmen der anderen Geräte (Ringe) nachladen – kommt etwas Neues, zeichnet reloadPlans() neu
        RecShare.start(this)
        RecShare.refreshAsync(this, 60_000L)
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

    /** Aufnahmen der ANDEREN Geräte (geteilte Liste, [RecShare]) – im Raster als Ringe */
    private var foreignAll: List<RecShare.Entry> = emptyList()

    /** davon die geplanten als „Zugang|Sender|Sendungsbeginn“ */
    private var foreignPlanKeys: Set<String> = emptySet()

    private fun reloadPlans() {
        planKeys = RecordingPlans.plans(this).map { it.url + "|" + it.showStart }.toSet()
        foreignAll = RecShare.foreign()
        foreignPlanKeys = foreignAll.filter { !it.running }.map { it.acct + "|" + it.sid + "|" + it.showStart }.toSet()
        if (::rv.isInitialized) refreshAll()
        updateTabDots()
    }

    /** Sendung: [RecDots.REC] wird gerade aufgenommen, [RecDots.PLAN] Aufnahme geplant (F_… auf anderem Gerät) */
    private fun showState(urls: List<String>, e: EpgEntry): Int {
        var s = 0
        if (urls.any { "$it|${e.startMs}" in planKeys }) s = s or RecDots.PLAN
        val r = LiveRecorder.active
        // nur die aufgenommene Sendung selbst – Vor-/Nachlauf ragt in die Nachbarsendungen, die zählen nicht
        if (r != null && r.isOn(urls) && r.covers(e.startMs, e.endMs) && e.endMs > now) s = s or RecDots.REC
        if (foreignAll.isNotEmpty()) {
            for (u in urls) {
                val k = RecShare.keyOf(u)
                if ("$k|${e.startMs}" in foreignPlanKeys) s = s or RecDots.F_PLAN
                if (foreignAll.any {
                        it.running && it.acct + "|" + it.sid == k && e.endMs > it.showStart && e.startMs < it.showEnd && e.endMs > now
                    }
                ) s = s or RecDots.F_REC
            }
        }
        return s
    }

    /** Sender: wird auf einem anderen Gerät aufgenommen bzw. ist dort eine Aufnahme geplant? */
    private fun foreignChannelState(urls: List<String>): Int {
        if (foreignAll.isEmpty()) return 0
        var s = 0
        for (u in urls) {
            val k = RecShare.keyOf(u)
            for (f in foreignAll) if (f.acct + "|" + f.sid == k) s = s or (if (f.running) RecDots.F_REC else RecDots.F_PLAN)
        }
        return s
    }

    /** Aufnahme eines anderen Geräts genau für diese Sendung (OK-lang-Menü) */
    private fun foreignOf(urls: List<String>, e: EpgEntry): RecShare.Entry? {
        if (foreignAll.isEmpty()) return null
        val keys = urls.map { RecShare.keyOf(it) }.toSet()
        return foreignAll.firstOrNull { f ->
            f.acct + "|" + f.sid in keys &&
                (if (f.running) e.endMs > f.showStart && e.startMs < f.showEnd else f.showStart == e.startMs)
        }
    }

    /** Platz, den die Punkte/Ringe oben rechts in einer Sendung brauchen */
    private fun dotsRoom(state: Int): Float =
        if (state == 0) 0f else (16f + (Integer.bitCount(state) - 1) * 13.5f) * density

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
                        if (row !is Row.Channel) continue
                        val urls = urlsOf(row.variants)
                        for (h in row.hits) {
                            val start = h.startMs
                            if (urls.any { "$it|$start" in planKeys }) s = s or RecDots.PLAN
                            if (rec != null && rec.isOn(urls) && rec.covers(start, start + 60_000L)) s = s or RecDots.REC
                        }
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

    /**
     * Punkte nebeneinander zeichnen (gelb geplant, rot läuft), rechtsbündig an [right]; Aufnahmen eines anderen
     * Geräts als Ring in derselben Farbe
     */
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
            x -= 3 * r
        }
        if (state and (RecDots.F_REC or RecDots.F_PLAN) == 0) return
        val style = paint.style
        val width = paint.strokeWidth
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.8f * density
        val ring = r - paint.strokeWidth / 2
        if (state and RecDots.F_REC != 0) {
            paint.color = RecDots.RED
            canvas.drawCircle(x, cy, ring, paint)
            x -= 3 * r
        }
        if (state and RecDots.F_PLAN != 0) {
            paint.color = RecDots.YELLOW
            canvas.drawCircle(x, cy, ring, paint)
        }
        paint.style = style
        paint.strokeWidth = width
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
        // Sport-Reiter: die gewählte Übertragung der Liste, sonst die Sendung zur gewählten Zeit
        val e = if (row.hits.isNotEmpty()) selectedHit(row)
        else epg[row.item.id]?.firstOrNull { cursor >= it.startMs && cursor < it.endMs }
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
        val active = LiveRecorder.active?.takeIf { it.isOn(urls) && it.covers(e.startMs, e.endMs) && e.endMs > now }
        // auf einem anderen Gerät geplant/aufgenommen bzw. dorthin beauftragt (Ring)
        val foreign = foreignOf(urls, e)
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
            foreign != null -> foreignOptions(foreign, options)
            else -> {
                // Aufnahmegeräte, die für diesen Zugang Aufträge annehmen (der Fire TV Stick 4K)
                val targets = RecShare.targetsFor(this, url)
                val local: Pair<String, () -> Unit> = when {
                    targets.isEmpty() -> if (running) "⏺  Jetzt aufnehmen (bis ${clock(e.endMs)})" else "⏺  Aufnahme planen"
                    running -> "⏺  Jetzt auf diesem Gerät aufnehmen (bis ${clock(e.endMs)})"
                    else -> "⏺  Auf diesem Gerät aufnehmen"
                } to { planRecording(row, e, running) }
                val remote = targets.map { (id, name) ->
                    (if (running) "⏺  Jetzt auf „$name“ aufnehmen (bis ${clock(e.endMs)})" else "⏺  Auf „$name“ aufnehmen") to {
                        orderRecording(id, name, row, e, running)
                    }
                }
                when (RecShare.role(this)) {
                    RecShare.Role.ALL -> {
                        options += local
                        options += remote
                    }
                    // Pocket TV: meist nimmt der Stick auf, er darf es aber auch selbst
                    RecShare.Role.OWN -> {
                        options += remote
                        options += local
                    }
                    // nur planen und abspielen: das Aufnahmegerät bekommt den Auftrag (nicht bekannt: erst nachsehen)
                    RecShare.Role.NONE -> if (remote.isNotEmpty()) options += remote else {
                        options += (if (running) "⏺  Jetzt aufnehmen (bis ${clock(e.endMs)})" else "⏺  Aufnahme planen") to {
                            withRecorder(url) { id, name -> orderRecording(id, name, row, e, running) }
                        }
                    }
                }
            }
        }
        options += "▶  $channel ansehen" to { play(pos) }
        val time = (if (running) "läuft" else dayLabel(e.startMs)) + ", " + clock(e.startMs) + " – " + clock(e.endMs)
        AlertDialog.Builder(this)
            .setTitle(e.title + "  ·  " + time)
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .show3d()
    }

    /** Menü zu einer Aufnahme eines anderen Geräts bzw. einem eigenen Auftrag dorthin */
    private fun foreignOptions(f: RecShare.Entry, options: MutableList<Pair<String, () -> Unit>>) {
        val name = f.deviceName
        when {
            f.pending -> options += "↩  Auftrag an „$name“ zurückziehen (noch nicht angenommen)" to {
                RecShare.withdraw(this, f)
                Toast.makeText(this, "Auftrag an „$name“ zurückgezogen", Toast.LENGTH_SHORT).show()
                reloadPlans()
            }
            f.running -> options += "⏹  Aufnahme auf „$name“ beenden (läuft bis ${clock(f.end)})" to { stopForeign(f) }
            RecShare.accepts(f.device) -> options += "🗑  Geplante Aufnahme auf „$name“ löschen" to {
                RecShare.orderDelete(this, f)
                Toast.makeText(this, "🗑 Geplante Aufnahme auf „$name“ gelöscht", Toast.LENGTH_SHORT).show()
                reloadPlans()
            }
            else -> options += "🕒  Aufnahme auf „$name“ geplant" to {
                Toast.makeText(this, "Ändern oder löschen geht nur auf „$name“", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** laufende Aufnahme eines anderen Geräts beenden lassen (es sieht alle 30 s nach) */
    private fun stopForeign(f: RecShare.Entry) {
        Toast.makeText(this, "„${f.deviceName}“ wird gebeten, die Aufnahme zu beenden …", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { RecShare.answer(applicationContext, f, RecShare.STOP) }.getOrDefault(false)
            }
            Toast.makeText(
                this@GuideActivity,
                if (ok) "⏹ „${f.deviceName}“ beendet die Aufnahme in der nächsten halben Minute"
                else "GitHub ist nicht erreichbar – „${f.deviceName}“ erfährt es nur über das Heimnetz",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /**
     * Andere Sender, die laut Programm dasselbe Spiel zeigen wie [e] auf [row] (nur Sport, soweit die Reiter schon
     * durchsucht sind) – der beste zuerst: deutscher Kommentar, Hauptsender vor Regionalfassung.
     */
    private fun sameGame(row: Row.Channel, e: EpgEntry): List<Found> {
        val own = row.variants.mapTo(HashSet()) { it.id }
        fun show(f: Found) = SameGame.Show(f.variants.first().name, f.entry.title, f.entry.description, f.start)
        val me = show(Found(e, row.variants))
        val out = ArrayList<Found>()
        for (s in sportTabs) {
            if (!s.isContent(e) && row.variants.none { s.isNamed(it.name) }) continue
            val shows = s.all.map { show(it) }
            s.all.forEachIndexed { i, f ->
                if (f.variants.none { it.id in own } && SameGame.same(me, shows[i], s.teamsRe, shows)) out += f
            }
        }
        return out.sortedBy { showRank(it.variants.first().name) }.distinctBy { it.variants.first().id }
    }

    /**
     * Ausweichsender für die Aufnahme von [row] (Nutzerwunsch 21.12.2026): Kommt vom gewählten Sender in den ersten
     * Minuten nichts, nimmt [LiveRecorder] von einem dieser auf. Zuerst andere Fassungen desselben Senders (RTL HD statt
     * RTL FHD), dann die [others] mit demselben Spiel, dann Regionalfassungen bzw. der Hauptsender.
     */
    private fun alternatives(row: Row.Channel, others: List<Found>): List<RecordingPlans.Alt> {
        val chosen = urlOf(row.item)
        val out = LinkedHashMap<String, String>()
        fun add(variants: List<StreamItem>, max: Int) {
            var n = 0
            // Fassungen aus sichtbaren Kategorien zuerst
            for (v in variants.sortedBy { if (it.group in shownIds) 0 else 1 }) {
                if (n >= max || out.size >= MAX_ALTS) return
                val url = urlOf(v)
                if (url == chosen || url in out || url.isBlank() || url.contains(".m3u8", ignoreCase = true)) continue
                if (GAME_PASS.containsMatchIn(v.name)) continue
                out[url] = v.displayName
                n++
            }
        }
        val key = channelKey(row.item.name)
        add(row.variants, ALT_VARIANTS)
        for (f in others) add(f.variants, ALT_VARIANTS)
        mainOf[key]?.let { add(it, ALT_VARIANTS) }
        regionalOf[key]?.forEach { add(it, 1) }
        add(row.variants, MAX_ALTS)
        return out.map { (url, name) -> RecordingPlans.Alt(name, url) }
    }

    /** Hinweis beim Planen: welcher andere Sender einspringt */
    private fun spareText(others: List<Found>, alts: List<RecordingPlans.Alt>): String {
        val urls = others.flatMapTo(HashSet()) { f -> f.variants.map { urlOf(it) } }
        val a = alts.firstOrNull { it.url in urls } ?: return ""
        return " · Ersatzsender: ${a.channel}"
    }

    /** Aufnahme auf einem anderen Gerät planen lassen (Auftrag über die geteilte Liste) */
    private fun orderRecording(dev: String, name: String, row: Row.Channel, e: EpgEntry, running: Boolean) {
        val channel = row.item.displayName
        val recTitle = RecTitles.title(channel, e.title, e.startMs)
        val others = sameGame(row, e)
        val alts = alternatives(row, others)
        val error = RecShare.orderAdd(
            this, dev, name, urlOf(row.item), channel, recTitle, row.item.icon, e.startMs, e.endMs, e.title, e.description, alts,
        )
        if (error != null) {
            AlertDialog.Builder(this)
                .setTitle("Aufnahme nicht möglich")
                .setMessage(error)
                .setPositiveButton("OK", null)
                .showFocused()
            return
        }
        val what = if (running) "„${e.title}“ jetzt aufnehmen" else "„${e.title}“, ${dayLabel(e.startMs)} ${clock(e.startMs)}"
        Toast.makeText(
            this,
            "⏺ Auftrag an „$name“: $what – zu Hause gleich, sonst holt „$name“ ihn innerhalb von 15 Minuten ab" +
                spareText(others, alts),
            Toast.LENGTH_LONG,
        ).show()
        reloadPlans()
    }

    private fun planRecording(row: Row.Channel, e: EpgEntry, running: Boolean) {
        DownloadPicker.withTargetDir(this, "Es wurde keine Aufnahme geplant.") {
            val channel = row.item.displayName
            val recTitle = RecTitles.title(channel, e.title, e.startMs)
            val others = sameGame(row, e)
            val alts = alternatives(row, others)
            val error = RecordingPlans.add(this, channel, recTitle, row.item.icon, urlOf(row.item), e.startMs, e.endMs, alts)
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
            Toast.makeText(this, msg + spareText(others, alts), Toast.LENGTH_LONG).show()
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
        // Aufnahmen der anderen Geräte nebenbei auffrischen (höchstens alle 2 Min., meist „nichts geändert“)
        RecShare.refreshAsync(this, 2 * 60_000L)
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
            // ganz links die Sport-Reiter – die Seite öffnet mit dem Fokus auf dem ersten (NFL)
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
        // jeder Reiterwechsel beginnt wieder bei der aktuellen Uhrzeit (Nutzerwunsch)
        now = System.currentTimeMillis()
        cursor = now
        windowStart = floorStep(now)
        header.invalidate()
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
            regionalSiblings(everywhere, shownCats.mapTo(HashSet()) { it.id })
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
     * DAZN, ESPN …). NFL-Sender zuerst, dann die deutschen Hauptüberträger. Ohne Game Pass ([GAME_PASS]).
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
            // nur Sender aus nicht versteckten Kategorien (Nutzerwunsch); Game Pass lässt sich nicht abspielen
            val usable = list.filter {
                it.group in shown && !BrowseActivity.ADULT.containsMatchIn(catName[it.group] ?: "") &&
                    !GAME_PASS.containsMatchIn(it.name)
            }
            if (usable.isEmpty()) continue
            val named = usable.any { s.isNamed(it.name) }
            val likely = usable.any {
                s.broadcasterRe.containsMatchIn(it.name) || s.categoryRe.containsMatchIn(catName[it.group] ?: "")
            }
            if (named || likely) out += usable.sortedBy { qualityRank(it.name) }
        }
        // zuerst durchsuchen: Sender dieses Sports, dann die deutschen Hauptüberträger – so fallen sie nie
        // unter die Höchstzahl
        return out.sortedWith(
            compareBy { v ->
                if (v.any { s.isNamed(it.name) }) 0 else if (v.any { s.mainRe.containsMatchIn(it.name) }) 1 else 2
            },
        ).take(NFL_MAX)
    }

    /** Durchsucht die Kandidaten (einmal pro Aufruf der Seite, erst wenn der Reiter gewählt wird). */
    private fun startScan(s: SportTab) {
        if (s.job != null) return
        s.job = lifecycleScope.launch {
            val sem = Semaphore(12)
            s.candidates.map { variants ->
                launch {
                    val hits = sem.withPermit { check(s, variants) }
                    s.checked++
                    hits.mapTo(s.all) { Found(it, variants) }
                    // Regionalfassung (RTL HD Bayern): unter dem Hauptsender einsortieren
                    if (hits.isNotEmpty()) addHits(s, hits, asMain(hits, variants)) else updateStatus(s)
                }
            }.joinAll()
            s.done = true
            updateStatus(s)
        }
    }

    /**
     * Alle Live-Übertragungen des Sports auf diesem Sender, die noch laufen oder kommen – an allen Tagen, für die
     * es Programm gibt. Bei Sendern des Sports (NFL Network …) zählt jede Live-Sendung; Event-Sender über die
     * Anstosszeit im Namen.
     */
    private suspend fun check(s: SportTab, variants: List<StreamItem>): List<EpgEntry> {
        val named = variants.any { s.isNamed(it.name) }
        // nur Live-Übertragungen (keine Wiederholungen, Magazine, Zusammenfassungen) – bei mehreren Tagen Programm
        // sind das Hunderte Sendungen: nicht im Hauptthread prüfen
        // Sendungen mit „Game Pass“ im Titel lassen sich nicht abspielen (Nutzer 20.12.2026)
        suspend fun hits(list: List<EpgEntry>, now: Long) = withContext(Dispatchers.Default) {
            list.filter {
                it.endMs > now && (named || s.isContent(it)) && s.isLive(it) && !GAME_PASS.containsMatchIn(it.title)
            }
        }
        // Event-Sender: Spiel und Anstoss stehen im Namen („… BEARS @ LIONS (26.11 18:57)“)
        if (named) {
            val first = variants.first()
            val start = eventStart(first.name)
            if (start != null) {
                val now = System.currentTimeMillis()
                if (start + s.eventMs <= now) return emptyList()
                val title = eventTitle(first.name)
                val entry = EpgEntry(title, "Live-Übertragung (Zeit laut Sendername)", start, start + s.eventMs)
                epg[first.id] = listOf(entry)
                return listOf(entry)
            }
        }
        for (v in variants.take(3)) {
            var list = sportEpgOf(source, profile.hash, v, variants)
            val now = System.currentTimeMillis()
            if (list.none { it.endMs > now }) continue
            list = withRegional(list, variants)
            // gleich für die Tabelle merken, dann muss nicht noch einmal gefragt werden
            putEpg(variants.first().id, list)
            return hits(list, now)
        }
        // Anbieter liefert nichts (z. B. alle Sky-Sport-Sender): öffentliche Programmdaten
        val pub = sportPublicEpg(variants)
        val now = System.currentTimeMillis()
        if (pub.any { it.endMs > now }) {
            putEpg(variants.first().id, pub)
            return hits(pub, now)
        }
        // ohne Programmdaten ist keine Live-Sendung erkennbar – nur echte Live-Übertragungen zeigen (Nutzerwunsch)
        return emptyList()
    }

    /** Regionalfassungen je Hauptsender ([regionalSiblings]) – für [withRegional] */
    private var regionalOf: Map<String, List<List<StreamItem>>> = emptyMap()

    /** umgekehrt: Regionalfassung (Schlüssel wie [channelKey]) → Fassungen ihres Hauptsenders – für [asMain] */
    private var mainOf: Map<String, List<StreamItem>> = emptyMap()

    /**
     * Regionalfassungen je Hauptsender (Schlüssel wie [channelKey]): „RTL HD Bayern“, „RTL Nord“ → „RTL“ – füllt
     * [regionalOf] und [mainOf]. Nur Sender aus sichtbaren Kategorien, deren Hauptsender es dort ebenfalls gibt.
     */
    private fun regionalSiblings(everywhere: Map<String, List<StreamItem>>, shown: Set<String>) {
        val siblings = HashMap<String, MutableList<List<StreamItem>>>()
        val mains = HashMap<String, List<StreamItem>>()
        for ((key, list) in everywhere) {
            val usable = list.filter { it.group in shown }
            val name = usable.firstOrNull()?.name ?: continue
            if (!REGION_WINDOW.containsMatchIn(Titles.stripCountry(name))) continue
            val main = channelKey(name.replace(REGION_WINDOW, " "))
            if (main.isEmpty() || main == key) continue
            val mainVariants = everywhere[main]?.filter { it.group in shown }.orEmpty()
            if (mainVariants.isEmpty()) continue
            siblings.getOrPut(main) { ArrayList() }.add(usable.sortedBy { qualityRank(it.name) })
            mains[key] = mainVariants.sortedBy { qualityRank(it.name) }
        }
        regionalOf = siblings
        mainOf = mains
    }

    /**
     * Treffer einer Regionalfassung (RTL HD Bayern) stehen beim Hauptsender (RTL), wenn es ihn in den sichtbaren
     * Kategorien gibt – es ist dieselbe Übertragung (Nutzerwunsch 18.12.2026: in der Liste soll RTL stehen). Fehlen
     * dem Hauptsender diese Sendungen im eigenen Programm, bekommt er die der Regionalfassung. Liefert die Fassungen,
     * unter denen die Treffer einsortiert werden.
     */
    private fun asMain(hits: List<EpgEntry>, variants: List<StreamItem>): List<StreamItem> {
        val main = mainOf[channelKey(variants.first().name)] ?: return variants
        val id = main.first().id
        if (epg[id] == null) {
            epg[id] = hits.sortedBy { it.startMs }
            // das eigene Programm des Hauptsenders nachladen (meist schon im Zwischenspeicher)
            lifecycleScope.launch {
                val own = sportEpgOf(source, profile.hash, main.first(), main)
                if (own.isNotEmpty()) {
                    putEpg(id, own)
                    notifyRow(id)
                }
            }
        } else {
            putEpg(id, hits, keepOld = true)
        }
        return main
    }

    /**
     * Programm [list] für den Sender [id] eintragen. Schon eingetragene Sendungen, deren Beginn [list] nicht abdeckt
     * (Treffer einer Regionalfassung), bleiben erhalten. [keepOld]: umgekehrt – das Eingetragene hat Vorrang, aus
     * [list] kommt nur dazu, was dort fehlt.
     */
    private fun putEpg(id: String, list: List<EpgEntry>, keepOld: Boolean = false) {
        val old = epg[id]
        if (old.isNullOrEmpty()) {
            epg[id] = list
            return
        }
        val (base, extra) = if (keepOld) old to list else list to old
        val missing = extra.filter { e -> base.none { it.startMs <= e.startMs && it.endMs > e.startMs } }
        epg[id] = if (missing.isEmpty()) base else (base + missing).sortedBy { it.startMs }
    }

    /**
     * Endet das Programm eines Hauptsenders früher als das seiner Regionalfassung (beim Anbieter ist z. B. das von
     * RTL HD kürzer als das von RTL HD Bayern), geht es dahinter mit dem Programm der Regionalfassung weiter – bis
     * auf kurze Regionalfenster ist es dasselbe. So stehen auch die Spiele späterer Tage beim Hauptsender.
     */
    private suspend fun withRegional(list: List<EpgEntry>, variants: List<StreamItem>): List<EpgEntry> {
        val siblings = regionalOf[channelKey(variants.first().name)] ?: return list
        var out = list
        for (r in siblings) {
            val end = out.maxOfOrNull { it.endMs } ?: return out
            val more = sportEpgOf(source, profile.hash, r.first(), r).filter { it.startMs >= end }
            if (more.isNotEmpty()) out = out + more
        }
        return out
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
     * Treffer eines Senders einsortieren: nach Tagen, darin nach Startzeit (laufende damit oben); dieselbe
     * Übertragung nur einmal. Der Fokus bleibt auf seiner Zeile.
     */
    private fun addHits(s: SportTab, hits: List<EpgEntry>, variants: List<StreamItem>) {
        val name = variants.first().name
        // Event-Sender: dasselbe Spiel steht oft auf mehreren Sendern (Sprachen, Kameras) – über die Mannschaften
        val match = if (eventStart(name) != null) {
            val teams = s.teamsRe?.findAll(name)?.map { it.value.uppercase(Locale.ROOT) }?.toList().orEmpty()
            if (teams.size >= 2) {
                teams.joinToString("-")
            } else {
                // ohne Teamliste: Name ohne Zusätze in Klammern (Sprache, Kamera …)
                eventTitle(name).replace(Regex("\\([^)]*\\)"), "").uppercase(Locale.ROOT).filter { it.isLetterOrDigit() }
            }
        } else {
            null
        }
        for (hit in hits) {
            val start = hit.startMs
            val key = if (match != null) {
                match + "|" + floorDay(start)
            } else {
                hit.title.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() } + "|" + start
            }
            val old = s.keys[key]
            // ein Sender zeigt nicht zwei Sendungen gleichzeitig: überschneidet sich der Treffer mit einem anderen
            // desselben Senders (z. B. eigenes Programm von RTL und das übernommene von RTL HD Bayern mit anderem
            // Titel), steht er nur einmal da
            val id = variants.first().id
            if (s.found.any { it !== old && it.variants.first().id == id && it.start < hit.endMs && start < it.end }) continue
            if (old != null) {
                if (showRank(name) >= showRank(old.variants.first().name)) continue
                s.found.remove(old)
            }
            val f = Found(hit, variants)
            s.keys[key] = f
            s.found += f
        }
        s.found.sortWith(compareBy({ it.start }, { hiddenRank(it.variants) }))
        rebuildRows(s)
        updateTabDots()
        if (currentSport !== s) return
        val focusedPos = focusedPosition()
        val focused = rows.getOrNull(focusedPos) as? Row.Channel
        rows = s.rows
        @SuppressLint("NotifyDataSetChanged")
        adapter.notifyDataSetChanged()
        if (focused != null && s.rows.isNotEmpty()) {
            // dieselbe Zeile (Sender + Tag) behält den Fokus und die gewählte Übertragung
            val i = s.rows.indexOfFirst { it is Row.Channel && it.item.id == focused.item.id && it.day == focused.day }
            focusRow(if (i >= 0) i else focusedPos.coerceIn(0, s.rows.lastIndex), keepHit = true)
        }
        updateStatus(s)
    }

    /**
     * Zeilen eines Sport-Reiters: je Tag eine Überschrift, darunter je Sender EINE Zeile mit seinen Übertragungen
     * dieses Tages (nach Beginn); die Sender nach ihrer ersten Übertragung. Tag = Kalendertag des Beginns, Grenze
     * genau um Mitternacht (Nutzerwunsch): was vor Mitternacht beginnt und darüber läuft, gehört zum Vortag.
     */
    private fun rebuildRows(s: SportTab) {
        // Player: Sender ▲▼ wechselt durch die gefundenen Sender, jeden nur einmal
        val queue = s.found.map { it.variants.first() }.distinctBy { it.id }
        val byDay = s.found.groupBy { dayStart(it.start) }
        val out = ArrayList<Row>(s.found.size + byDay.size)
        for ((day, list) in byDay) {
            out += Row.Day(dayTitle(day, list.size))
            // je Sender eine Zeile; Reihenfolge nach der ersten Übertragung (list ist nach Beginn sortiert)
            for ((_, same) in list.groupBy { it.variants.first().id }) {
                val item = same.first().variants.first()
                val hits = same.map { it.entry }.sortedBy { it.startMs }
                out += Row.Channel(item, queue, queue.indexOfFirst { it.id == item.id }, same.first().variants, hits, day)
            }
        }
        s.rows = out
        s.count = s.found.size
        s.days = byDay.size
    }

    private fun liveCount(n: Int): String = if (n == 1) "1 Live-Übertragung" else "$n Live-Übertragungen"

    private fun status(s: SportTab): String {
        val found = liveCount(s.count) + if (s.days > 1) " an ${s.days} Tagen" else ""
        return when {
            !s.done -> "$found  ·  Suche läuft … (${s.checked} von ${s.candidates.size})"
            s.count == 0 -> "Keine ${s.noun}-Live-Übertragungen im Programm gefunden"
            else -> "$found  ·  ▼ zur Tabelle"
        }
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
                val got = gate.withPermit { epgOf(source, profile.hash, v, false) }
                if (got.any { it.endMs > System.currentTimeMillis() }) {
                    list = got
                    break
                }
            }
            if (list.isEmpty()) {
                val pub = publicEpg(item.name)
                if (pub.any { it.endMs > System.currentTimeMillis() }) list = pub
            }
            // leere Antworten nicht dauerhaft merken – der Anbieter antwortet nicht immer auf jede Anfrage.
            // Hat die Suche eines Sport-Reiters inzwischen das (längere) Programm eingetragen, bleibt es.
            if (list.isEmpty()) {
                emptyAt[item.id] = System.currentTimeMillis()
            } else if (!epg.containsKey(item.id)) {
                epg[item.id] = list
            }
            loading.remove(item.id)
            notifyRow(item.id)
        }
    }

    /**
     * Zeilen des Senders [itemId] neu zeichnen – über ihre Position in den *aktuellen* Zeilen (nach einem
     * Reiterwechsel stimmt die alte Position nicht mehr; in den Sport-Reitern kann ein Sender an mehreren Tagen
     * stehen). Liegen die Daten schon im Zwischenspeicher, kommt das Ergebnis noch während die Liste aufgebaut
     * wird (aus onBindViewHolder); ein notify dort lässt die App abstürzen – dann erst nach dem Aufbau.
     */
    private fun notifyRow(itemId: String) {
        val update = Runnable {
            val focused = focusedPosition()
            for (pos in rows.indices) {
                if ((rows[pos] as? Row.Channel)?.item?.id != itemId) continue
                adapter.notifyItemChanged(pos)
                if (pos == focused) updateInfo()
            }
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

    /** Sport-Reiter: Beginn der gewählten Übertragung in der Zeile mit dem Fokus (◄ ► wechseln) */
    private var selectedStart = 0L

    /** gewählte Übertragung einer Sport-Zeile (die erste, wenn die gewählte nicht in dieser Zeile steht) */
    private fun selectedHit(row: Row.Channel): EpgEntry? =
        row.hits.firstOrNull { it.startMs == selectedStart } ?: row.hits.firstOrNull()

    /** Sport-Zeile: ◄ ► wählt die vorige bzw. nächste Übertragung der Liste */
    private fun moveHit(row: Row.Channel, forward: Boolean) {
        val i = row.hits.indexOf(selectedHit(row))
        val j = (i + if (forward) 1 else -1).coerceIn(0, row.hits.lastIndex)
        selectedStart = row.hits[j].startMs
        refreshAll()
    }

    /**
     * Zeile [target] in den Fokus (Tages-Überschrift: die Zeile darunter). Sport-Reiter: gewählt ist die erste
     * Übertragung der Zeile – [keepHit]: beim Neuaufbau der Liste bleibt die bisher gewählte.
     */
    private fun focusRow(target: Int, keepHit: Boolean = false) {
        var pos = target
        while (pos in rows.indices && rows[pos] !is Row.Channel) pos++
        if (pos !in rows.indices) return
        (rows[pos] as? Row.Channel)?.hits?.let { hits ->
            if (hits.isNotEmpty() && (!keepHit || hits.none { it.startMs == selectedStart })) selectedStart = hits.first().startMs
        }
        val lm = rv.layoutManager as LinearLayoutManager
        // Tages-Überschrift darüber, die oben aus dem Bild ragt (beim Hochgehen): mit ins Bild holen, damit man
        // sieht, zu welchem Tag die Zeile gehört
        if (rows.getOrNull(pos - 1) is Row.Day) {
            val title = lm.findViewByPosition(pos - 1)
            val first = lm.findFirstVisibleItemPosition()
            val above = if (title != null) title.top < 0 else first != RecyclerView.NO_POSITION && first >= pos
            if (above) {
                lm.scrollToPositionWithOffset(pos - 1, 0)
                rv.doOnNextLayout { lm.findViewByPosition(pos)?.requestFocus() }
                return
            }
        }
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
                val forward = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                val row = rows[pos] as? Row.Channel
                // Sport-Reiter: durch die Liste der Übertragungen, sonst durch das Programm
                if (row != null && row.hits.isNotEmpty()) moveHit(row, forward) else moveCursor(entriesAt(pos), forward)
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
        // Sport-Reiter: die gewählte Übertragung der Liste, sonst die Sendung zur gewählten Zeit
        val e = if (row.hits.isNotEmpty()) selectedHit(row) else list?.firstOrNull { cursor >= it.startMs && cursor < it.endMs }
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
            dayStart(today, 1) -> "morgen"
            else -> dayFmt.format(Date(t))
        }
    }

    private fun floorDay(t: Long): Long = dayStart(t)

    /** 0 Uhr des Tages von [t], um [days] Tage verschoben (über den Kalender – stimmt auch bei der Zeitumstellung) */
    private fun dayStart(t: Long, days: Int = 0): Long {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = t
        c.set(java.util.Calendar.HOUR_OF_DAY, 0)
        c.set(java.util.Calendar.MINUTE, 0)
        c.set(java.util.Calendar.SECOND, 0)
        c.set(java.util.Calendar.MILLISECOND, 0)
        if (days != 0) c.add(java.util.Calendar.DAY_OF_MONTH, days)
        return c.timeInMillis
    }

    private val weekdayFmt = SimpleDateFormat("EEEE, dd.MM.", Locale.GERMANY)

    /**
     * Tages-Überschrift im Sport-Reiter: „Heute · Donnerstag, 18.12.   3 Live-Übertragungen“. „Gestern“ steht nur
     * über Übertragungen, die gestern begonnen haben und noch laufen (über Mitternacht).
     */
    private fun dayTitle(day: Long, count: Int): CharSequence {
        val today = dayStart(System.currentTimeMillis())
        val rel = when (day) {
            today -> "Heute  ·  "
            dayStart(today, 1) -> "Morgen  ·  "
            dayStart(today, -1) -> "Gestern  ·  "
            else -> ""
        }
        val head = rel + weekdayFmt.format(Date(day))
        val text = android.text.SpannableString(head + "    " + liveCount(count))
        text.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, head.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(
            android.text.style.ForegroundColorSpan(0xFFB8C2D0.toInt()),
            head.length,
            text.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        text.setSpan(android.text.style.RelativeSizeSpan(0.85f), head.length, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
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
        override fun getItemViewType(position: Int): Int = if (rows[position] is Row.Day) 1 else 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v: View = if (viewType == 1) {
                // Tages-Überschrift (Sport-Reiter) – nicht wählbar, ▲ ▼ springen darüber hinweg
                TextView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(-1, (40 * density).toInt())
                    gravity = android.view.Gravity.BOTTOM or android.view.Gravity.START
                    setPadding((10 * density).toInt(), 0, (10 * density).toInt(), (6 * density).toInt())
                    setTextColor(0xFF8FB8FF.toInt())
                    textSize = 17f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    isFocusable = false
                }
            } else {
                RowView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(-1, (68 * density).toInt())
                }
            }
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Day -> (holder.itemView as TextView).text = row.title
                is Row.Channel -> {
                    val v = holder.itemView as RowView
                    v.item = row.item
                    v.variants = row.variants
                    v.hits = row.hits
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

        /** Sport-Reiter: die Übertragungen dieser Zeile (ein Tag, ein Sender), sonst leer */
        var hits: List<EpgEntry> = emptyList()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val arrowPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB8C2D0.toInt()
            textSize = 22 * density
            textAlign = Paint.Align.CENTER
        }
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
            // Sendername oben rechts: rot = wird aufgenommen, gelb = Aufnahme geplant. Sport-Reiter: nur, wenn an
            // diesem Tag eine der Übertragungen der Zeile aufgenommen wird bzw. geplant ist (Nutzerwunsch – sonst
            // leuchtete RTL an jedem Tag, weil heute etwas geplant ist)
            val urls = urlsOf(variants.ifEmpty { listOf(it) })
            val chState = if (hits.isNotEmpty()) hits.fold(0) { s, e -> s or showState(urls, e) }
            else RecDots.stateOf(context, urls) or foreignChannelState(urls)
            if (chState != 0) drawDots(canvas, fill, chState, nameWidth - 4.5f * density, top + 9 * density)

            // Sport-Reiter: rechts die Übertragungen dieses Tages als Liste statt des Zeitrasters (Nutzerwunsch)
            if (hits.isNotEmpty()) {
                drawHits(canvas, w, top, bottom, radius, focused, urls)
                return
            }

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

        /**
         * Sport-Reiter: die Übertragungen nebeneinander – Titel, darunter „19:00 – 22:00“; die gewählte (◄ ►) ist
         * hervorgehoben. Passen nicht alle hin, rückt der Ausschnitt mit der Auswahl, Pfeile zeigen weitere an.
         */
        private fun drawHits(canvas: Canvas, w: Int, top: Float, bottom: Float, radius: Float, focused: Boolean, urls: List<String>) {
            val n = hits.size
            var x0 = nameWidth + gap
            var area = w - x0
            val minW = 180 * density
            val fit = max(1, ((area + gap) / (minW + gap)).toInt())
            val shown = min(n, fit)
            val sel = if (focused) hits.indexOfFirst { it.startMs == selectedStart }.coerceAtLeast(0) else -1
            var first = 0
            if (n > shown) {
                // Platz für die Pfeile links und rechts
                val arrow = 18 * density
                x0 += arrow
                area -= 2 * arrow
                first = (max(sel, 0) - shown / 2).coerceIn(0, n - shown)
                val cy = (top + bottom) / 2 + arrowPaint.textSize / 3
                if (first > 0) canvas.drawText("‹", x0 - arrow / 2, cy, arrowPaint)
                if (first + shown < n) canvas.drawText("›", x0 + area + arrow / 2, cy, arrowPaint)
            }
            val bw = (area - (shown - 1) * gap) / shown
            val pad = 8 * density
            for (k in 0 until shown) {
                val e = hits[first + k]
                val left = x0 + k * (bw + gap)
                val right = left + bw
                r.set(left, top, right, bottom)
                val running = now >= e.startMs && now < e.endMs
                val selected = first + k == sel
                fill.color = when {
                    selected -> 0xFF2F80ED.toInt()
                    running -> if (focused) 0x992F80ED.toInt() else 0x662F80ED
                    focused -> 0x40FFFFFF
                    else -> 0x1FFFFFFF
                }
                canvas.drawRoundRect(r, radius, radius, fill)
                if (selected) canvas.drawRoundRect(r, radius, radius, stroke)
                // oben rechts: rot = wird aufgenommen, gelb = Aufnahme geplant
                val state = showState(urls, e)
                if (state != 0) drawDots(canvas, fill, state, right - 4.5f * density, top + 9 * density)
                val titleRoom = bw - 2 * pad - dotsRoom(state)
                if (titleRoom > 12 * density) {
                    val title = TextUtils.ellipsize(e.title, titlePaint, titleRoom, TextUtils.TruncateAt.END)
                    canvas.drawText(title, 0, title.length, left + pad, top + 26 * density, titlePaint)
                    val time = clock(e.startMs) + " – " + clock(e.endMs) + if (running) "  ·  läuft" else ""
                    val t2 = TextUtils.ellipsize(time, smallPaint, bw - 2 * pad, TextUtils.TruncateAt.END)
                    canvas.drawText(t2, 0, t2.length, left + pad, bottom - 8 * density, smallPaint)
                }
            }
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
            // Sport-Reiter: kein Zeitraster, die Übertragungen stehen als Liste je Sender – die Leiste bleibt leer
            // (auch keine Bedienhinweise, Nutzerwunsch)
            if (currentSport != null) return
            paint.typeface = Typeface.DEFAULT_BOLD
            tmpDate.time = windowStart
            // „Heute, Do 18.12.“ / „Morgen, Fr 19.12.“ / weiter voraus nur „Sa 20.12.“
            val date = dayFmt.format(tmpDate)
            val rel = dayLabel(windowStart)
            val day = if (rel == "heute" || rel == "morgen") rel.replaceFirstChar { it.uppercase() } + ", " + date else date
            canvas.drawText(day, 10 * density, h - 9 * density, paint)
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
