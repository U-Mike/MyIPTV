package de.myiptv.tv.ui

import android.content.Context
import de.myiptv.tv.data.Store
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Titel und Dateinamen von Aufnahmen: „Sender – Sendung (15.12.2026, 20.15)“. Am Datum am Ende erkennt die App auf
 * jedem Gerät, dass eine Datei eine Aufnahme ist („Downloads“ → TV-Sendungen statt Filme) und wann sie lief.
 *
 * Nutzer 21.12.2026: Eine Aufnahme stand unter „Filme“ und galt deshalb als verpasst. Der Dateiname wurde nach 120
 * Zeichen abgeschnitten – bei einem Event-Sender, der wie das Spiel heißt (der Name stand zweimal im Titel), mitten im
 * Datum. Jetzt wird vorn gekürzt ([fileName]), der Name steht nur einmal da ([title]), und schon vorhandene
 * abgeschnittene Aufnahmen werden erkannt ([titleOf], [isRecording]).
 */
object RecTitles {
    /** längster Dateiname (ohne Endung) */
    private const val MAX = 120

    private val STAMP = Regex("""\((\d{2}\.\d{2}\.\d{4}, \d{2}\.\d{2})\)(?: \(\d+\))?$""")

    /** „ (2)“: gleicher Name war schon vergeben */
    private val NUMBER = Regex(""" \(\d+\)$""")

    /** angefangenes Datum am Ende eines abgeschnittenen Namens: „… VIKINGS (21.1“ */
    private val CUT_STAMP = Regex("""\s*\([\d., ]*$""")

    /** Event-Sender: Anstoss im Namen, „(21.12.2026 02:00)“ oder „(26.11 18:57)“ – im Dateinamen „_“ statt „:“ */
    private val EVENT = Regex("""\((\d{1,2})\.(\d{1,2})\.?(\d{4})?\s+(\d{1,2})[:_](\d{2})\)""")

    /** andere Schreibweise: „(2026-11-26 18:15:00)“ */
    private val EVENT_ISO = Regex("""\((\d{4})-(\d{2})-(\d{2})\s+(\d{1,2})[:_](\d{2})(?:[:_]\d{2})?\)""")

    private fun format() = SimpleDateFormat("dd.MM.yyyy, HH.mm", Locale.GERMANY)

    /** nur Buchstaben und Ziffern – gleich für Titel und Dateinamen (dort sind Zeichen wie : | ? ersetzt) */
    private fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** Sender mit Anstosszeit im Namen: sendet nur zum Spiel, oft erst ab Beginn */
    fun isEvent(channel: String): Boolean = EVENT.containsMatchIn(channel) || EVENT_ISO.containsMatchIn(channel)

    private fun withoutEvent(channel: String): String = channel.replace(EVENT, "").replace(EVENT_ISO, "").trim()

    /** Titel einer Aufnahme; heißt der Sender wie die Sendung (Event-Sender), steht der Name nur einmal da */
    fun title(channel: String, show: String, start: Long): String {
        val s = show.trim()
        val name = when {
            s.isEmpty() -> channel
            key(withoutEvent(channel)) == key(s) -> s
            else -> "$channel – $s"
        }
        return "$name (${format().format(Date(start))})"
    }

    /** Dateiname ohne Endung. Zu lange Titel werden vorn gekürzt – das Datum am Ende bleibt immer stehen. */
    fun fileName(title: String): String {
        val safe = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        if (safe.length <= MAX) return safe.ifBlank { "Aufnahme" }
        val stamp = STAMP.find(safe)?.value ?: return safe.take(MAX)
        return safe.dropLast(stamp.length).take(MAX - stamp.length - 1).trim() + " " + stamp
    }

    /** Aufnahme mit einem Namen aus der Zeit, als hinten abgeschnitten wurde (bis v1.1.18) */
    private fun isCut(name: String): Boolean {
        val base = name.replace(NUMBER, "")
        return base.length == MAX && " – " in base && !STAMP.containsMatchIn(base)
    }

    /** von [LiveRecorder] aufgenommen (nicht heruntergeladen)? [title] wie von [titleOf] */
    fun isRecording(file: File, title: String): Boolean =
        file.extension.equals("ts", ignoreCase = true) && (STAMP.containsMatchIn(title) || isCut(file.nameWithoutExtension))

    /** dasselbe nur nach dem Dateinamen („….ts“) */
    fun isRecordingName(name: String): Boolean = isRecording(File(name), name.substringBeforeLast('.'))

    /** Sendungsbeginn laut Titel, null = steht nicht darin */
    fun startOf(title: String): Long? {
        val m = STAMP.find(title) ?: return null
        return runCatching { format().parse(m.groupValues[1])?.time }.getOrNull()
    }

    /** Titel ohne Datum: „Sender – Sendung“ bzw. nur „Sender“ */
    fun bare(title: String): String = STAMP.replace(title, "").trim()

    /** für die Anzeige: älterer Titel eines Event-Senders ohne den doppelten Namen */
    fun display(title: String): String {
        val stamp = STAMP.find(title)?.value ?: return title
        val name = bare(title)
        val show = name.substringAfter(" – ", "")
        return if (show.isNotEmpty() && key(withoutEvent(name.substringBefore(" – "))) == key(show)) "$show $stamp" else title
    }

    /**
     * Titel einer Datei in „Downloads“: der gemerkte (mit den Zeichen, die im Dateinamen fehlen), sonst der
     * Dateiname. Einer abgeschnittenen Aufnahme ([isCut]) fehlt das Datum – bei Event-Sendern steht der Beginn vorn
     * im Namen und wird ergänzt.
     */
    fun titleOf(c: Context, file: File): String {
        val name = file.nameWithoutExtension
        val base = name.replace(NUMBER, "")
        Store.downloadTitle(c, base)?.let { return it }
        if (!file.extension.equals("ts", ignoreCase = true) || !isCut(name)) return name
        val front = base.replace(CUT_STAMP, "").trim()
        val start = eventStart(front, file.lastModified()) ?: return front
        val full = "$front (${format().format(Date(start))})"
        // auf dem aufnehmenden Gerät ist der vollständige Titel gemerkt (samt Logo und Beschreibung)
        return Store.downloadTitle(c, full) ?: display(full)
    }

    /** Anstoss aus dem Namen eines Event-Senders; ohne Jahr gilt das der Datei ([modified]) */
    private fun eventStart(name: String, modified: Long): Long? {
        val iso = EVENT_ISO.find(name)
        val (y, mo, d, h, mi) = if (iso != null) {
            iso.groupValues.drop(1)
        } else {
            val g = EVENT.find(name)?.groupValues ?: return null
            listOf(g[3], g[2], g[1], g[4], g[5])
        }
        val cal = Calendar.getInstance()
        cal.timeInMillis = if (modified > 0L) modified else System.currentTimeMillis()
        val year = y.toIntOrNull() ?: cal.get(Calendar.YEAR)
        cal.clear()
        cal.set(year, mo.toInt() - 1, d.toInt(), h.toInt(), mi.toInt())
        return cal.timeInMillis
    }
}
