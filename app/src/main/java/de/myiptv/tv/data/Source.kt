package de.myiptv.tv.data

import android.content.Context

const val CATEGORY_ALL = "__all__"

/** Einheitliche Schnittstelle für Xtream-Codes-Server und M3U-Playlists. */
interface Source {
    suspend fun categories(kind: Kind): List<Category>
    suspend fun items(kind: Kind, categoryId: String): List<StreamItem>

    /** Staffel -> Episoden einer Serie (nur Xtream). */
    suspend fun episodes(seriesId: String): Map<String, List<StreamItem>>

    /** Aktuelle und folgende Sendungen eines Senders (nur Xtream). */
    suspend fun epg(item: StreamItem, limit: Int = 4): List<EpgEntry>

    /** Inhaltsangabe, Bilder usw. eines Films (nur Xtream); null wenn nichts bekannt ist. */
    suspend fun movieInfo(item: StreamItem): MovieInfo? = null

    /**
     * Kurzangaben eines Films oder einer Serie (Genre, Freigabe, Jahr, Laufzeit). Bei Filmen werden sie einmal
     * beim Anbieter geholt und auf dem Gerät gemerkt. null = nichts bekannt.
     */
    suspend fun quickInfo(item: StreamItem): QuickInfo? = knownInfo(item)

    /** Kurzangaben nur aus der Liste bzw. dem Speicher auf dem Gerät – ohne Netz (für schnelles Filtern). */
    fun knownInfo(item: StreamItem): QuickInfo? =
        if (item.genre.isNotBlank() || item.releaseYear > 0) {
            QuickInfo(genre = item.genre, year = item.releaseYear.takeIf { it > 0 }?.toString() ?: "")
        } else {
            null
        }

    /**
     * Nur das Genre, so schnell wie möglich (für Vergleiche über zehntausende Filme): ohne das Jahr aus dem Titel
     * zu lesen, das [knownInfo] nebenbei tut.
     */
    fun knownGenre(item: StreamItem): String = item.genre

    /**
     * Abspiel-Adresse eines Eintrags. Mit alt = true die Ausweich-Adresse
     * (bei Xtream-Live HLS statt TS) oder "" wenn es keine gibt.
     */
    fun streamUrl(item: StreamItem, alt: Boolean = false): String = if (alt) "" else item.url

    /**
     * Adressen, unter denen der Film auch stehen könnte, wenn unter der bekannten keine Videodatei kommt: Endung frisch
     * beim Anbieter erfragt, danach die übrigen üblichen. Ohne die bekannte Adresse.
     */
    suspend fun otherAddresses(item: StreamItem): List<String> = emptyList()

    /** Ablaufdatum des Zugangs in ms (nur Xtream); 0 = unbegrenzt, null = unbekannt. */
    suspend fun expiry(): Long? = null

    /**
     * Verbindungen des Zugangs laut Anbieter: (gerade aktiv, höchstens erlaubt) – nur Xtream, null = unbekannt.
     * Kurze Frist (4 s): wird vor dem Abspielen gefragt.
     */
    suspend fun connections(): Pair<Int, Int>? = null

    /**
     * Gesamtliste („Alle“) im Hintergrund auffrischen, falls sie nur aus dem Zwischenspeicher auf dem Gerät kam.
     * Liefert true, wenn neue Daten übernommen wurden.
     */
    suspend fun refreshAll(kind: Kind): Boolean = false

    fun clearCache()

    /** Stand der Bibliothek: wann die Listen zuletzt vom Anbieter geladen wurden (ms), null = unbekannt. */
    fun libraryTime(): Long? = null

    /** Alle Kategorien und Listen (Live, Filme, Serien) frisch vom Anbieter holen. */
    suspend fun syncAll() {
        clearCache()
        for (k in Kind.entries) {
            categories(k)
            items(k, CATEGORY_ALL)
        }
    }
}

object Session {
    private var src: Source? = null
    private var srcKey: String? = null

    fun source(c: Context): Source? {
        val p = Store.activeProfile(c) ?: return null
        if ((src == null) || (srcKey != p.key)) {
            src = create(c, p)
            srcKey = p.key
        }
        return src
    }

    fun create(c: Context, p: Profile): Source =
        if (p.type == ProfileType.XTREAM) XtreamSource(p, c.applicationContext.cacheDir) else M3uSource(c.applicationContext, p)

    fun reset() {
        src = null
        srcKey = null
    }
}

/** Wiedergabeliste, die vom Browser an den Player übergeben wird. */
object PlayerQueue {
    var items: List<StreamItem> = emptyList()
    var index: Int = 0

    /** Einmalig: ersten Eintrag von vorn statt an der gemerkten Stelle starten („Von vorn abspielen“). */
    var fromStart: Boolean = false
}
