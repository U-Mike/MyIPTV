package de.myiptv.tv.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import de.myiptv.tv.ui.GlassToast as Toast
import java.io.File
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import de.myiptv.tv.R
import de.myiptv.tv.data.Http
import de.myiptv.tv.data.Kind
import de.myiptv.tv.data.PlayerQueue
import de.myiptv.tv.data.Profile
import de.myiptv.tv.data.Session
import de.myiptv.tv.data.Source
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.StreamItem
import de.myiptv.tv.data.Downloads
import de.myiptv.tv.data.Titles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DecimalFormat
import java.util.Locale
import kotlin.math.abs

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(ScreenCompat.wrap(newBase))
    // 3D-Modus: Dialoge dieser Seite doppelt zeichnen
    override fun getSystemService(name: String): Any? =
        if (name == WINDOW_SERVICE) Stereo.windowManager(this, super.getSystemService(name)) else super.getSystemService(name)

    companion object {
        // Aufnahmen anderer Geräte (RecShare): so viel vorher fragen, so viel vorher die Wiedergabe beenden
        private const val SHARE_WARN_MS = 5 * 60_000L
        private const val SHARE_STOP_BEFORE_MS = 20_000L
        private const val SHARE_CHECK_MS = 20_000L
        private const val SHARE_FIRST_CHECK_MS = 4_000L
        /** während der Wiedergabe höchstens so oft übers Netz nachsehen */
        private const val SHARE_REFRESH_MS = 2 * 60_000L
        /** beim Öffnen genügt ein so junger Stand (sonst frisch holen) */
        private const val SHARE_FRESH_MS = 15_000L
        /** so lange auf das Ende einer fremden Aufnahme warten (das Gerät schaut alle 30 s nach) */
        private const val SHARE_STOP_WAIT_MS = 90_000L
        private const val SHARE_WATCH = "watch"
        private const val SHARE_RECORD = "record"

        // Neuversuche bei Abbrüchen: Live großzügig (Sender hängen oft nur kurz), Filme etwas weniger
        private const val MAX_RETRIES_LIVE = 8
        private const val MAX_RETRIES_VOD = 5

        /**
         * so lange darf der Stream hängen (Puffern ohne Fortschritt), bevor neu verbunden wird – Filme und HLS-Sender.
         * Live über den Zwischenspeicher: der verbindet selbst neu ([TimeshiftBuffer]), beobachtet von [LiveWatch].
         */
        private const val STALL_MS = 20_000L

        /** Filme: Wartezeiten vor den Neuversuchen – der Server braucht oft ein paar Sekunden, bis er eine Verbindung freigibt */
        private val VOD_RETRY_DELAYS = longArrayOf(1_000L, 3_000L, 6_000L, 10_000L, 15_000L)

        /** Abstand zwischen dem Ende eines Streams und dem Start eines Films (nur ein Stream erlaubt) */
        private const val START_GAP_MS = 2_000L

        /** Puffer für Filme/Serien (Standard von Media3: 50 s). Mindestens 50 s, darüber bis 3 Min., solange ≤ 100 MB */
        private const val BUFFER_MIN_MS = 50_000
        private const val BUFFER_MAX_MS = 180_000
        private const val BUFFER_START_MS = 2_500
        private const val BUFFER_AFTER_STALL_MS = 8_000

        /** Live mit Vorrat: nach einem Hänger schon damit weiter, der Rest wächst beim Zuschauen nach ([LiveWatch]) */
        private const val LIVE_AFTER_STALL_US = 4_000_000L

        /** Abstand zu „live“ mindestens (ohne Vorrat) */
        private const val LIVE_LAG_MS = 2_000L

        /** nach einem Abriss so lange darauf achten, ob inzwischen ein anderes Gerät aufnimmt */
        private const val YIELD_MS = 60_000L
        /** Puffer-Obergrenze: ein Drittel des freien Java-Speichers, zwischen 32 und 80 MB (4K-Stick: Heap nur
         *  192 MB; 100 MB fest → App eingefroren, die Hälfte → 177/192 MB belegt, 15.12.2026) */
        private const val BUFFER_BYTES_MIN = 32 * 1024 * 1024
        private const val BUFFER_BYTES_MAX = 80 * 1024 * 1024
        /** unter diesem Vorrat wird auch bei voller Byte-Grenze weitergeladen */
        private const val STARVE_US = 2_000_000L
        private const val STATS_MS = 1_000L
        private const val LOG_EVERY = 10
        private const val TAG = "MyIPTV-Play"

        /** Ende des letzten Streams (elapsedRealtime), prozessweit – auch die Größen-Abfrage der Infoseite setzt ihn */
        @Volatile var lastStreamClosed = 0L

        /** Filme, die nur unter einer anderen Adresse laufen als in der Liste steht ([inspectFilm]), bis zum App-Ende */
        private val workingUrl = java.util.concurrent.ConcurrentHashMap<String, String>()
        private const val NEXT_EPISODE_SECS = 10
        private val SUB_SIZES = floatArrayOf(0.045f, 0.0533f, 0.07f)
        private val SUB_SIZE_NAMES = arrayOf("Klein", "Normal", "Groß")
        private const val SAVE_INTERVAL_MS = 10_000L
        /** Spulschritt für ◄ ► und ⏪ ⏩, Filme und Live (Nutzerwunsch 16.12.2026: 10 s statt 30 s) */
        private const val SKIP_MS = 10_000L
        /** Taste gedrückt gehalten (Wiederholungen): größere Schritte, um schnell weit zu spulen (Nutzerwunsch) */
        private const val SKIP_HOLD_MS = 30_000L

        /** höchstens so weit hinter der Live-Stelle ([liveLagMs]) gilt noch als live */
        private const val LIVE_EDGE_MS = 6_000L
        private const val BAR_HIDE_MS = 4_000L
        private const val LONG_PRESS_MS = 600L
        private val SPEEDS = floatArrayOf(0.1f, 0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        private const val SLOWMO_START = 2 // 0,5×
        private const val NORMAL_SPEED = 4 // 1×

        private val RESIZE_MODES = intArrayOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH,
        )
        private val RESIZE_NAMES = arrayOf(
            "Original (ganzes Bild)",
            "Bildschirm füllen (Zoom)",
            "Strecken",
            "An Breite anpassen",
        )
    }

    /** Bedienmodus bei Filmen/Episoden. */
    private enum class Mode { NORMAL, SLOWMO }

    private var player: ExoPlayer? = null
    private var source: Source? = null
    private var profile: Profile? = null
    private var items: List<StreamItem> = emptyList()
    private var index = 0
    private var retries = 0

    /** vor dem ersten Neuversuch lief schon ein Bild */
    private var hadPicture = false
    private var resumeAt = 0L
    private var readySince = 0L
    private var epgJob: Job? = null

    /** Live-TV: vorher gesehener Sender (◄ springt dorthin zurück), -1 = keiner */
    private var previousIndex = -1

    // Live-TV-Zwischenspeicher (Pause und Spulen): Byte-Stelle, ab der der Player gerade liest, und das
    // angesteuerte Spulziel, solange die Tasten noch gedrückt werden
    @Volatile private var timeshift: TimeshiftBuffer? = null
    private var tsBaseOffset = 0L
    private var tsPendingTarget: Long? = null

    /** angehalten oder gespult worden (und noch nicht wieder bei „live“) */
    private var tsShifted = false

    /** gewünschter Vorrat bei Live-TV (Einstellungen → „Vorrat bei Live-TV“), 0 = aus */
    @Volatile private var reserveMs = 0L

    /** aufgegeben (Meldung steht im Bild): OK versucht es noch einmal */
    private var gaveUp = false

    /** Abrisse ([TimeshiftBuffer.drops]) beim letzten Nachsehen; so lange noch auf fremde Aufnahmen achten */
    private var seenDrops = 0
    private var yieldUntil = 0L
    private lateinit var directSources: DefaultDataSource.Factory
    private lateinit var timeshiftDir: File
    private val applyLiveSeek = Runnable { applyLiveSeek() }

    /** Sekunden bis zur nächsten Folge; 0 = kein Countdown */
    private var nextCountdown = 0
    private lateinit var nextView: TextView
    private var mode = Mode.NORMAL
    private var speedIndex = NORMAL_SPEED
    private var okHeld = false
    private var okLong = false
    private var resizeIndex = 0

    /** Ton für die Zeitlupe abgeschaltet, weil das Gerät ihn nicht verlangsamen kann. */
    private var audioOffForSpeed = false

    private lateinit var playerView: PlayerView
    private lateinit var progress: ProgressBar
    private lateinit var errorView: TextView
    private lateinit var overlay: View
    private lateinit var ovTitle: TextView
    private lateinit var ovEpg: TextView
    /** Live-Infofenster unten rechts: Empfangsrate */
    private lateinit var ovStats: TextView
    /** Live-Infofenster: Zeitleiste des Pausenspeichers (nur angehalten/zurückgespult) */
    private lateinit var ovShiftRow: View
    private lateinit var ovProgress: ProgressBar
    private lateinit var ovTime: TextView
    private lateinit var bar: View
    private lateinit var barTitle: TextView
    private lateinit var barProgress: ProgressBar
    private lateinit var barTime: TextView
    private lateinit var speedView: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val hideOverlay = Runnable {
        // Live angehalten: das Infofenster (mit Zeitleiste) bleibt stehen, wie früher die Leiste
        if (isLive && player?.playWhenReady == false) return@Runnable
        overlay.visibility = View.GONE
    }
    private val retryRunnable = Runnable { retryNow() }

    /** Ton über den Gerätedecoder statt FFmpeg (nach einem FFmpeg-Tonfehler, nur für den aktuellen Titel) */
    private var platformAudio = false
    private val saver = object : Runnable {
        override fun run() {
            savePosition()
            handler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }
    private val barUpdater = object : Runnable {
        override fun run() {
            updateBar()
            if (bar.isVisible) handler.postDelayed(this, 500L)
        }
    }
    private val hideBar = Runnable {
        // pausiert bleibt die Leiste stehen
        if (player?.playWhenReady == false) return@Runnable
        bar.visibility = View.GONE
    }
    private val speedCheck = Runnable { player?.let { checkSpeedApplied(it.playbackParameters.speed) } }

    // ---- Messwerte: über das Netz geladene Bytes (Ladethread), daraus Rate je Sekunde
    private var statsLastBytes = 0L
    private var statsLastTime = 0L
    private var statsTick = 0

    /** geglättete Download-Rate in Bit/s, -1 = noch keine Messung */
    private var rateBps = -1L
    private var startRequestedAt = 0L
    private var bufferingSince = 0L
    private var pendingStart: Runnable? = null
    private lateinit var barStats: TextView

    // für die Neuverbindung im Ladethread (RenewingDataSource): zuletzt gemessener Stand
    @Volatile private var volBufferedSecs = -1L
    @Volatile private var volDurationMs = 0L
    @Volatile private var volLive = true
    private var lastBufferedMs = 0L

    /** nächster Hänger folgt auf Spulen (kein echter Hänger) */
    private var afterSeek = false

    private val renewPolicy = object : RenewingDataSource.Policy {
        override fun enabled() = !volLive
        override fun bufferedSecs() = volBufferedSecs
        override fun durationMs() = volDurationMs
        override fun onRenew(rateBps: Long, neededBps: Long) {
            Log.i(TAG, String.format(Locale.GERMANY, "Neue Verbindung: Rate %.1f Mbit/s, Film braucht %.1f Mbit/s, Puffer %d s",
                rateBps / 1e6, neededBps / 1e6, volBufferedSecs))
        }
        override fun onOpened(ms: Long, renewed: Boolean) {
            Log.i(TAG, (if (renewed) "Neue Verbindung" else "Verbindung") + " steht nach $ms ms")
        }
    }

    // in Java (NetCounter.java): verträgt dataSpec = null beim Umschalten – der Kotlin-Listener stürzte daran ab
    private val netCounter = NetCounter()

    private val statsUpdater = object : Runnable {
        override fun run() {
            updateStats()
            handler.postDelayed(this, STATS_MS)
        }
    }

    /** Countdown „Nächste Folge in …“ */
    private val nextTick = object : Runnable {
        override fun run() {
            if (nextCountdown <= 0) return
            nextCountdown--
            if (nextCountdown == 0) {
                hideNextEpisode()
                play(index + 1)
            } else {
                updateNextEpisode()
                handler.postDelayed(this, 1000L)
            }
        }
    }

    /** Live über den Zwischenspeicher: Hinweise, wenn gerade nichts kommt, und der Vorrat ([updateStats], jede Sekunde) */
    private val liveWatch = LiveWatch(object : LiveWatch.Actions {
        override fun notice(n: LiveWatch.Notice?) = showLiveNotice(n)

        override fun resumeAt(offset: Long) = restartLiveAt(offset)

        override fun stuck() =
            onError(PlaybackException("Stream hängt", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
    })

    /** Hängt der Stream zu lange beim Puffern, wie bei einem Fehler neu verbinden. */
    private val stallCheck = Runnable {
        val p = player ?: return@Runnable
        if (timeshift != null) return@Runnable
        if (p.playbackState == Player.STATE_BUFFERING && p.playWhenReady) {
            onError(PlaybackException("Stream hängt", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        }
    }
    private val okLongPress = Runnable {
        if (okHeld) {
            okLong = true
            startSlowMotion()
        }
    }

    /** zuletzt geladenes Programm des Senders (für den Aufnahme-Dialog) */
    private var liveEpg: Pair<StreamItem, List<de.myiptv.tv.data.EpgEntry>>? = null

    /** Geplante Aufnahme beginnt: Verbindung abgeben bzw. Zwischenspeicher teilen, dann umschalten */
    private val recHost = object : LiveRecorder.Host {
        override fun takeover(url: String): TimeshiftBuffer? {
            val b = timeshift
            // (Verbindung schon abgebrochen, z. B. Event-Sender vor dem Anstoss: die Aufnahme verbindet selbst)
            if (b != null && b.url == url && b.alive()) return b
            // eigenen Stream sofort beenden – nur eine Verbindung erlaubt
            savePosition()
            handler.removeCallbacks(retryRunnable)
            handler.removeCallbacks(applyLiveSeek)
            player?.stop()
            timeshift = null
            b?.close()
            return null
        }

        override fun afterTakeover(rec: LiveRecorder.Rec) =
            showRecorded(rec, "⏺ Geplante Aufnahme beginnt: ${rec.title}")

        override fun afterSwitch(rec: LiveRecorder.Rec, channel: String) =
            showRecorded(rec, "⏺ Vom Sender kommt nichts – die Aufnahme versucht es mit „$channel“")

        /** auf den Sender der Aufnahme schalten; steht er nicht in der Senderliste, endet die Wiedergabe */
        private fun showRecorded(rec: LiveRecorder.Rec, text: String) {
            val idx = items.indexOfFirst { it.kind == Kind.LIVE && urlOf(it) == rec.url }
            if (idx >= 0) {
                if (idx != index || timeshift == null) play(idx)
                Toast.makeCentered(this@PlayerActivity, text, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(
                    this@PlayerActivity, "$text – Wiedergabe beendet (nur ein Stream erlaubt)", Toast.LENGTH_LONG,
                ).show()
                finish()
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            progress.visibility =
                if (playbackState == Player.STATE_BUFFERING && liveWatch.shown == null) View.VISIBLE else View.GONE
            handler.removeCallbacks(stallCheck)
            val now = SystemClock.elapsedRealtime()
            if (playbackState == Player.STATE_BUFFERING) {
                handler.postDelayed(stallCheck, STALL_MS)
                if (readySince > 0L && bufferingSince == 0L) {
                    bufferingSince = now
                    Log.i(TAG, (if (afterSeek) "Laden nach Spulen: " else "Hänger beginnt: ") + statsText())
                }
                updateStats()
            }
            if (playbackState == Player.STATE_READY) {
                // (der Hinweis auf den Ersatzfilm bleibt stehen, solange er läuft)
                if (liveWatch.shown == null) errorView.visibility = View.GONE
                if (readySince == 0L) {
                    readySince = now
                    if (startRequestedAt > 0L) Log.i(TAG, "Start nach ${now - startRequestedAt} ms: ${statsText()}")
                    startRequestedAt = 0L
                    checkRecordingLength()
                }
                if (bufferingSince > 0L) {
                    Log.i(TAG, (if (afterSeek) "Spulen fertig nach " else "Hänger vorbei nach ") +
                        "${now - bufferingSince} ms: ${statsText()}")
                    bufferingSince = 0L
                }
                afterSeek = false
            }
            if (playbackState == Player.STATE_ENDED) onEnded()
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            checkSpeedApplied(playbackParameters.speed)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (items.isEmpty()) return
            if (isLive && timeshift == null) return
            if (isLive && !playWhenReady) tsShifted = true
            showBar()
        }

        override fun onPlayerError(error: PlaybackException) {
            onError(error)
        }

        /** Spulen mitprotokollieren: innerhalb des Puffers oder dahinter (dann neue Verbindung) */
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK || isLive) return
            val from = oldPosition.positionMs
            val to = newPosition.positionMs
            val inBuffer = to >= from && to <= lastBufferedMs
            afterSeek = true
            Log.i(TAG, "Spulen ${formatTime(from)} → ${formatTime(to)} " +
                (if (inBuffer) "(im Puffer)" else "(außerhalb des Puffers – neue Verbindung)"))
        }
    }

    private val current: StreamItem get() = items[index]
    private val isLive: Boolean get() = current.kind == Kind.LIVE

    /** Adresse erst jetzt aus dem Profil bauen – in Listen und Favoriten steht kein Passwort. */
    private fun urlOf(item: StreamItem, alt: Boolean = false): String {
        if (item.url.isNotEmpty()) return if (alt) "" else item.url
        if (!alt && item.kind == Kind.MOVIE) workingUrl[item.favKey]?.let { return it }
        return source?.streamUrl(item, alt) ?: ""
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        items = PlayerQueue.items
        if (items.isEmpty()) {
            finish()
            return
        }
        index = PlayerQueue.index.coerceIn(0, items.size - 1)
        source = Session.source(this)
        profile = Store.activeProfile(this)
        RecShare.start(this)
        setContentView(R.layout.activity_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 3D-Modus: Player mit TextureView (an gleicher Stelle), damit das Bild je Auge gezeichnet werden kann
        if (Stereo.enabled(this)) {
            val old = findViewById<View>(R.id.playerView)
            val parent = old.parent as android.view.ViewGroup
            val at = parent.indexOfChild(old)
            val lp = old.layoutParams
            parent.removeViewAt(at)
            parent.addView(layoutInflater.inflate(R.layout.view_player_texture, parent, false), at, lp)
        }
        playerView = findViewById(R.id.playerView)
        progress = findViewById(R.id.progress)
        errorView = findViewById(R.id.error)
        overlay = findViewById(R.id.overlay)
        ovTitle = findViewById(R.id.ovTitle)
        ovEpg = findViewById(R.id.ovEpg)
        ovStats = findViewById(R.id.ovStats)
        ovShiftRow = findViewById(R.id.ovShiftRow)
        ovProgress = findViewById(R.id.ovProgress)
        ovTime = findViewById(R.id.ovTime)
        bar = findViewById(R.id.bar)
        barTitle = findViewById(R.id.barTitle)
        barProgress = findViewById(R.id.barProgress)
        barTime = findViewById(R.id.barTime)
        speedView = findViewById(R.id.speed)
        // Einstellung „Uhrzeit bei Wiedergabe“: kleine Uhr oben rechts, die Zeitlupen-Anzeige rückt darunter
        if (Store.playerClock(this)) {
            findViewById<View>(R.id.playerClock).visibility = View.VISIBLE
            (speedView.layoutParams as android.view.ViewGroup.MarginLayoutParams).topMargin =
                (36 * resources.displayMetrics.density).toInt()
        }
        barStats = findViewById(R.id.barStats)
        nextView = findViewById(R.id.nextEpisode)
        // eigene Steuerung über die Fernbedienung statt der eingebauten Player-Leiste
        playerView.useController = false
        resizeIndex = getPreferences(MODE_PRIVATE).getInt("resize", 0).coerceIn(0, RESIZE_MODES.size - 1)
        playerView.resizeMode = RESIZE_MODES[resizeIndex]
        applySubtitleSize()
    }

    private fun applySubtitleSize() {
        val i = Store.subtitleSize(this).coerceIn(0, SUB_SIZES.size - 1)
        playerView.subtitleView?.setFractionalTextSize(SUB_SIZES[i])
    }

    override fun onStart() {
        super.onStart()
        if (items.isEmpty()) return
        val p = buildPlayer()
        p.addListener(playerListener)
        playerView.player = p
        player = p
        LiveRecorder.host = recHost
        reserveMs = Store.liveReserve(this) * 1000L
        startChecked(index)
        // kurz vor Aufnahmen anderer Geräte fragen (weiterschauen oder aufnehmen lassen)
        handler.postDelayed(shareWatch, SHARE_FIRST_CHECK_MS)
        handler.postDelayed(saver, SAVE_INTERVAL_MS)
        statsLastTime = 0L
        rateBps = -1L
        handler.postDelayed(statsUpdater, STATS_MS)
    }

    private fun buildPlayer(): ExoPlayer {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
            .setTransferListener(netCounter)
        // Decoder-Fallback: Kann der bevorzugte Decoder ein Format (z. B. AC3) nicht, wird ein anderer probiert.
        // Ton bevorzugt über den mitgelieferten FFmpeg-Decoder: Der Pocket TV meldet zwar einen DTS-Decoder,
        // liefert damit aber keinen Ton (fehlende DTS-Lizenz). FFmpeg dekodiert DTS, AC3, TrueHD usw. selbst.
        // Lautstärke angleichen (Einstellung, wirkt sofort): eigener Tonverarbeiter vor der Ausgabe
        val appCtx = applicationContext
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(LoudnessProcessor { Store.loudnessNormalize(appCtx) }))
                    .build()
        }
            .setEnableDecoderFallback(true)
            // nach einem FFmpeg-Tonfehler (beschädigte Tonspur) Gerätedecoder zuerst – die überspringen kaputte Pakete
            .setExtensionRendererMode(
                if (platformAudio) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
            )
        // Live-TV läuft über den Timeshift-Zwischenspeicher, damit ⏯ die Sendung wirklich anhält
        val direct = DefaultDataSource.Factory(this, http)
        directSources = direct
        de.myiptv.tv.data.Nas.init(this)
        // alte Reste löschen – außer dem Zwischenspeicher einer laufenden Aufnahme
        val keep = LiveRecorder.active?.buffer?.dir
        timeshiftDir = File(cacheDir, "timeshift").apply {
            mkdirs()
            listFiles()?.forEach { if (it != keep) it.deleteRecursively() }
        }
        val sources = androidx.media3.datasource.DataSource.Factory {
            // Filme: bei gebremster Verbindung und knappem Puffer selbst neu verbinden (Live-Puffer nutzt direct)
            // Downloads auf dem NAS („file:///~nas/…“) liest NasDataSource von der Freigabe
            TimeshiftDataSource(RenewingDataSource(NasDataSource(direct.createDataSource(), netCounter), renewPolicy)) { timeshift }
        }
        // größerer Vorrat gegen kurze Einbrüche der Download-Rate; Byte-Grenze nach freiem Speicher
        // (die Grenze gilt hart, auch unter 50 s). Nach einem Hänger erst weiter, wenn wieder 8 s da sind.
        val rt = Runtime.getRuntime()
        val free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        val bufferBytes = (free / 3).coerceIn(BUFFER_BYTES_MIN.toLong(), BUFFER_BYTES_MAX.toLong()).toInt()
        Log.i(TAG, "Puffergrenze ${bufferBytes / (1024 * 1024)} MB (Heap ${rt.maxMemory() / (1024 * 1024)} MB, frei ${free / (1024 * 1024)} MB)")
        val allocator = androidx.media3.exoplayer.upstream.DefaultAllocator(true, androidx.media3.common.C.DEFAULT_BUFFER_SEGMENT_SIZE)
        // Byte-Grenze voll, aber kaum etwas abspielbar (Bild und Ton liegen im Stream weit auseinander):
        // dann trotzdem weiterladen, bis etwas Vorrat da ist – sonst stockt der Ton alle 0,2 s (16.12.2026).
        // Notbremse bei 60 % des freien Speichers, damit der 4K-Stick nicht wieder einfriert.
        // Alle Aufrufe ausdrücklich weiterreichen – Kotlin-„by“ reicht die Java-Standardmethoden von LoadControl
        // NICHT weiter (getBackBufferDurationUs → Absturz beim Öffnen jedes Titels, 16.12.2026).
        val baseLoad = DefaultLoadControl.Builder()
            .setAllocator(allocator)
            .setBufferDurationsMs(BUFFER_MIN_MS, BUFFER_MAX_MS, BUFFER_START_MS, BUFFER_AFTER_STALL_MS)
            .setTargetBufferBytes(bufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val hardCap = maxOf(bufferBytes.toLong(), free * 6 / 10)
        val load = object : androidx.media3.exoplayer.LoadControl {
            override fun onPrepared(playerId: androidx.media3.exoplayer.analytics.PlayerId) = baseLoad.onPrepared(playerId)
            override fun onTracksSelected(
                parameters: androidx.media3.exoplayer.LoadControl.Parameters,
                trackGroups: androidx.media3.exoplayer.source.TrackGroupArray,
                trackSelections: Array<out androidx.media3.exoplayer.trackselection.ExoTrackSelection?>
            ) = baseLoad.onTracksSelected(parameters, trackGroups, trackSelections)
            override fun onStopped(playerId: androidx.media3.exoplayer.analytics.PlayerId) = baseLoad.onStopped(playerId)
            override fun onReleased(playerId: androidx.media3.exoplayer.analytics.PlayerId) = baseLoad.onReleased(playerId)
            override fun getAllocator(playerId: androidx.media3.exoplayer.analytics.PlayerId) = baseLoad.getAllocator(playerId)
            override fun getBackBufferDurationUs(playerId: androidx.media3.exoplayer.analytics.PlayerId) =
                baseLoad.getBackBufferDurationUs(playerId)
            override fun retainBackBufferFromKeyframe(playerId: androidx.media3.exoplayer.analytics.PlayerId) =
                baseLoad.retainBackBufferFromKeyframe(playerId)
            override fun shouldContinuePreloading(
                playerId: androidx.media3.exoplayer.analytics.PlayerId,
                timeline: androidx.media3.common.Timeline,
                mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
                bufferedDurationUs: Long
            ) = baseLoad.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)
            override fun shouldStartPlayback(parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean {
                if (volLive && reserveMs > 0L && parameters.rebuffering && parameters.bufferedDurationUs >= LIVE_AFTER_STALL_US) {
                    return true
                }
                return baseLoad.shouldStartPlayback(parameters)
            }
            private var logged = false
            override fun shouldContinueLoading(parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean {
                if (baseLoad.shouldContinueLoading(parameters)) return true
                val starving = parameters.bufferedDurationUs < STARVE_US &&
                    allocator.totalBytesAllocated < hardCap
                if (starving && !logged) {
                    logged = true
                    Log.i(TAG, "Puffer voll, aber nur ${parameters.bufferedDurationUs / 1000} ms abspielbar – lade weiter")
                }
                return starving
            }
        }
        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(sources, AviAudioFix.extractorsFactory()).setLoadErrorHandlingPolicy(loadErrors)
            )
            .setLoadControl(load)
            .build()
        // bevorzugte Tonsprache (zuletzt gewählte, sonst Deutsch); Untertitel in derselben Sprache, falls vorhanden
        val lang = Store.audioLanguage(this)
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(lang)
            .build()
        return p
    }

    /**
     * Meldet der Live-Zwischenspeicher einen Fehler, hat er selbst schon alles versucht: gleich an [onError]. Media3 öffnete
     * ihn sonst noch einmal – von vorn: Das Bild sprang nach einem Abriss dorthin zurück, wo man eingeschaltet hatte, und
     * lief von da in Schleife, ohne neue Verbindung (21.12.2026 nachgestellt).
     */
    private val loadErrors = object : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(
            loadErrorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
        ): Long =
            if (loadErrorInfo.loadEventInfo.dataSpec.uri.scheme == TimeshiftBuffer.SCHEME) C.TIME_UNSET
            else super.getRetryDelayMsFor(loadErrorInfo)
    }

    override fun onStop() {
        super.onStop()
        if (LiveRecorder.host === recHost) LiveRecorder.host = null
        savePosition()
        hideNextEpisode()
        inspectJob?.cancel()
        handler.removeCallbacksAndMessages(null)
        okHeld = false
        pendingStart = null
        playerView.player = null
        if (isStreaming()) lastStreamClosed = SystemClock.elapsedRealtime()
        player?.release()
        player = null
        closeTimeshift()
    }

    /** Player neu aufbauen (z. B. mit anderem Tondecoder), Ansicht und Listener bleiben */
    private fun rebuildPlayer() {
        playerView.player = null
        player?.release()
        closeTimeshift()
        val p = buildPlayer()
        p.addListener(playerListener)
        playerView.player = p
        player = p
    }

    /** Fehler beim Dekodieren des Tons (nicht Netz/Bild) */
    private fun isAudioDecodeError(e: PlaybackException): Boolean {
        val x = e as? androidx.media3.exoplayer.ExoPlaybackException ?: return false
        if (x.type != androidx.media3.exoplayer.ExoPlaybackException.TYPE_RENDERER) return false
        val mime = x.rendererFormat?.sampleMimeType ?: return false
        return androidx.media3.common.MimeTypes.isAudio(mime)
    }

    private fun closeTimeshift() {
        handler.removeCallbacks(applyLiveSeek)
        tsPendingTarget = null
        val b = timeshift ?: return
        timeshift = null
        // läuft darauf eine Aufnahme, bleibt der Zwischenspeicher samt Verbindung bestehen
        if (LiveRecorder.detach(b)) return
        // Löschen der Dateien nicht im Main-Thread
        Thread { b.close() }.start()
    }

    private fun play(i: Int) {
        // Aufnahme wird gerade repariert (Zeitstempel): erst danach abspielen
        TsRepair.fileOf(items[i])?.let { f ->
            TsRepair.job(f)?.let { job ->
                Toast.makeText(this, "Diese Aufnahme wird gerade repariert (${job.percent} %) – Abspielen geht, sobald das fertig ist", Toast.LENGTH_LONG).show()
                if (player?.currentMediaItem == null) finish()
                return
            }
        }
        // nur ein Stream erlaubt: anderer Sender/Film erst, wenn die Aufnahme beendet ist
        val rec = LiveRecorder.active
        if (rec != null) {
            val url = urlOf(items[i])
            if (url != rec.url && !url.startsWith("file:")) {
                askEndRecording(rec) { play(i) }
                return
            }
        }
        // ebenso, wenn ein ANDERES Gerät gerade über diesen Zugang aufnimmt (geteilte Liste, RecShare)
        val target = urlOf(items[i])
        if (RecShare.isProviderUrl(target)) {
            val f = RecShare.runningFor(this, target)
            if (f != null && f.showKey !in shareAllowed) {
                askForeignRunning(f) { play(i) }
                return
            }
        }
        hideNextEpisode()
        inspectJob?.cancel()
        if (i != index && items.getOrNull(index)?.kind == Kind.LIVE) previousIndex = index
        index = i
        PlayerQueue.index = i
        retries = 0
        startRequestedAt = 0L
        // nächster Titel wieder mit dem FFmpeg-Ton (DTS auf dem Pocket TV usw.)
        if (platformAudio) {
            platformAudio = false
            rebuildPlayer()
        }
        handler.removeCallbacks(retryRunnable)
        errorView.visibility = View.GONE
        resetMode()
        playerView.requestFocus()
        // Filme für die Kategorie „Zuletzt“ merken (nicht heruntergeladene Dateien)
        val prof = profile
        if (prof != null && current.kind == Kind.MOVIE && !current.url.startsWith("file:")) {
            Store.addRecent(this, prof, current)
        }
        val fromStart = PlayerQueue.fromStart
        PlayerQueue.fromStart = false
        val startAt = if (isLive || fromStart) 0L else Store.position(this, profile, current)
        start(urlOf(current), startAt)
        showOverlay()
    }

    /** Player liest gerade aus dem Netz (oder Live-Zwischenspeicher mit eigener Verbindung) */
    private fun isStreaming(): Boolean {
        val p = player ?: return false
        if (timeshift != null) return true
        val s = p.playbackState
        if (s != Player.STATE_READY && s != Player.STATE_BUFFERING) return false
        val uri = p.currentMediaItem?.localConfiguration?.uri?.toString() ?: return false
        return !uri.startsWith("file:")
    }

    private fun start(url: String, positionMs: Long) {
        val p = player ?: return
        readySince = 0L
        bufferingSince = 0L
        gaveUp = false
        liveWatch.reset()
        seenDrops = 0
        yieldUntil = 0L
        pendingStart?.let { handler.removeCallbacks(it) }
        pendingStart = null
        if (url.isEmpty()) {
            showFinalError(getString(R.string.player_failed, current.name, "keine Adresse"))
            return
        }
        // alte Verbindung sofort beenden; ein Film startet erst kurz danach – der Server lässt nur
        // einen Stream zu und gibt die vorige Verbindung oft erst nach ein paar Sekunden frei
        val now = SystemClock.elapsedRealtime()
        if (isStreaming()) {
            p.stop()
            lastStreamClosed = now
        }
        closeTimeshift()
        val wait = lastStreamClosed + START_GAP_MS - now
        if (!isLive && !url.startsWith("file:") && wait > 0) {
            Log.i(TAG, "warte $wait ms auf Freigabe der vorigen Verbindung")
            progress.visibility = View.VISIBLE
            if (startRequestedAt == 0L) startRequestedAt = now
            val r = Runnable {
                pendingStart = null
                startNow(url, positionMs)
            }
            pendingStart = r
            handler.postDelayed(r, wait)
            return
        }
        startNow(url, positionMs)
    }

    private fun startNow(url: String, positionMs: Long) {
        val p = player ?: return
        if (startRequestedAt == 0L) startRequestedAt = SystemClock.elapsedRealtime()
        volLive = isLive
        volBufferedSecs = 0L
        volDurationMs = 0L
        lastBufferedMs = 0L
        afterSeek = false
        Log.i(TAG, "Start: ${current.name}" + (if (positionMs > 0) " ab ${formatTime(positionMs)}" else "") +
            (if (retries > 0) " (Versuch $retries)" else ""))
        // Live (außer HLS): über den Zwischenspeicher, damit ⏯ wirklich anhält und man spulen kann
        if (isLive && !url.contains(".m3u8", ignoreCase = true)) {
            // derselbe Sender wird gerade aufgenommen: dessen Zwischenspeicher mitnutzen (keine zweite Verbindung)
            val recorded = LiveRecorder.attach(url)
            val b = recorded ?: TimeshiftBuffer(directSources.createDataSource(), url, timeshiftDir)
            // Abrisse selbst überbrücken
            b.viewing = true
            if (recorded == null) b.start()
            timeshift = b
            seenDrops = b.drops
            tsBaseOffset = if (recorded != null) b.offsetAt(SystemClock.elapsedRealtime() - liveLagMs) else 0L
            tsShifted = false
            p.setMediaItem(MediaItem.fromUri(TimeshiftBuffer.uri(tsBaseOffset)))
        } else if (positionMs > 0) {
            p.setMediaItem(MediaItem.fromUri(url), positionMs)
        } else {
            p.setMediaItem(MediaItem.fromUri(url))
        }
        p.prepare()
        p.playWhenReady = true
    }

    // ---------------------------------------------------------------- Live: Pause und Spulen

    /** Gerade gezeigte Stelle der Sendung als Ankunftszeit im Zwischenspeicher (elapsedRealtime) */
    private fun livePosition(): Long {
        val b = timeshift ?: return SystemClock.elapsedRealtime()
        return b.arrivalOf(tsBaseOffset, player?.currentPosition ?: 0L)
    }

    /** „live“ heißt: so weit hinter dem zuletzt Angekommenen – der Vorrat ist damit gleich da */
    private val liveLagMs: Long get() = maxOf(LIVE_LAG_MS, reserveMs)

    /** so weit hinter dem zuletzt Angekommenen gilt noch als live */
    private val liveEdgeMs: Long get() = liveLagMs + LIVE_EDGE_MS

    /** Live ab Byte-Stelle [offset] des Zwischenspeichers neu beginnen */
    private fun restartLiveAt(offset: Long) {
        val p = player ?: return
        if (timeshift == null) return
        tsBaseOffset = offset
        readySince = 0L
        p.setMediaItem(MediaItem.fromUri(TimeshiftBuffer.uri(offset)))
        p.prepare()
    }

    /** Hinweis, warum das Bild steht bzw. nur ein Ersatzbild läuft; er verschwindet von selbst, sobald es weitergeht */
    private fun showLiveNotice(n: LiveWatch.Notice?) {
        if (n == null) {
            errorView.visibility = View.GONE
            progress.visibility = if (player?.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            return
        }
        val code = if (n == LiveWatch.Notice.LOST) timeshift?.upstreamError?.let { httpCodeOf(it) } else null
        errorView.text = when {
            n == LiveWatch.Notice.FILLER -> getString(R.string.player_live_filler)
            code != null -> getString(R.string.player_live_refused, code)
            else -> getString(R.string.player_live_lost)
        }
        errorView.visibility = View.VISIBLE
        progress.visibility = View.GONE
    }

    /**
     * Nach einem Abriss: Nimmt inzwischen ein anderes Gerät über diesen Zugang auf (es hat die einzige Verbindung
     * übernommen)? Dann nicht dagegen anverbinden, sondern fragen wie vor dem Abspielen. true = Wiedergabe beendet.
     */
    private fun yieldToForeign(b: TimeshiftBuffer): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (b.drops != seenDrops) {
            seenDrops = b.drops
            Log.i(TAG, "Verbindung zum Anbieter abgerissen (${b.drops}), Vorrat ${bufferedSecs()} s")
            yieldUntil = now + YIELD_MS
            RecShare.refreshAsync(this, 5_000L)
        }
        if (now > yieldUntil || LiveRecorder.isRecording(b.url) || !RecShare.isProviderUrl(b.url)) return false
        val f = RecShare.runningFor(this, b.url) ?: return false
        if (f.showKey in shareAllowed) return false
        yieldUntil = 0L
        player?.stop()
        player?.clearMediaItems()
        lastStreamClosed = now
        closeTimeshift()
        liveWatch.reset()
        errorView.visibility = View.GONE
        askForeignRunning(f) { play(index) }
        return true
    }

    /** pausiert oder zurückgespult – dann spulen ◄ ► statt Sender bzw. Tonspur zu wechseln */
    private fun liveShifted(): Boolean {
        if (timeshift == null) return false
        return tsShifted || player?.playWhenReady == false
    }

    /** Spulen im Live-TV um [deltaMs]; mehrere Tastendrücke werden gesammelt und dann auf einmal angesprungen */
    private fun seekLive(deltaMs: Long) {
        val b = timeshift
        if (b == null) {
            Toast.makeText(this, "Spulen ist bei diesem Sender nicht möglich", Toast.LENGTH_SHORT).show()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val target = ((tsPendingTarget ?: livePosition()) + deltaMs).coerceIn(b.oldestTime(), now)
        tsPendingTarget = target
        tsShifted = true
        showBar()
        handler.removeCallbacks(applyLiveSeek)
        handler.postDelayed(applyLiveSeek, 600L)
    }

    private fun applyLiveSeek() {
        val b = timeshift ?: return
        val target = tsPendingTarget ?: return
        tsPendingTarget = null
        val now = SystemClock.elapsedRealtime()
        // fast live: ganz an die Live-Kante (ein paar Sekunden Vorlauf, damit es nicht gleich wieder puffert)
        val atLive = target >= now - liveEdgeMs
        val t = if (atLive) now - liveLagMs else target
        if (atLive) {
            tsShifted = false
            Toast.makeCentered(this, "▶ Live", Toast.LENGTH_SHORT).show()
        }
        restartLiveAt(b.offsetAt(t))
        showBar()
    }

    /**
     * Fehlerbehandlung mit automatischer Wiederholung: Live bis zu 4 Versuche (abwechselnd TS und HLS),
     * Filme/Episoden bis zu 2 Versuche an der letzten Position. Lief der Stream vor dem Fehler
     * schon eine Weile stabil, beginnt die Zählung neu – so überbrückt die App auch wiederholte Aussetzer.
     */
    private fun onError(error: PlaybackException) {
        val p = player ?: return
        // Live: nach einem Abriss kommt der Sender in anderem Bild- oder Tonformat – ab dort neu beginnen, kein Fehler
        val seam = causeOf<LiveSeam.Restart>(error)
        if (seam != null && timeshift != null) {
            Log.i(TAG, "Sender in anderem Format, Neubeginn ab Byte ${seam.offset}")
            restartLiveAt(seam.offset)
            return
        }
        if (causeOf<TimeshiftBuffer.Contested>(error) != null) {
            Log.w(TAG, "immer wieder getrennt – läuft der Zugang auf einem anderen Gerät?")
            closeTimeshift()
            lastStreamClosed = SystemClock.elapsedRealtime()
            showFinalError(getString(R.string.player_live_contested))
            return
        }
        val stableMs = SystemClock.elapsedRealtime() - readySince
        if ((readySince > 0L) && (stableMs > 15_000L)) retries = 0
        // Ton lässt sich mit FFmpeg nicht dekodieren (z. B. beschädigtes MP3/AC3-Paket in alten AVI-Filmen):
        // einmal mit dem Tondecoder des Geräts an derselben Stelle weiter – zählt nicht als Wiederholung
        if (!platformAudio && !isLive && isAudioDecodeError(error)) {
            platformAudio = true
            resumeAt = p.currentPosition
            rebuildPlayer()
            start(urlOf(current), resumeAt)
            return
        }
        // was ankommt, ist kein Video, das der Player kennt: Neuversuche helfen nicht, erst nachsehen, was es ist
        if (!isLive && error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED &&
            urlOf(current).startsWith("http")
        ) {
            inspectFilm(current)
            return
        }
        // ab jetzt steht hier die Meldung zum Neuversuch
        liveWatch.reset()
        // lief der Sender schon? Dann zuerst dieselbe Adresse noch einmal, nicht die Ausweich-Adresse
        if (retries == 0) hadPicture = readySince > 0L
        val max = if (isLive) MAX_RETRIES_LIVE else MAX_RETRIES_VOD
        val code = httpCodeOf(error)
        Log.w(TAG, "Fehler ${error.errorCodeName}" + (if (code != null) " HTTP $code" else "") +
            " (Versuch ${retries + 1}/$max): ${statsText()}")
        bufferingSince = 0L
        if (retries >= max) {
            showFinalError(
                getString(
                    R.string.player_failed, current.name,
                    if (code != null) "${error.errorCodeName}, HTTP $code" else error.errorCodeName,
                )
            )
            return
        }
        retries++
        resumeAt = if (isLive) 0L else p.currentPosition
        errorView.text = if (code != null) getString(R.string.player_retry_server, code, retries, max)
            else getString(R.string.player_retry, retries, max)
        errorView.visibility = View.VISIBLE
        handler.removeCallbacks(retryRunnable)
        // Filme: wachsende Wartezeit, damit der Server die vorige Verbindung freigeben kann
        val delay = if (isLive) (if (retries == 1) 500L else 2500L)
            else VOD_RETRY_DELAYS[(retries - 1).coerceIn(0, VOD_RETRY_DELAYS.size - 1)]
        handler.postDelayed(retryRunnable, delay)
    }

    private var inspectJob: Job? = null
    private val inspectedOnce = HashSet<String>()

    /** Anfang dessen, was unter [url] kommt */
    private class Probe(val kind: StreamKind?, val http: Int, val type: String, val size: Long, val head: ByteArray)

    private fun probe(url: String): Probe {
        val c = try {
            Http.open(url, mapOf("Range" to "bytes=0-65535"), timeoutMs = 15_000)
        } catch (e: de.myiptv.tv.data.HttpStatusException) {
            return Probe(null, e.code, "", -1L, ByteArray(0))
        }
        try {
            val buf = ByteArray(65_536)
            var n = 0
            c.inputStream.use { s ->
                while (n < buf.size) {
                    val r = s.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
            }
            val size = c.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            return Probe(StreamKind.of(buf, n), c.responseCode, c.contentType.orEmpty(), size, buf.copyOf(n))
        } finally {
            c.disconnect()
        }
    }

    /**
     * Der Player erkennt den Film nicht (22.12.2026, „Spaziergang nach Syrakus“): nachsehen, was der Anbieter wirklich
     * schickt, die übrigen möglichen Adressen durchgehen (es läuft immer nur eine Verbindung) und die erste nehmen,
     * unter der ein Video kommt. Sonst verständlich sagen, woran es liegt, und eine andere Fassung anbieten. Das
     * Ergebnis geht ohne Adresse und Zugangsdaten als Prüfbericht nach MyIPTV-Daten.
     */
    private fun inspectFilm(item: StreamItem) {
        val first = urlOf(item)
        player?.stop()
        lastStreamClosed = SystemClock.elapsedRealtime()
        progress.visibility = View.VISIBLE
        errorView.text = getString(R.string.player_inspect)
        errorView.visibility = View.VISIBLE
        inspectJob?.cancel()
        inspectJob = lifecycleScope.launch {
            val src = source
            val report = StringBuilder("Film: ${item.name}\nNummer ${item.id}, Endung „${item.ext}“\n")
            var original: Probe? = null
            var found: String? = null
            // unter einer Ersatzadresse schon einmal gescheitert: nicht im Kreis suchen
            val others = if (workingUrl.remove(item.favKey) != null) emptyList() else src?.otherAddresses(item).orEmpty()
            for (url in listOf(first) + others) {
                delay(START_GAP_MS)
                val p = withContext(Dispatchers.IO) { runCatching { probe(url) }.getOrNull() }
                lastStreamClosed = SystemClock.elapsedRealtime()
                val ext = url.substringAfterLast('.').take(4)
                report.append(".$ext: ").append(describe(p)).append('\n')
                Log.i(TAG, "Film geprüft (.$ext): ${describe(p)}")
                if (url == first) original = p
                if (p?.kind?.video == true) {
                    // auch unter der bekannten Adresse kommt jetzt ein Video: einmal neu versuchen (vorhin kam vielleicht
                    // nur eine Absage, z. B. weil der Zugang belegt war); scheitert es wieder, liegt es am Inhalt
                    if (url != first || inspectedOnce.add(item.favKey)) found = url
                    break
                }
            }
            if (found != null) report.append(if (found == first) "→ jetzt kommt ein Video, neuer Versuch\n" else "→ weiter mit der anderen Adresse\n")
            val text = report.toString()
            Thread { runCatching { RecShare.putReport(applicationContext, "film-" + item.id, text) } }.start()
            if (isFinishing || player == null || current !== item) return@launch
            if (found != null) {
                if (found != first) workingUrl[item.favKey] = found
                errorView.visibility = View.GONE
                start(found, Store.position(this@PlayerActivity, profile, item))
                return@launch
            }
            showFinalError(getString(R.string.player_no_video, item.displayName, reason(original)))
            offerOtherVersion(item)
        }
    }

    /** für Protokoll und Prüfbericht: nur Art und Größe, nie Adresse oder Seiteninhalt */
    private fun describe(p: Probe?): String = when {
        p == null -> "keine Antwort"
        p.kind == null -> "HTTP ${p.http}"
        else -> "${p.kind.name}, HTTP ${p.http}, „${p.type.take(60)}“, ${p.size} Byte" +
            if (p.kind.name == StreamKind.TEXT) "" else ", Anfang " + p.head.take(32).joinToString(" ") { "%02x".format(it) }
    }

    private fun reason(p: Probe?): String = when {
        p == null -> "Der Anbieter antwortet gerade nicht."
        p.kind == null -> "Der Anbieter lehnt den Film ab (HTTP ${p.http})."
        p.kind.video -> "Die Datei (${p.kind.name}) ist beschädigt oder anders aufgebaut als üblich."
        p.kind.name == StreamKind.TEXT -> "Der Anbieter schickt statt des Films nur eine Textseite, die Datei fehlt dort wohl."
        p.kind.name == StreamKind.EMPTY -> "Beim Anbieter liegt nur eine leere Datei."
        p.kind.name == StreamKind.ZEROS -> "Die Datei beim Anbieter ist beschädigt."
        p.kind.name == StreamKind.UNKNOWN -> "Was der Anbieter schickt, ist kein bekanntes Videoformat."
        else -> "Die Datei hat ein Format, das der Player nicht lesen kann: ${p.kind.name}."
    }

    /** derselbe Film noch einmal in der Liste (andere Kategorie, 4K …)? Dann anbieten */
    private suspend fun offerOtherVersion(item: StreamItem) {
        val src = source ?: return
        val all = try {
            src.items(Kind.MOVIE, de.myiptv.tv.data.CATEGORY_ALL)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        val hidden = profile?.let { Store.hiddenCategories(this, it, Kind.MOVIE) }.orEmpty()
        val list = withContext(Dispatchers.Default) {
            val title = MovieInfoActivity.matchTitle(item.name)
            all.filter {
                it.id != item.id && !it.adult && it.group !in hidden && MovieInfoActivity.matchTitle(it.name) == title &&
                    (it.releaseYear == 0 || item.releaseYear == 0 || it.releaseYear == item.releaseYear)
            }.distinctBy { it.id }.take(5)
        }
        if (list.isEmpty() || isFinishing || player == null || current !== item) return
        AlertDialog.Builder(this)
            .setTitle("Andere Fassung abspielen?")
            .glassItems(list.map { "▶  " + it.name }.toTypedArray()) { _, which ->
                items = listOf(list[which])
                PlayerQueue.items = items
                index = 0
                play(0)
            }
            .show3d()
    }

    private fun retryNow() {
        if (player == null || items.isEmpty()) return
        val item = current
        val alt = urlOf(item, alt = true)
        // ungerade Versuche: Ausweich-Adresse (HLS), gerade: wieder die normale (umgekehrt, wenn der Sender schon lief)
        // während einer Aufnahme nie die Ausweich-Adresse – das wäre eine zweite Verbindung
        val useAlt = alt.isNotEmpty() && retries % 2 == (if (hadPicture) 0 else 1) && !LiveRecorder.isRecording(urlOf(item))
        val url = if (useAlt) alt else urlOf(item)
        start(url, resumeAt)
    }

    private fun showFinalError(text: String) {
        gaveUp = true
        progress.visibility = View.GONE
        errorView.text = text
        errorView.visibility = View.VISIBLE
    }

    private fun onEnded() {
        // Live hat kein Ende: Der Anbieter hat getrennt (HLS-Sender) – neu verbinden, sonst bliebe das Bild einfach stehen
        if (isLive) {
            onError(PlaybackException("Stream zu Ende", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
            return
        }
        Store.setPosition(this, profile, current, 0L)
        markWatched(current)
        when {
            index + 1 >= items.size -> finish()
            // Serien: erst kurz ankündigen, dann automatisch weiter
            current.kind == Kind.SERIES -> showNextEpisode()
            else -> play(index + 1)
        }
    }

    private fun markWatched(item: StreamItem) {
        val prof = profile ?: return
        Store.setWatched(this, prof, item, true)
        Store.updateContinue(this, prof, item, 0L, 0L)
    }

    private fun showNextEpisode() {
        nextCountdown = NEXT_EPISODE_SECS
        updateNextEpisode()
        nextView.visibility = View.VISIBLE
        bar.visibility = View.GONE
        handler.removeCallbacks(nextTick)
        handler.postDelayed(nextTick, 1000L)
    }

    private fun updateNextEpisode() {
        nextView.text = getString(R.string.player_next_episode, items[index + 1].displayName, nextCountdown)
    }

    private fun hideNextEpisode() {
        nextCountdown = 0
        handler.removeCallbacks(nextTick)
        if (::nextView.isInitialized) nextView.visibility = View.GONE
    }

    private fun savePosition() {
        val p = player ?: return
        if (items.isEmpty() || isLive) return
        if (p.playbackState != Player.STATE_READY && p.playbackState != Player.STATE_BUFFERING) return
        val pos = p.currentPosition
        val dur = p.duration
        val keep = dur > 0 && pos > 10_000 && pos < dur - 30_000
        Store.setPosition(this, profile, current, if (keep) pos else 0L)
        val prof = profile ?: return
        when {
            keep -> Store.updateContinue(this, prof, current, pos, dur)
            // in den letzten 30 Sekunden (Abspann): gilt als gesehen
            dur > 0 && pos >= dur - 30_000 -> markWatched(current)
        }
    }

    /** ◄ im Live-TV: zurück zum vorher gesehenen Sender (und wieder hin) */
    private fun previousChannel() {
        val prev = previousIndex
        if (prev !in items.indices || prev == index) {
            Toast.makeText(this, R.string.player_no_previous, Toast.LENGTH_SHORT).show()
            return
        }
        play(prev)
    }

    private fun zap(delta: Int) {
        if (items.size < 2) return
        play((index + delta + items.size) % items.size)
    }

    private fun showOverlay() {
        val item = current
        epgJob?.cancel()
        if (!isLive) {
            overlay.visibility = View.GONE
            showBar()
            return
        }
        ovTitle.text = getString(R.string.player_live_title, index + 1, item.displayName) +
            (LiveRecorder.active?.takeIf { it.url == urlOf(item) }?.let { "   ⏺ Aufnahme bis ${LiveRecorder.timeText(it.endWall)}" } ?: "")
        // Zeile erscheint erst, wenn Programmdaten da sind
        ovEpg.text = ""
        ovEpg.visibility = View.GONE
        ovStats.text = statsText()
        bar.visibility = View.GONE
        updateLiveShift()
        overlay.visibility = View.VISIBLE
        handler.removeCallbacks(hideOverlay)
        handler.postDelayed(hideOverlay, 5000)
        val src = source ?: return
        epgJob = lifecycleScope.launch {
            try {
                val all = GuideActivity.upcomingEpg(src, item)
                // für „Aufnehmen“ merken – der Dialog erscheint dann sofort
                liveEpg = item to all
                val list = all.take(2)
                if (list.isNotEmpty()) {
                    ovEpg.text = BrowseActivity.formatEpg(list, withDescription = false)
                    ovEpg.visibility = View.VISIBLE
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // ohne Programmdaten nur der Sendername
            }
        }
    }

    // ---------------------------------------------------------------- Steuerleiste (Filme/Episoden)

    private val duration: Long
        get() = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L

    /**
     * Live-TV hat nur EIN Fenster: das Infofenster unten (Nutzerwunsch 16.12.2026 – vorher erschien beim Umschalten/
     * Fortsetzen zusätzlich die Leiste und beide überlagerten sich). Angehalten/zurückgespult zeigt es die Zeitleiste.
     */
    private fun showLiveInfo() {
        bar.visibility = View.GONE
        if (!overlay.isVisible) {
            showOverlay()
            return
        }
        updateLiveShift()
        handler.removeCallbacks(hideOverlay)
        handler.postDelayed(hideOverlay, 5000)
    }

    /** Zeitleiste im Live-Infofenster: Balken = gespeicherter Bereich, Stand = gezeigte Stelle, rechts Abstand zu live */
    private fun updateLiveShift() {
        val b = timeshift
        val p = player
        if (b == null || p == null || !(liveShifted() || tsPendingTarget != null)) {
            ovShiftRow.visibility = View.GONE
            return
        }
        val now = SystemClock.elapsedRealtime()
        val oldest = b.oldestTime()
        val pos = (tsPendingTarget ?: livePosition()).coerceIn(oldest, now)
        val span = (now - oldest).coerceAtLeast(1L)
        ovProgress.progress = ((pos - oldest) * 1000 / span).toInt()
        ovProgress.secondaryProgress = 1000
        val behind = now - pos
        val state = if (!p.playWhenReady) "⏸  " else ""
        ovTime.text = state + if (!tsShifted || behind <= liveEdgeMs) "LIVE" else "−${formatTime(behind)}"
        ovShiftRow.visibility = View.VISIBLE
    }

    private fun showBar() {
        if (isLive) {
            showLiveInfo()
            return
        }
        bar.visibility = View.VISIBLE
        handler.removeCallbacks(barUpdater)
        barUpdater.run()
        handler.removeCallbacks(hideBar)
        handler.postDelayed(hideBar, BAR_HIDE_MS)
    }

    private fun updateBar() {
        val p = player ?: return
        if (items.isEmpty()) return
        barStats.text = statsText()
        if (isLive) {
            updateLiveBar(p)
            return
        }
        val dur = duration
        val pos = p.currentPosition
        barTitle.text = current.displayName
        barProgress.progress = if (dur > 0) (pos * 1000 / dur).toInt() else 0
        barProgress.secondaryProgress = if (dur > 0) (p.bufferedPosition * 1000 / dur).toInt() else 0
        val state = if (!p.playWhenReady) "⏸  " else ""
        barTime.text = state + formatTime(pos) + if (dur > 0) "  /  ${formatTime(dur)}" else ""
    }

    /** Live: Balken = gespeicherter Bereich, Stand = gezeigte Stelle; rechts, wie weit man hinter „live“ ist */
    private fun updateLiveBar(p: ExoPlayer) {
        val b = timeshift ?: return
        val now = SystemClock.elapsedRealtime()
        val oldest = b.oldestTime()
        val pos = (tsPendingTarget ?: livePosition()).coerceIn(oldest, now)
        val span = (now - oldest).coerceAtLeast(1L)
        barTitle.text = (if (LiveRecorder.isRecording(b.url)) "⏺ " else "") + current.displayName
        barProgress.progress = ((pos - oldest) * 1000 / span).toInt()
        barProgress.secondaryProgress = 1000
        val behind = now - pos
        val state = if (!p.playWhenReady) "⏸  " else ""
        barTime.text = state + if (!tsShifted || behind <= liveEdgeMs) "LIVE" else "−${formatTime(behind)}  hinter live"
    }

    private fun formatTime(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
        else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }

    // ---------------------------------------------------------------- Messwerte (Puffer, Download-Rate)

    /** HTTP-Antwortcode, falls der Server die Anfrage abgelehnt hat */
    private fun httpCodeOf(error: Throwable): Int? = causeOf<HttpDataSource.InvalidResponseCodeException>(error)?.responseCode

    /** der Fehler selbst oder eine seiner Ursachen, wenn sie von dieser Art ist */
    private inline fun <reified T : Throwable> causeOf(error: Throwable): T? =
        generateSequence(error) { it.cause }.take(6).firstOrNull { it is T } as T?

    /** Sekunden im Puffer vor der gezeigten Stelle */
    private fun bufferedSecs(): Long {
        val p = player ?: return 0L
        return ((p.bufferedPosition - p.currentPosition) / 1000L).coerceAtLeast(0L)
    }

    private fun rateText(): String =
        if (rateBps < 0) "– Mbit/s" else String.format(Locale.GERMANY, "%.1f Mbit/s", rateBps / 1_000_000.0)

    /**
     * z. B. „Puffer 42 s · 18,4 Mbit/s“ – bei Filmen, Folgen und Aufnahmen gleich, ohne Datenrate des Videos
     * (Nutzerwunsch 16.12.2026). Live: nur die Rate – der Zwischenspeicher füllt sich in Echtzeit.
     */
    private fun statsText(): String =
        if (isLive) rateText() else "Puffer ${bufferedSecs()} s · ${rateText()}"

    private fun updateStats() {
        val now = SystemClock.elapsedRealtime()
        val bytes = netCounter.bytes.get()
        // Rate nur über mindestens ~1 s messen (Zwischenaufrufe bei Zustandswechseln zählen nicht)
        if (statsLastTime == 0L) {
            statsLastBytes = bytes
            statsLastTime = now
        } else if (now - statsLastTime >= 900L) {
            val bps = (bytes - statsLastBytes) * 8_000L / (now - statsLastTime)
            rateBps = if (rateBps < 0) bps else (rateBps + bps) / 2
            statsLastBytes = bytes
            statsLastTime = now
        }
        val p = player ?: return
        if (items.isEmpty()) return
        val text = statsText()
        if (bar.isVisible) barStats.text = text
        if (isLive && overlay.isVisible) {
            ovStats.text = text
            updateLiveShift()
        }
        val buffering = p.playbackState == Player.STATE_BUFFERING
        // Spulen ohne Ladepause: Kennzeichen wieder löschen, damit der nächste echte Hänger als solcher gilt
        if (p.playbackState == Player.STATE_READY && bufferingSince == 0L) afterSeek = false
        volLive = isLive
        volBufferedSecs = if (isLive) -1L else bufferedSecs()
        volDurationMs = duration
        lastBufferedMs = p.bufferedPosition
        val b = timeshift
        if (isLive && b != null && !gaveUp) {
            if (yieldToForeign(b)) return
            liveWatch.tick(p, b, reserveMs)
        }
        // regelmäßig ins Protokoll (adb logcat -s MyIPTV-Play), nur während Wiedergabe
        if (++statsTick % LOG_EVERY == 0 && (p.isPlaying || buffering)) {
            val rt = Runtime.getRuntime()
            Log.i(TAG, "$text · Speicher ${(rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)}/${rt.maxMemory() / (1024 * 1024)} MB")
        }
    }

    private fun clampPosition(ms: Long): Long {
        val dur = duration
        return if (dur > 0) ms.coerceIn(0L, (dur - 1_000L).coerceAtLeast(0L)) else ms.coerceAtLeast(0L)
    }

    private fun skip(deltaMs: Long) {
        val p = player ?: return
        p.seekTo(clampPosition(p.currentPosition + deltaMs))
        showBar()
    }

    private fun togglePause() {
        val p = player ?: return
        p.playWhenReady = !p.playWhenReady
        showBar()
    }

    private fun startSlowMotion() {
        val p = player ?: return
        mode = Mode.SLOWMO
        p.playWhenReady = true
        setSpeed(SLOWMO_START)
        showBar()
    }

    private fun setSpeed(i: Int) {
        speedIndex = i.coerceIn(0, SPEEDS.size - 1)
        val s = SPEEDS[speedIndex]
        if (speedIndex == NORMAL_SPEED) setAudioOffForSpeed(false)
        player?.setPlaybackSpeed(s)
        updateSpeedLabel()
        // Manche Geräte geben den Ton (AC3/DTS) unverändert an den Lautsprecher weiter (Passthrough) –
        // dann bleibt die Geschwindigkeit stillschweigend bei 1×. Das wird hier kurz danach geprüft.
        handler.removeCallbacks(speedCheck)
        if (speedIndex != NORMAL_SPEED) handler.postDelayed(speedCheck, 400L)
    }

    private fun updateSpeedLabel() {
        val s = SPEEDS[speedIndex]
        val label = getString(R.string.player_speed, DecimalFormat("0.##").format(s.toDouble()))
        speedView.text = if (audioOffForSpeed) "$label  🔇" else label
        speedView.visibility = if (mode == Mode.SLOWMO) View.VISIBLE else View.GONE
    }

    /** Wurde das Tempo nicht übernommen, läuft die Zeitlupe ohne Ton – dann richtet sich der Takt nach dem Bild. */
    private fun checkSpeedApplied(actual: Float) {
        if (speedIndex == NORMAL_SPEED || audioOffForSpeed) return
        val wanted = SPEEDS[speedIndex]
        if (abs(actual - wanted) < 0.01f) return
        setAudioOffForSpeed(true)
        player?.setPlaybackSpeed(wanted)
        updateSpeedLabel()
    }

    private fun setAudioOffForSpeed(off: Boolean) {
        val p = player ?: return
        if (audioOffForSpeed == off) return
        audioOffForSpeed = off
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, off)
            .build()
    }

    private fun resetMode() {
        handler.removeCallbacks(okLongPress)
        okHeld = false
        okLong = false
        mode = Mode.NORMAL
        setSpeed(NORMAL_SPEED)
        handler.removeCallbacks(speedCheck)
        speedView.visibility = View.GONE
        if (isLive) bar.visibility = View.GONE
    }


    // ---------------------------------------------------------------- Live: Aufnahme

    /** „⏸ Angehalten“ / „▶ Weiter“ in der Bildmitte (eine Meldung ersetzt die vorige) */
    private var pauseToast: android.widget.Toast? = null

    private fun showPauseState(playing: Boolean) {
        pauseToast?.cancel()
        pauseToast = Toast.makeCentered(this, if (playing) "▶ Weiter" else "⏸ Angehalten", Toast.LENGTH_SHORT)
            .also { it.show() }
    }

    /** Live-Menü (▲): Aufnahme starten bzw. beenden/verlängern, dazu Ton, Untertitel, Bildformat. */
    private fun showLiveMenu() {
        val rec = LiveRecorder.active
        val here = rec != null && rec.url == urlOf(current)
        val entries = ArrayList<Pair<String, () -> Unit>>()
        if (here) {
            entries += "⏹  Aufnahme beenden (läuft bis ${LiveRecorder.timeText(rec!!.endWall)})" to {
                LiveRecorder.stop()
                Toast.makeCentered(this, "⏹ Aufnahme beendet – gespeichert in „Downloads“", Toast.LENGTH_LONG).show()
                showOverlay()
            }
            entries += "⏱  Aufnahme um 30 Min. verlängern" to {
                LiveRecorder.extend(30 * 60_000L)
                Toast.makeCentered(
                    this, "⏺ Aufnahme jetzt bis ${LiveRecorder.timeText(LiveRecorder.active?.endWall ?: 0L)}",
                    Toast.LENGTH_SHORT,
                ).show()
                showOverlay()
            }
        } else {
            entries += "⏺  Aufnehmen …" to { showRecordDialog() }
        }
        entries += "🔊  Tonspur" to { showTrackDialog(C.TRACK_TYPE_AUDIO) }
        entries += "💬  Untertitel" to { showTrackDialog(C.TRACK_TYPE_TEXT) }
        entries += "🖼  Bildformat: ${RESIZE_NAMES[resizeIndex]}" to { showResizeDialog() }
        AlertDialog.Builder(this)
            .setTitle(current.displayName)
            .glassItems(entries.map { it.first }.toTypedArray(), values = true) { _, which -> entries[which].second() }
            .show3d()
    }

    /** Was aufnehmen: laufende Sendung (laut Programm) oder eine feste Dauer ab der gerade gezeigten Stelle. */
    private fun showRecordDialog() {
        if (timeshift == null) {
            Toast.makeText(this, "Bei diesem Sender ist keine Aufnahme möglich", Toast.LENGTH_LONG).show()
            return
        }
        LiveRecorder.active?.let {
            Toast.makeText(this, "Es läuft schon eine Aufnahme: ${it.title}", Toast.LENGTH_LONG).show()
            return
        }
        val item = current
        val src = source
        // Programm ist meist schon da (Senderinfo lädt es) → Dialog sofort; sonst höchstens 1,5 s warten
        val cached = liveEpg?.takeIf { it.first == item }?.second
        if (cached != null || src == null) {
            buildRecordDialog(item, cached ?: emptyList())
            return
        }
        lifecycleScope.launch {
            val epg = try {
                kotlinx.coroutines.withTimeoutOrNull(1_500L) { GuideActivity.upcomingEpg(src, item) } ?: emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (epg.isNotEmpty()) liveEpg = item to epg
            if (current == item && !isFinishing) buildRecordDialog(item, epg)
        }
    }

    private fun buildRecordDialog(item: StreamItem, epg: List<de.myiptv.tv.data.EpgEntry>) {
        // dieses Gerät nimmt nicht selbst auf: Auftrag an das Aufnahmegerät
        if (RecShare.role(this) == RecShare.Role.NONE) {
            withRecorder(urlOf(item)) { id, name -> if (current == item) buildOrderDialog(item, epg, id, name) }
            return
        }
        run {
            val b = timeshift ?: return
            val now = System.currentTimeMillis()
            val show = epg.firstOrNull { it.startMs <= now && it.endMs > now }
            val channel = item.displayName
            // Byte-Stelle zu einer Uhrzeit (Wanduhr) im Zwischenspeicher; Älteres gibt es nicht mehr → älteste Stelle
            fun offsetOfWall(wall: Long): Long =
                b.offsetAt(SystemClock.elapsedRealtime() - (System.currentTimeMillis() - wall))
            val options = ArrayList<Pair<String, () -> Unit>>()
            if (show != null) {
                val end = show.endMs + LiveRecorder.POST_PAD_MS
                options += "📺  „${show.title}“  ${LiveRecorder.timeText(show.startMs)}–${LiveRecorder.timeText(show.endMs)}" to {
                    val recTitle = RecTitles.title(channel, show.title, show.startMs)
                    // Sendung laut Programm merken – „Details“ in Downloads zeigt sie
                    Store.setRecordingInfo(this, recTitle, show.title, show.description, show.startMs, show.endMs)
                    startRecording(b, recTitle, offsetOfWall(show.startMs - LiveRecorder.PRE_PAD_MS), end, show.startMs)
                }
            }
            for ((label, mins) in listOf("30 Minuten" to 30, "1 Stunde" to 60, "2 Stunden" to 120, "3 Stunden" to 180)) {
                options += "⏺  Ab hier $label" to {
                    val from = livePosition()
                    startRecording(
                        b, RecTitles.title(channel, "", System.currentTimeMillis()),
                        b.offsetAt(from), System.currentTimeMillis() + mins * 60_000L, 0L,
                    )
                }
            }
            AlertDialog.Builder(this@PlayerActivity)
                .setTitle("Aufnehmen – $channel")
                .glassItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
                .show3d()
        }
    }

    /** Was das Aufnahmegerät [dev] ([name]) aufnehmen soll: laufende Sendung oder eine feste Dauer ab jetzt */
    private fun buildOrderDialog(item: StreamItem, epg: List<de.myiptv.tv.data.EpgEntry>, dev: String, name: String) {
        val now = System.currentTimeMillis()
        val show = epg.firstOrNull { it.startMs <= now && it.endMs > now }
        val options = ArrayList<Pair<String, () -> Unit>>()
        if (show != null) {
            options += "📺  „${show.title}“  ${LiveRecorder.timeText(show.startMs)}–${LiveRecorder.timeText(show.endMs)}" to {
                confirmOrder(item, dev, name, show)
            }
        }
        for ((label, mins) in listOf("30 Minuten" to 30, "1 Stunde" to 60, "2 Stunden" to 120, "3 Stunden" to 180)) {
            options += "⏺  Ab jetzt $label" to {
                val from = System.currentTimeMillis()
                confirmOrder(item, dev, name, de.myiptv.tv.data.EpgEntry("", "", from, from + mins * 60_000L))
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Auf „$name“ aufnehmen – ${item.displayName}")
            .glassItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .show3d()
    }

    /** Auftrag bestätigen – nur ein Stream erlaubt: Die Wiedergabe hier endet, damit das andere Gerät aufnehmen kann */
    private fun confirmOrder(item: StreamItem, dev: String, name: String, show: de.myiptv.tv.data.EpgEntry) {
        AlertDialog.Builder(this)
            .setTitle("⏺ Auf „$name“ aufnehmen")
            .setMessage(
                (if (show.title.isEmpty()) item.displayName else "„${show.title}“") + " bis ${LiveRecorder.timeText(show.endMs)}.\n\n" +
                    "Dein Zugang erlaubt nur einen Stream, deshalb endet die Wiedergabe hier. Die Aufnahme beginnt, sobald " +
                    "der Auftrag dort ankommt: zu Hause meist sofort, im Standby spätestens nach 15 Minuten.",
            )
            .setPositiveButton("Aufnehmen") { _, _ ->
                val channel = item.displayName
                val error = RecShare.orderAdd(
                    this, dev, name, urlOf(item), channel, RecTitles.title(channel, show.title, show.startMs), item.icon,
                    show.startMs, show.endMs, show.title, show.description,
                )
                if (error != null) {
                    AlertDialog.Builder(this)
                        .setTitle("Aufnahme nicht möglich")
                        .setMessage(error)
                        .setPositiveButton("OK", null)
                        .showFocused()
                } else {
                    Toast.makeText(this, "⏺ Auftrag an „$name“ geschickt – Wiedergabe beendet", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
            .setNegativeButton("Weiterschauen", null)
            .showFocused()
    }

    /** [showStart] > 0: Sendungsbeginn – Hinweis, falls der Anfang nicht mehr zwischengespeichert war */
    private fun startRecording(b: TimeshiftBuffer, title: String, fromOffset: Long, endWall: Long, showStart: Long) {
        DownloadPicker.withTargetDir(this, "Es wurde nichts aufgenommen.") { dir ->
            // inzwischen neu verbunden (neuer Zwischenspeicher desselben Senders): den nehmen, ab Anfang
            val cur = timeshift
            if (cur == null || cur.url != b.url) {
                Toast.makeText(this, "Sender wurde gewechselt – keine Aufnahme gestartet", Toast.LENGTH_LONG).show()
                return@withTargetDir
            }
            val from = if (cur === b) fromOffset else 0L
            val ok = LiveRecorder.start(
                this, current.displayName, title, current.icon, cur, from, endWall, dir, showStart = showStart,
            )
            if (!ok) {
                Toast.makeText(this, "Aufnahme konnte nicht gestartet werden", Toast.LENGTH_LONG).show()
                return@withTargetDir
            }
            // ab wann wirklich aufgenommen wird (Zwischenspeicher beginnt erst beim Einschalten des Senders)
            val fromWall = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - cur.timeAt(maxOf(from, cur.oldestOffsetLocked())))
            val missed = showStart > 0 && fromWall > showStart + 60_000L
            Toast.makeCentered(
                this,
                "⏺ Aufnahme bis ${LiveRecorder.timeText(endWall)}" +
                    (if (missed) " – Anfang fehlt, aufgenommen ab ${LiveRecorder.timeText(fromWall)}" else ""),
                Toast.LENGTH_LONG,
            ).show()
            showOverlay()
        }
    }

    /** Anderer Sender/Film gewünscht, während aufgenommen wird: Aufnahme beenden oder weiter aufnehmen. */
    private fun askEndRecording(rec: LiveRecorder.Rec, then: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("⏺ Aufnahme läuft")
            .setMessage(
                "„${rec.title}“ wird noch bis ${LiveRecorder.timeText(rec.endWall)} aufgenommen.\n\n" +
                    "Dein Zugang erlaubt nur einen Sender gleichzeitig – zum Umschalten muss die Aufnahme beendet werden.",
            )
            .setPositiveButton("Weiter aufnehmen") { _, _ ->
                // es lief noch nichts (Player gerade geöffnet): zurück, woher man kam
                if (player?.currentMediaItem == null) finish()
            }
            .setNegativeButton("Aufnahme beenden") { _, _ ->
                LiveRecorder.stop()
                then()
            }
            .setOnCancelListener { if (player?.currentMediaItem == null) finish() }
            .showFocused()
    }

    // ---------------------------------------------------------------- Aufnahme mit springenden Zeitstempeln

    /** für diese Adresse schon gefragt (einmal je Player) */
    private var repairOffered: String? = null

    /**
     * Eigene Aufnahme, deren Länge unmöglich ist (z. B. 20 Std. – während der Aufnahme war die Verbindung zum
     * Anbieter unterbrochen, die Zeitstempel springen): Spulen klappt dann nicht. Reparatur anbieten ([TsRepair]).
     */
    private fun checkRecordingLength() {
        val p = player ?: return
        if (items.isEmpty()) return
        val item = current
        val file = TsRepair.fileOf(item) ?: return
        if (repairOffered == item.url || !RecTitles.isRecording(file, item.name)) return
        val dur = p.duration
        if (dur == C.TIME_UNSET || !TsRepair.implausible(this, item.name, dur)) return
        repairOffered = item.url
        Log.i(TAG, "Aufnahme mit unmöglicher Länge ${formatTime(dur)}: ${item.name}")
        AlertDialog.Builder(this)
            .setTitle("⚠ Länge der Aufnahme stimmt nicht")
            .setMessage(
                "Die Aufnahme meldet ${formatTime(dur)}. Während der Aufnahme war die Verbindung zum Anbieter " +
                    "unterbrochen – deshalb klappt Spulen nicht.\n\n" +
                    "Jetzt reparieren? Dauert je nach Größe einige Minuten oder länger und läuft im Hintergrund (Fortschritt in " +
                    "„Downloads“). Danach stimmen Länge und Spulen.",
            )
            .setPositiveButton("Reparieren") { _, _ ->
                val app = applicationContext
                val title = item.name
                Toast.makeText(this, "🛠 Reparatur läuft – Fortschritt in „Downloads“", Toast.LENGTH_LONG).show()
                // erst den Player schließen (gibt die Datei frei), dann reparieren
                finish()
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ TsRepair.start(app, file, title) }, 1500L)
            }
            .setNegativeButton("Weiter ansehen", null)
            .showFocused()
    }

    // ---------------------------------------------------------------- Aufnahmen anderer Geräte (RecShare)

    /** laufende Aufnahmen anderer Geräte, bei denen trotzdem abgespielt wird (Nutzer hat entschieden; [RecShare.Entry.showKey]) */
    private val shareAllowed = HashSet<String>()

    /**
     * kommende Aufnahmen anderer Geräte, zu denen schon gefragt wurde → Antwort ([SHARE_WATCH]/[SHARE_RECORD], null =
     * keine). Schlüssel [RecShare.Entry.showKey]: gleich, ob die Aufnahme noch Auftrag, schon Plan oder schon laufend ist.
     */
    private val shareAsked = HashMap<String, String?>()
    private var shareDialog: AlertDialog? = null
    private var shareStop: Runnable? = null

    private val shareWatch = object : Runnable {
        override fun run() {
            checkForeignUpcoming()
            handler.postDelayed(this, SHARE_CHECK_MS)
        }
    }

    /**
     * Beim Öffnen: erst frisch nachsehen, ob ein anderes Gerät gerade über diesen Zugang aufnimmt (dann fragt
     * [play]). Ist GitHub nicht erreichbar, beim Anbieter nachfragen, ob schon eine Verbindung besteht.
     */
    private fun startChecked(i: Int) {
        val url = urlOf(items[i])
        if (!RecShare.enabled(this) || !RecShare.isProviderUrl(url) || LiveRecorder.active != null) {
            play(i)
            return
        }
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            // höchstens 5 s warten (liest gerade eine andere Seite, wartet das Lesen sonst darauf)
            val reading = async(Dispatchers.IO) {
                runCatching { RecShare.refresh(applicationContext, SHARE_FRESH_MS, 4_000) }.getOrDefault(false)
            }
            val fresh = kotlinx.coroutines.withTimeoutOrNull(5_000L) { reading.await() } ?: false
            val busy = !fresh && player != null && providerBusy()
            if (player == null) return@launch
            // (beim Start zeigt der Player den Kreis wieder, solange er lädt)
            progress.visibility = View.GONE
            if (busy) {
                askProviderBusy { play(i) }
                return@launch
            }
            play(i)
        }
    }

    /** laut Anbieter sind schon alle Verbindungen belegt – und zwar nicht von diesem Gerät */
    private suspend fun providerBusy(): Boolean {
        if (LiveRecorder.active != null) return false
        if (Downloads.tasks.any { it.state == Downloads.State.RUNNING }) return false
        // eine eben beendete eigene Verbindung zählt beim Anbieter oft noch eine Weile mit
        if (lastStreamClosed > 0L && SystemClock.elapsedRealtime() - lastStreamClosed < 60_000L) return false
        val cons = source?.connections() ?: return false
        Log.i(TAG, "Anbieter: ${cons.first} von ${cons.second} Verbindungen belegt")
        return cons.first >= maxOf(1, cons.second)
    }

    private fun askProviderBusy(then: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Zugang belegt")
            .setMessage(
                "Laut Anbieter wird dein Zugang gerade schon genutzt – vielleicht nimmt ein anderes Gerät auf. " +
                    "Nachsehen ging nicht (GitHub nicht erreichbar).\n\nAbspielen könnte eine Aufnahme stören.",
            )
            .setPositiveButton("Abbrechen") { _, _ -> if (player?.currentMediaItem == null) finish() }
            .setNegativeButton("Trotzdem abspielen") { _, _ -> then() }
            .setOnCancelListener { if (player?.currentMediaItem == null) finish() }
            .showFocused()
    }

    /** Ein anderes Gerät nimmt gerade auf: nicht abspielen oder die Aufnahme dort beenden lassen */
    private fun askForeignRunning(f: RecShare.Entry, then: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("⏺ Aufnahme auf „${f.deviceName}“")
            .setMessage(
                (if (f.pending) {
                    "Dieses Gerät hat „${f.deviceName}“ beauftragt, „${Titles.clean(f.title)}“ aufzunehmen " +
                        "(bis ${LiveRecorder.timeText(f.end)}). Sobald es den Auftrag abholt, beginnt die Aufnahme.\n\n"
                } else {
                    "Dort wird gerade „${Titles.clean(f.title)}“ aufgenommen (bis ${LiveRecorder.timeText(f.end)}).\n\n"
                }) + "Dein Zugang erlaubt nur einen Stream – Abspielen würde die Aufnahme stören.",
            )
            .setPositiveButton("Abbrechen") { _, _ -> if (player?.currentMediaItem == null) finish() }
            .setNegativeButton(if (f.pending) "Auftrag zurückziehen und schauen" else "Aufnahme beenden und schauen") { _, _ ->
                stopForeignThen(f, then)
            }
            .setOnCancelListener { if (player?.currentMediaItem == null) finish() }
            .showFocused()
    }

    /**
     * Das andere Gerät bitten, die Aufnahme zu beenden (Antwort in der geteilten Liste), warten, bis es das getan hat
     * (es schaut alle 30 s nach; höchstens [SHARE_STOP_WAIT_MS]), dann abspielen.
     */
    private fun stopForeignThen(f: RecShare.Entry, then: () -> Unit) {
        if (f.pending) {
            // noch nicht angenommen: hier zurückziehen genügt (ein schon angenommener Plan wird dort gelöscht)
            RecShare.withdraw(this, f)
            shareAllowed += f.showKey
            Toast.makeCentered(this, "Auftrag an „${f.deviceName}“ zurückgezogen", Toast.LENGTH_LONG).show()
            then()
            return
        }
        progress.visibility = View.VISIBLE
        Toast.makeCentered(this, "„${f.deviceName}“ wird gebeten, die Aufnahme zu beenden …", Toast.LENGTH_LONG).show()
        lifecycleScope.launch {
            val sent = withContext(Dispatchers.IO) {
                runCatching { RecShare.answer(applicationContext, f, RecShare.STOP) }.getOrDefault(false)
            }
            if (player == null) return@launch
            if (!sent) {
                progress.visibility = View.GONE
                AlertDialog.Builder(this@PlayerActivity)
                    .setTitle("Bitte kam nicht an")
                    .setMessage("GitHub ist nicht erreichbar – „${f.deviceName}“ nimmt weiter auf.")
                    .setPositiveButton("Abbrechen") { _, _ -> if (player?.currentMediaItem == null) finish() }
                    .setNegativeButton("Trotzdem abspielen") { _, _ ->
                        shareAllowed += f.showKey
                        then()
                    }
                    .setOnCancelListener { if (player?.currentMediaItem == null) finish() }
                    .showFocused()
                return@launch
            }
            val deadline = SystemClock.elapsedRealtime() + SHARE_STOP_WAIT_MS
            var stopped = false
            while (SystemClock.elapsedRealtime() < deadline) {
                delay(5_000L)
                withContext(Dispatchers.IO) { runCatching { RecShare.refresh(applicationContext, 0L, 4_000) } }
                if (player == null) return@launch
                if (!RecShare.stillBusy(f)) {
                    stopped = true
                    break
                }
            }
            shareAllowed += f.showKey
            Toast.makeCentered(
                this@PlayerActivity,
                if (stopped) "⏹ Aufnahme auf „${f.deviceName}“ beendet" else "„${f.deviceName}“ hat nicht geantwortet – spiele trotzdem ab",
                Toast.LENGTH_LONG,
            ).show()
            // der Anbieter gibt die Verbindung erst nach ein paar Sekunden frei
            delay(3_000L)
            if (player == null) return@launch
            then()
        }
    }

    /** alle [SHARE_CHECK_MS]: beginnt bald auf einem anderen Gerät eine Aufnahme über denselben Zugang? */
    private fun checkForeignUpcoming() {
        if (items.isEmpty() || !RecShare.enabled(this)) return
        val url = urlOf(current)
        if (!RecShare.isProviderUrl(url) || !isStreaming()) return
        // höchstens alle 2 Minuten übers Netz nachsehen
        RecShare.refreshAsync(this, SHARE_REFRESH_MS)
        val e = RecShare.upcomingFor(this, url, System.currentTimeMillis() + SHARE_WARN_MS) ?: return
        if (e.showKey in shareAsked) return
        shareAsked[e.showKey] = null
        askForeignUpcoming(e)
        scheduleForeignStop(e)
    }

    /** Frage vor einer fremden Aufnahme; ohne Antwort hat die Aufnahme Vorrang (Nutzerentscheidung 18.12.2026) */
    private fun askForeignUpcoming(e: RecShare.Entry) {
        shareDialog?.dismiss()
        val d = AlertDialog.Builder(this)
            .setTitle("⏺ Gleich beginnt eine Aufnahme")
            .setMessage(
                "Um ${LiveRecorder.timeText(e.start)} beginnt auf „${e.deviceName}“ die Aufnahme " +
                    "„${Titles.clean(e.title)}“" + (if (e.pending) " (Auftrag von diesem Gerät)" else "") +
                    ".\n\nDein Zugang erlaubt nur einen Stream. Ohne Antwort endet die " +
                    "Wiedergabe kurz vorher, und die Aufnahme beginnt.",
            )
            .setPositiveButton("Aufnehmen lassen") { _, _ ->
                shareAsked[e.showKey] = SHARE_RECORD
                Toast.makeCentered(
                    this, "Die Wiedergabe endet um ${LiveRecorder.timeText(e.start - SHARE_STOP_BEFORE_MS)}", Toast.LENGTH_LONG,
                ).show()
            }
            .setNegativeButton("Weiterschauen, nicht aufnehmen") { _, _ -> keepWatching(e) }
            .showFocused()
        // (der Hinweis eines vorigen Dialogs kommt erst nach diesem an – nur den eigenen vergessen)
        d.setOnDismissListener { if (shareDialog === d) shareDialog = null }
        shareDialog = d
    }

    /** Aufnahme auf dem anderen Gerät auslassen lassen und weiterschauen */
    private fun keepWatching(e: RecShare.Entry) {
        shareAsked[e.showKey] = SHARE_WATCH
        if (e.pending) {
            // eigener Auftrag, noch nicht angenommen: zurückziehen (ein schon angenommener Plan wird dort gelöscht)
            RecShare.withdraw(this, e)
            Toast.makeText(this, "Auftrag an „${e.deviceName}“ zurückgezogen – keine Aufnahme", Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { RecShare.answer(applicationContext, e, RecShare.SKIP) }.getOrDefault(false)
            }
            if (isFinishing) return@launch
            if (ok) {
                Toast.makeText(this@PlayerActivity, "„${e.deviceName}“ lässt die Aufnahme aus", Toast.LENGTH_LONG).show()
            } else {
                // kam nicht an: das andere Gerät nimmt wie geplant auf – dann hat die Aufnahme Vorrang
                shareAsked[e.showKey] = SHARE_RECORD
                Toast.makeText(
                    this@PlayerActivity,
                    "Antwort kam nicht an (GitHub nicht erreichbar) – die Aufnahme beginnt wie geplant, " +
                        "die Wiedergabe endet um ${LiveRecorder.timeText(e.start - SHARE_STOP_BEFORE_MS)}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** kurz vor Beginn der fremden Aufnahme die Wiedergabe beenden – außer es wurde „weiterschauen“ gewählt */
    private fun scheduleForeignStop(e: RecShare.Entry) {
        shareStop?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            shareStop = null
            if (shareAsked[e.showKey] == SHARE_WATCH) return@Runnable
            if (items.isEmpty() || !RecShare.isProviderUrl(urlOf(current)) || !isStreaming()) return@Runnable
            shareDialog?.dismiss()
            Toast.makeText(
                this,
                "⏺ Auf „${e.deviceName}“ beginnt die Aufnahme „${Titles.clean(e.title)}“ – Wiedergabe beendet (nur ein Stream erlaubt)",
                Toast.LENGTH_LONG,
            ).show()
            finish()
        }
        shareStop = r
        handler.postDelayed(r, (e.start - SHARE_STOP_BEFORE_MS - System.currentTimeMillis()).coerceAtLeast(0L))
    }

    /** Menü (▲): Ton, Untertitel, Bildformat, Fernseher. */
    private fun showMenu() {
        val entries = arrayOf(
            "🔊  Tonspur",
            "💬  Untertitel",
            "🔤  Untertitelgröße: ${SUB_SIZE_NAMES[Store.subtitleSize(this).coerceIn(0, SUB_SIZES.size - 1)]}",
            "🖼  Bildformat: ${RESIZE_NAMES[resizeIndex]}",
        ) + if (TvCast.available(this)) arrayOf("📺  Auf Fernseher abspielen (DLNA)") else emptyArray()
        AlertDialog.Builder(this)
            .setTitle("Einstellungen")
            .glassItems(entries, values = true) { _, which ->
                when (which) {
                    0 -> showTrackDialog(C.TRACK_TYPE_AUDIO)
                    1 -> showTrackDialog(C.TRACK_TYPE_TEXT)
                    2 -> showSubtitleSizeDialog()
                    3 -> showResizeDialog()
                    4 -> castCurrent()
                }
            }
            .show3d()
    }

    private fun showSubtitleSizeDialog() {
        AlertDialog.Builder(this)
            .setTitle("Untertitelgröße")
            .glassChoice(SUB_SIZE_NAMES, Store.subtitleSize(this).coerceIn(0, SUB_SIZES.size - 1)) { d, which ->
                Store.setSubtitleSize(this, which)
                applySubtitleSize()
                d.dismiss()
            }
            .show3d()
    }

    private fun showResizeDialog() {
        AlertDialog.Builder(this)
            .setTitle("Bildformat")
            .glassChoice(RESIZE_NAMES, resizeIndex) { d, which ->
                resizeIndex = which
                playerView.resizeMode = RESIZE_MODES[which]
                getPreferences(MODE_PRIVATE).edit { putInt("resize", which) }
                d.dismiss()
            }
            .show3d()
    }

    /** Ton- bzw. Untertitelspur wählen; bei Untertiteln gibt es zusätzlich „Aus“. */
    private fun showTrackDialog(type: Int) {
        val p = player ?: return
        val audio = type == C.TRACK_TYPE_AUDIO
        val groups = p.currentTracks.groups.filter { it.type == type && it.length > 0 }
        if (audio && groups.size < 2) {
            Toast.makeText(this, "Nur eine Tonspur vorhanden", Toast.LENGTH_SHORT).show()
            return
        }
        if (!audio && groups.isEmpty()) {
            Toast.makeText(this, "Keine Untertitel vorhanden", Toast.LENGTH_SHORT).show()
            return
        }
        val textOff = !audio && p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val labels = ArrayList<CharSequence>()
        if (!audio) labels += "Aus" + if (textOff || groups.none { it.isSelected }) "  ✓" else ""
        groups.forEachIndexed { i, g ->
            val f = g.getTrackFormat(0)
            val name = f.label ?: f.language?.let { Locale.forLanguageTag(it).displayLanguage } ?: "unbekannt"
            val codec = (f.sampleMimeType ?: "").substringAfter('/')
            val ch = if (audio && f.channelCount > 0) "  ${f.channelCount}ch" else ""
            labels += "${i + 1}: $name  $codec$ch" + if (g.isSelected && !textOff) "  ✓" else ""
        }
        AlertDialog.Builder(this)
            .setTitle(if (audio) "Tonspur" else "Untertitel")
            .glassItems(labels.toTypedArray()) { _, which ->
                val b = p.trackSelectionParameters.buildUpon()
                if (!audio && which == 0) {
                    b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                } else {
                    val g = groups[if (audio) which else which - 1]
                    b.setTrackTypeDisabled(type, false)
                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0))
                    // gewählte Tonsprache für künftige Filme merken
                    if (audio) g.getTrackFormat(0).language?.takeIf { it.isNotBlank() && it != "und" }?.let {
                        Store.setAudioLanguage(this, it)
                        b.setPreferredAudioLanguage(it)
                    }
                }
                p.trackSelectionParameters = b.build()
            }
            .show3d()
    }

    /**
     * Laufende Sendung bzw. Film an den Fernseher weitergeben. Die eigene Wiedergabe wird ganz gestoppt,
     * damit die Verbindung zum Server frei wird – viele Anbieter erlauben nur eine gleichzeitig.
     */
    private fun castCurrent() {
        val p = player ?: return
        if (LiveRecorder.active != null) {
            Toast.makeText(this, "Während einer Aufnahme nicht möglich (nur ein Stream erlaubt)", Toast.LENGTH_LONG).show()
            return
        }
        val position = if (isLive) 0L else p.currentPosition
        savePosition()
        p.stop()
        TvCast.cast(this, current.name, urlOf(current), isLive, position)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (items.isEmpty()) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if ((event.action == KeyEvent.ACTION_DOWN) && (event.repeatCount == 0)) {
                // DLNA nur auf dem Pocket TV; sonst (Fire TV) öffnet die Menütaste das Menü
                when {
                    TvCast.available(this) -> castCurrent()
                    isLive -> showLiveMenu()
                    else -> showMenu()
                }
            }
            return true
        }
        if (isLive) return dispatchLiveKey(event) || super.dispatchKeyEvent(event)
        return dispatchVodKey(event) || super.dispatchKeyEvent(event)
    }

    /** Spulschritt: kurz getippt 10 s, gedrückt gehalten (Tastenwiederholung) 30 s je Wiederholung */
    private fun skipStep(event: KeyEvent): Long = if (event.repeatCount > 0) SKIP_HOLD_MS else SKIP_MS

    /** Live anhalten/fortsetzen (OK kurz und ⏯); [play] null = umschalten */
    private fun toggleLivePlay(play: Boolean?) {
        val p = player ?: return
        if (gaveUp) {
            play(index)
            return
        }
        p.playWhenReady = play ?: !p.playWhenReady
        showLiveInfo()
        showPauseState(p.playWhenReady)
    }

    private fun dispatchLiveKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            // Tastenbelegung Live (Nutzerwunsch 16.12.2026): ▲ Menü, ▼ Infofenster, ◄ ► Sender zurück/vor
            // (angehalten/zurückgespult: 10 s spulen – ein Senderwechsel würde den Pausenspeicher verwerfen),
            // OK = ⏯, ⏪ ⏩ spulen. Kanal ▲▼ wie bisher.
            KeyEvent.KEYCODE_CHANNEL_UP -> if (down) zap(1)
            KeyEvent.KEYCODE_CHANNEL_DOWN -> if (down) zap(-1)
            // ▲ öffnet das Live-Menü (ersetzt OK lang, Nutzerwunsch 16.12.2026)
            KeyEvent.KEYCODE_DPAD_UP -> if (down && event.repeatCount == 0) showLiveMenu()
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down && event.repeatCount == 0) showLiveInfo()
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) {
                if (liveShifted()) seekLive(skipStep(event)) else if (event.repeatCount == 0) zap(1)
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) {
                if (liveShifted()) seekLive(-skipStep(event)) else if (event.repeatCount == 0) zap(-1)
            }
            // OK: Anhalten/Weiter wie ⏯ (gedrückt halten hat keine eigene Aktion mehr, Menü über ▲)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                if (down && event.repeatCount == 0) toggleLivePlay(null)
            KeyEvent.KEYCODE_MEDIA_RECORD -> if (down && event.repeatCount == 0) {
                if (LiveRecorder.isRecording(urlOf(current))) showLiveMenu() else showRecordDialog()
            }
            KeyEvent.KEYCODE_LAST_CHANNEL -> if (down && event.repeatCount == 0) previousChannel()
            // ⏯ hält die Sendung an (Timeshift) und setzt sie an derselben Stelle fort
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE ->
                if (down && event.repeatCount == 0) toggleLivePlay(
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> true
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> false
                        else -> null
                    }
                )
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (down) seekLive(skipStep(event))
            KeyEvent.KEYCODE_MEDIA_REWIND -> if (down) seekLive(-skipStep(event))
            else -> return false
        }
        return true
    }

    /**
     * Filme/Episoden:
     *  ◄ ►  10 s zurück/vor · ▼ Fortschritt anzeigen · ▲ Menü
     *  OK   Pause/Weiter · OK halten: Zeitlupe (◄ ► Tempo, Zurück: normales Tempo)
     *  Zurück  direkt zurück zur Infoseite (Stelle wird gespeichert)
     */
    private fun dispatchVodKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        val first = down && event.repeatCount == 0
        // während „Nächste Folge in …“: OK = sofort, Zurück = abbrechen (und zur Infoseite)
        if (nextCountdown > 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                    if (first) play(index + 1)
                KeyEvent.KEYCODE_BACK -> if (first) {
                    hideNextEpisode()
                    finish()
                }
                else -> return true
            }
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!down) return true
                val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                when (mode) {
                    Mode.NORMAL -> skip(dir * skipStep(event))
                    Mode.SLOWMO -> if (first) {
                        setSpeed(speedIndex + dir)
                        showBar()
                    }
                }
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (down) skip(skipStep(event))
            KeyEvent.KEYCODE_MEDIA_REWIND -> if (down) skip(-skipStep(event))
            KeyEvent.KEYCODE_DPAD_DOWN -> if (first) showBar()
            KeyEvent.KEYCODE_DPAD_UP -> if (first) showMenu()
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (first) {
                    okHeld = true
                    okLong = false
                    handler.postDelayed(okLongPress, LONG_PRESS_MS)
                } else if (event.action == KeyEvent.ACTION_UP && okHeld) {
                    okHeld = false
                    handler.removeCallbacks(okLongPress)
                    if (!okLong) togglePause()
                }
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (first) togglePause()
            KeyEvent.KEYCODE_BACK -> if (first) {
                when (mode) {
                    Mode.SLOWMO -> {
                        mode = Mode.NORMAL
                        setSpeed(NORMAL_SPEED)
                        showBar()
                    }
                    // direkt zurück zur Infoseite; die Stelle wird beim Verlassen gespeichert (onStop)
                    Mode.NORMAL -> finish()
                }
            }
            else -> return false
        }
        return true
    }
}
