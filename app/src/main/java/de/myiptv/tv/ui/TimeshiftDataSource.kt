package de.myiptv.tv.ui

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * Zwischenspeicher für Live-TV (Timeshift): Ein Hintergrund-Thread liest den Live-Stream ununterbrochen weiter
 * und legt ihn in Dateistücken zu genau 4 MB ab. Schon Gesehenes bleibt liegen (bis
 * [MAX_BACKLOG] bzw. bis der Speicher knapp wird – dann fallen die ältesten Stücke weg), so kann man anhalten und
 * zurück- und vorspulen. Beim Umschalten löscht [close] den ganzen Ordner (PlayerActivity.closeTimeshift, im Hintergrund).
 * Zu jedem Zeitpunkt wird gemerkt, wie viele Bytes bis dahin angekommen waren – damit lässt sich eine
 * Spulposition (Zeit) in eine Stelle im Speicher umrechnen.
 *
 * Reißt die Verbindung ab, wird selbst neu verbunden und einfach weitergeschrieben: bei einer Aufnahme ([keepAlive]) und
 * beim Zuschauen ([viewing], seit 21.12.2026 – vorher blieb das Bild stehen oder sprang an den Anfang des Speichers
 * zurück). Der Player merkt davon nichts, solange sein Vorrat reicht; die Nahtstellen ([joins]) glättet [LiveSeam].
 */
@UnstableApi
class TimeshiftBuffer(private val upstream: DataSource, val url: String, parent: File) {
    companion object {
        const val SEGMENT_BYTES = 4L * 1024 * 1024

        /** höchstens so viel zwischenspeichern (≈ 25–50 Min. HD) und immer etwas Speicher frei lassen */
        const val MAX_BACKLOG = 1536L * 1024 * 1024
        const val MIN_FREE = 400L * 1024 * 1024
        const val SCHEME = "timeshift"
        private const val TS_PACKET = 188L

        /** kommt beim Zuschauen so lange nichts mehr, gilt die Verbindung als abgerissen; bei einer Aufnahme ohne Zuschauer */
        private const val STALL_MS = 5_000L
        private const val STALL_REC_MS = 10_000L
        private const val STALL_MAX_MS = 20_000L

        /** Zuschauen: Pausen vor dem 1., 2., … neuen Versuch, danach [RETRY_SLOW_MS] */
        private val RETRY_MS = longArrayOf(700L, 1_500L, 2_000L, 3_000L)
        private const val RETRY_SLOW_MS = 5_000L

        /** es kommt nur der Ersatzfilm des Anbieters (2,7 MB je Verbindung): so oft nachsehen, nach 10 Minuten seltener */
        private const val RETRY_FILM_MS = 4_000L
        private const val RETRY_FILM_SLOW_MS = 15_000L
        private const val FILM_SLOW_AFTER_MS = 10 * 60_000L

        /** kam noch gar nichts (Umschalten): so oft selbst noch einmal versuchen, dann übernimmt der Player (HLS-Adresse) */
        private const val FIRST_TRIES = 2

        /**
         * Hielt eine Verbindung so lange, war sie in Ordnung. Was schon nach weniger als [SHORT_MS] wieder abreißt, hat
         * vermutlich ein anderes Gerät beendet (es verbindet sich ja auch gleich wieder); dazwischen ist es der Anbieter.
         */
        private const val GOOD_MS = 20_000L
        private const val SHORT_MS = 8_000L

        /** in dieser Zeit zählen die kurzen Verbindungen zusammen ([maxCuts]) */
        private const val CUT_WINDOW_MS = 3 * 60_000L

        /**
         * nach so vielen kurzen Verbindungen aufgeben ([Contested]), wenn schon [watched] ms zugeschaut wird. Wer länger
         * schaut, gibt eher nach: So behält das Gerät den Stream, an dem zuletzt eingeschaltet wurde.
         */
        private fun maxCuts(watched: Long): Int = if (watched < 30_000L) 6 else if (watched < 90_000L) 4 else 3

        /** so lange kommt nichts Brauchbares mehr: aufgeben */
        private const val GIVE_UP_MS = 10 * 60_000L
        private const val GIVE_UP_FILM_MS = 2 * 3600_000L

        /** Adresse für den Player: Wiedergabe ab Byte [offset] des Zwischenspeichers */
        fun uri(offset: Long): Uri = Uri.parse("$SCHEME://buffer/$offset")
    }

