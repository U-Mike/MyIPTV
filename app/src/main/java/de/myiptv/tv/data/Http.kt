package de.myiptv.tv.data

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class HttpStatusException(val code: Int) : IOException("Server antwortet mit HTTP $code")

object Http {
    const val UA = "MyIPTV/1.0 (Android TV)"
    private const val MAX_REDIRECTS = 5
    private val REDIRECT_CODES = 300..399

    /**
     * Öffnet eine GET-Verbindung und folgt Weiterleitungen (auch http <-> https).
     * [timeoutMs] > 0: kurze Frist für Verbindung und Lesen (statt 15 s / 60 s).
     */
    fun open(start: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 0): HttpURLConnection {
        var url = start
        repeat(MAX_REDIRECTS + 1) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = if (timeoutMs > 0) timeoutMs else 15000
            c.readTimeout = if (timeoutMs > 0) timeoutMs else 60000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", UA)
            for ((k, v) in headers) c.setRequestProperty(k, v)
            val code = c.responseCode
            if (code in REDIRECT_CODES) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Weiterleitung ohne Ziel")
                url = URL(URL(url), loc).toString()
                return@repeat
            }
            if (code !in 200..299) {
                c.disconnect()
                throw HttpStatusException(code)
            }
            return c
        }
        throw IOException("Zu viele Weiterleitungen")
    }

    /** Dateigröße per 1-Byte-Anfrage; -1, wenn der Anbieter sie nicht verrät */
    fun size(url: String): Long {
        val c = open(url, mapOf("Range" to "bytes=0-0"))
        return try {
            val n = if (c.responseCode == 206) c.getHeaderField("Content-Range")?.substringAfter('/', "")
            else c.getHeaderField("Content-Length")
            n?.toLongOrNull() ?: -1L
        } finally {
            c.disconnect()
        }
    }

    fun getString(url: String, timeoutMs: Int = 0): String {
        val c = open(url, timeoutMs = timeoutMs)
        return try {
            c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    fun download(url: String, target: File) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        val c = open(url)
        try {
            c.inputStream.use { input -> tmp.outputStream().use { out -> input.copyTo(out) } }
        } finally {
            c.disconnect()
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) throw IOException("Playlist konnte nicht gespeichert werden")
    }
}
