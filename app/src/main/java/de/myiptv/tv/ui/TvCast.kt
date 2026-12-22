package de.myiptv.tv.ui

import de.myiptv.tv.ui.GlassToast as Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import de.myiptv.tv.data.Dlna
import de.myiptv.tv.data.DlnaDevice
import de.myiptv.tv.data.MediaServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * „Auf Fernseher abspielen“: sucht DLNA-Fernseher im WLAN, schickt ihnen die Stream-Adresse
 * und zeigt eine kleine Fernbedienung (Pause/Weiter, Stopp).
 * Heruntergeladene Dateien (file://) werden über den [MediaServer] der App bereitgestellt.
 */
object TvCast {
    /** Zuletzt benutzter Fernseher – wird bei mehreren Treffern vorne einsortiert. */
    private var lastDevice: DlnaDevice? = null

    /**
     * DLNA nur auf dem Pocket TV anbieten (Nutzerwunsch) – erkannt am Google-TV-Startbildschirm, den nur er hat
     * (Fire TV: Amazon, Beamer: HTC-Startbildschirm).
     */
    fun available(c: android.content.Context): Boolean =
        runCatching { c.packageManager.getPackageInfo("com.google.android.apps.tv.launcherx", 0) }.isSuccess

    /**
     * @param url Stream-Adresse (http/https) oder file://-Adresse einer heruntergeladenen Datei
     * @param live true bei Live-TV (kein Spulen, keine Startposition)
     * @param startMs Position, ab der ein Film auf dem Fernseher weiterlaufen soll
     */
    fun cast(activity: AppCompatActivity, title: String, url: String, live: Boolean, startMs: Long = 0L) {
        if (url.isEmpty()) {
            Toast.makeText(activity, "Keine Adresse für diesen Eintrag", Toast.LENGTH_LONG).show()
            return
        }
        var job: Job? = null
        val searching = AlertDialog.Builder(activity)
            .setTitle("Auf Fernseher abspielen")
            .setMessage("Suche Fernseher im WLAN …")
            .setNegativeButton("Abbrechen") { _, _ -> job?.cancel() }
            .setOnCancelListener { job?.cancel() }
            .show3d()
        job = activity.lifecycleScope.launch {
            val devices = try {
                withContext(Dispatchers.IO) { Dlna.discover(activity) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            searching.dismiss()
            val sorted = devices.sortedByDescending { it.avTransportUrl == lastDevice?.avTransportUrl }
            when (sorted.size) {
                0 -> showNotFound(activity)
                1 -> start(activity, sorted[0], title, url, live, startMs)
                else -> AlertDialog.Builder(activity)
                    .setTitle("Fernseher wählen")
                    .glassItems(sorted.map { it.name }.toTypedArray<CharSequence>()) { _, which ->
                        start(activity, sorted[which], title, url, live, startMs)
                    }
                    .setNegativeButton("Abbrechen", null)
                    .show3d()
            }
        }
    }

    private fun showNotFound(activity: AppCompatActivity) {
        AlertDialog.Builder(activity)
            .setTitle("Kein Fernseher gefunden")
            .setMessage(
                "Bitte prüfen:\n\n" +
                    "• Der Fernseher ist eingeschaltet und im selben WLAN/Netzwerk.\n" +
                    "• Samsung: Einstellungen → Allgemein → Geräte-Manager (bzw. Externe Geräteverwaltung) → " +
                    "„Zugriffsbenachrichtigung“ an und das Gerät unter „Geräteliste“ nicht gesperrt.\n" +
                    "• Beim ersten Mal fragt der Fernseher, ob das Gerät zugreifen darf – mit „Zulassen“ bestätigen.",
            )
            .setPositiveButton("OK", null)
            .showFocused()
    }

    private fun start(
        activity: AppCompatActivity,
        device: DlnaDevice,
        title: String,
        url: String,
        live: Boolean,
        startMs: Long,
    ) {
        lastDevice = device
        val wait = AlertDialog.Builder(activity)
            .setTitle(device.name)
            .setMessage("Starte Wiedergabe …\n(Beim ersten Mal ggf. am Fernseher „Zulassen“ wählen.)")
            .setCancelable(false)
            .show3d()
        activity.lifecycleScope.launch {
            var playUrl = ""
            val error = try {
                withContext(Dispatchers.IO) {
                    val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
                    // Dateityp so benennen, wie das Gerät ihn selbst angibt (Samsung "video/x-mkv", LG …)
                    val mime = Dlna.mimeFor(ext, device)
                    val localIp = Dlna.localAddressFor(device)
                    playUrl = when {
                        url.startsWith("file:") -> {
                            val file = File(url.toUri().path ?: throw IllegalStateException("Ungültige Datei"))
                            MediaServer.urlFor(file, localIp, mime)
                        }
                        // HLS-Playlisten verweisen auf viele Einzelteile – die holt der Fernseher selbst
                        ext == "m3u8" -> url
                        // sonst über die App durchreichen (Token-Weiterleitungen, HEAD, Range)
                        else -> MediaServer.proxyUrlFor(url, ext, live, localIp, mime)
                    }
                    Dlna.play(device, playUrl, title, mime, seekable = !live)
                    waitUntilPlaying(device)
                    if (!live && (startMs > 10_000L)) seekWhenReady(device, startMs)
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            wait.dismiss()
            if (error != null) {
                AlertDialog.Builder(activity)
                    .setTitle("Wiedergabe auf „${device.name}“ fehlgeschlagen")
                    .setMessage(error)
                    .setPositiveButton("OK", null)
                    .showFocused()
            } else {
                showRemote(activity, device, title, playUrl)
            }
        }
    }

    /**
     * Wartet bis zu 20 Sekunden, bis der Fernseher wirklich spielt. Bricht er mit Fehler ab
     * (Samsung zeigt dann „Ein unerwarteter Fehler ist aufgetreten“), wird das hier gemeldet.
     */
    private suspend fun waitUntilPlaying(device: DlnaDevice) {
        repeat(20) {
            delay(1.seconds)
            val (state, error) = runCatching { Dlna.transportState(device) }.getOrNull() ?: return@repeat
            if (state == "PLAYING") return
            if (error || ((state == "STOPPED") && (it >= 3))) {
                throw IOException(
                    "Der Fernseher konnte das Video nicht abspielen.\n\n" +
                        "Meist unterstützt er das Format oder die Tonspur nicht (Samsung z. B. kein DTS-Ton). " +
                        "Probiere einen anderen Film oder Sender – oder spiele ihn direkt hier ab.",
                )
            }
        }
    }

    /** Spulen klappt erst, wenn der Fernseher wirklich spielt – daher einige Versuche. */
    private suspend fun seekWhenReady(device: DlnaDevice, positionMs: Long) {
        repeat(5) {
            if (runCatching { Dlna.seek(device, positionMs) }.isSuccess) return
            delay(2.seconds)
        }
    }

    private fun showRemote(activity: AppCompatActivity, device: DlnaDevice, title: String, playUrl: String) {
        var paused = false
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Läuft auf „${device.name}“")
            .setMessage(title)
            .setPositiveButton("Pause", null)
            .setNegativeButton("Stopp", null)
            .create()
        // kein Schließen-Knopf: Zurück schließt das Fenster, der Film läuft am Fernseher weiter
        dialog.show3d()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
        val pauseButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun command(action: (DlnaDevice) -> Unit, onSuccess: () -> Unit) {
            activity.lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { runCatching { action(device) } }
                result.onSuccess { onSuccess() }.onFailure {
                    Toast.makeText(activity, it.message ?: "Fernseher antwortet nicht", Toast.LENGTH_LONG).show()
                }
            }
        }
        // eigene Listener, damit der Dialog bei "Pause" offen bleibt
        pauseButton.setOnClickListener {
            command({ if (paused) Dlna.resume(it) else Dlna.pause(it) }) {
                paused = !paused
                pauseButton.text = if (paused) "Weiter" else "Pause"
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            command({ Dlna.stop(it) }) { dialog.dismiss() }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { dialog.dismiss() }

        // Fernseher beobachten: Ist der Film zu Ende, wurde am Fernseher gestoppt oder etwas anderes
        // gestartet, schließt sich das Fenster von selbst. Pause am Fernseher wird übernommen.
        val watcher = activity.lifecycleScope.launch {
            var stoppedPolls = 0
            var failedPolls = 0
            while (isActive) {
                delay(2.seconds)
                val info = withContext(Dispatchers.IO) {
                    runCatching { Dlna.transportState(device).first to Dlna.currentUri(device) }.getOrNull()
                }
                if (info == null) {
                    // Fernseher ausgeschaltet oder nicht mehr im Netz
                    if (++failedPolls >= 3) {
                        endRemote(activity, dialog, "„${device.name}“ ist nicht mehr erreichbar")
                        break
                    }
                    continue
                }
                failedPolls = 0
                val (state, uri) = info
                if (uri.isNotEmpty() && (uri != playUrl)) {
                    endRemote(activity, dialog, "Auf „${device.name}“ läuft jetzt etwas anderes")
                    break
                }
                // zweimal hintereinander prüfen – beim Spulen meldet mancher Fernseher kurz STOPPED
                stoppedPolls = if ((state == "STOPPED") || (state == "NO_MEDIA_PRESENT")) stoppedPolls + 1 else 0
                if (stoppedPolls >= 2) {
                    endRemote(activity, dialog, "Wiedergabe auf „${device.name}“ beendet")
                    break
                }
                val nowPaused = state == "PAUSED_PLAYBACK"
                if (nowPaused != paused) {
                    paused = nowPaused
                    pauseButton.text = if (paused) "Weiter" else "Pause"
                }
            }
        }
        dialog.setOnDismissListener { watcher.cancel() }
    }

    private fun endRemote(activity: AppCompatActivity, dialog: AlertDialog, message: String) {
        if (!dialog.isShowing) return
        dialog.dismiss()
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }
}
