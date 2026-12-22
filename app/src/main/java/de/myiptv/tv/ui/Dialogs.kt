package de.myiptv.tv.ui

import androidx.appcompat.app.AlertDialog

/**
 * Dialog anzeigen – im 3D-Modus (Videobrille) VOR dem Anzeigen fertig aufgebaut und gleich als 3D-Fenster
 * eingerichtet (kein kurzes flaches Aufblitzen wie beim nachträglichen Umbauen). Ohne 3D wie `show()`.
 * Alle Menüs/Abfragen der App nutzen das statt `show()`.
 */
fun AlertDialog.show3d(): AlertDialog {
    // Menüzeilen ([MenuAdapter]): die blaue Fokusfläche liegt mit etwas Abstand im Menü statt bis an den Rand
    listView?.takeIf { it.adapter is MenuAdapter }?.apply {
        val pad = (8 * resources.displayMetrics.density).toInt()
        setPadding(pad, 0, pad, pad)
        clipToPadding = false
        divider = null
        setSelector(de.myiptv.tv.R.drawable.item_bg)
    }
    if (Stereo.enabled(context)) {
        create() // Inhalt aufbauen, ohne das Fenster schon zu zeigen
        Stereo.prepareDialog(this)
    }
    show()
    return this
}

fun AlertDialog.Builder.show3d(): AlertDialog = create().show3d()

/**
 * Zeigt den Dialog und legt den Fokus gleich auf die Hauptschaltfläche (z. B. „Schließen“, „Löschen“, „OK“),
 * damit ein Druck auf OK genügt. [which] wählt eine andere Schaltfläche, z. B. [AlertDialog.BUTTON_NEUTRAL].
 */
fun AlertDialog.Builder.showFocused(which: Int = AlertDialog.BUTTON_POSITIVE): AlertDialog {
    val dialog = show3d()
    dialog.getButton(which)?.requestFocus()
    return dialog
}