    /**
     * Jede neue Verbindung wurde gleich wieder getrennt. Der Zugang erlaubt nur einen Stream: Läuft er auf einem anderen
     * Gerät, nähmen sich beide die Verbindung immer wieder gegenseitig weg – und eine Aufnahme dort litte darunter.
     */
    class Contested : IOException("immer wieder getrennt")

    /** eigener Ordner je Sender, damit sich ein alter und ein neuer Sender beim Umschalten nicht stören */
    val dir = File(parent, "s${System.nanoTime()}")
    val lock = Object()

    /** Aufnahme läuft: bei Abbruch der Verbindung selbst neu verbinden statt aufzuhören */
    @Volatile var keepAlive = false

    /** ein Player schaut zu: Abrisse ebenso selbst überbrücken, nur schneller */
    @Volatile var viewing = false
        set(on) {
            if (on && !field) {
                viewedSince = SystemClock.elapsedRealtime()
                goodAt = viewedSince
            }
            field = on
        }
    @Volatile private var viewedSince = 0L

    /** Stück, das die Aufnahme gerade liest – das und neuere werden nie gelöscht */
    @Volatile var recSeg = Int.MAX_VALUE
    private var thread: Thread? = null
    private var guard: Thread? = null
    @Volatile var closed = false
        private set

    // unter lock
    /** ältestes noch vorhandenes Stück */
    var firstSeg = 0
        private set
    /** bisher insgesamt angekommene Bytes */
    var written = 0L
        private set
    var finished = false
        private set
    var error: IOException? = null
        private set

    /** letzter Fehler der Verbindung zum Anbieter; null = sie steht (bzw. es kam noch keiner) */
    @Volatile var upstreamError: IOException? = null
        private set
    /** Stück, das der Player gerade liest – das und neuere werden nie gelöscht */
    var readerSeg = 0

    /** Stellen, an denen eine neue Verbindung beginnt (ohne die erste) */
    private val joins = ArrayList<Long>()

    // laufende Verbindung: Bytes, seit wann auf die nächsten gewartet wird (0 = gerade nicht), von [watch] getrennt
    @Volatile private var received = 0L
    @Volatile private var waitingSince = 0L
    @Volatile private var stalled = false
    private var stallMs = 0L
    private var lastStall = 0L

    // Zuschauen: Versuche seit der letzten guten Verbindung und wann das war, kurze Verbindungen
    private var tries = 0
    @Volatile private var goodAt = 0L
    private var lastReceived = -1L
    private val cuts = ArrayList<Long>()

    /** seit wann keine Verbindung mehr steht (elapsedRealtime), 0 = es kommt etwas */
    @Volatile private var downSince = 0L

    /** so oft riss die Verbindung beim Zuschauen ab */
    @Volatile var drops = 0
        private set

    // Stand der Wiedergabe: setzt der Lade-Thread des Players ([TimeshiftDataSource]), liest der Main-Thread
    /** welche Datenquelle gerade gilt (beim Spulen kann die vorige noch kurz weiterlaufen) */
    @Volatile var view: Any? = null

    /** der Anbieter schickt gerade nur seinen Ersatzfilm */
    @Volatile var filler = false

    /** nach dem Ersatzfilm läuft ab dieser Stelle wieder der Sender – der Player soll gleich dorthin; -1 = nein */
    @Volatile var resumeAt = -1L

    /** [LiveSeam.seams] */
    @Volatile var seams = LongArray(0)

    // Zeitmarken: Ankunftszeit (elapsedRealtime) und Bytes bis dahin, etwa alle 0,5 s
    private val times = ArrayList<Long>()
    private val bytesAt = ArrayList<Long>()

    fun seg(i: Int) = File(dir, "ts_$i.part")

    fun start() {
        dir.mkdirs()
        goodAt = SystemClock.elapsedRealtime()
        thread = Thread({ pump() }, "Timeshift").apply { isDaemon = true; start() }
        guard = Thread({ watch() }, "Timeshift-Wache").apply { isDaemon = true; start() }
    }

