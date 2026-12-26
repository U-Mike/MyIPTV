package de.myiptv.tv.ui

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.text.format.Formatter
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import de.myiptv.tv.R
import android.util.Log
import de.myiptv.tv.data.Downloads
import de.myiptv.tv.data.Nas
import de.myiptv.tv.data.Store
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Live-Aufnahme. Der Zugang erlaubt nur EINEN Stream – deshalb öffnet die Aufnahme keine eigene Verbindung, sondern
 * liest aus dem Timeshift-Zwischenspeicher ([TimeshiftBuffer]) des gerade gesehenen Senders und schreibt ihn als
 * .ts-Datei in den Download-Ordner. Verlässt man den Player, bleibt der Zwischenspeicher (samt Verbindung) für die
 * Aufnahme bestehen; kehrt man zum selben Sender zurück, nutzt der Player ihn wieder. Ein anderer Sender geht erst,
 * wenn die Aufnahme beendet ist. Laufende Aufnahmen erscheinen in „Downloads“ (lange drücken = beenden).
 */
@OptIn(UnstableApi::class)
object LiveRecorder {
    /** Sendung aufnehmen: so viel vor Beginn (falls schon zwischengespeichert) und nach Ende */
    const val PRE_PAD_MS = 60_000L
    const val POST_PAD_MS = 5 * 60_000L

    class Rec(
        channel: String,
        val title: String,
        url: String,
        buffer: TimeshiftBuffer,
        val task: Downloads.Task,
        /** kommt vom gewählten Sender nichts: von diesen aufnehmen ([switchSource]) */
        val alts: List<RecordingPlans.Alt> = emptyList(),
    ) {
        /** gewählter Sender (bleibt, auch wenn auf einen Ausweichsender gewechselt wurde) */
        val chosenUrl = url

        /** Sender, von dem gerade aufgenommen (bzw. es versucht) wird, mit seinem Zwischenspeicher */
        @Volatile var url = url
            internal set
        @Volatile var buffer = buffer
            internal set

        /**
         * Sender in der geteilten Liste ([RecShare]): anfangs der gewählte, ein Ausweichsender erst, wenn von ihm auch
         * etwas kommt – sonst ginge jeder Versuch als Änderung an die anderen Geräte
         */
        @Volatile var sharedUrl = url
            internal set
        @Volatile var sharedChannel = channel
            internal set

        @Volatile var playerAttached = true
        @Volatile var stop = false
        var thread: Thread? = null
        val endWall: Long get() = task.recordUntil

        /** aus diesem Plan gestartet (0 = von Hand) – andere Geräte können sie darüber beenden lassen ([RecShare]) */
        @Volatile var planId = 0L

        /** Kennung in [MissedRecordings], falls nichts daraus wird */
        var missId = ""

        /** eigentlich aufgenommener Zeitraum ohne Vor-/Nachlauf (Sendungsbeginn bzw. Start „ab hier“) */
        var coreStart = System.currentTimeMillis()
        /** Ende enthält den Nachlauf [POST_PAD_MS] (Sendung aufgenommen) */
        var padded = false
        val coreEnd: Long get() = if (padded) endWall - POST_PAD_MS else endWall

        /** Gehört diese Sendung zur Aufnahme? (nicht schon wegen Vor-/Nachlauf die Nachbarsendungen) */
        fun covers(startMs: Long, endMs: Long): Boolean = endMs > coreStart && startMs < coreEnd

        /** ist einer dieser Sender der gewählte oder der, von dem gerade aufgenommen wird? */
        fun isOn(urls: List<String>): Boolean = url in urls || chosenUrl in urls
    }

    /** Der Player, solange er offen ist – gibt für eine geplante Aufnahme die (einzige) Verbindung ab. */
    interface Host {
        /** Zeigt der Player schon [url]: dessen Zwischenspeicher. Sonst eigenen Stream sofort beenden → null. */
        fun takeover(url: String): TimeshiftBuffer?

        /** Aufnahme läuft: Player schaltet auf den aufgenommenen Sender (oder schließt sich) */
        fun afterTakeover(rec: Rec)

        /** Nutzer sah der Aufnahme zu, sie ist auf den Ausweichsender [channel] gewechselt: Player schaltet mit um */
        fun afterSwitch(rec: Rec, channel: String)
    }

    var host: Host? = null

    private val lock = Any()
    @Volatile var active: Rec? = null
        private set
    private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Runnable>()

    /** Aufnahme beginnt/endet/ändert sich – [r] läuft dann im Main-Thread (z. B. roter Punkt in Listen) */
    fun addListener(r: Runnable) = listeners.addIfAbsent(r)
    fun removeListener(r: Runnable) = listeners.remove(r)
    private fun changed() = main.post { listeners.forEach { it.run() } }

    /** auch für geplante Aufnahmen (gelbe Punkte) */
    fun notifyChanged() = changed()

    /** läuft gerade eine Aufnahme dieser Adresse? */
    fun isRecording(url: String): Boolean = active?.url == url

