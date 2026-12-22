package de.myiptv.tv.ui

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import de.myiptv.tv.ui.GlassToast as Toast
import androidx.appcompat.app.AlertDialog
import de.myiptv.tv.data.Downloads
import java.io.File

/**
 * Ordnerauswahl für die Fernbedienung: Speicher wählen, durch die Unterordner blättern,
 * bei Bedarf einen neuen Ordner anlegen und mit „Hier speichern“ bestätigen.
 *
 * Ersetzt die System-Ordnerauswahl (ACTION_OPEN_DOCUMENT_TREE), die auf vielen Android-TV-Geräten
 * fehlt. Funktioniert nur mit „Zugriff auf alle Dateien“ – sonst liefert [Downloads.storageRoots] nichts.
 */
class FolderChooser(
    private val context: Context,
    private val onChosen: (File) -> Unit,
) {
    private val roots = Downloads.storageRoots(context)

    /** Ordner direkt unter der Speicherwurzel, die man nicht als Ziel anbieten sollte. */
    private val hiddenAtRoot = setOf("android", "lost.dir", "system volume information")

    /** Startet im Ordner [start] (z. B. dem zuletzt gewählten), sonst bei der Speicherauswahl. */
    fun show(start: File? = null) {
        val root = start?.let { s -> roots.firstOrNull { Downloads.isInside(s, it.dir) } }
        if ((start != null) && (root != null) && start.isDirectory) showDir(start, root) else showRoots()
    }

    private fun showRoots() {
        if (roots.isEmpty()) {
            Toast.makeText(context, "Kein Speicher verfügbar", Toast.LENGTH_LONG).show()
            return
        }
        if (roots.size == 1) {
            showDir(roots[0].dir, roots[0])
            return
        }
        AlertDialog.Builder(context)
            .setTitle("Speicher wählen")
            .glassItems(roots.map { it.label }.toTypedArray<CharSequence>()) { _, which ->
                showDir(roots[which].dir, roots[which])
            }
            .setNegativeButton("Abbrechen", null)
            .show3d()
    }

    private fun showDir(dir: File, root: Downloads.Volume) {
        val atRoot = dir.absolutePath == root.dir.absolutePath
        val subDirs = (dir.listFiles() ?: emptyArray())
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .filterNot { atRoot && it.name.lowercase() in hiddenAtRoot }
            .sortedBy { it.name.lowercase() }

        val entries = ArrayList<CharSequence>()
        entries.add("✓ Hier speichern")
        entries.add("＋ Neuer Ordner …")
        val canGoUp = !atRoot || (roots.size > 1)
        if (canGoUp) entries.add(if (atRoot) "⬆ Anderer Speicher" else "⬆ Übergeordneter Ordner")
        val firstSub = entries.size
        subDirs.forEach { entries.add("▸ " + it.name) }

        AlertDialog.Builder(context)
            .setTitle(Downloads.describe(context, dir))
            .glassItems(entries.toTypedArray()) { _, which ->
                when {
                    which == 0 -> choose(dir, root)
                    which == 1 -> askNewFolder(dir, root)
                    which >= firstSub -> showDir(subDirs[which - firstSub], root)
                    atRoot -> showRoots()
                    else -> showDir(dir.parentFile ?: root.dir, root)
                }
            }
            .setNegativeButton("Abbrechen", null)
            .show3d()
    }

    private fun choose(dir: File, root: Downloads.Volume) {
        if (!dir.canWrite()) {
            Toast.makeText(context, "In diesen Ordner darf nicht geschrieben werden", Toast.LENGTH_LONG).show()
            showDir(dir, root)
            return
        }
        onChosen(dir)
    }

    private fun askNewFolder(parent: File, root: Downloads.Volume) {
        val input = EditText(context)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        input.hint = "Ordnername"
        val pad = (24 * context.resources.displayMetrics.density).toInt()
        val box = FrameLayout(context)
        box.setPadding(pad, pad / 2, pad, 0)
        box.addView(input)

        AlertDialog.Builder(context)
            .setTitle("Neuer Ordner in " + Downloads.describe(context, parent))
            .setView(box)
            .setPositiveButton("Anlegen") { _, _ ->
                val name = input.text.toString().replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
                val dir = File(parent, name)
                when {
                    name.isEmpty() || name.startsWith(".") -> {
                        Toast.makeText(context, "Ungültiger Name", Toast.LENGTH_SHORT).show()
                        showDir(parent, root)
                    }
                    dir.isDirectory || dir.mkdir() -> showDir(dir, root)
                    else -> {
                        Toast.makeText(context, "Ordner konnte nicht angelegt werden", Toast.LENGTH_LONG).show()
                        showDir(parent, root)
                    }
                }
            }
            .setNegativeButton("Abbrechen") { _, _ -> showDir(parent, root) }
            .show3d()
        input.requestFocus()
    }
}
