package de.myiptv.tv.ui

import android.app.Activity
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import de.myiptv.tv.R

/**
 * Eigene Bildschirmtastatur im Glas-Look für den 3D-Modus (die System-Tastatur ist ein Android-Fenster und bliebe
 * flach). Öffnet sich mit OK auf einem Eingabefeld; jede Taste schreibt sofort ins Feld (Suche filtert beim
 * Tippen), „OK“ schließt und löst die Feld-Aktion aus (z. B. Suchen → zu den Treffern), Zurück schließt nur.
 * Als normaler Dialog – wird also wie alle Dialoge im 3D-Modus doppelt gezeichnet.
 */
object GlassKeyboard {
    private val ROWS = listOf(
        "1234567890",
        "qwertzuiopü",
        "asdfghjklöä",
        "yxcvbnmß.-",
    )

    /** alle Eingabefelder einer Seite auf die eigene Tastatur umstellen */
    fun hookAll(activity: Activity) {
        val root = activity.findViewById<View>(android.R.id.content) ?: return
        fun walk(v: View) {
            if (v is EditText) hook(activity, v)
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
    }

    private fun hook(activity: Activity, et: EditText) {
        et.showSoftInputOnFocus = false
        et.setOnClickListener { show(activity, et) }
    }

    fun show(activity: Activity, et: EditText) {
        val dp = activity.resources.displayMetrics.density
        fun px(v: Float) = (v * dp).toInt()
        val password = (et.inputType and InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD
        var shift = false
        val line = TextView(activity).apply {
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundResource(R.drawable.glass_panel)
            setPadding(px(12f), px(8f), px(12f), px(8f))
            gravity = Gravity.CENTER_VERTICAL
            minHeight = px(40f)
        }
        fun showLine() {
            val t = et.text?.toString().orEmpty()
            line.text = (if (password) "•".repeat(t.length) else t) + "▏"
            if (t.isEmpty() && !et.hint.isNullOrEmpty()) line.hint = et.hint
        }
        fun type(s: String) {
            et.text?.append(s)
            et.setSelection(et.text?.length ?: 0)
            showLine()
        }
        fun erase() {
            val e = et.text ?: return
            if (e.isNotEmpty()) e.delete(e.length - 1, e.length)
            showLine()
        }
        lateinit var dialog: AlertDialog
        val letterButtons = ArrayList<Button>()
        fun key(label: String, weight: Float = 1f, onClick: () -> Unit): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundResource(R.drawable.tile_bg)
            minWidth = 0
            minHeight = 0
            minimumWidth = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, px(40f), weight).apply { setMargins(px(2f), px(2f), px(2f), px(2f)) }
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12f), px(8f), px(12f), px(8f))
            addView(line, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8f) })
        }
        var first: View? = null
        for (row in ROWS) {
            val r = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (ch in row) {
                val b = key(ch.toString()) { type(if (shift) ch.uppercase() else ch.toString()) }
                letterButtons += b
                r.addView(b)
                if (first == null) first = b
            }
            box.addView(r, LinearLayout.LayoutParams(-1, -2))
        }
        val bottom = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        bottom.addView(key("⇧", 1.2f) {
            shift = !shift
            for (b in letterButtons) b.text = if (shift) b.text.toString().uppercase() else b.text.toString().lowercase()
        })
        bottom.addView(key("@") { type("@") })
        bottom.addView(key(":") { type(":") })
        bottom.addView(key("/") { type("/") })
        bottom.addView(key("Leerzeichen", 3.5f) { type(" ") })
        bottom.addView(key("⌫", 1.2f) { erase() })
        bottom.addView(key("OK", 1.6f) {
            dialog.dismiss()
            // Feld-Aktion wie bei der System-Tastatur (z. B. Suchen → Fokus zu den Treffern, Weiter → nächstes Feld)
            val action = et.imeOptions and EditorInfo.IME_MASK_ACTION
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) et.onEditorAction(action)
        })
        box.addView(bottom, LinearLayout.LayoutParams(-1, -2))
        showLine()
        dialog = AlertDialog.Builder(activity).setView(box).create()
        dialog.show3d()
        first?.requestFocus()
    }
}