    private fun pump() {
        val buf = ByteArray(64 * 1024)
        var out: FileOutputStream? = null
        try {
            out = FileOutputStream(seg(0))
            while (!closed) {
                val opened = SystemClock.elapsedRealtime()
                var dataAt = opened
                var failure: IOException? = null
                received = 0L
                stalled = false
                try {
                    upstream.open(DataSpec(Uri.parse(url)))
                    upstreamError = null
                    while (!closed) {
                        waitingSince = SystemClock.elapsedRealtime()
                        val n = upstream.read(buf, 0, buf.size)
                        waitingSince = 0L
                        if (n == C.RESULT_END_OF_INPUT) break
                        var off = 0
                        while (off < n) {
                            // Stücke genau 4 MB groß, damit sich eine Byte-Stelle direkt einem Stück zuordnen lässt
                            val room = (SEGMENT_BYTES - written % SEGMENT_BYTES).toInt()
                            val k = minOf(n - off, room)
                            out!!.write(buf, off, k)
                            off += k
                            synchronized(lock) {
                                if (received == 0L && written > 0L) joins += written
                                received += k
                                downSince = 0L
                                written += k
                                val now = SystemClock.elapsedRealtime()
                                dataAt = now
                                if (times.isEmpty() || now - times.last() >= 500) {
                                    times += now
                                    bytesAt += written
                                }
                                lock.notifyAll()
                            }
                            if (written % SEGMENT_BYTES == 0L) {
                                out.close()
                                out = FileOutputStream(seg((written / SEGMENT_BYTES).toInt()))
                                // Platz schaffen; geht das nicht (alles noch ungesehen), Pause bis der Player weiterliest
                                while (!closed && !trim()) Thread.sleep(500)
                            }
                        }
                    }
                } catch (e: IOException) {
                    failure = e
                } catch (e: RuntimeException) {
                    // Verbindung wurde während des Lesens geschlossen (von [watch] oder beim Umschalten): wie ein Fehler
                    failure = IOException(e)
                } finally {
                    waitingSince = 0L
                }
                if (failure != null) {
                    if (stalled) failure = SocketTimeoutException("keine Daten mehr")
                    upstreamError = failure
                }
                // Aufnahme und Zuschauen: neu verbinden. Kam beim Umschalten noch gar nichts, nur kurz – dann versucht es
                // der Player mit der Ausweich-Adresse. Sonst (oder Speicher voll) aufhören.
                val again = keepAlive || (viewing && (synchronized(lock) { written } > 0L || tries < FIRST_TRIES))
                if (failure != null && (!again || closed || dir.usableSpace < MIN_FREE / 4)) throw failure
                if (!again) break
                // Verbindung (nur diese eine) kurz schließen und neu aufbauen, Bytes zählen weiter
                runCatching { upstream.close() }
                if (closed) break
                val lasted = SystemClock.elapsedRealtime() - opened
                Thread.sleep(
                    when {
                        viewing -> viewerPause(dataAt - opened)
                        // gleich wieder zu Ende (Sender gestört, es kommt nur der Ersatzfilm des Anbieters – TsFix.Filler):
                        // nicht pausenlos neu verbinden
                        upstreamError == null && lasted < 20_000L -> 5000L
                        else -> 2000L
                    }
                )
            }
        } catch (e: IOException) {
            synchronized(lock) { error = e }
        } catch (_: InterruptedException) {
        } catch (e: RuntimeException) {
            // Fehler beim Schließen während des Lesens (Umschalten) o. Ä.: wie ein Verbindungsfehler behandeln –
            // ein unbehandelter Fehler in diesem Thread beendete sonst die ganze App
            synchronized(lock) { error = IOException(e) }
        } finally {
            runCatching { out?.close() }
            runCatching { upstream.close() }
            synchronized(lock) {
                finished = true
                lock.notifyAll()
            }
        }
    }

