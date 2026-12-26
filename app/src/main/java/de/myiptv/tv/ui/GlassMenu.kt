package de.myiptv.tv.ui

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import de.myiptv.tv.R

/**
 * Einheitliches Aussehen aller Menüs (Nutzerwunsch 22.12.2026: aufgeräumter und professioneller): links ein
 * einfarbiges Symbol, daneben Name und kurze Erklärung, rechts der eingestellte Wert, ein Schalter, ein Haken oder
 * „›“ für ein Untermenü. Keine Emojis in Menüzeilen.
 *
 * - [glassMenu]: die Einstellungen – Zeilen als [MenuRow], Schalter wirken, ohne dass das Menü zugeht
 * - [glassItems]/[glassChoice]: Ersatz für `setItems`/`setSingleChoiceItems` (gleiche Aufrufe); ein Zeichen am Anfang
 *   der Beschriftung („🗑  Löschen“) wird durch das passende Symbol ersetzt
 */
class MenuRow(
    val id: Int,
    val icon: Int,
    val title: String,
    val desc: String? = null,
    /** rechts angezeigter Wert, bei jedem Zeichnen neu gefragt */
    val value: (() -> String?)? = null,
    /** Schalter an/aus (statt eines Werts) */
    val switch: (() -> Boolean)? = null,
    /** führt weiter („›“) */
    val more: Boolean = false,
    /** Menü bleibt nach OK offen (Schalter); sonst wird es vorher geschlossen */
    val stay: Boolean = switch != null,
    /** null = nur zur Information */
    val action: (() -> Unit)? = null,
)

/** Schalter: an = weiße Fläche mit farbigem Knopf (auch auf der Fokusfläche gut zu sehen), aus = blass */
private class SwitchMark(c: Context) : View(c) {
    var on = false
        set(v) { field = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accent = Look.color(c, R.attr.selSolid)

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val w = width.toFloat()
        paint.color = if (on) 0xFFFFFFFF.toInt() else 0x40FFFFFF
        canvas.drawRoundRect(0f, 0f, w, h, h / 2, h / 2, paint)
        paint.color = if (on) accent else 0xD9FFFFFF.toInt()
        canvas.drawCircle(if (on) w - h / 2 else h / 2, h / 2, h / 2 * 0.72f, paint)
    }
}

/** Zeilen eines Menüs; [checked] = Zeile mit Haken (Auswahl), −1 = Menü ohne Auswahl */
class MenuAdapter(private val c: Context, private val rows: List<MenuRow>, var checked: Int = -1) : BaseAdapter() {
    private val dp = c.resources.displayMetrics.density
    private val icons = rows.any { it.icon != 0 }
    private fun px(v: Int) = (v * dp).toInt()

    private class Holder(
        val icon: ImageView, val title: TextView, val desc: TextView, val value: TextView,
        val switch: SwitchMark, val mark: ImageView,
    )

    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val v = convertView ?: build()
        val h = v.tag as Holder
        val r = rows[position]
        h.icon.visibility = if (icons) View.VISIBLE else View.GONE
        if (r.icon != 0) h.icon.setImageResource(r.icon) else h.icon.setImageDrawable(null)
        h.icon.imageTintList = if (r.icon == R.drawable.ic_m_record) RED else ICON
        h.title.text = r.title
        h.desc.text = r.desc.orEmpty()
        h.desc.visibility = if (r.desc.isNullOrEmpty()) View.GONE else View.VISIBLE
        val value = r.value?.invoke()
        h.value.text = value.orEmpty()
        h.value.visibility = if (value.isNullOrEmpty()) View.GONE else View.VISIBLE
        h.switch.visibility = if (r.switch != null) View.VISIBLE else View.GONE
        r.switch?.let { h.switch.on = it() }
        val mark = when {
            position == checked -> R.drawable.ic_m_check
            r.more -> R.drawable.ic_m_more
            else -> 0
        }
        h.mark.visibility = if (mark == 0) View.GONE else View.VISIBLE
        if (mark != 0) h.mark.setImageResource(mark)
        return v
    }

    private fun build(): View {
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = px(46)
            setPadding(px(16), px(7), px(16), px(7))
        }
        val icon = ImageView(c)
        row.addView(icon, LinearLayout.LayoutParams(px(22), px(22)).apply { marginEnd = px(16) })
        val texts = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(c).apply {
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val desc = TextView(c).apply {
            textSize = 12f
            setTextColor(DIM)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        texts.addView(title)
        texts.addView(desc)
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val value = TextView(c).apply {
            textSize = 14f
            setTextColor(states(Look.color(c, R.attr.selText)))
            gravity = Gravity.END
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = px(230)
        }
        row.addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = px(16) })
        val switch = SwitchMark(c)
        row.addView(switch, LinearLayout.LayoutParams(px(36), px(20)).apply { marginStart = px(16) })
        val mark = ImageView(c).apply { imageTintList = ICON }
        row.addView(mark, LinearLayout.LayoutParams(px(20), px(20)).apply { marginStart = px(8) })
        row.tag = Holder(icon, title, desc, value, switch, mark)
        return row
    }

    private companion object {
        /** die Zeile im Fokus ist „selected“ (farbige Fläche) – dort alles weiß */
        fun states(normal: Int) = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(0xFFFFFFFF.toInt(), normal),
        )
        val DIM = states(0xFFB4BFD0.toInt())
        val ICON = states(0xFFC9D8F0.toInt())
        val RED: ColorStateList = ColorStateList.valueOf(0xFFFF5A52.toInt())
    }
}

