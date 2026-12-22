package de.myiptv.tv.ui

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import de.myiptv.tv.ui.GlassToast as Toast

/**
 * Aufnahmegerät für den Sender [url] bestimmen und [then] mit Kennung und Name aufrufen – für Geräte, die nicht selbst
 * aufnehmen ([RecShare.Role.NONE]). Ist noch keines bekannt, erst nachsehen; gibt es mehrere, fragen; gibt es keines,
 * erklären, was zu tun ist.
 */
internal fun AppCompatActivity.withRecorder(url: String, then: (id: String, name: String) -> Unit) {
    val known = RecShare.targetsFor(this, url)
    if (known.isNotEmpty() || !RecShare.enabled(this)) {
        pickRecorder(known, then)
        return
    }
    Toast.makeText(this, "Suche das Aufnahmegerät …", Toast.LENGTH_SHORT).show()
    lifecycleScope.launch {
        withContext(Dispatchers.IO) { runCatching { RecShare.refresh(applicationContext, 0L, 5_000) } }
        if (!isFinishing) pickRecorder(RecShare.targetsFor(this@withRecorder, url), then)
    }
}

private fun AppCompatActivity.pickRecorder(list: List<Pair<String, String>>, then: (id: String, name: String) -> Unit) {
    when (list.size) {
        0 -> AlertDialog.Builder(this)
            .setTitle("Kein Aufnahmegerät gefunden")
            .setMessage(
                "Dieses Gerät ist nur zum Planen und Abspielen da, aufnehmen soll der Fire TV Stick 4K.\n\n" +
                    (if (!RecShare.enabled(this)) "Dafür muss auf beiden Geräten „Aufnahmen teilen“ eingerichtet sein."
                    else "Er ist hier noch nicht bekannt. Öffne dort einmal MyIPTV, mit derselben Playliste und mit " +
                        "„Aufnahmen teilen“." +
                        (RecShare.lastError?.let { "\n\nNachsehen ging gerade nicht: $it." } ?: "")) +
                    "\n\nWelches Gerät aufnimmt, stellst du unter Einstellungen → Aufnahmen teilen ein.",
            )
            .setPositiveButton("OK", null)
            .showFocused()
        1 -> then(list[0].first, list[0].second)
        else -> AlertDialog.Builder(this)
            .setTitle("Auf welchem Gerät aufnehmen?")
            .glassItems(list.map { it.second }.toTypedArray()) { _, i -> then(list[i].first, list[i].second) }
            .show3d()
    }
}

/** laufende Aufnahme eines anderen Geräts beenden lassen (es sieht alle 30 s nach) */
internal fun AppCompatActivity.stopForeign(f: RecShare.Entry) {
    Toast.makeText(this, "„${f.deviceName}“ wird gebeten, die Aufnahme zu beenden …", Toast.LENGTH_SHORT).show()
    lifecycleScope.launch {
        val ok = withContext(Dispatchers.IO) {
            runCatching { RecShare.answer(applicationContext, f, RecShare.STOP) }.getOrDefault(false)
        }
        Toast.makeText(
            this@stopForeign,
            if (ok) "⏹ „${f.deviceName}“ beendet die Aufnahme in der nächsten halben Minute"
            else "GitHub ist nicht erreichbar – „${f.deviceName}“ erfährt es nur über das Heimnetz",
            Toast.LENGTH_LONG,
        ).show()
    }
}
