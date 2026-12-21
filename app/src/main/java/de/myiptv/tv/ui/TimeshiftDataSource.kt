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

/**
 * Zwischenspeicher für Live-TV (Timeshift): Ein Hintergrund-Thread liest den Live-Stream ununterbrochen weiter
 * und legt ihn in Dateistücken zu genau 4 MB ab. Schon Gesehenes bleibt liegen (bis
 * [MAX_BACKLOG] bzw. bis der Speicher knapp wird – dann fallen die ältesten Stücke weg), so kann man anhalten und
 * zurück- und vorspulen. Beim Umschalten löscht [close] den ganzen Ordner (PlayerActivity.closeTimeshift, im Hintergrund).
 * Zu jedem Zeitpunkt wird gemerkt, wie viele Bytes bis dahin angekommen waren – damit lässt sich eine
 * Spulposition (Zeit) in eine Stelle im Speicher umrechnen.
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

        /** Adresse für den Player: Wiedergabe ab Byte [offset] des Zwischenspeichers */
        fun uri(offset: Long): Uri = Uri.parse("$SCHEME://buffer/$offset")
    }

    /** eigener Ordner je Sender, damit sich ein alter und ein neuer Sender beim Umschalten nicht stören */
    val dir = File(parent, "s${System.nanoTime()}")
    val lock = Object()

    /** Aufnahme läuft: bei Abbruch der Verbindung selbst neu verbinden statt aufzuhören */
    @Volatile var keepAlive = false

    /** Stück, das die Aufnahme gerade liest – das und neuere werden nie gelöscht */
    @Volatile var recSeg = Int.MAX_VALUE
    private var thread: Thread? = null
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

    // Zeitmarken: Ankunftszeit (elapsedRealtime) und Bytes bis dahin, etwa alle 0,5 s
    private val times = ArrayList<Long>()
    private val bytesAt = ArrayList<Long>()

    fun seg(i: Int) = File(dir, "ts_$i.part")

    fun start() {
        dir.mkdirs()
        thread = Thread({ pump() }, "Timeshift").apply { isDaemon = true; start() }
    }

    private fun pump() {
        val buf = ByteArray(64 * 1024)
        var out: FileOutputStream? = null
        try {
            out = FileOutputStream(seg(0))
            while (!closed) {
                val opened = SystemClock.elapsedRealtime()
                try {
                    upstream.open(DataSpec(Uri.parse(url)))
                    upstreamError = null
                    while (!closed) {
                        val n = upstream.read(buf, 0, buf.size)
                        if (n == C.RESULT_END_OF_INPUT) break
                        var off = 0
                        while (off < n) {
                            // Stücke genau 4 MB groß, damit sich eine Byte-Stelle direkt einem Stück zuordnen lässt
                            val room = (SEGMENT_BYTES - written % SEGMENT_BYTES).toInt()
                            val k = minOf(n - off, room)
                            out!!.write(buf, off, k)
                            off += k
                            synchronized(lock) {
                                written += k
                                val now = SystemClock.elapsedRealtime()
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
                    if (!keepAlive) break
                } catch (e: IOException) {
                    upstreamError = e
                    // ohne Aufnahme (oder Speicher voll) wie bisher aufhören – der Player verbindet selbst neu
                    if (!keepAlive || closed || dir.usableSpace < MIN_FREE / 4) throw e
                }
                // Aufnahme: Verbindung (nur diese eine) kurz schließen und neu aufbauen, Bytes zählen weiter
                runCatching { upstream.close() }
                if (closed) break
                // gleich wieder zu Ende (Sender gestört, es kommt nur der Ersatzfilm des Anbieters – TsFix.Filler):
                // nicht pausenlos neu verbinden
                Thread.sleep(if (upstreamError == null && SystemClock.elapsedRealtime() - opened < 20_000L) 5000L else 2000L)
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

    /** Verbindung steht noch bzw. wird weiter versucht */
    fun alive(): Boolean = synchronized(lock) { !finished && !closed }

    /** Player liest nicht mehr (Aufnahme läuft allein weiter) */
    fun detachReader() = synchronized(lock) { readerSeg = Int.MAX_VALUE }

    fun close() {
        closed = true
        synchronized(lock) { lock.notifyAll() }
        // Verbindung sofort trennen – viele Anbieter erlauben nur eine gleichzeitig (der nächste Sender wartet)
        runCatching { upstream.close() }
        thread?.interrupt()
        thread?.join(1000)
        thread = null
        dir.deleteRecursively()
    }
}

/**
 * Datenquelle des Players: Adressen `timeshift://buffer/<Byte>` liest sie aus dem [TimeshiftBuffer], alles andere
 * (HLS-Ausweichadresse, Filme) reicht sie unverändert an [upstream] durch.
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
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (direct) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        val b = this.buffer ?: throw IOException("nicht geöffnet")
        while (true) {
            var seg = 0
            var want = 0
            // nur Verwaltung unter der Sperre – das Lesen von der Platte danach, damit der Empfangs-Thread nicht wartet
            synchronized(b.lock) {
                while (true) {
                    if (b.closed) throw IOException("geschlossen")
                    // so weit zurück gibt es nichts mehr: an der ältesten Stelle weiter
                    if (this.offset < b.oldestOffset) this.offset = b.oldestOffset
                    val available = b.written - this.offset
                    if (available > 0L) {
                        seg = (this.offset / TimeshiftBuffer.SEGMENT_BYTES).toInt()
                        val inSeg = TimeshiftBuffer.SEGMENT_BYTES - this.offset % TimeshiftBuffer.SEGMENT_BYTES
                        want = minOf(length.toLong(), available, inSeg).toInt()
                        // schützt das Stück vor dem Löschen, bevor es geöffnet ist
                        if (input == null || inputSeg != seg) b.readerSeg = seg
                        break
                    }
                    if (b.finished) {
                        b.error?.let { throw it }
                        return C.RESULT_END_OF_INPUT
                    }
                    try {
                        b.lock.wait(200)
                    } catch (_: InterruptedException) {
                        throw InterruptedIOException()
                    }
                }
            }
            if (input == null || inputSeg != seg) {
                runCatching { input?.close() }
                input = FileInputStream(b.seg(seg)).also { it.skip(this.offset % TimeshiftBuffer.SEGMENT_BYTES) }
                inputSeg = seg
            }
            val n = input!!.read(buffer, offset, want)
            if (n > 0) {
                this.offset += n
                return n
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
    }
}
