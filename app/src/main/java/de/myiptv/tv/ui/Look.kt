package de.myiptv.tv.ui

import android.content.Context
import android.content.res.Resources
import android.util.TypedValue
import android.view.ContextThemeWrapper
import androidx.appcompat.app.AppCompatActivity
import de.myiptv.tv.R
import de.myiptv.tv.data.Store

/**
 * Grundlage aller Seiten: einheitliche Bildschirmgröße ([ScreenCompat]) und die selbst gewählten Farben ([Look]).
 */
abstract class AppActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(ScreenCompat.wrap(newBase))

    /** bei jedem setTheme (auch 3D-Modus): die gewählten Farben darüberlegen */
    override fun onApplyThemeResource(theme: Resources.Theme, resid: Int, first: Boolean) {
        super.onApplyThemeResource(theme, resid, first)
        Look.applyTo(this, theme)
    }
}

/**
 * Selbst gewählte Farben (Nutzerwunsch 22.12.2026), je Gerät: „Auswahl“ (Kachel, Zeile oder Knopf im Fokus, Balken),
 * „Hintergrund“ (Seiten, Menüs, Infofelder, Meldungen) und „Rahmen“ (Linien um Kacheln, Knöpfe, Fenster, Felder). Alle Grafiken holen ihre Farbe aus dem Design (`?attr/sel…`,
 * `?attr/bg…`, `?attr/edge…`, siehe attrs.xml); eine Wahl legt ein kleines Design aus farben.xml darüber. Feste Farben für Fokus oder
 * Flächen daher nie direkt in Grafiken oder Code schreiben, sondern [color] bzw. `?attr/` nehmen.
 */
object Look {
    /** [styles] = Designs der Skala, [sample] = Farbe, die das Feld der Skala zeigt */
    enum class Kind(val styles: Int, val sample: Int) {
        SELECTION(R.array.sel_styles, R.attr.selSolid),
        BACKGROUND(R.array.back_styles, R.attr.bgPageCenter),
        FRAME(R.array.edge_styles, R.attr.edgeFocus),
    }

    /** Aufbau der Skala, muss zu tools/farben.py passen: Farbtöne und Grau nebeneinander, hell bis dunkel untereinander */
    const val COLUMNS = 37
    const val ROWS = 7

    fun applyTo(c: Context, theme: Resources.Theme) {
        for (kind in Kind.entries) {
            val style = styleOf(c, kind, Store.lookColor(c, kind.name))
            if (style != 0) theme.applyStyle(style, true)
        }
    }

    /** Design zum Feld [index] der Skala; 0 = Vorgabe */
    private fun styleOf(c: Context, kind: Kind, index: Int): Int {
        if (index !in 0 until COLUMNS * ROWS) return 0
        val a = c.resources.obtainTypedArray(kind.styles)
        return try { a.getResourceId(index, 0) } finally { a.recycle() }
    }

    /** Kontext mit App-Design und gewählten Farben – für Dienste und Meldungen, die keine Seite haben */
    fun themed(c: Context): Context = ContextThemeWrapper(c, R.style.AppTheme).also { applyTo(c, it.theme) }

    /** Kontext, als wäre für [kind] das Feld [index] gewählt (Vorschau) */
    fun preview(c: Context, kind: Kind, index: Int): Context = ContextThemeWrapper(c, R.style.AppTheme).also {
        for (k in Kind.entries) {
            val style = styleOf(c, k, if (k == kind) index else Store.lookColor(c, k.name))
            if (style != 0) it.theme.applyStyle(style, true)
        }
    }

    /** Farbe [attr] (R.attr.sel… / bg… / edge…) */
    fun color(c: Context, attr: Int): Int {
        val v = TypedValue()
        if (!c.theme.resolveAttribute(attr, v, true)) themed(c).theme.resolveAttribute(attr, v, true)
        return v.data
    }

    /** alle Farben der Skala, zeilenweise */
    fun scale(c: Context, kind: Kind): IntArray {
        val attr = intArrayOf(kind.sample)
        val styles = c.resources.obtainTypedArray(kind.styles)
        return IntArray(styles.length()) { i ->
            val a = c.theme.obtainStyledAttributes(styles.getResourceId(i, 0), attr)
            a.getColor(0, 0).also { a.recycle() }
        }.also { styles.recycle() }
    }
}
