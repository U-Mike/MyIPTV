package de.myiptv.tv.ui

import java.util.Locale
import kotlin.math.abs

/**
 * Dasselbe Spiel auf verschiedenen Sendern erkennen – für die Ausweichsender einer Aufnahme (Nutzerwunsch 21.12.2026:
 * Kommt vom Event-Sender „… LIONS AT VIKINGS“ nichts, soll von RTL aufgenommen werden). Lieber keinen Ausweichsender
 * als einen mit einem anderen Spiel: Im Zweifel ist die Antwort „nein“.
 */
internal object SameGame {
    /** Übertragung [title] auf dem Sender [channel] (Event-Sender nennen das Spiel im Sendernamen) */
    class Show(val channel: String, val title: String, val description: String, val start: Long)

    /** so weit darf der Beginn auseinanderliegen (Vorberichte, Anstoss 02:00 oder 02:15) */
    private const val START_TOLERANCE_MS = 45L * 60_000

    /** Konferenz, RedZone: mehrere Spiele – nie Ersatz für ein bestimmtes */
    private val SEVERAL = Regex("(?i)RED\\s?ZONE|KONFERENZ|GOAL\\s?ZONE|MULTI\\s?(VIEW|GAME|FEED)|ALLE SPIELE")

    /** mehr Mannschaften als hier nennt kein Text zu einem einzelnen Spiel (Vorschau, Rückblick) */
    private const val MAX_TEAMS = 4

    /**
     * Zeigen [a] und [b] dasselbe Spiel? [teams] erkennt die Mannschaften der Sportart (null = keine Liste, dann über
     * die Wörter im Titel). [all]: alle bekannten Übertragungen dieser Sportart – nennt ein Sender die Mannschaften
     * nicht (RTL: „NFL LIVE“), gilt er nur dann, wenn zu dieser Zeit bloß ein einziges Spiel beginnt.
     */
    fun same(a: Show, b: Show, teams: Regex?, all: List<Show>): Boolean {
        if (!close(a, b)) return false
        if (SEVERAL.containsMatchIn(a.channel + " " + a.title) || SEVERAL.containsMatchIn(b.channel + " " + b.title)) return false
        if (teams == null) return sameWords(a, b)
        val ta = teamsOf(a, teams)
        val tb = teamsOf(b, teams)
        if (ta.isNotEmpty() && tb.isNotEmpty()) return sameTeams(ta, tb)
        val games = all.filter { close(a, it) }.map { teamsOf(it, teams) }.filter { it.isNotEmpty() }
        val game = ta.ifEmpty { tb }.ifEmpty { games.firstOrNull() ?: return false }
        return games.isNotEmpty() && games.all { sameTeams(it, game) }
    }

    private fun close(a: Show, b: Show) = abs(a.start - b.start) <= START_TOLERANCE_MS

    /** Mannschaften einer Übertragung: aus Sendername und Titel, sonst aus der Beschreibung; leer = keine Paarung */
    private fun teamsOf(s: Show, teams: Regex): Set<String> {
        fun find(text: String) = teams.findAll(text).mapTo(HashSet()) { it.value.uppercase(Locale.ROOT) }
        val named = find(s.channel + " " + s.title)
        if (named.size >= 2) return if (named.size <= MAX_TEAMS) named else emptySet()
        val described = find(s.title + " " + s.description)
        return if (described.size in 2..MAX_TEAMS) described else emptySet()
    }

    /** die Beschreibung nennt oft noch andere (letzte Gegner): alle der kürzeren Liste müssen in der längeren stehen */
    private fun sameTeams(a: Set<String>, b: Set<String>): Boolean = if (a.size <= b.size) b.containsAll(a) else a.containsAll(b)

    // ---------------------------------------------------------------- ohne Liste der Mannschaften (Fußball)

    private val STOP_WORDS = setOf(
        "UEFA", "CHAMPIONS", "LEAGUE", "KÖNIGSKLASSE", "LIVE", "FUSSBALL", "FUßBALL", "FOOTBALL", "SOCCER", "MATCHDAY",
        "MATCH", "SPIELTAG", "SPIEL", "PHASE", "LIGAPHASE", "GRUPPENPHASE", "GRUPPE", "GROUP", "STAGE", "ACHTELFINALE",
        "VIERTELFINALE", "HALBFINALE", "FINALE", "FINAL", "ROUND", "RUNDE", "PLAYOFF", "PLAYOFFS", "HINSPIEL", "RÜCKSPIEL",
        "GEGEN", "ÜBERTRAGUNG", "LAUT", "SENDERNAME", "ZEIT", "EVENT", "GERMAN", "ENGLISH", "SPORT", "CLUB",
        "TEIL", "ANSTOSS", "ANPFIFF", "EINZELSPIEL", "ORIGINALTON",
    )

    private fun words(text: String): Set<String> =
        Regex("[\\p{L}]{4,}").findAll(text.uppercase(Locale.ROOT)).map { it.value }.filterTo(HashSet()) { it !in STOP_WORDS }

    /**
     * Gleiche Paarung über die Vereinsnamen: mindestens zwei gemeinsame Wörter und deutlich mehr als die Hälfte der
     * kürzeren Liste („BAYERN MUNICH VS ARSENAL“ = „FC Bayern München - Arsenal“), damit „Real Madrid – Manchester City“
     * nicht als „Atlético Madrid – Manchester United“ gilt.
     */
    private fun sameWords(a: Show, b: Show): Boolean {
        fun wordsOf(s: Show): Set<String> {
            val named = words(if (RecTitles.isEvent(s.channel)) s.channel else s.title)
            return if (named.size >= 2) named else words(s.title + " " + s.description)
        }
        val wa = wordsOf(a)
        val wb = wordsOf(b)
        val common = wa.count { it in wb }
        return common >= 2 && common >= 0.6 * minOf(wa.size, wb.size)
    }
}