    /**
     * Zuschauen: Pause bis zum nächsten Versuch (die vorige Verbindung lieferte [lasted] ms lang). Wirft, wenn es keinen
     * mehr geben soll.
     */
    private fun viewerPause(lasted: Long): Long {
        val now = SystemClock.elapsedRealtime()
        if (downSince == 0L) downSince = now
        val got = received
        // immer gleich viel: das ist der Ersatzfilm, kein Abriss
        val film = got > 0L && lasted < GOOD_MS && (got == lastReceived || filler)
        if (got > 0L) lastReceived = got
        if (got > 0L && !film) drops++
        if (film || lasted >= GOOD_MS) cuts.clear()
        else if (got > 0L && lasted < SHORT_MS) cuts += now
        if (!film && lasted >= SHORT_MS) {
            tries = 0
            goodAt = now
        }
        cuts.removeAll { now - it > CUT_WINDOW_MS }
        // (eine Aufnahme gibt nicht auf)
        if (!keepAlive) {
            if (cuts.size >= maxCuts(now - viewedSince)) throw Contested()
            if (now - goodAt > (if (film) GIVE_UP_FILM_MS else GIVE_UP_MS)) throw upstreamError ?: IOException("nichts mehr vom Sender")
        }
        val pause = when {
            film -> if (now - goodAt < FILM_SLOW_AFTER_MS) RETRY_FILM_MS else RETRY_FILM_SLOW_MS
            tries < RETRY_MS.size -> RETRY_MS[tries]
            else -> RETRY_SLOW_MS
        }
        tries++
        return pause
    }

    /**
     * Steht die Verbindung noch, aber es kommt nichts mehr, wartete der Empfang bis zum Zeitlimit (20 s) – hier wird sie
     * vorher geschlossen, damit [pump] neu verbinden kann. Nur, wenn über sie schon etwas kam: Bis zum ersten Byte darf es
     * dauern, mancher Sender wird beim Anbieter erst gestartet.
     */
    private fun watch() {
        try {
            while (!closed && !synchronized(lock) { finished }) {
                Thread.sleep(500)
                val since = waitingSince
                if (since == 0L || received == 0L) continue
                val now = SystemClock.elapsedRealtime()
                val limit = maxOf(stallMs, if (viewing) STALL_MS else STALL_REC_MS)
                if (now - since < limit) continue
                // schon wieder? Dann schickt dieser Sender wohl nur in größeren Abständen: mehr Geduld
                if (lastStall > 0L && now - lastStall < 90_000L) stallMs = minOf(limit * 2, STALL_MAX_MS)
                lastStall = now
                stalled = true
                waitingSince = 0L
                runCatching { upstream.close() }
            }
        } catch (_: InterruptedException) {
        }
    }

    /** Zuschauen: gerade keine Verbindung bzw. nur der Ersatzfilm, es wird weiter versucht */
    fun waiting(): Boolean = viewing && (downSince > 0L || filler) && alive()

    /** so lange (ms) schon keine Verbindung */
    fun downFor(now: Long): Long = downSince.let { if (it == 0L) 0L else now - it }

    /** nächste Verbindungs-Naht nach Byte-Stelle [after], -1 = keine (unter lock aufrufen) */
    fun joinAfter(after: Long): Long = joins.firstOrNull { it > after } ?: -1L

    /**
     * Ankunftszeit dessen, was der Player [posMs] nach dem Beginn an Byte-Stelle [base] zeigt. An einer Naht, an der ein
     * Stück fehlt, geht es im Player gleich weiter – dort neu ansetzen, sonst stimmte „hinter live“ danach nicht mehr.
     */
    fun arrivalOf(base: Long, posMs: Long): Long {
        val s = seams
        var i = s.size - 2
        while (i >= 0 && s[i] > posMs) i -= 2
        return if (i >= 0) timeAt(s[i + 1]) + posMs - s[i] else timeAt(base) + posMs
    }

    /** Älteste Stücke löschen, solange zu viel gespeichert ist; false, wenn trotzdem kein Platz ist. */
    private fun trim(): Boolean {
        synchronized(lock) {
            val writeSeg = (written / SEGMENT_BYTES).toInt()
            // ohne Player (nur Aufnahme im Hintergrund) nur das Nötigste behalten
            val backlog = if (readerSeg == Int.MAX_VALUE) 2 * SEGMENT_BYTES else MAX_BACKLOG
            val keepFrom = minOf(readerSeg, recSeg)
            fun tooMuch() = written - firstSeg * SEGMENT_BYTES > backlog || dir.usableSpace < MIN_FREE
            while (tooMuch() && firstSeg < keepFrom && firstSeg < writeSeg) {
                seg(firstSeg).delete()
                firstSeg++
            }
            // Zeitmarken der gelöschten Stücke wegwerfen (eine davor bleibt als Anker)
            val oldest = firstSeg * SEGMENT_BYTES
            var drop = 0
            while (drop + 1 < bytesAt.size && bytesAt[drop + 1] <= oldest) drop++
            if (drop > 0) {
                times.subList(0, drop).clear()
                bytesAt.subList(0, drop).clear()
            }
            joins.removeAll { it < oldest }
            return !tooMuch() || dir.usableSpace >= MIN_FREE / 2
        }
    }

