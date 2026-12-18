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
import de.myiptv.tv.R
import android.util.Log
import de.myiptv.tv.data.Downloads
import de.myiptv.tv.data.Nas
import de.myiptv.tv.data.Store
import java.io.BufferedOutputStream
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
        val channel: String,
        val title: String,
        val url: String,
        val buffer: TimeshiftBuffer,
        val task: Downloads.Task,
    ) {
        @Volatile var playerAttached = true
        @Volatile var stop = false
        var thread: Thread? = null
        val endWall: Long get() = task.recordUntil

        /** aus diesem Plan gestartet (0 = von Hand) – andere Geräte können sie darüber beenden lassen ([RecShare]) */
        @Volatile var planId = 0L

        /** eigentlich aufgenommener Zeitraum ohne Vor-/Nachlauf (Sendungsbeginn bzw. Start „ab hier“) */
        var coreStart = System.currentTimeMillis()
        /** Ende enthält den Nachlauf [POST_PAD_MS] (Sendung aufgenommen) */
        var padded = false
        val coreEnd: Long get() = if (padded) endWall - POST_PAD_MS else endWall

        /** Gehört diese Sendung zur Aufnahme? (nicht schon wegen Vor-/Nachlauf die Nachbarsendungen) */
        fun covers(startMs: Long, endMs: Long): Boolean = endMs > coreStart && startMs < coreEnd
    }

    /** Der Player, solange er offen ist – gibt für eine geplante Aufnahme die (einzige) Verbindung ab. */
    interface Host {
        /** Zeigt der Player schon [url]: dessen Zwischenspeicher. Sonst eigenen Stream sofort beenden → null. */
        fun takeover(url: String): TimeshiftBuffer?

        /** Aufnahme läuft: Player schaltet auf den aufgenommenen Sender (oder schließt sich) */
        fun afterTakeover(rec: Rec)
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
    ): Boolean {
        val rec = synchronized(lock) {
            if (active != null || b.closed) return false
            app = c.applicationContext
            val file = uniqueFile(dir, title)
            val task = Downloads.Task(title, b.url, file).apply {
                state = Downloads.State.RUNNING
                recordUntil = endWall
            }
            val from = synchronized(b.lock) {
                val f = fromOffset.coerceIn(b.oldestOffset, b.written)
                b.recSeg = (f / TimeshiftBuffer.SEGMENT_BYTES).toInt()
                f
            }
            b.keepAlive = true
            val r = Rec(channel, title, b.url, b, task)
            r.playerAttached = playerAttached
            if (showStart > 0L) {
                r.coreStart = showStart
                r.padded = true
            }
            if (!playerAttached) b.detachReader()
            active = r
            Downloads.tasks.add(task)
            r.thread = Thread({ write(r, from) }, "Aufnahme").apply { start() }
            r
        }
        // Bild in „Downloads“ (Senderlogo) und Originaltitel (Doppelpunkt usw.) merken
        Store.setDownloadIcon(c, rec.title, icon)
        Store.setDownloadTitle(c, rec.title)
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
        if (p.end <= now) return false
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
                failed(p, "Gleichzeitig lief die Aufnahme „${r.title}“ (nur ein Stream erlaubt)")
                return false
            }
            stop()
        }
        val dir = targetDir(c)
        if (dir == null) {
            failed(p, "Download-Ordner nicht erreichbar (SD-Karte?)")
            return false
        }
        val h = host
        val fromPlayer = h?.takeover(p.url)
        val b = fromPlayer ?: TimeshiftBuffer(
            androidx.media3.datasource.DefaultHttpDataSource.Factory()
                .setUserAgent(de.myiptv.tv.data.Http.UA)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(20000)
                .createDataSource(),
            p.url, File(c.cacheDir, "timeshift").apply { mkdirs() },
        ).also {
            it.keepAlive = true // auch die erste Verbindung wiederholen (WLAN nach dem Aufwachen noch nicht da)
            it.detachReader()
            it.start()
        }
        // Anfang der Sendung, falls der Player ihn schon zwischengespeichert hat
        val from = if (fromPlayer != null) {
            b.offsetAt(android.os.SystemClock.elapsedRealtime() - (now - p.start))
        } else 0L
        val ok = start(c, p.channel, p.title, p.icon, b, from, p.end, dir, playerAttached = fromPlayer != null, showStart = p.showStart)
        if (!ok) {
            if (fromPlayer == null) Thread { b.close() }.start()
            failed(p, "Aufnahme konnte nicht gestartet werden")
            return false
        }
        active?.let { r ->
            r.planId = p.id
            changed() // Plan-Kennung steht jetzt fest → auch in der geteilten Liste
            h?.afterTakeover(r)
        }
        return true
    }

    /** Geplante Aufnahme auf Wunsch eines anderen Geräts ausgelassen ([RecShare]): in „Downloads“ vermerken */
    fun skipped(p: RecordingPlans.Plan, by: String) = failed(p, "$SKIPPED – auf „$by“ wurde weitergeschaut")

    /** Anfang der Meldung einer ausgelassenen Aufnahme (Downloads zeigt dann „Ausgelassen“ statt „Fehler“) */
    const val SKIPPED = "Ausgelassen"

    /** Download-Ordner ohne Nachfrage (geplante Aufnahme, niemand da zum Auswählen) */
    private fun targetDir(c: Context): File? {
        Downloads.fireTvDir(c)?.let { return it }
        val path = Store.downloadDir(c) ?: return c.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES)?.also { it.mkdirs() }
        return File(path).takeIf { it.isDirectory && it.canWrite() }
    }

    /** gescheiterte geplante Aufnahme in „Downloads“ als Fehler zeigen */
    private fun failed(p: RecordingPlans.Plan, why: String) {
        val t = Downloads.Task(p.title, p.url, File(p.title)).apply {
            recordUntil = p.end
            error = why
            state = Downloads.State.FAILED
        }
        Downloads.tasks.add(t)
        changed()
    }

    /** Aufnahme beenden – das bisher Aufgenommene bleibt als Datei. Wartet kurz, bis die Datei fertig ist. */
    fun stop() {
        val r = active ?: return
        r.stop = true
        synchronized(r.buffer.lock) { r.buffer.lock.notifyAll() }
        r.thread?.join(3000)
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
        val safe = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(120).ifBlank { "Aufnahme" }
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

    private fun write(r: Rec, from: Long) {
        val b = r.buffer
        val task = r.task
        val seg = TimeshiftBuffer.SEGMENT_BYTES
        // NAS eingerichtet und erreichbar: dorthin aufnehmen, sonst wie bisher in den Download-Ordner.
        // (Der Zwischenspeicher für Pause/Spulen bleibt immer im Gerät.)
        val c = app
        val nas = c != null && Nas.enabled(c) && Nas.list(c, force = true) != null
        if (nas) task.file = uniqueNasFile(task.file)
        val partName = task.file.name + ".part"
        val localPart = File(task.file.parentFile, partName)
        fun openOut(append: Boolean): OutputStream =
            if (nas) BufferedOutputStream(Nas.openOutput(partName, append), 1024 * 1024) else FileOutputStream(localPart, append)
        var off = from
        /** so viel steht (bestätigt) in der Teil-Datei */
        var fileBytes = 0L
        var out: OutputStream? = null
        var input: FileInputStream? = null
        var inSeg = -1
        var error: String? = null
        val buf = ByteArray(256 * 1024)
        /** NAS-Verbindung weg: Ausgabe zu, kurz warten; der Zwischenspeicher hält die Daten so lange fest */
        fun nasLost(e: Exception) {
            Log.w("MyIPTV-Nas", "Aufnahme: NAS-Verbindung unterbrochen: ${e.message}")
            runCatching { out?.close() }
            out = null
            task.note = "NAS nicht erreichbar – neuer Versuch …"
            Thread.sleep(5000)
        }
        try {
            while (!r.stop && !task.cancel && System.currentTimeMillis() < task.recordUntil) {
                val avail = synchronized(b.lock) {
                    if (b.closed) throw IOException("Zwischenspeicher geschlossen")
                    if (off < b.oldestOffset) off = b.oldestOffset
                    val a = b.written - off
                    if (a <= 0L) {
                        if (b.finished) throw b.error ?: IOException("Stream beendet")
                        b.lock.wait(500)
                    }
                    a
                }
                if (avail <= 0L) continue
                if (out == null) {
                    try {
                        out = openOut(fileBytes > 0)
                        if (nas && fileBytes > 0) {
                            // nach Abbruch: was ungepuffert verloren ging, ab der wirklichen Dateilänge neu schreiben
                            val len = Nas.length(partName)
                            if (len < 0) throw IOException("Länge unbekannt")
                            if (len < fileBytes) {
                                off -= fileBytes - len
                                fileBytes = len
                                runCatching { input?.close() }
                                input = null
                            }
                        }
                        task.note = ""
                    } catch (e: Exception) {
                        if (!nas) throw e
                        nasLost(e)
                        continue
                    }
                }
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
                try {
                    out!!.write(buf, 0, n)
                } catch (e: IOException) {
                    if (!nas) throw e
                    nasLost(e)
                    continue
                }
                off += n
                fileBytes += n
                task.done += n
                b.recSeg = (off / seg).toInt()
            }
        } catch (e: InterruptedException) {
            error = "unterbrochen"
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        } finally {
            runCatching { input?.close() }
            runCatching { out?.close() } // NAS: schreibt den Rest des Puffers
        }
        // Aufgenommenes behalten, auch wenn die Aufnahme vorzeitig endete
        val saved = if (nas) {
            // NAS kurz weg: bis 1 Minute lang versuchen, die Teil-Datei fertig zu benennen
            var ok = false
            for (i in 0 until 12) {
                val len = Nas.length(partName)
                if (len == 0L) break
                if (len > 0 && runCatching { Nas.rename(partName, task.file.name) }.isSuccess) {
                    ok = true
                    break
                }
                Thread.sleep(5000)
            }
            ok
        } else {
            localPart.length() > 0 && localPart.renameTo(task.file)
        }
        if (saved) {
            task.note = ""
            task.state = Downloads.State.DONE
            // neue Aufnahme: zählt auf der Downloads-Kachel, bis sie in Downloads angeklickt wird
            app?.let { Store.setNewRecording(it, task.file.absolutePath, true) }
        } else {
            if (nas) Nas.delete(partName) else localPart.delete()
            task.error = error ?: (if (nas) "NAS nicht erreichbar" else "Nichts aufgenommen")
            task.state = Downloads.State.FAILED
        }
        finish(r)
    }

    private fun finish(r: Rec) {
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
            val id = intent.getLongExtra(EXTRA_ID, 0L)
            val plan = RecordingPlans.peek(this, id)
            if (plan != null && RecShare.enabled(this)) {
                // erst nachsehen, ob ein anderes Gerät sie auslassen ließ (dort wird weitergeschaut) – übers Netz,
                // daher im Hintergrund; so lange wach bleiben. Ohne Antwort/ohne Netz: wie geplant aufnehmen.
                // Der Plan bleibt so lange in der Liste (für die anderen Geräte sichtbar).
                holdLocks()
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
                                LiveRecorder.skipped(p, by)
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
