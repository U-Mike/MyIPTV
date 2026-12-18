package de.myiptv.tv.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Reiner Parser ohne Android-Abhängigkeiten – dadurch mit einem normalen Unit-Test prüfbar. */
object M3uParser {
    fun parse(lines: Sequence<String>): List<StreamItem> {
        val out = ArrayList<StreamItem>()
        var name = ""
        var logo = ""
        var group = ""
        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF")) {
                val q = line.lastIndexOf('"')
                val comma = line.indexOf(',', if (q < 0) 0 else q)
                name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                logo = attr(line, "tvg-logo")
                group = attr(line, "group-title")
            } else if (line.startsWith("#EXTGRP:")) {
                group = line.substring(8).trim()
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                out.add(
                    StreamItem(
                        kindOf(line), line, name.ifBlank { line }, logo, line,
                        group = group.ifBlank { "Ohne Gruppe" },
                    ),
                )
                name = ""
                logo = ""
                group = ""
            }
        }
        return out
    }

    fun kindOf(url: String): Kind {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.contains("/series/") -> Kind.SERIES
            path.contains("/movie/") || path.endsWith(".mp4") ||
                path.endsWith(".mkv") || path.endsWith(".avi") -> Kind.MOVIE
            else -> Kind.LIVE
        }
    }

    fun attr(line: String, key: String): String {
        val k = "$key=\""
        val i = line.indexOf(k)
        if (i < 0) return ""
        val s = i + k.length
        val e = line.indexOf('"', s)
        return if (e < 0) "" else line.substring(s, e)
    }
}

class M3uSource(private val ctx: Context, private val p: Profile) : Source {
    private val lock = Mutex()
    private var all: List<StreamItem>? = null
    private val file: File get() = File(ctx.cacheDir, "playlist_" + p.hash + ".m3u")

    private suspend fun load(): List<StreamItem> = lock.withLock {
        all ?: withContext(Dispatchers.IO) { parse() }.also { all = it }
    }

    suspend fun validate() {
        if (load().isEmpty()) throw IOException("Die Playlist enthält keine Einträge")
    }

    private fun parse(): List<StreamItem> {
        val f = file
        val maxAge = 12L * 60 * 60 * 1000
        val age = System.currentTimeMillis() - f.lastModified()
        if (!f.exists() || (age > maxAge)) {
            try {
                Http.download(p.url, f)
            } catch (e: Exception) {
                if (!f.exists()) throw e // ohne alte Kopie geht es nicht weiter
            }
        }
        return f.bufferedReader().useLines { M3uParser.parse(it) }
    }

    override suspend fun categories(kind: Kind): List<Category> {
        val groups = load().asSequence().filter { it.kind == kind }.mapTo(LinkedHashSet()) { it.group }
        val list = groups.mapTo(ArrayList()) { Category(it, it) }
        if (list.isNotEmpty()) list.add(Category(CATEGORY_ALL, "Alle"))
        return list
    }

    override suspend fun items(kind: Kind, categoryId: String): List<StreamItem> =
        load().filter { it.kind == kind && (categoryId == CATEGORY_ALL || it.group == categoryId) }

    override suspend fun episodes(seriesId: String): Map<String, List<StreamItem>> = emptyMap()

    override suspend fun epg(item: StreamItem, limit: Int): List<EpgEntry> = emptyList()

    override fun clearCache() {
        all = null
        file.delete()
    }

    override fun libraryTime(): Long? = file.takeIf { it.exists() }?.lastModified()
}