    /** älteste noch vorhandene Byte-Stelle (unter lock aufrufen) */
    val oldestOffset: Long get() = firstSeg * SEGMENT_BYTES

    /** Ankunftszeit des Bytes an [offset] */
    fun timeAt(offset: Long): Long = synchronized(lock) {
        if (times.isEmpty()) return SystemClock.elapsedRealtime()
        var lo = 0
        var hi = bytesAt.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (bytesAt[mid] >= offset) hi = mid else lo = mid + 1
        }
        if (bytesAt[lo] < offset) SystemClock.elapsedRealtime() else times[lo]
    }

    /** Byte-Stelle, die zur Zeit [time] angekommen war (auf TS-Pakete ausgerichtet) */
    fun offsetAt(time: Long): Long = synchronized(lock) {
        var off = oldestOffset
        for (i in times.indices.reversed()) {
            if (times[i] <= time) {
                off = bytesAt[i]
                break
            }
        }
        off = off.coerceIn(oldestOffset, written)
        off - off % TS_PACKET
    }

    /** älteste noch vorhandene Byte-Stelle (von außen, sperrt selbst) */
    fun oldestOffsetLocked(): Long = synchronized(lock) { oldestOffset }

    /** Ankunftszeit des ältesten noch vorhandenen Bytes */
    fun oldestTime(): Long = synchronized(lock) { timeAt(oldestOffset) }

    /** Verbindung trennen, [pump] baut sie neu auf (der Anbieter schickt ein falsches Programm, [FeedWatch]) */
    fun reconnect() {
        stalled = true
        waitingSince = 0L
        runCatching { upstream.close() }
    }

    /** Verbindung steht noch bzw. wird weiter versucht */
    fun alive(): Boolean = synchronized(lock) { !finished && !closed }

    /** Player liest nicht mehr (Aufnahme läuft allein weiter) */
    fun detachReader() = synchronized(lock) {
        viewing = false
        readerSeg = Int.MAX_VALUE
    }

    fun close() {
        closed = true
        synchronized(lock) { lock.notifyAll() }
        // Verbindung sofort trennen – viele Anbieter erlauben nur eine gleichzeitig (der nächste Sender wartet)
        runCatching { upstream.close() }
        guard?.interrupt()
        thread?.interrupt()
        thread?.join(1000)
        thread = null
        dir.deleteRecursively()
    }
}

/**
 * Datenquelle des Players: Adressen `timeshift://buffer/<Byte>` liest sie aus dem [TimeshiftBuffer] – durch [LiveSeam], das
 * Verbindungsabrisse glättet –, alles andere (HLS-Ausweichadresse, Filme) reicht sie unverändert an [upstream] durch.
 */