/** Kopf eines Menüs: Name, darunter klein der Weg dorthin bzw. eine Erklärung */
private fun menuHeader(c: Context, title: String, sub: String?): View {
    val dp = c.resources.displayMetrics.density
    return LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        setPadding((24 * dp).toInt(), (18 * dp).toInt(), (24 * dp).toInt(), (8 * dp).toInt())
        addView(TextView(c).apply {
            text = title
            textSize = 21f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(0xFFFFFFFF.toInt())
        })
        if (!sub.isNullOrEmpty()) addView(TextView(c).apply {
            text = sub
            textSize = 12.5f
            setTextColor(0xFFB4BFD0.toInt())
        })
    }
}

/**
 * Menü mit [rows] zeigen, Fokus auf der Zeile mit der Kennung [selected]. [checked] = Kennung der gewählten Zeile
 * (Auswahl mit Haken). [onBack] = Zurück. Gibt den Dialog zurück; `(listView.adapter as BaseAdapter)` neu zeichnen, um
 * nachgeladene Werte zu zeigen ([refreshMenu]).
 */
fun Activity.glassMenu(
    title: String, sub: String?, rows: List<MenuRow>, selected: Int, checked: Int? = null, onBack: (() -> Unit)? = null,
): AlertDialog {
    val adapter = MenuAdapter(this, rows, if (checked == null) -1 else rows.indexOfFirst { it.id == checked })
    val dialog = AlertDialog.Builder(this)
        .setCustomTitle(menuHeader(this, title, sub))
        .setAdapter(adapter, null)
        .setOnCancelListener { onBack?.invoke() }
        .create()
    dialog.create()
    // eigener Klick statt dem des Dialogs: der schließt das Menü bei jeder Zeile
    dialog.listView?.setOnItemClickListener { _, _, pos, _ ->
        val r = rows[pos]
        val act = r.action ?: return@setOnItemClickListener
        if (r.stay) {
            if (adapter.checked >= 0) adapter.checked = pos
            act()
            adapter.notifyDataSetChanged()
        } else {
            dialog.dismiss()
            act()
        }
    }
    dialog.show3d()
    if (!Stereo.enabled(this)) {
        dialog.window?.setLayout((640 * resources.displayMetrics.density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    val index = rows.indexOfFirst { it.id == selected }.coerceAtLeast(0)
    dialog.listView?.let { lv ->
        lv.post {
            lv.setSelection(index)
            lv.requestFocus()
        }
    }
    return dialog
}

/** nachgeladene Werte anzeigen */
fun AlertDialog.refreshMenu() {
    (listView?.adapter as? BaseAdapter)?.notifyDataSetChanged()
}

/** Zeichen am Anfang einer Beschriftung → Symbol */
private val SIGNS = mapOf(
    "🗑" to R.drawable.ic_m_delete, "⏹" to R.drawable.ic_m_stop, "⏺" to R.drawable.ic_m_record,
    "▶" to R.drawable.ic_m_play, "↩" to R.drawable.ic_m_undo, "🔊" to R.drawable.ic_m_volume,
    "💬" to R.drawable.ic_m_subtitles, "🔤" to R.drawable.ic_m_text, "🖼" to R.drawable.ic_m_aspect,
    "📺" to R.drawable.ic_m_tv, "⏱" to R.drawable.ic_m_clock, "⏸" to R.drawable.ic_m_pause,
    "✖" to R.drawable.ic_m_close, "ℹ" to R.drawable.ic_m_info, "🛠" to R.drawable.ic_m_repair,
    "✓" to R.drawable.ic_m_check, "＋" to R.drawable.ic_m_add, "⬆" to R.drawable.ic_m_up,
    "▸" to R.drawable.ic_m_folder, "👤" to R.drawable.ic_m_person,
)

/** Beschriftung → Zeile: Zeichen vorn wird Symbol; [values]: „Name: Wert“ → Wert nach rechts */
private fun rowOf(i: Int, label: CharSequence, values: Boolean): MenuRow {
    var text = label.toString()
    var icon = 0
    SIGNS.entries.firstOrNull { text.startsWith(it.key) }?.let {
        icon = it.value
        text = text.removePrefix(it.key).removePrefix("\uFE0F").trimStart()
    }
    val cut = if (values) text.indexOf(": ") else -1
    return if (cut > 0) {
        val value = text.substring(cut + 2)
        MenuRow(i, icon, text.substring(0, cut), value = { value })
    } else MenuRow(i, icon, text)
}

/** wie `setItems`, im einheitlichen Aussehen; eine Zeile, die auf „  ✓“ endet, bekommt den Haken rechts */
fun AlertDialog.Builder.glassItems(
    labels: Array<out CharSequence>, values: Boolean = false, onClick: (DialogInterface, Int) -> Unit,
): AlertDialog.Builder {
    val checked = labels.indexOfFirst { it.endsWith("  ✓") }
    val rows = labels.mapIndexed { i, l -> rowOf(i, l.removeSuffix("  ✓"), values) }
    return setAdapter(MenuAdapter(context, rows, checked)) { d, which -> onClick(d, which) }
}

/** wie `setSingleChoiceItems` (bleibt offen, bis [onClick] schließt), Haken rechts */
fun AlertDialog.Builder.glassChoice(
    labels: Array<out CharSequence>, checked: Int, onClick: (DialogInterface, Int) -> Unit,
): AlertDialog.Builder {
    val adapter = MenuAdapter(context, labels.mapIndexed { i, l -> rowOf(i, l, false) }, checked)
    return setSingleChoiceItems(adapter, checked) { d, which ->
        adapter.checked = which
        adapter.notifyDataSetChanged()
        onClick(d, which)
    }
}
