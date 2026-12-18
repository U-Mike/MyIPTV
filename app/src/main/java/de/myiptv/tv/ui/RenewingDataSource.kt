package de.myiptv.tv.ui

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * Filme/Serien: Der Anbieter liefert eine frische Verbindung meist sehr schnell (bis ~100 Mbit/s) und
 * bremst sie nach einer Weile (3–15 Mbit/s). Wird der Puffer knapp (< 30 s) und liefert die Verbindung
 * deutlich weniger, als der Film braucht, wird sie geschlossen und ab derselben Byte-Stelle neu geöffnet
 * (HTTP-Range, wie beim Spulen). Für den Player unsichtbar – er liest einfach weiter.
 *
 * Beim Laden (Start/nach Spulen) wird NICHT neu verbunden: getestet 15.12.2026, brachte nichts – mitten
 * in der Datei lieferte dort jede neue Verbindung gleich langsam, der Start dauerte eher länger.
 *
 * Gemessen wird nur die Zeit, die wirklich in read() gewartet wird: Ist der Puffer voll, ruht das Laden,
 * und diese Pausen dürfen die Rate nicht drücken.
 */
@UnstableApi
class RenewingDataSource(
    private val upstream: DataSource,
    private val policy: Policy,
) : DataSource {

    interface Policy {
        /** false = nie neu verbinden (Live) */
        fun enabled(): Boolean

        /** Sekunden im Puffer, -1 = unbekannt */
        fun bufferedSecs(): Long

        /** Filmlänge, 0 = unbekannt */
        fun durationMs(): Long

        fun onRenew(rateBps: Long, neededBps: Long)

        /** Antwortzeit des Servers beim Öffnen (bis die Kopfzeilen da sind) */
        fun onOpened(ms: Long, renewed: Boolean)
    }

    companion object {
        /** so lange (reine Wartezeit in read) wird die Rate gemessen */
        private const val WINDOW_NS = 4_000_000_000L

        /** nur neu verbinden, wenn weniger als so viel im Puffer ist */
        private const val LOW_BUFFER_S = 30L

        /** frühestens so lange nach der letzten (Neu-)Verbindung */
        private const val MIN_GAP_MS = 12_000L

        /** Film-Bitrate unbekannt: unter dieser Rate gilt die Verbindung als gebremst */
        private const val FALLBACK_BPS = 8_000_000L
    }

    private var spec: DataSpec? = null
    private var bytesRead = 0L
    private var totalBytes = C.LENGTH_UNSET.toLong()
    private var renewable = false
    private var winBytes = 0L
    private var winNanos = 0L
    private var lastConnect = 0L

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        bytesRead = 0L
        winBytes = 0L
        winNanos = 0L
        val t0 = SystemClock.elapsedRealtime()
        val n = upstream.open(dataSpec)
        val scheme = dataSpec.uri.scheme
        renewable = (scheme == "http" || scheme == "https") && policy.enabled()
        if (renewable) policy.onOpened(SystemClock.elapsedRealtime() - t0, false)
        totalBytes = totalOf(n, dataSpec)
        lastConnect = SystemClock.elapsedRealtime()
        return n
    }

    /** Gesamtgröße der Datei: aus Content-Range „bytes a-b/gesamt“, sonst Länge ab Anfang */
    private fun totalOf(length: Long, dataSpec: DataSpec): Long {
        val range = upstream.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }?.value?.firstOrNull()
        range?.substringAfterLast('/')?.trim()?.toLongOrNull()?.let { return it }
        return if (length != C.LENGTH_UNSET.toLong()) dataSpec.position + length else C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val t0 = System.nanoTime()
        val n = upstream.read(buffer, offset, length)
        if (n > 0) {
            bytesRead += n
            if (renewable) {
                winBytes += n
                winNanos += System.nanoTime() - t0
                if (winNanos >= WINDOW_NS) checkRate()
            }
        }
        return n
    }

    private fun checkRate() {
        val rate = winBytes * 8L * 1_000_000_000L / winNanos.coerceAtLeast(1L)
        winBytes = 0L
        winNanos = 0L
        if (!policy.enabled()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastConnect < MIN_GAP_MS) return
        val buffered = policy.bufferedSecs()
        if (buffered < 0L || buffered >= LOW_BUFFER_S) return
        val dur = policy.durationMs()
        val needed = if (totalBytes > 0L && dur > 0L) totalBytes * 8L * 1000L / dur else 0L
        val threshold = if (needed > 0L) needed * 3L / 2L else FALLBACK_BPS
        if (rate >= threshold) return
        val s = spec ?: return
        policy.onRenew(rate, needed)
        // alte Verbindung zu, neue ab der nächsten noch nicht gelesenen Stelle; scheitert das,
        // geht der Fehler an den Player (der lädt dann selbst mit Wartezeit neu)
        upstream.close()
        val t0 = SystemClock.elapsedRealtime()
        upstream.open(s.subrange(bytesRead))
        lastConnect = SystemClock.elapsedRealtime()
        policy.onOpened(lastConnect - t0, true)
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        spec = null
        upstream.close()
    }
}