    fun timeText(wall: Long): String = SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date(wall))

    /**
     * Aufnahme starten: ab Byte-Stelle [fromOffset] des Zwischenspeichers bis [endWall] (Uhrzeit).
     * false, wenn schon eine Aufnahme läuft oder der Zwischenspeicher schon zu ist.
     */
    fun start(
        c: Context, channel: String, title: String, icon: String,
        b: TimeshiftBuffer, fromOffset: Long, endWall: Long, dir: File, playerAttached: Boolean = true,
        /** > 0: eine Sendung mit diesem Beginn wird aufgenommen (Ende mit Nachlauf) */
        showStart: Long = 0L,
        /** Plan, aus dem die Aufnahme beginnt (0 = von Hand) */
        planId: Long = 0L,
        alts: List<RecordingPlans.Alt> = emptyList(),
    ): Boolean {
        val rec = synchronized(lock) {
            if (active != null || b.closed) return false
            app = c.applicationContext
            val file = uniqueFile(dir, title)
            val task = Downloads.Task(title, b.url, file).apply {
                state = Downloads.State.RUNNING
                recordUntil = endWall
                owner = Owners.ofUrl(c, b.url)
            }
            val from = synchronized(b.lock) {
                val f = fromOffset.coerceIn(b.oldestOffset, b.written)
                b.recSeg = (f / TimeshiftBuffer.SEGMENT_BYTES).toInt()
                f
            }
            b.keepAlive = true
            val r = Rec(channel, title, b.url, b, task, alts)
            r.playerAttached = playerAttached
            r.planId = planId
            if (showStart > 0L) {
                r.coreStart = showStart
                r.padded = true
            }
            r.missId = MissedRecordings.idOf(RecShare.deviceId(c), planId, r.coreStart)
            if (!playerAttached) b.detachReader()
            active = r
            Downloads.tasks.add(task)
            MissedRecordings.begin(c, r.missId, title, icon, r.coreStart, r.coreEnd, task.owner)
            r.thread = Thread({ write(r, from) }, "Aufnahme").apply { start() }
            r
        }
        // Bild in „Downloads“ (Senderlogo) und Originaltitel (Doppelpunkt usw.) merken
        Store.setDownloadIcon(c, rec.title, icon)
        Store.setDownloadTitle(c, rec.title, RecTitles.fileName(rec.title))
        val a = c.applicationContext
        ContextCompat.startForegroundService(a, Intent(a, RecordingService::class.java))
        changed()
        return true
    }

    /**
     * Geplante Aufnahme beginnen (Main-Thread, aus dem Dienst). Nimmt dem Player die Verbindung ab bzw. übernimmt
     * seinen Zwischenspeicher, wenn er schon diesen Sender zeigt; sonst eigene Verbindung ohne Player.
     */
    fun startPlanned(c: Context, p: RecordingPlans.Plan): Boolean {
        val now = System.currentTimeMillis()
        if (p.end <= now) {
            // der Wecker kam erst nach der Sendung
            MissedRecordings.missed(c, p)
            return false
        }
        active?.let { r ->
            if (r.url == p.url) {
                // läuft schon (z. B. von Hand gestartet): nur verlängern
                if (p.end > r.task.recordUntil) r.task.recordUntil = p.end
                r.planId = p.id
                changed()
                return true
            }
            // anderer Sender: ist der nur noch im Nachlauf (bzw. endet gleich), hat die geplante Sendung Vorrang
            if (r.endWall - now > POST_PAD_MS + PRE_PAD_MS) {
                MissedRecordings.failed(c, p, "Gleichzeitig lief die Aufnahme „${r.title}“ (nur ein Stream erlaubt).")
                return false
            }
            stop()
        }
        val dir = targetDir(c)
        if (dir == null) {
            MissedRecordings.failed(c, p, "Der Download-Ordner war nicht erreichbar (SD-Karte?).")
            return false
        }
        val h = host
        val fromPlayer = h?.takeover(p.url)
        val b = fromPlayer ?: ownBuffer(c, p.url).also { it.start() }
        // Anfang der Sendung, falls der Player ihn schon zwischengespeichert hat
        val from = if (fromPlayer != null) {
            b.offsetAt(android.os.SystemClock.elapsedRealtime() - (now - p.start))
        } else 0L
        val ok = start(
            c, p.channel, p.title, p.icon, b, from, p.end, dir,
            playerAttached = fromPlayer != null, showStart = p.showStart, planId = p.id, alts = p.alts,
        )
        if (!ok) {
            if (fromPlayer == null) Thread { b.close() }.start()
            MissedRecordings.failed(c, p, "Die Aufnahme ließ sich nicht starten.")
            return false
        }
        active?.let { h?.afterTakeover(it) }
        return true
    }

    /** Zwischenspeicher mit eigener Verbindung, ohne Player (noch nicht gestartet) */
    private fun ownBuffer(c: Context, url: String) = TimeshiftBuffer(
        androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent(de.myiptv.tv.data.Http.UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
            .createDataSource(),
        url, File(c.cacheDir, "timeshift").apply { mkdirs() },
    ).also {
        it.keepAlive = true // auch die erste Verbindung wiederholen (WLAN nach dem Aufwachen noch nicht da)
        it.detachReader()
    }

    /** Download-Ordner ohne Nachfrage (geplante Aufnahme, niemand da zum Auswählen) */
    private fun targetDir(c: Context): File? {
        Downloads.fireTvDir(c)?.let { return it }
        val path = Store.downloadDir(c) ?: return c.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES)?.also { it.mkdirs() }
        return File(path).takeIf { it.isDirectory && it.canWrite() }
    }

    /**
     * Aufnahme beenden – das bisher Aufgenommene bleibt als Datei. Wartet kurz; hängt das Schreiben (NAS antwortet
     * nicht), wird die Verbindung trotzdem freigegeben (die nächste Aufnahme braucht sie), und das Speichern läuft
     * im Hintergrund zu Ende.
     */
    fun stop() {
        val r = active ?: return
        r.stop = true
        synchronized(r.buffer.lock) { r.buffer.lock.notifyAll() }
        r.thread?.join(3000)
        if (r.thread?.isAlive == true) releaseInput(r)
    }

    /** Ende verschieben (verlängern) */
    fun extend(ms: Long) {
        val r = active ?: return
        r.task.recordUntil = maxOf(r.task.recordUntil, System.currentTimeMillis()) + ms
        app?.let { ContextCompat.startForegroundService(it, Intent(it, RecordingService::class.java)) }
        changed()
    }

    /** Player hört mit diesem Zwischenspeicher auf; true = die Aufnahme behält ihn (nicht schließen!) */
    fun detach(b: TimeshiftBuffer): Boolean = synchronized(lock) {
        val r = active
        if (r == null || r.buffer !== b) return false
        r.playerAttached = false
        b.detachReader()
        true
    }

    /** Zwischenspeicher der laufenden Aufnahme für den Player, wenn er denselben Sender zeigen will */
    fun attach(url: String): TimeshiftBuffer? = synchronized(lock) {
        val r = active ?: return null
        if (r.url != url || r.buffer.closed) return null
        r.playerAttached = true
        r.buffer
    }

    private fun uniqueFile(dir: File, title: String): File {
        val safe = RecTitles.fileName(title)
        var file = File(dir, "$safe.ts")
        var n = 2
        while (file.exists() || File(dir, file.name + ".part").exists()) {
            file = File(dir, "$safe ($n).ts")
            n++
        }
        return file
    }

    /** freier Name auf dem NAS (gegen die gerade gelesene Ordnerliste) */
    private fun uniqueNasFile(local: File): File {
        val taken = Nas.cachedNames()
        val base = local.nameWithoutExtension
        var name = local.name
        var n = 2
        while (name in taken || "$name.part" in taken) {
            name = "$base ($n).ts"
            n++
        }
        return File(Nas.ROOT, name)
    }

    /** nach dem Ende der Aufnahmezeit so lange versuchen, den Rest noch aufs NAS zu bekommen */
    private const val DRAIN_MS = 20 * 60_000L

    /** nach „beenden“ höchstens so lange (Gelesenes speichern, Datei fertig benennen) */
    private const val STOP_DRAIN_MS = 2 * 60_000L

    /** in Stücken dieser Größe aufs NAS (bzw. in die Datei) schreiben */
    private const val FLUSH_BYTES = 1024 * 1024

    /** kommt so lange nichts vom Sender, steht das bei der laufenden Aufnahme */
    private const val SILENT_MS = 20_000L
    private const val FILLER_NOTE = "Der Sender läuft gerade nicht: Der Anbieter schickt nur seinen Ersatzfilm. Der wird nicht aufgenommen."
    private const val WRONG_NOTE = "Der Anbieter schickt gerade ein anderes Programm. Neuer Versuch, sonst Ausweichsender."
    private const val DOUBT_NOTE = "Der Anbieter schickt den Sender anders als bisher, vielleicht ist es ein falsches Programm."
    private const val SILENT_NOTE = "Vom Sender kommt gerade nichts – neuer Versuch …"

    /** vor Ablauf dieser Zeit beendet und nichts gespeichert: war so gewollt, kein Fehler des Senders */
    private const val STOPPED_EARLY_MS = 60_000L

    // Ausweichsender (Nutzerwunsch 21.12.2026): Nur wenn vom gewählten Sender noch GAR nichts kam, geht es mit einem
    // anderen weiter. Danach bleibt die Aufnahme bei dem Sender, der liefert – außer er schickt plötzlich ein anderes
    // Programm ([FeedWatch]).
    /** so lange wird der gewählte Sender mindestens versucht … */
    private const val FIRST_TRY_MS = 90_000L

    /** … und mindestens bis so lange nach Beginn der Sendung (Event-Sender senden oft erst, wenn es losgeht) */
    private const val PATIENCE_MS = 60_000L
    private const val EVENT_PATIENCE_MS = 5 * 60_000L

    /** danach reihum: ein Ausweichsender, wieder der gewählte, der nächste Ausweichsender … */
    private const val ALT_TRY_MS = 45_000L

    /** kommen gerade die ersten Daten, höchstens so lange länger warten */
    private const val ARRIVING_MS = 20_000L

    /** hat der Zwischenspeicher aufgehört, so oft hintereinander einen neuen öffnen */
    private const val MAX_REOPEN = 5

    /** Pause zwischen zwei Verbindungen – der Anbieter erlaubt nur eine und gibt sie nicht sofort frei */
    private const val SWITCH_GAP_MS = 2_000L

    private fun write(r: Rec, from: Long) {
        var b = r.buffer
        val task = r.task
        val seg = TimeshiftBuffer.SEGMENT_BYTES
        val c = app
        // NAS eingerichtet: IMMER dorthin – Ausweichen ins Gerät hilft nicht, der Fire-TV-Stick hat für eine
        // Sendung zu wenig Speicher (Nutzer 20.12.2026). Ist das NAS gerade nicht erreichbar (Stick eben aus dem
        // Standby aufgewacht, NAS-Platten im Ruhezustand), hält der Zwischenspeicher im Gerät die Sendung fest,
        // und das Schreiben versucht es weiter. (Der Zwischenspeicher für Pause/Spulen bleibt immer im Gerät.)
        val nas = c != null && Nas.enabled(c)
        if (nas) {
            // freien Namen gegen die Ordnerliste wählen – das NAS braucht nach dem Aufwachen evtl. ein paar Sekunden
            for (i in 0 until 3) {
                if (Nas.list(c!!, force = true) != null || r.stop) break
                Thread.sleep(3000)
            }
            task.file = uniqueNasFile(task.file)
        }
        // schon jetzt: Bricht die Aufnahme ab, benennt später vielleicht ein anderes Gerät die Teil-Datei fertig
        if (c != null) Owners.setFile(c, task.file, task.owner)
        val locks = c?.let { WakeLocks(it, "MyIPTV:Aufnahme-Datei") }
        val out = RecOutput(nas, task)
        // Zeitstempel durchgehend machen und angeschnittene Pakete weglassen: Reißt die Verbindung zum Anbieter ab,
        // startet er den Stream oft neu – die Zeitstempel springen, und der Player zeigte dann eine falsche Länge
        // (20 Std.) und blieb beim Spulen hängen (Aufnahme vom 20.12.2026)
        fun newFixer() = TsFix.Stream({ pb, po, _, _ -> out.add(pb, po, TsFix.PACKET) }, true)
        var fixer = newFixer()
        var off = from
        var input: FileInputStream? = null
        var inSeg = -1
        var error: String? = null
        val buf = ByteArray(256 * 1024)
        val begun = System.currentTimeMillis()
        /** wann zuletzt etwas vom Sender kam */
        var lastData = begun
        val chosen = RecordingPlans.Alt(r.sharedChannel, r.url)
        val patience = if (RecTitles.isEvent(chosen.channel)) EVENT_PATIENCE_MS else PATIENCE_MS
        /** Sender, von dem gerade versucht wird, seit wann, und wie oft schon gewechselt wurde */
        var source = chosen
        var sourceSince = begun
        var switches = 0
        /** warum vom gewählten Sender nichts kam (beim ersten Wechsel) */
        var chosenError = ""
        /** so oft hintereinander selbst neu verbunden, ohne dass etwas kam */
        var reopened = 0
        /** bis zu dieser Naht (Beginn einer neuen Verbindung) ist der Zwischenspeicher verarbeitet */
        var joined = 0L
        /** plötzlich ein anderes Programm unter derselben Adresse: neu verbinden, sonst Ausweichsender */
        val feed = FeedWatch(r.alts.size, object : FeedWatch.Actions {
            override fun reconnect() {
                Log.i(TAG, "„${task.name}“: anderes Programm vom Sender, neu verbinden")
                b.reconnect()
            }

            override fun switchTo(i: Int): Boolean {
                source = if (i < 0) chosen else r.alts[i]
                Log.i(TAG, "„${task.name}“: falsches Programm, weiter mit „${source.channel}“")
                b = switchSource(r, source) ?: return false
                runCatching { input?.close() }
                input = null
                inSeg = -1
                off = 0L
                joined = 0L
                fixer.join(i >= 0)
                return true
            }
        })
        /** bis zu dieser Stelle des Zwischenspeichers wird aufgenommen (festgelegt, sobald die Aufnahmezeit um ist) */
        var endOffset = Long.MAX_VALUE
        /** Rest bis dahin schreiben – danach aufgeben (NAS weiter nicht erreichbar) */
        var giveUpAt = Long.MAX_VALUE
        try {
            while (true) {
                val now = System.currentTimeMillis()
                if (c != null) MissedRecordings.alive(c, r.missId, nas && out.confirmed > 0L)
                if (r.stop || task.cancel) {
                    // beendet: nichts mehr aus dem Zwischenspeicher, nur schon Gelesenes speichern
                    if (endOffset > off) endOffset = off
                    giveUpAt = minOf(giveUpAt, now + STOP_DRAIN_MS)
                } else if (endOffset == Long.MAX_VALUE && now >= task.recordUntil) {
                    // Aufnahmezeit vorbei: was bis jetzt angekommen ist, kommt noch in die Datei (auch wenn das NAS
                    // zwischendurch weg war und noch einiges im Zwischenspeicher liegt)
                    endOffset = synchronized(b.lock) { b.written }
                    giveUpAt = now + DRAIN_MS
                }
                if (r.alts.isNotEmpty() && out.added == 0L && endOffset == Long.MAX_VALUE) {
                    // ohne Netz liegt es nicht am Sender: warten, die Zeit zählt erst danach
                    if (offline(b.upstreamError)) sourceSince = now
                    var until = sourceSince + if (switches == 0) FIRST_TRY_MS else ALT_TRY_MS
                    if (switches == 0) until = maxOf(until, r.coreStart + patience)
                    val arriving = task.done > 0L && now - lastData < 5_000L && now < until + ARRIVING_MS
                    if (now >= until && !arriving) {
                        if (switches == 0) chosenError = nothingText(task.done, b.upstreamError, fixer.filler() > 0L)
                        source = if (switches % 2 == 0) r.alts[switches / 2 % r.alts.size] else chosen
                        switches++
                        Log.i(TAG, "„${task.name}“: vom Sender kommt nichts, weiter mit „${source.channel}“")
                        val next = switchSource(r, source) ?: continue // inzwischen beendet
                        runCatching { input?.close() }
                        input = null
                        inSeg = -1
                        b = next
                        off = 0L
                        fixer = newFixer()
                        task.done = 0L
                        lastData = System.currentTimeMillis()
                        sourceSince = lastData
                        continue
                    }
                }
                if (endOffset == Long.MAX_VALUE && out.added > 0L) {
                    if (!feed.tick(now, fixer.gate)) continue // inzwischen beendet
                    if (feed.searching()) task.note = WRONG_NOTE
                    else if (feed.doubtful()) task.note = DOUBT_NOTE
                    else if (task.note == WRONG_NOTE || task.note == DOUBT_NOTE) task.note = ""
                }
                if (off >= endOffset) break
                if (now > giveUpAt) {
                    error = "NAS nicht erreichbar"
                    break
                }
                // NAS weg: nichts Neues lesen (der Zwischenspeicher hält es fest), warten und erneut versuchen
                if (!out.flushIfDue()) {
                    out.waitRetry { r.stop || task.cancel }
                    continue
                }
                var join = false
                val avail = synchronized(b.lock) {
                    if (b.closed) throw IOException("Zwischenspeicher geschlossen")
                    if (off < b.oldestOffset) off = b.oldestOffset
                    val next = b.joinAfter(joined)
                    if (next in 0..off) {
                        joined = next
                        join = true
                        return@synchronized 1L
                    }
                    val a = minOf(b.written, endOffset, if (next < 0L) Long.MAX_VALUE else next) - off
                    if (a <= 0L) {
                        if (b.finished) return@synchronized -1L
                        b.lock.wait(500)
                    }
                    a
                }
                if (join) {
                    fixer.join(false)
                    feed.joined()
                    continue
                }
                if (avail < 0L) {
                    // Der Zwischenspeicher hat aufgehört: Verbindung des Players war schon beendet, als die Aufnahme ihn
                    // übernahm, oder der Gerätespeicher war voll. Alles darin ist gelesen – selbst neu verbinden.
                    if (reopened++ >= MAX_REOPEN) throw b.error ?: IOException("Stream beendet")
                    b = switchSource(r, source, announce = false) ?: continue
                    runCatching { input?.close() }
                    input = null
                    inSeg = -1
                    off = 0L
                    joined = 0L
                    fixer.join(false)
                    feed.joined()
                    continue
                }
                if (avail <= 0L) {
                    if (now - lastData > SILENT_MS && task.note.isEmpty()) task.note = SILENT_NOTE
                    continue
                }
                lastData = now
                reopened = 0
                if (task.note == SILENT_NOTE) task.note = ""
                val s = (off / seg).toInt()
                if (input == null || inSeg != s) {
                    runCatching { input?.close() }
                    input = FileInputStream(b.seg(s)).also { it.skip(off % seg) }
                    inSeg = s
                }
                val want = minOf(buf.size.toLong(), avail, seg - off % seg).toInt()
                val n = input!!.read(buf, 0, want)
                if (n <= 0) {
                    runCatching { input?.close() }
                    input = null
                    continue
                }
                fixer.feed(buf, 0, n)
                if (fixer.fillerNow()) {
                    if (task.note.isEmpty()) task.note = FILLER_NOTE
                } else if (task.note == FILLER_NOTE) {
                    task.note = ""
                }
                off += n
                task.done += n
                b.recSeg = (off / seg).toInt()
                // vom Ausweichsender kommt etwas: dabei bleibt es, und so steht es jetzt auch auf den anderen Geräten
                if (r.sharedUrl != r.url && out.added > 0L && !feed.searching()) {
                    r.sharedUrl = source.url
                    r.sharedChannel = source.channel
                    task.source = if (source.url == chosen.url) "" else source.channel
                    changed()
                }
            }
        } catch (e: InterruptedException) {
            error = "unterbrochen"
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        } finally {
            runCatching { input?.close() }
        }
        // Eingang fertig: Verbindung und Zwischenspeicher frei – die nächste Aufnahme kann schon beginnen
        releaseInput(r)
        val deadline = if (giveUpAt == Long.MAX_VALUE) System.currentTimeMillis() + STOP_DRAIN_MS
        else maxOf(giveUpAt, System.currentTimeMillis() + 60_000L)
        val saved = try {
            runCatching { fixer.finish() }
            if (fixer.filler() > 0) Log.i(TAG, "„${task.name}“: ${fixer.filler()} Bytes Ersatzfilm des Anbieters weggelassen")
            if (fixer.pidChanges() > 0) Log.i(TAG, "„${task.name}“: ${fixer.pidChanges()}-mal andere Stromnummern angeglichen")
            if (fixer.jumps() > 0 || fixer.skipped() > 0) {
                Log.i(TAG, "„${task.name}“: ${fixer.jumps()} Zeitsprünge herausgerechnet, ${fixer.skipped()} Bytes angeschnittener Pakete weggelassen")
            }
            // Rest schreiben; scheitert das (Gerät: Speicher voll), bleibt wenigstens das schon Geschriebene
            runCatching { out.finish(deadline) }.onFailure { if (error == null) error = it.message ?: it.javaClass.simpleName }
            out.rename(deadline, c)
        } catch (e: Exception) {
            if (error == null) error = e.message ?: e.javaClass.simpleName
            false
        }
        if (saved) {
            task.note = ""
            task.state = Downloads.State.DONE
            // neue Aufnahme: zählt auf der Downloads-Kachel, bis sie in Downloads angeklickt wird
            app?.let {
                if (task.source.isNotEmpty()) Store.setRecordingSource(it, r.title, task.source)
                Owners.setFile(it, task.file, task.owner)
                Store.setNewRecording(it, task.file.absolutePath, true)
                MissedRecordings.done(it, r.missId)
            }
        } else {
            // liegt schon etwas auf dem NAS: Teil-Datei NICHT löschen, sie wird fertig benannt, sobald das NAS wieder
            // da ist (recoverParts)
            val part = if (nas && out.confirmed > 0L) out.partName else ""
            if (part.isEmpty()) out.deletePart()
            val early = (r.stop || task.cancel) && System.currentTimeMillis() - begun < STOPPED_EARLY_MS
            task.error = when {
                part.isNotEmpty() -> Nas.explain(out.lastError) + " Das Aufgenommene liegt dort als „$part“ und " +
                    "erscheint hier von selbst, sobald das NAS wieder antwortet."
                early -> "Beendet, bevor etwas gespeichert war."
                // Sender und NAS auseinanderhalten (Nutzerwunsch 21.12.2026): Kam vom Sender nichts, stand hier
                // trotzdem „NAS nicht erreichbar“
                noSpace(b.upstreamError) || noSpace(out.lastError) -> "Der Speicher im Gerät ist voll."
                out.added == 0L && switches > 0 -> chosenError + " Auch von den Ausweichsendern kam nichts (" +
                    r.alts.take((switches + 1) / 2).joinToString { it.channel } + ")."
                out.added == 0L -> nothingText(task.done, b.upstreamError, fixer.filler() > 0L)
                nas && out.lastError != null -> Nas.explain(out.lastError)
                out.lastError != null -> "Speichern im Gerät ging nicht."
                else -> "Die Aufnahme wurde unterbrochen" + (error?.let { " ($it)" } ?: "") + "."
            }
            task.state = Downloads.State.FAILED
            // bleibt mit Grund in „Downloads“, auch nach einem Neustart der App und auf den anderen Geräten
            app?.let {
                MissedRecordings.fail(it, r.missId, r.coreEnd, task.error, part)
                Downloads.tasks.remove(task)
            }
        }
        changed()
        // erst schlafen lassen, wenn die anderen Geräte Bescheid wissen – sonst stünde die Aufnahme dort bis zum
        // nächsten Aufwachen als laufend. In eigenem Thread: auf das Ende von diesem wartet stop() im Main-Thread
        Thread({
            if (c != null) runCatching { RecShare.publishNow(c) }
            locks?.release()
        }, "Aufnahme melden").start()
    }

    /**
     * Aufnahme [r] auf den Sender [to] umstellen (im Schreib-Thread): alte Verbindung schließen – der Zugang erlaubt nur
     * eine –, kurz warten, neue öffnen. [announce]: anderer Sender, ein zusehender Player soll mit umschalten.
     * null = die Aufnahme wurde inzwischen beendet.
     */
    private fun switchSource(r: Rec, to: RecordingPlans.Alt, announce: Boolean = true): TimeshiftBuffer? {
        val b = ownBuffer(app ?: return null, to.url)
        val old = r.buffer
        val watched = synchronized(lock) {
            if (active !== r) return null
            r.url = to.url
            r.buffer = b
            r.playerAttached.also { r.playerAttached = false }
        }
        // Player zuerst: er soll nicht versuchen, den alten Sender mit einer eigenen Verbindung wieder zu öffnen
        if (watched && announce) main.post { if (active === r && r.url == to.url) host?.afterSwitch(r, to.channel) }
        old.keepAlive = false
        old.close()
        Thread.sleep(SWITCH_GAP_MS)
        synchronized(lock) {
            if (active !== r) return null
            b.recSeg = 0 // nichts löschen, bevor es in der Datei steht
            b.start()
        }
        changed()
        return b
    }

    /** kein Netz (Server nicht zu finden) – dann liegt es nicht am Sender */
    private fun offline(e: Throwable?): Boolean =
        generateSequence(e) { it.cause }.take(6).any { it is java.net.UnknownHostException }

    /** warum von einem Sender nichts Brauchbares kam; [bytes] = so viel kam an */
    private fun nothingText(bytes: Long, e: Throwable?, filler: Boolean): String =
        if (filler) "Der Sender lief nicht: Der Anbieter schickte nur seinen Ersatzfilm."
        else if (bytes == 0L) "Vom Sender kam nichts: " + providerText(e)
        else "Vom Sender kam kein Fernsehsignal, sondern unbekannte Daten."

    private fun noSpace(e: Throwable?): Boolean =
        generateSequence(e) { it.cause }.take(6).any { it.message?.contains("ENOSPC") == true }

    /** Warum vom Anbieter nichts kam, in Worten – bewusst ohne die Meldung selbst (die Adresse enthält Zugangsdaten) */
    private fun providerText(e: Throwable?): String {
        var x = e
        while (x != null) {
            when (x) {
                is HttpDataSource.InvalidResponseCodeException -> {
                    val code = x.responseCode
                    return when (code) {
                        404 -> "Der Anbieter hat diesen Sender nicht (HTTP 404)."
                        in 400..499 -> "Der Anbieter hat abgelehnt (HTTP $code). Entweder lief über den Zugang schon ein anderer Stream, " +
                            "oder dieser Sender ist gesperrt."
                        else -> "Störung beim Anbieter (HTTP $code)."
                    }
                }
                is java.net.UnknownHostException -> return "Der Anbieter war nicht zu finden, vermutlich fehlte das Internet."
                is java.net.SocketTimeoutException -> return "Der Anbieter hat nicht geantwortet."
                is java.net.SocketException -> return "Keine Verbindung zum Anbieter."
            }
            x = x.cause.takeIf { it !== x }
        }
        return if (e == null) "Die Verbindung zum Anbieter stand, er hat aber keine Daten geschickt."
        else "Fehler in der Verbindung zum Anbieter (${e.javaClass.simpleName})."
    }

    /** Eingangsseite der Aufnahme freigeben (Verbindung, Zwischenspeicher); die Datei wird ggf. noch fertig geschrieben */
    private fun releaseInput(r: Rec) {
        val close = synchronized(lock) {
            if (active !== r) return
            active = null
            r.buffer.keepAlive = false
            r.buffer.recSeg = Int.MAX_VALUE
            !r.playerAttached
        }
        // ohne Player: Verbindung jetzt freigeben
        if (close) r.buffer.close()
        changed()
        // Dienst beenden – außer eine geplante Aufnahme folgt gleich (der Dienst beendet sich sonst selbst)
        app?.let { it.stopService(Intent(it, RecordingService::class.java)) }
    }

    private const val TAG = "MyIPTV-Rec"

    /** schon versuchte Teil-Dateien (Name → Zeit), damit nicht bei jeder Ordnerliste erneut */
    private val recoverTried = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Aufnahme-Teil-Dateien auf dem NAS, die nicht mehr wachsen (NAS war beim Abschluss nicht erreichbar, App
     * beendet), fertig benennen – dann erscheinen sie in „Downloads“. Nur „….ts.part“ mit Aufnahme-Namen, seit
     * 30 Minuten unverändert und von keinem laufenden Download/keiner laufenden Aufnahme. Nicht im Main-Thread.
     */
    fun recoverParts(c: Context, list: List<Nas.Entry>) {
        val now = System.currentTimeMillis()
        val busy = Downloads.tasks.filter {
            it.state == Downloads.State.RUNNING || it.state == Downloads.State.QUEUED || it.state == Downloads.State.PAUSED
        }.mapTo(HashSet()) { it.file.name + ".part" }
        val names = list.mapTo(HashSet()) { it.name }
        for (e in list) {
            if (!e.name.endsWith(".ts.part") || e.name in busy || e.size <= 0L) continue
            if (e.modified <= 0L || now - e.modified < 30 * 60_000L) continue
            val finalName = e.name.removeSuffix(".part")
            if (!RecTitles.isRecordingName(finalName)) continue
            val tried = recoverTried[e.name]
            if (tried != null && now - tried < 10 * 60_000L) continue
            recoverTried[e.name] = now
            var target = finalName
            var n = 2
            while (target in names) {
                target = finalName.removeSuffix(".ts") + " ($n).ts"
                n++
            }
            try {
                Nas.rename(e.name, target)
                if (target != finalName) Owners.setFile(c, File(Nas.ROOT, target), Owners.ofFile(c, File(Nas.ROOT, finalName)))
                Log.i(TAG, "Liegengebliebene Aufnahme fertig benannt: $target")
                Store.setNewRecording(c, File(Nas.ROOT, target).absolutePath, true)
                MissedRecordings.recovered(c, e.name)
            } catch (x: Exception) {
                Log.w(TAG, "Teil-Datei ${e.name} nicht umbenannt: ${x.message}")
            }
        }
    }

    /** WakeLock + WLAN-Sperre für das Fertigschreiben (der Aufnahme-Dienst endet vorher) */
    private class WakeLocks(c: Context, tag: String) {
        private val wake = (c.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply { setReferenceCounted(false); acquire(6 * 3600_000L) }

        @Suppress("DEPRECATION")
        private val wifi = runCatching {
            (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, tag).apply { setReferenceCounted(false); acquire() }
        }.getOrNull()

        fun release() {
            runCatching { if (wifi?.isHeld == true) wifi.release() }
            runCatching { if (wake.isHeld) wake.release() }
        }
    }

    /**
     * Ausgabe einer Aufnahme: sammelt bis [FLUSH_BYTES] und schreibt dann in einem Stück. Auf dem NAS gilt erst als
     * geschrieben, was das NAS bestätigt hat: Reißt die Verbindung ab, bleibt das Gesammelte hier, und nach dem
     * Wiederverbinden geht es ab der wirklichen Dateilänge weiter – nichts doppelt, nichts verloren.
     */
    private class RecOutput(private val nas: Boolean, private val task: Downloads.Task) {
        val partName = task.file.name + ".part"
        private val localPart = File(task.file.parentFile, partName)
        private var pending = ByteArray(2 * FLUSH_BYTES)
        private var size = 0
        /** so viel steht (bestätigt) in der Teil-Datei */
        var confirmed = 0L
            private set
        /** so viel kam vom Sender (nur gültige Pakete) */
        var added = 0L
            private set
        /** letzter Fehler beim Schreiben, null = zuletzt ging es */
        var lastError: Exception? = null
            private set
        private var stream: OutputStream? = null
        /** Teil-Datei angelegt → danach nur noch anhängen */
        private var created = false
        private var failures = 0
        private var ok = true
        private var lastWrite = System.currentTimeMillis()

        fun add(b: ByteArray, off: Int, len: Int) {
            if (size + len > pending.size) pending = pending.copyOf(maxOf(pending.size * 2, size + len))
            System.arraycopy(b, off, pending, size, len)
            size += len
            added += len
        }

        /** schreiben, wenn genug gesammelt ist (oder seit 5 s nichts); false = NAS gerade nicht erreichbar */
        fun flushIfDue(): Boolean {
            if (!ok) return false
            if (size >= FLUSH_BYTES || (size > 0 && System.currentTimeMillis() - lastWrite > 5000)) return flush()
            return true
        }

        /** nach einem Fehlschlag: etwas warten (abbrechbar), dann neu verbinden und schreiben */
        fun waitRetry(stop: () -> Boolean) {
            val until = System.currentTimeMillis() + minOf(2000L shl minOf(failures, 3), 15_000L)
            while (System.currentTimeMillis() < until && !stop()) Thread.sleep(500)
            flush()
        }

        fun flush(): Boolean {
            if (size == 0) {
                ok = true
                return true
            }
            try {
                val s = stream ?: open()
                s.write(pending, 0, size)
                confirmed += size
                size = 0
                lastWrite = System.currentTimeMillis()
                if (failures > 0) {
                    Log.i("MyIPTV-Nas", "Aufnahme: NAS wieder erreichbar")
                    task.note = ""
                }
                failures = 0
                ok = true
                lastError = null
                return true
            } catch (e: IOException) {
                lastError = e
                if (!nas) throw e
                Log.w("MyIPTV-Nas", "Aufnahme: NAS nicht erreichbar (${failures + 1}.): ${e.message}")
                runCatching { stream?.close() }
                stream = null
                failures++
                ok = false
                task.note = "NAS nicht erreichbar – neuer Versuch …"
                // ab dem 2. Fehlschlag die alten NAS-Verbindungen verwerfen (nach Standby/Ruhezustand oft tot)
                if (failures >= 2) Nas.reconnect()
                return false
            }
        }

        private fun open(): OutputStream {
            if (!nas) {
                return FileOutputStream(localPart, created).also {
                    created = true
                    stream = it
                }
            }
            val s = Nas.openOutput(partName, created)
            if (created) {
                // was beim Abbruch doch noch ankam, nicht doppelt schreiben
                val len = Nas.length(partName)
                if (len < 0) {
                    runCatching { s.close() }
                    throw IOException("Länge der Teil-Datei unbekannt")
                }
                if (len > confirmed) {
                    val skip = minOf(len - confirmed, size.toLong()).toInt()
                    System.arraycopy(pending, skip, pending, 0, size - skip)
                    size -= skip
                    confirmed += skip
                } else if (len < confirmed) {
                    Log.w("MyIPTV-Nas", "Aufnahme: NAS hat ${confirmed - len} Bytes verloren")
                    confirmed = len
                }
            }
            created = true
            stream = s
            return s
        }

        /** Rest schreiben (bis [deadline] immer wieder versuchen) und schließen */
        fun finish(deadline: Long) {
            while (size > 0 && !flush()) {
                if (System.currentTimeMillis() > deadline) break
                Thread.sleep(5000)
            }
            runCatching { stream?.close() } // schreibt auf dem NAS den Rest
            stream = null
        }

        /** Teil-Datei fertig benennen (NAS: bis [deadline] immer wieder versuchen); false = nichts gespeichert */
        fun rename(deadline: Long, c: Context?): Boolean {
            if (!nas) return localPart.length() > 0 && localPart.renameTo(task.file)
            // nie etwas zu speichern gehabt: nicht erst 20 Minuten auf eine Datei warten, die es nicht gibt
            if (!created) return false
            while (true) {
                val len = Nas.length(partName)
                if (len == 0L) return false
                if (len > 0) {
                    // Name inzwischen vergeben (Ordnerliste beim Start nicht lesbar)? Dann einen freien nehmen
                    val names = c?.let { Nas.list(it, force = true) }
                    if (names != null && names.any { it.name == task.file.name }) task.file = uniqueNasFile(task.file)
                    try {
                        Nas.rename(partName, task.file.name)
                        return true
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                if (System.currentTimeMillis() > deadline) return false
                Thread.sleep(5000)
            }
        }

        fun deletePart() {
            if (!nas) localPart.delete()
            else if (created) runCatching { Nas.delete(partName) }
        }
    }
}

/**
 * Hält das Gerät während einer Aufnahme wach (CPU + WLAN), auch wenn MyIPTV im Hintergrund ist oder der
 * Bildschirm ausgeht, und zeigt die Aufnahme als Benachrichtigung.
 */
@OptIn(UnstableApi::class)
class RecordingService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val updater = object : Runnable {
        override fun run() {
            val r = LiveRecorder.active
            if (r == null) {
                // eine geplante Aufnahme wird gerade noch mit den anderen Geräten abgestimmt
                if (checking == 0) stopSelf() else handler.postDelayed(this, 15_000L)
                return
            }
            notifyNow(text(r))
            handler.postDelayed(this, 15_000L)
        }
    }

    /** so viele geplante Aufnahmen warten gerade auf die Rückfrage bei den anderen Geräten ([RecShare]) */
    private var checking = 0

    /**
     * Während der Aufnahme alle 30 s: hat ein anderes Gerät gebeten, sie zu beenden (dort wurde „Aufnahme beenden
     * und schauen“ gewählt)? Dann beenden – das bisher Aufgenommene bleibt.
     */
    private val remoteCheck = object : Runnable {
        override fun run() {
            val r = LiveRecorder.active ?: return
            val app = applicationContext
            Thread({
                val by = runCatching { RecShare.stopRequestedBy(app, r) }.getOrNull()
                handler.post {
                    if (by != null && LiveRecorder.active === r) {
                        Log.i("MyIPTV-Share", "Aufnahme „${r.title}“ auf Wunsch von „$by“ beendet")
                        LiveRecorder.stop()
                    } else if (LiveRecorder.active != null) {
                        handler.postDelayed(this, REMOTE_CHECK_MS)
                    }
                }
            }, "Aufnahme-Rückfrage").start()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification(LiveRecorder.active?.let { text(it) } ?: "Aufnahme beginnt …"), type,
        )
        // geteilte Aufnahmeliste: Start/Ende dieser Aufnahme auch für die anderen Geräte
        RecShare.start(this)
        // Wecker einer geplanten Aufnahme
        if (intent?.action == ACTION_PLAN) {
            // ab hier hält der Dienst das Gerät wach, die Sperre des Weckers hat ihren Zweck erfüllt
            holdLocks()
            RecordingWake.release()
            val id = intent.getLongExtra(EXTRA_ID, 0L)
            val plan = RecordingPlans.peek(this, id)
            if (plan != null && RecShare.enabled(this)) {
                // erst nachsehen, ob ein anderes Gerät sie auslassen ließ (dort wird weitergeschaut) – übers Netz,
                // daher im Hintergrund. Ohne Antwort/ohne Netz: wie geplant aufnehmen.
                // Der Plan bleibt so lange in der Liste (für die anderen Geräte sichtbar).
                checking++
                val app = applicationContext
                Thread({
                    val by = runCatching { RecShare.skippedBy(app, plan) }.getOrNull()
                    handler.post {
                        checking--
                        // (null: schon von einem zweiten Wecker übernommen)
                        RecordingPlans.take(this, id)?.let { p ->
                            if (by != null) {
                                Log.i("MyIPTV-Share", "Aufnahme „${p.title}“ ausgelassen – auf „$by“ wird weitergeschaut")
                                MissedRecordings.skipped(this, p, by)
                            } else {
                                LiveRecorder.startPlanned(this, p)
                            }
                        }
                        afterStart()
                    }
                }, "Aufnahme-Start").start()
                return START_NOT_STICKY
            }
            RecordingPlans.take(this, id)?.let { LiveRecorder.startPlanned(this, it) }
        }
        afterStart()
        return START_NOT_STICKY
    }

    /** Läuft (noch) eine Aufnahme: wach halten und Benachrichtigung auffrischen, sonst Dienst beenden */
    private fun afterStart() {
        if (LiveRecorder.active == null) {
            if (checking == 0) stopSelf()
            return
        }
        holdLocks()
        handler.removeCallbacks(updater)
        handler.post(updater)
        handler.removeCallbacks(remoteCheck)
        if (RecShare.enabled(this)) handler.postDelayed(remoteCheck, REMOTE_CHECK_MS)
    }

    @SuppressLint("WakelockTimeout") // wird beim Ende der Aufnahme freigegeben
    private fun holdLocks() {
        if (wake == null) {
            wake = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyIPTV:Aufnahme").apply { acquire() }
        }
        if (wifi == null) {
            runCatching {
                @Suppress("DEPRECATION")
                wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MyIPTV:Aufnahme").apply { acquire() }
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(updater)
        handler.removeCallbacks(remoteCheck)
        runCatching { if (wake?.isHeld == true) wake?.release() }
        runCatching { if (wifi?.isHeld == true) wifi?.release() }
        wake = null
        wifi = null
        super.onDestroy()
    }

    private fun text(r: LiveRecorder.Rec): String =
        "⏺ ${r.title} – bis ${LiveRecorder.timeText(r.endWall)} (" +
            Formatter.formatShortFileSize(this, r.task.done) + ")"

    private fun notifyNow(text: String) {
        runCatching {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification(text))
        }
    }

    private fun notification(text: String): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Aufnahmen", NotificationManager.IMPORTANCE_LOW))
            }
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("MyIPTV – Aufnahme")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val ACTION_PLAN = "de.myiptv.tv.RECORD_PLAN"
        const val EXTRA_ID = "id"
        private const val CHANNEL = "recordings"
        private const val NOTIFICATION_ID = 2
        /** so oft fragt eine laufende Aufnahme nach, ob ein anderes Gerät sie beenden lassen will */
        private const val REMOTE_CHECK_MS = 30_000L
    }
}
