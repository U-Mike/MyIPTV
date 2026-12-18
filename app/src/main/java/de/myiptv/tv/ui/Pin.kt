package de.myiptv.tv.ui

import android.app.Activity
import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import de.myiptv.tv.R
import de.myiptv.tv.ui.GlassToast as Toast
import androidx.appcompat.app.AlertDialog
import de.myiptv.tv.data.Store
import java.security.MessageDigest

/** 4-stelliger Code für den Erwachsenen-Ordner. Gespeichert wird nur eine Prüfsumme, nie der Code selbst. */
object Pin {
    private const val LENGTH = 4

    private fun hash(code: String): String =
        MessageDigest.getInstance("SHA-256").digest(("myiptv:$code").toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun isSet(c: Context): Boolean = Store.pinHash(c) != null

    fun matches(c: Context, code: String): Boolean = Store.pinHash(c) == hash(code)

    fun clear(c: Context) = Store.setPinHash(c, null)

    /**
     * Fragt vier Ziffern ab; sobald die vierte getippt ist, geht es ohne weiteren Tastendruck weiter.
     * Eigenes, kompaktes Zahlenfeld im Dialog (die System-Tastatur des Fire TV öffnet sich bildschirmfüllend und
     * ist viel zu groß – Nutzerwunsch: normale Größe, Zahlenfeld gleich sichtbar). Die Zifferntasten der
     * Fernbedienung gehen auch; Zurück löscht die letzte Ziffer, bei leerer Eingabe bricht es ab.
     */
    fun prompt(activity: Activity, title: String, onCancel: (() -> Unit)? = null, onCode: (String) -> Unit) {
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val code = StringBuilder()
        val dots = TextView(activity).apply {
            gravity = Gravity.CENTER
            textSize = 22f
            letterSpacing = 0.5f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, px(4), 0, px(12))
        }
        fun showDots() { dots.text = (0 until LENGTH).joinToString("") { if (it < code.length) "●" else "○" } }
        showDots()

        lateinit var dialog: AlertDialog
        var done = false
        fun type(d: Char) {
            if (done || code.length >= LENGTH) return
            code.append(d)
            showDots()
            if (code.length == LENGTH) {
                done = true
                dots.postDelayed({
                    dialog.dismiss()
                    onCode(code.toString())
                }, 150)
            }
        }
        fun erase() {
            if (code.isNotEmpty()) { code.setLength(code.length - 1); showDots() }
        }

        val grid = GridLayout(activity).apply {
            columnCount = 3
            useDefaultMargins = false
        }
        var first: View? = null
        // kein Schließen-Knopf (App-Regel) – abbrechen mit Zurück
        for (label in listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "⌫", "0")) {
            val b = Button(activity).apply {
                text = label
                textSize = 18f
                isAllCaps = false
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundResource(R.drawable.tile_bg)
                minWidth = 0
                minHeight = 0
                minimumWidth = 0
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    if (label == "⌫") erase() else type(label[0])
                }
            }
            grid.addView(b, GridLayout.LayoutParams().apply {
                width = px(64)
                height = px(44)
                setMargins(px(4), px(4), px(4), px(4))
            })
            if (label == "1") first = b
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(px(16), px(4), px(16), px(8))
            addView(dots, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(grid, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(box)
            .create()
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> { type('0' + (keyCode - KeyEvent.KEYCODE_0)); true }
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> { type('0' + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)); true }
                KeyEvent.KEYCODE_DEL -> { erase(); true }
                // Zurück: erst Ziffern löschen, bei leerer Eingabe schließen
                KeyEvent.KEYCODE_BACK -> if (code.isNotEmpty()) { erase(); true } else false
                else -> false
            }
        }
        // Zurück bei leerer Eingabe: einen Schritt zurück (vorige Abfrage bzw. Menü)
        dialog.setOnCancelListener { onCancel?.invoke() }
        // keine System-Tastatur
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        dialog.show3d()
        first?.requestFocus()
    }

    /**
     * Neuen Code festlegen: zweimal eingeben, damit ein Tippfehler den Ordner nicht aussperrt.
     * Zurück in der Wiederholung → erste Eingabe, in der ersten → [onCancel]. Stimmen sie nicht überein, beginnt
     * es von vorn.
     */
    fun setup(activity: Activity, onCancel: (() -> Unit)? = null, onDone: () -> Unit) {
        prompt(activity, "Neuen 4-stelligen Code festlegen", onCancel) { first ->
            prompt(activity, "Code zur Bestätigung wiederholen", { setup(activity, onCancel, onDone) }) { second ->
                if (first == second) {
                    Store.setPinHash(activity, hash(first))
                    Toast.makeText(activity, "Code gespeichert", Toast.LENGTH_SHORT).show()
                    onDone()
                } else {
                    Toast.makeText(activity, "Die beiden Eingaben stimmen nicht überein", Toast.LENGTH_LONG).show()
                    setup(activity, onCancel, onDone)
                }
            }
        }
    }

    /** Code abfragen und nur bei richtiger Eingabe weitermachen; falsch → noch einmal, Zurück → [onCancel]. */
    fun verify(activity: Activity, onCancel: (() -> Unit)? = null, onOk: () -> Unit) {
        prompt(activity, "Code eingeben", onCancel) { code ->
            if (matches(activity, code)) onOk()
            else {
                Toast.makeText(activity, "Falscher Code", Toast.LENGTH_SHORT).show()
                verify(activity, onCancel, onOk)
            }
        }
    }
}
