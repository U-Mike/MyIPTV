package de.myiptv.tv.data

import org.junit.Assert.assertEquals
import org.junit.Test

class M3uParserTest {
    private val playlist = listOf(
        "#EXTM3U",
        "#EXTINF:-1 tvg-id=\"ard\" tvg-logo=\"http://x/ard.png\" group-title=\"Deutschland\",Das Erste, HD",
        "http://host/live/u/p/1.ts",
        "",
        "#EXTINF:-1 group-title=\"Filme\",Ein Film",
        "http://host/movie/u/p/2.mkv",
        "#EXTINF:-1,Ohne Attribute",
        "http://host/series/u/p/3.mp4?token=1"
    )

    @Test
    fun readsNameLogoAndGroup() {
        val items = M3uParser.parse(playlist.asSequence())
        assertEquals(3, items.size)
        assertEquals("Das Erste, HD", items[0].name)
        assertEquals("http://x/ard.png", items[0].icon)
        assertEquals("Deutschland", items[0].group)
        assertEquals("http://host/live/u/p/1.ts", items[0].url)
    }

    @Test
    fun detectsKindFromUrl() {
        val items = M3uParser.parse(playlist.asSequence())
        assertEquals(Kind.LIVE, items[0].kind)
        assertEquals(Kind.MOVIE, items[1].kind)
        assertEquals(Kind.SERIES, items[2].kind)
    }

    @Test
    fun missingGroupGetsDefault() {
        val items = M3uParser.parse(playlist.asSequence())
        assertEquals("Ohne Attribute", items[2].name)
        assertEquals("Ohne Gruppe", items[2].group)
    }

    @Test
    fun seriesAndEpisodeFavoritesDoNotCollide() {
        val series = StreamItem(Kind.SERIES, "42", "Serie", folder = true)
        val episode = StreamItem(Kind.SERIES, "42", "Episode")
        assert(series.favKey != episode.favKey)
    }
}
