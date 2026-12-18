package de.myiptv.tv.data

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale

/** Ein Fernseher (oder anderer DLNA-Renderer) im WLAN, der Videos von einer Adresse abspielen kann. */
data class DlnaDevice(
    val name: String,
    val avTransportUrl: String,
    /** Dateitypen, die das Gerät laut eigener Angabe annimmt (leer = unbekannt). */
    val mimes: Set<String> = emptySet(),
) {
    val host: String get() = URL(avTransportUrl).host
}

/**
 * Minimaler DLNA/UPnP-Controller: findet Fernseher per SSDP und steuert sie über den AVTransport-Dienst.
 * Der Fernseher holt den Stream selbst – das Gerät gibt nur die Adresse weiter.
 */
object Dlna {
    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val CM = "urn:schemas-upnp-org:service:ConnectionManager:1"
    private const val RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"

    /** Sucht etwa [timeoutMs] lang nach Geräten. Blockiert – nur im Hintergrund aufrufen. */
    fun discover(c: Context, timeoutMs: Long = 3000L): List<DlnaDevice> {
        val wifi = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("myiptv-dlna")
        lock.setReferenceCounted(false)
        lock.acquire()
        val locations = LinkedHashSet<String>()
        try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 300
                // Manche Fernseher antworten nur auf den Gerätetyp, andere nur auf den Dienst – beides fragen.
                val messages = listOf(AVT, RENDERER).map { st ->
                    (
                        "M-SEARCH * HTTP/1.1\r\n" +
                            "HOST: $SSDP_ADDR:$SSDP_PORT\r\n" +
                            "MAN: \"ssdp:discover\"\r\n" +
                            "MX: 2\r\n" +
                            "ST: $st\r\n\r\n"
                        ).toByteArray()
                }
                val group = InetAddress.getByName(SSDP_ADDR)
                val buf = ByteArray(4096)
                val end = SystemClock.elapsedRealtime() + timeoutMs
                var nextSend = 0L
                var sent = 0
                while (SystemClock.elapsedRealtime() < end) {
                    // UDP kann verloren gehen – Anfrage dreimal im Abstand von einer Sekunde schicken
                    if ((sent < 3) && (SystemClock.elapsedRealtime() >= nextSend)) {
                        for (msg in messages) socket.send(DatagramPacket(msg, msg.size, group, SSDP_PORT))
                        sent++
                        nextSend = SystemClock.elapsedRealtime() + 1000L
                    }
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        location(String(packet.data, 0, packet.length, Charsets.UTF_8))?.let { locations.add(it) }
                    } catch (_: SocketTimeoutException) {
                        // weiter warten
                    }
                }
            }
        } finally {
            lock.release()
        }
        return locations
            .mapNotNull { runCatching { describe(it) }.getOrNull() }
            .distinctBy { it.first.avTransportUrl }
            .map { (device, cmUrl) -> device.copy(mimes = sinkMimes(cmUrl)) }
            // reine Lautsprecher (z. B. Sonos) nennen keine Video-Formate
            .filter { d -> d.mimes.isEmpty() || d.mimes.any { it.startsWith("video/") } }
    }

    /**
     * Fragt beim ConnectionManager, welche Dateitypen das Gerät annimmt ("Sink"-Liste, Einträge der Form
     * "http-get:*:video/mp4:DLNA.ORG_PN=…"). Antwortet das Gerät nicht, bleibt die Menge leer.
     */
    private fun sinkMimes(cmUrl: String): Set<String> {
        if (cmUrl.isEmpty()) return emptySet()
        val response = runCatching { soapCall(cmUrl, CM, "GetProtocolInfo", "") }.getOrNull() ?: return emptySet()
        val sink = response.substringAfter("<Sink>", "").substringBefore("</Sink>")
        return sink.split(',')
            .mapNotNull { it.trim().split(':').getOrNull(2)?.trim()?.lowercase() }
            .filter { it.contains('/') }
            .toSet()
    }

    /** Adresse der Gerätebeschreibung aus einer SSDP-Antwort. */
    private fun location(response: String): String? =
        response.lineSequence()
            .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.ifEmpty { null }

    /**
     * Liest die Gerätebeschreibung: Name, Steueradresse des AVTransport-Dienstes und die des
     * ConnectionManagers aus derselben Dienstliste (also desselben Geräts).
     */
    private fun describe(location: String): Pair<DlnaDevice, String>? {
        val xml = Http.getString(location)
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(xml.reader())
        var name = ""
        var urlBase = ""
        var type = ""
        var control = ""
        var listAvt = ""
        var listCm = ""
        var avt = ""
        var cm = ""
        var tag = ""
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = parser.name.substringAfter(':')
                    if (tag == "service") {
                        type = ""
                        control = ""
                    }
                    if (tag == "serviceList") {
                        listAvt = ""
                        listCm = ""
                    }
                }
                XmlPullParser.TEXT -> {
                    val t = parser.text.trim()
                    if (t.isNotEmpty()) {
                        when (tag) {
                            "friendlyName" -> if (name.isEmpty()) name = t
                            "URLBase" -> urlBase = t
                            "serviceType" -> type = t
                            "controlURL" -> control = t
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name.substringAfter(':')) {
                        "service" -> when {
                            type.contains(":AVTransport:") -> listAvt = control
                            type.contains(":ConnectionManager:") -> listCm = control
                        }
                        "serviceList" -> if (avt.isEmpty() && listAvt.isNotEmpty()) {
                            avt = listAvt
                            cm = listCm
                        }
                    }
                    tag = ""
                }
            }
        }
        if (avt.isEmpty()) return null
        val base = URL(urlBase.ifEmpty { location })
        val device = DlnaDevice(name.ifEmpty { base.host }, URL(base, avt).toString())
        return device to (if (cm.isEmpty()) "" else URL(base, cm).toString())
    }

    // ---- Steuerung ----

    /**
     * Startet die Wiedergabe von [url] auf dem Fernseher.
     * [seekable] = false bei Live-TV (der Fernseher bietet dann kein Spulen an).
     */
    fun play(d: DlnaDevice, url: String, title: String, mime: String, seekable: Boolean) {
        runCatching { soap(d, "Stop", "") } // manche Fernseher nehmen keine neue Adresse, solange etwas läuft
        val flags = if (seekable) "DLNA.ORG_OP=01;DLNA.ORG_CI=0" else "DLNA.ORG_OP=00;DLNA.ORG_CI=0"
        val meta = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>" + esc(title) + "</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:" + mime + ":" + flags + "\">" + esc(url) + "</res>" +
            "</item></DIDL-Lite>"
        soap(
            d, "SetAVTransportURI",
            "<CurrentURI>" + esc(url) + "</CurrentURI><CurrentURIMetaData>" + esc(meta) + "</CurrentURIMetaData>",
        )
        resume(d)
    }

    fun resume(d: DlnaDevice) {
        soap(d, "Play", "<Speed>1</Speed>")
    }

    fun pause(d: DlnaDevice) {
        soap(d, "Pause", "")
    }

    fun stop(d: DlnaDevice) {
        soap(d, "Stop", "")
    }

    /** Zustand der Wiedergabe, z. B. "PLAYING", "TRANSITIONING" oder "STOPPED" – plus Fehlerkennung. */
    fun transportState(d: DlnaDevice): Pair<String, Boolean> {
        val r = soap(d, "GetTransportInfo", "")
        val state = r.substringAfter("<CurrentTransportState>", "").substringBefore("</CurrentTransportState>")
        val status = r.substringAfter("<CurrentTransportStatus>", "").substringBefore("</CurrentTransportStatus>")
        return state to status.equals("ERROR_OCCURRED", ignoreCase = true)
    }

    /** Adresse, die der Fernseher gerade geladen hat (leer, wenn nichts). */
    fun currentUri(d: DlnaDevice): String {
        val r = soap(d, "GetMediaInfo", "")
        return r.substringAfter("<CurrentURI>", "").substringBefore("</CurrentURI>").trim()
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&")
    }

    fun seek(d: DlnaDevice, positionMs: Long) {
        val s = positionMs / 1000
        val target = String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
        soap(d, "Seek", "<Unit>REL_TIME</Unit><Target>$target</Target>")
    }

    private fun soap(d: DlnaDevice, action: String, args: String): String =
        soapCall(d.avTransportUrl, AVT, action, "<InstanceID>0</InstanceID>$args")

    private fun soapCall(controlUrl: String, service: String, action: String, args: String): String {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
            "<u:$action xmlns:u=\"$service\">$args</u:$action>" +
            "</s:Body></s:Envelope>"
        val bytes = body.toByteArray(Charsets.UTF_8)
        val c = URL(controlUrl).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 5000
            c.readTimeout = 10000
            c.requestMethod = "POST"
            c.doOutput = true
            c.setFixedLengthStreamingMode(bytes.size)
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            c.setRequestProperty("SOAPACTION", "\"$service#$action\"")
            c.outputStream.use { it.write(bytes) }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code >= 400) {
                val upnp = text.substringAfter("<errorCode>", "").substringBefore("</errorCode>")
                val detail = if (upnp.isNotEmpty()) " (UPnP-Fehler $upnp)" else ""
                throw IOException("Fernseher lehnt „$action“ ab: HTTP $code$detail")
            }
            return text
        } finally {
            c.disconnect()
        }
    }

    private fun esc(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    /** Eigene IP-Adresse in dem Netz, über das der Fernseher erreichbar ist. */
    fun localAddressFor(d: DlnaDevice): String =
        DatagramSocket().use { s ->
            s.connect(InetAddress.getByName(d.host), SSDP_PORT)
            s.localAddress.hostAddress ?: throw IOException("Keine Netzwerkadresse")
        }

    /**
     * Übliche Bezeichnungen je Endung – die erste ist der Standard, falls das Gerät keine Liste liefert.
     * Hersteller nutzen unterschiedliche Namen (Samsung z. B. "video/x-mkv", andere "video/x-matroska").
     */
    private fun mimeCandidates(ext: String): List<String> = when (ext.lowercase()) {
        "mkv" -> listOf("video/x-mkv", "video/x-matroska", "video/mkv", "video/matroska")
        "avi" -> listOf("video/x-msvideo", "video/avi", "video/x-avi", "video/divx")
        "ts", "mts", "m2ts" -> listOf("video/mp2t", "video/vnd.dlna.mpeg-tts", "video/mpeg", "video/mpeg2")
        "m3u8" -> listOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl")
        "mov" -> listOf("video/quicktime", "video/mp4")
        "webm" -> listOf("video/webm")
        "wmv" -> listOf("video/x-ms-wmv", "video/x-ms-asf")
        "flv" -> listOf("video/x-flv", "video/flv")
        "mpg", "mpeg" -> listOf("video/mpeg", "video/mpeg2")
        else -> listOf("video/mp4", "video/mpeg4", "video/x-m4v")
    }

    /** Dateityp für [d]: die Bezeichnung, die das Gerät selbst nennt – sonst der übliche Standard. */
    fun mimeFor(ext: String, d: DlnaDevice? = null): String {
        val candidates = mimeCandidates(ext)
        val known = d?.mimes.orEmpty()
        return candidates.firstOrNull { it in known } ?: candidates.first()
    }
}
