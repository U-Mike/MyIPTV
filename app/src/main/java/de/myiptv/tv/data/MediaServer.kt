package de.myiptv.tv.data

import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Kleiner HTTP-Server, über den der Fernseher (DLNA) Videos abruft.
 *
 * - Heruntergeladene Dateien werden direkt ausgeliefert.
 * - IPTV-Streams werden durchgereicht (Proxy). Das ist nötig, weil viele IPTV-Server auf kurzlebige
 *   Token-Adressen umleiten, HEAD-Anfragen nicht beantworten oder fehlerhafte Header schicken –
 *   daran scheitern Fernseher wie Samsung („Ein unerwarteter Fehler ist aufgetreten“).
 *   Die App holt bei jeder Anfrage des Fernsehers eine frische Verbindung und reicht Range-Anfragen weiter.
 *
 * Ausgeliefert wird nur, was vorher freigegeben wurde – jeweils unter einer zufälligen, nicht erratbaren Adresse.
 */
object MediaServer {
    private sealed interface Target {
        /** Dateityp, wie er dem Fernseher im Auftrag genannt wurde – muss in der Antwort gleich lauten. */
        val mime: String
    }

    private class LocalFile(val file: File, override val mime: String) : Target

    private class Remote(val url: String, val live: Boolean, override val mime: String) : Target {
        /** Gesamtgröße, sobald bekannt (für HEAD-Antworten). */
        @Volatile var total: Long = -1L
    }

    private const val FLAGS = "DLNA.ORG_FLAGS=01700000000000000000000000000000"

    private var server: ServerSocket? = null
    private val shared = ConcurrentHashMap<String, Target>()

    /** Gibt eine heruntergeladene Datei frei und liefert die Adresse für den Fernseher. */
    fun urlFor(file: File, localIp: String, mime: String): String {
        val ext = file.extension.lowercase().ifEmpty { "mp4" }
        return register(localIp, ext) { it is LocalFile && it.file == file && it.mime == mime }
            ?: register(localIp, ext, LocalFile(file, mime))
    }

    /** Reicht einen IPTV-Stream über die App an den Fernseher durch. */
    fun proxyUrlFor(url: String, ext: String, live: Boolean, localIp: String, mime: String): String {
        val e = ext.ifEmpty { if (live) "ts" else "mp4" }
        return register(localIp, e) { it is Remote && it.url == url && it.mime == mime }
            ?: register(localIp, e, Remote(url, live, mime))
    }

    @Synchronized
    private fun register(localIp: String, ext: String, match: (Target) -> Boolean): String? {
        val token = shared.entries.firstOrNull { match(it.value) }?.key ?: return null
        return "http://$localIp:${ensureRunning()}/$token/video.$ext"
    }

    @Synchronized
    private fun register(localIp: String, ext: String, target: Target): String {
        val token = UUID.randomUUID().toString()
        shared[token] = target
        return "http://$localIp:${ensureRunning()}/$token/video.$ext"
    }