@UnstableApi
class TimeshiftDataSource(
    private val upstream: DataSource,
    private val bufferOf: () -> TimeshiftBuffer?,
) : DataSource {
    private var buffer: TimeshiftBuffer? = null
    private var direct = false
    private var uri: Uri? = null
    private var offset = 0L
    private var input: FileInputStream? = null
    private var inputSeg = -1

    private var seam: LiveSeam? = null
    private var raw = ByteArray(0)

    /** fertige Pakete, noch nicht abgeholt */
    private var ready = ByteArray(0)
    private var readyFrom = 0
    private var readyTo = 0

    /** bis hierher sind die Verbindungs-Nähte abgearbeitet */
    private var joined = 0L

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        if (dataSpec.uri.scheme != TimeshiftBuffer.SCHEME) {
            direct = true
            return upstream.open(dataSpec)
        }
        direct = false
        val b = bufferOf() ?: throw IOException("kein Zwischenspeicher")
        buffer = b
        offset = (dataSpec.uri.lastPathSegment?.toLongOrNull() ?: 0L) + dataSpec.position
        joined = offset
        seam = LiveSeam { p, o -> put(p, o) }
        if (raw.isEmpty()) raw = ByteArray(64 * 1024)
        ready = ByteArray(READY_BYTES)
        readyFrom = 0
        readyTo = 0
        b.view = this
        b.filler = false
        b.resumeAt = -1L
        b.seams = LongArray(0)
        return C.LENGTH_UNSET.toLong()
    }

    private fun put(p: ByteArray, o: Int) {
        if (readyTo + TsFix.PACKET > ready.size) ready = ready.copyOf(ready.size * 2)
        System.arraycopy(p, o, ready, readyTo, TsFix.PACKET)
        readyTo += TsFix.PACKET
    }

    /** [step] verarbeitet Daten oder eine Naht; danach den Stand für die Anzeige weitergeben */
    private inline fun stitch(b: TimeshiftBuffer, s: LiveSeam, step: () -> Unit) {
        try {
            step()
        } catch (e: LiveSeam.Restart) {
            if (e.now && b.view === this) b.resumeAt = e.offset
            throw e
        } finally {
            if (b.view === this) {
                b.filler = s.filler()
                if (b.seams !== s.seams()) b.seams = s.seams()
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (direct) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        val b = this.buffer ?: throw IOException("nicht geöffnet")
        val s = seam ?: throw IOException("nicht geöffnet")
        while (true) {
            if (readyTo > readyFrom) {
                val n = minOf(length, readyTo - readyFrom)
                System.arraycopy(ready, readyFrom, buffer, offset, n)
                readyFrom += n
                return n
            }
            readyFrom = 0
            readyTo = 0
            if (ready.size > 4 * READY_BYTES) ready = ByteArray(READY_BYTES)
            var seg = 0
            var want = 0
            var join = false
            // nur Verwaltung unter der Sperre – das Lesen von der Platte danach, damit der Empfangs-Thread nicht wartet
            synchronized(b.lock) {
                while (true) {
                    if (b.closed) throw IOException("geschlossen")
                    // so weit zurück gibt es nichts mehr: an der ältesten Stelle weiter (dazwischen fehlt etwas)
                    if (this.offset < b.oldestOffset) {
                        this.offset = b.oldestOffset
                        join = true
                        break
                    }
                    val next = b.joinAfter(joined)
                    if (next == this.offset) {
                        join = true
                        break
                    }
                    val available = (if (next < 0L) b.written else next) - this.offset
                    if (available > 0L) {
                        seg = (this.offset / TimeshiftBuffer.SEGMENT_BYTES).toInt()
                        val inSeg = TimeshiftBuffer.SEGMENT_BYTES - this.offset % TimeshiftBuffer.SEGMENT_BYTES
                        want = minOf(raw.size.toLong(), available, inSeg).toInt()
                        // schützt das Stück vor dem Löschen, bevor es geöffnet ist
                        if (input == null || inputSeg != seg) b.readerSeg = seg
                        break
                    }
                    // (kein Ende melden: Live hat keins, der Player bliebe sonst einfach stehen)
                    if (b.finished) throw b.error ?: IOException("Verbindung beendet")
                    try {
                        b.lock.wait(200)
                    } catch (_: InterruptedException) {
                        throw InterruptedIOException()
                    }
                }
            }
            if (join) {
                joined = this.offset
                stitch(b, s) { s.join(this.offset) }
                continue
            }
            if (input == null || inputSeg != seg) {
                runCatching { input?.close() }
                input = FileInputStream(b.seg(seg)).also { it.skip(this.offset % TimeshiftBuffer.SEGMENT_BYTES) }
                inputSeg = seg
            }
            val n = input!!.read(raw, 0, want)
            if (n > 0) {
                this.offset += n
                stitch(b, s) { s.feed(raw, 0, n) }
                continue
            }
            // unerwartet nichts gelesen: Datei neu öffnen
            runCatching { input?.close() }
            input = null
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        if (direct) runCatching { upstream.close() }
        runCatching { input?.close() }
        input = null
        inputSeg = -1
        buffer = null
        seam = null
        ready = ByteArray(0)
        readyFrom = 0
        readyTo = 0
    }

    private companion object {
        const val READY_BYTES = 256 * 1024
    }
}
