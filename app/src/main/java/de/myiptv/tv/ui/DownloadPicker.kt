package de.myiptv.tv.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.Formatter
import de.myiptv.tv.ui.GlassToast as Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import de.myiptv.tv.data.Downloads
import de.myiptv.tv.data.Http
import de.myiptv.tv.data.Nas
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.StreamItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Film bzw. Episode herunterladen – ohne Auswahl immer in den festgelegten Ordner (z. B. „Movies“ auf der SD-Karte).
 * Ist der Ordner nicht erreichbar (SD-Karte fehlt) oder reicht der Platz nicht, wird nichts gespeichert.
 */
object DownloadPicker {
    /** Etwas Luft lassen, damit der Speicher nicht randvoll wird. */
    private const val RESERVE_BYTES = 200L * 1024 * 1024

    // usableSpace reicht: die SD-Karte hat keinen vom System freiräumbaren Cache, und
    // getAllocatableBytes() braucht eine Volume-UUID.
    @SuppressLint("UsableSpace")
    fun start(a: AppCompatActivity, item: StreamItem, url: String) {
        if (!url.startsWith("http", ignoreCase = true)) {
            Toast.makeText(a, "Dieser Eintrag lässt sich nicht herunterladen", Toast.LENGTH_SHORT).show()
            return
        }
        // nur ein Stream gleichzeitig erlaubt – die Aufnahme braucht ihn
        LiveRecorder.active?.let {
            Toast.makeText(a, "Während einer Aufnahme ist kein Download möglich (nur ein Stream erlaubt)", Toast.LENGTH_LONG).show()
            return
        }
        if (Nas.enabled(a)) {
            startOnNas(a, item, url)
            return
        }
        withTargetDir(a, "Der Film wurde nicht gespeichert.") { dir -> checkSpaceAndEnqueue(a, item, url, dir) }
    }

    /**
     * NAS eingerichtet (nur auf diesem Gerät): dorthin laden. Ist es gerade nicht erreichbar, nachfragen, ob
     * stattdessen ins Gerät geladen werden soll.
     */
    private fun startOnNas(a: AppCompatActivity, item: StreamItem, url: String) {
        a.lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { Nas.list(a, force = true) != null }
            if (ok) {
                requestNotificationPermission(a)
                checkSpaceAndEnqueue(a, item, url, Nas.ROOT)
                return@launch
            }
            AlertDialog.Builder(a)
                .setTitle("NAS nicht erreichbar")
                .setMessage("${Nas.label(a)} antwortet nicht (ausgeschaltet oder im Ruhezustand?).\n\nStattdessen im Gerät speichern?")
                .setPositiveButton("Im Gerät speichern") { _, _ ->
                    withTargetDir(a, "Der Film wurde nicht gespeichert.") { dir -> checkSpaceAndEnqueue(a, item, url, dir) }
                }
                .setNegativeButton("Abbrechen", null)
                .showFocused(AlertDialog.BUTTON_NEGATIVE)
        }
    }

    /**
     * Download-Ordner ermitteln (Fire TV fest, sonst der gewählte; beim ersten Mal auswählen lassen) und [onDir]
     * damit aufrufen – nicht, wenn er gerade nicht erreichbar ist (dann Hinweis mit [notSaved]).
     */
    fun withTargetDir(a: AppCompatActivity, notSaved: String, onDir: (File) -> Unit) {
        Downloads.fireTvDir(a)?.let { fire ->
            if (Store.downloadDir(a) != fire.absolutePath) Store.setDownloadDir(a, fire.absolutePath)
        }
        val path = Store.downloadDir(a)
        if (path == null) {
            // noch nie festgelegt: einmalig den Ordner wählen lassen
            FolderChooser(a) { dir ->
                Store.setDownloadDir(a, dir.absolutePath)
                withTargetDir(a, notSaved, onDir)
            }.show(null)
            return
        }
        val dir = File(path)
        if (!dir.isDirectory || !dir.canWrite()) {
            showProblem(
                a, "Speicherort nicht verfügbar",
                "Der Download-Ordner ist nicht erreichbar:\n${Downloads.describe(a, dir)}\n\n" +
                    "Ist die SD-Karte eingelegt? $notSaved",
            )
            return
        }
        requestNotificationPermission(a)
        onDir(dir)
    }

    @SuppressLint("UsableSpace")
    private fun checkSpaceAndEnqueue(a: AppCompatActivity, item: StreamItem, url: String, dir: File) {
        a.lifecycleScope.launch {
            val size = withContext(Dispatchers.IO) { probeSize(url) }
            val free = if (Nas.isNas(dir)) {
                withContext(Dispatchers.IO) { Nas.freeSpace() }.takeIf { it >= 0 } ?: Long.MAX_VALUE
            } else dir.usableSpace
            // laufende Downloads in denselben Ordner brauchen ihren restlichen Platz auch noch
            val pending = Downloads.tasks
                .filter { it.file.parentFile?.absolutePath == dir.absolutePath && it.total > 0 }
                .filter { it.state == Downloads.State.QUEUED || it.state == Downloads.State.RUNNING }
                .sumOf { (it.total - it.done).coerceAtLeast(0L) }
            if (size > 0 && size + pending + RESERVE_BYTES > free) {
                showProblem(
                    a, "Nicht genug Speicherplatz",
                    "„${item.name}“ braucht ${Formatter.formatFileSize(a, size)}, frei sind nur " +
                        "${Formatter.formatFileSize(a, (free - pending).coerceAtLeast(0L))}" +
                        (if (pending > 0) " (abzüglich laufender Downloads)" else "") +
                        ".\n\nDer Film wurde nicht gespeichert.",
                )
                return@launch
            }
            enqueue(a, item, url, dir, size)
        }
    }

    private fun enqueue(a: AppCompatActivity, item: StreamItem, url: String, dir: File, size: Long) {
        requestNotificationPermission(a)
        val ok = Downloads.enqueue(a, item.name, url, dir)
        // Plakat merken, damit der Film in „Downloads“ mit Bild erscheint
        Store.setDownloadIcon(a, item.name, item.icon)
        // Originaltitel merken – im Dateinamen müssen z. B. „???“ zu „___“ werden
        Store.setDownloadTitle(a, item.name)
        // Film oder Folge – für die Kategorien in „Downloads“
        Store.setDownloadKind(a, item.name, item.kind.name)
        val sizeText = if (size > 0) " (" + Formatter.formatFileSize(a, size) + ")" else ""
        Toast.makeText(
            a,
            if (ok) "Download gestartet$sizeText – ${Downloads.describe(a, dir)}"
            else "Dieser Download läuft bereits",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun showProblem(a: AppCompatActivity, title: String, message: String) {
        AlertDialog.Builder(a)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .showFocused()
    }

    /** Dateigröße per 1-Byte-Anfrage; -1 wenn der Anbieter sie nicht verrät (dann wird ohne Prüfung geladen). */
    fun probeSize(url: String): Long = try {
        val conn = Http.open(url, mapOf("Range" to "bytes=0-0"))
        try {
            if (conn.responseCode == 206) {
                conn.getHeaderField("Content-Range")?.substringAfter('/', "")?.toLongOrNull() ?: -1L
            } else {
                conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            }
        } finally {
            conn.disconnect()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        -1L
    }

    @SuppressLint("InlinedApi")
    private fun requestNotificationPermission(a: AppCompatActivity) {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(a, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            ActivityCompat.requestPermissions(a, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