    private fun ensureRunning(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0)
        server = s
        Thread({ acceptLoop(s) }, "MediaServer").apply { isDaemon = true }.start()
        return s.localPort
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val client = try {
                s.accept()
            } catch (_: IOException) {
                break
            }
            Thread({ handle(client) }, "MediaServer-Client").apply { isDaemon = true }.start()
        }
    }

    private fun handle(client: Socket) {
        client.use { sock ->
            try {
                sock.soTimeout = 30_000
                val input = BufferedInputStream(sock.getInputStream())
                val requestLine = readLine(input) ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
                }
                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0) ?: ""
                val token = parts.getOrNull(1)?.trimStart('/')?.substringBefore('/') ?: ""
                val out = sock.getOutputStream()
                val headOnly = method == "HEAD"
                val target = shared[token]
                when {
                    (method != "GET") && !headOnly -> status(out, "405 Method Not Allowed")
                    target is LocalFile && target.file.isFile ->
                        serveFile(out, target.file, target.mime, headers["range"], headOnly)
                    target is Remote -> serveRemote(out, target, headers["range"], headOnly)
                    else -> status(out, "404 Not Found")
                }
            } catch (_: IOException) {
                // Fernseher hat die Verbindung beendet (z. B. beim Spulen oder Stoppen) – normal
            }
        }
    }

    // ---- heruntergeladene Dateien ----

    private fun serveFile(out: OutputStream, file: File, mime: String, range: String?, headOnly: Boolean) {
        val length = file.length()
        var start = 0L
        var end = length - 1
        val partial = range != null && range.startsWith("bytes=")
        if (partial) {
            val spec = range.removePrefix("bytes=").substringBefore(',')
            val from = spec.substringBefore('-').trim()
            val to = spec.substringAfter('-', "").trim()
            if (from.isEmpty()) {
                // "bytes=-500": die letzten 500 Bytes
                start = (length - (to.toLongOrNull() ?: 0L)).coerceAtLeast(0L)
            } else {
                start = from.toLongOrNull() ?: 0L
                to.toLongOrNull()?.let { end = it.coerceAtMost(length - 1) }
            }
            if (start >= length) {
                status(out, "416 Range Not Satisfiable", "Content-Range: bytes */$length\r\n")
                return
            }
        }
        val count = end - start + 1
        val contentRange = if (partial) "bytes $start-$end/$length" else null
        writeHead(out, if (partial) "206 Partial Content" else "200 OK", mime, count, contentRange, true)
        if (headOnly) return
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(256 * 1024)
            var left = count
            while (left > 0) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                left -= n
            }
        }
        out.flush()
    }

    // ---- IPTV-Streams durchreichen ----

    private fun serveRemote(out: OutputStream, r: Remote, range: String?, headOnly: Boolean) {
        if (r.live) {
            // Live: keine Länge, kein Spulen – einfach durchreichen
            if (headOnly) {
                writeHead(out, "200 OK", r.mime, -1L, null, false)
                return
            }
            val conn = openUpstream(out, r.url, emptyMap()) ?: return
            try {
                writeHead(out, "200 OK", r.mime, -1L, null, false)
                copy(conn.inputStream, out)
            } finally {
                conn.disconnect()
            }
            return
        }

        if (headOnly) {
            if (r.total < 0) probeSize(r)
            writeHead(out, "200 OK", r.mime, r.total, null, true)
            return
        }

        val upstreamHeaders = if (range != null && range.startsWith("bytes=")) mapOf("Range" to range) else emptyMap()
        val conn = openUpstream(out, r.url, upstreamHeaders) ?: return
        try {
            val length = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            if (conn.responseCode == 206) {
                val cr = conn.getHeaderField("Content-Range")
                cr?.substringAfter('/', "")?.toLongOrNull()?.let { r.total = it }
                writeHead(out, "206 Partial Content", r.mime, length, cr, true)
            } else {
                if (length >= 0) r.total = length
                writeHead(out, "200 OK", r.mime, length, null, true)
            }
            copy(conn.inputStream, out)
        } finally {
            conn.disconnect()
        }
    }

    /** Öffnet die Verbindung zum IPTV-Server; bei Fehlern bekommt der Fernseher eine passende Antwort. */
    private fun openUpstream(out: OutputStream, url: String, headers: Map<String, String>): HttpURLConnection? =
        try {
            Http.open(url, headers)
        } catch (e: HttpStatusException) {
            if (e.code == 416) status(out, "416 Range Not Satisfiable") else status(out, "502 Bad Gateway")
            null
        } catch (_: IOException) {
            status(out, "502 Bad Gateway")
            null
        }

    /** Ermittelt die Gesamtgröße mit einer 1-Byte-Range-Anfrage. */
    private fun probeSize(r: Remote) {
        try {
            val conn = Http.open(r.url, mapOf("Range" to "bytes=0-0"))
            try {
                r.total = if (conn.responseCode == 206) {
                    conn.getHeaderField("Content-Range")?.substringAfter('/', "")?.toLongOrNull() ?: -1L
                } else {
                    conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: IOException) {
            // Größe bleibt unbekannt
        }
    }

    private fun copy(input: InputStream, out: OutputStream) {
        input.use {
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
        out.flush()
    }

    // ---- HTTP-Hilfen ----

    private fun writeHead(
        out: OutputStream,
        status: String,
        mime: String,
        length: Long,
        contentRange: String?,
        seekable: Boolean,
    ) {
        val op = if (seekable) "DLNA.ORG_OP=01" else "DLNA.ORG_OP=00"
        val head = StringBuilder()
            .append("HTTP/1.1 ").append(status).append("\r\n")
            .append("Content-Type: ").append(mime).append("\r\n")
        if (length >= 0) head.append("Content-Length: ").append(length).append("\r\n")
        if (contentRange != null) head.append("Content-Range: ").append(contentRange).append("\r\n")
        if (seekable) head.append("Accept-Ranges: bytes\r\n")
        head.append("transferMode.dlna.org: Streaming\r\n")
            .append("contentFeatures.dlna.org: ").append(op).append(";DLNA.ORG_CI=0;").append(FLAGS).append("\r\n")
            .append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun status(out: OutputStream, status: String, extra: String = "") {
        out.write("HTTP/1.1 $status\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    /** Liest eine Kopfzeile (bis CRLF); null am Ende des Datenstroms. */
    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) throw IOException("Kopfzeile zu lang")
            sb.append(b.toChar())
        }
    }
}
