package de.myiptv.tv.data

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.SystemClock
import android.os.storage.StorageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import de.myiptv.tv.R
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** Warteschlange für Film-/Episoden-Downloads und die Ordner, in denen fertige Downloads liegen. */
object Downloads {
    enum class State { QUEUED, RUNNING, PAUSED, DONE, FAILED, CANCELLED }

    class Task(val name: String, val url: String, file: File) {
        /** Zieldatei; eine Live-Aufnahme wechselt beim Start auf das NAS, wenn es erreichbar ist */
        @Volatile var file: File = file
        @Volatile var done: Long = 0L
        @Volatile var total: Long = -1L
        @Volatile var state: State = State.QUEUED
        @Volatile var error: String = ""
        @Volatile var note: String = ""
        @Volatile var cancel: Boolean = false
        /** angehalten: Teil-Datei bleibt, [resume] setzt dort fort */
        @Volatile var pause: Boolean = false

        /** Live-Aufnahme: geplantes Ende (System.currentTimeMillis), 0 = normaler Download */
        @Volatile var recordUntil: Long = 0L

        /** Live-Aufnahme: Ausweichsender, von dem gerade aufgenommen wird; leer = vom gewählten */
        @Volatile var source: String = ""
        val isRecording: Boolean get() = recordUntil > 0L

        /** Profil, zu dem der Download bzw. die Aufnahme gehört ([de.myiptv.tv.ui.Owners]) */
        @Volatile var owner: String = ""
    }

    class Volume(val label: String, val dir: File)

    val tasks = CopyOnWriteArrayList<Task>()

    /** Vorhandene Ordner, die als Ziel in Frage kommen – in dieser Reihenfolge. */
    private val VIDEO_DIRS = listOf("Videos", "Video", "Movies", "Filme")
    private val VIDEO_EXT = setOf("mp4", "mkv", "avi", "ts", "mov", "m4v", "webm", "mpg", "mpeg", "wmv", "flv")

    /** true, wenn Android 11+ läuft und der Zugriff auf alle Dateien noch nicht erlaubt wurde. */
    fun needsAllFilesAccess(): Boolean =
        (Build.VERSION.SDK_INT >= 30) && !Environment.isExternalStorageManager()

    /**
     * Ordner, in denen fertige Downloads liegen können: der festgelegte Download-Ordner, vorhandene
     * Video-Ordner auf allen Speichern (ältere Downloads) und die App-eigenen Ordner. Legt nichts an.
     */
    private fun scanDirs(c: Context): List<File> {
        val out = LinkedHashMap<String, File>()
        chosenDir(c)?.let { out[it.absolutePath] = it }
        for (root in storageRoots(c)) findVideoDir(root.dir)?.let { out.getOrPut(it.absolutePath) { it } }
        for (v in appDirs(c)) out.getOrPut(v.dir.absolutePath) { v.dir }
        return out.values.toList()
    }

    /**
     * Wurzelverzeichnisse aller eingebundenen Speicher (interner Speicher, SD-Karte, USB).
     * Leer, solange der "Zugriff auf alle Dateien" fehlt – ohne ihn darf die App dort nicht schreiben.
     */
    fun storageRoots(c: Context): List<Volume> {
        val out = ArrayList<Volume>()
        if ((Build.VERSION.SDK_INT < 30) || needsAllFilesAccess()) return out
        try {
            val sm = c.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            for (v in sm.storageVolumes) {
                if (v.state != Environment.MEDIA_MOUNTED) continue
                val root = v.directory ?: continue
                val name = if (v.isPrimary) "Interner Speicher" else (v.getDescription(c) ?: "SD-Karte / USB")
                out.add(Volume(name, root))
            }
        } catch (_: Exception) {
            // dann eben keine Speicher
        }
        return out
    }

    /** Lesbare Bezeichnung eines Ordners, z. B. "SD-Karte – Ordner „Movies/Kinder“". */
    fun describe(c: Context, dir: File): String {
        if (Nas.isNas(dir)) return Nas.label(c)
        c.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.let { if (isInside(dir, it)) return "Interner Speicher" }
        val root = storageRoots(c).filter { isInside(dir, it.dir) }.maxByOrNull { it.dir.path.length }
            ?: return dir.absolutePath
        val rel = dir.absolutePath.removePrefix(root.dir.absolutePath).trim('/')
        return if (rel.isEmpty()) root.label else root.label + " – Ordner „" + rel + "“"
    }

    /** eingelegte SD-Karte (kein USB-Stick) oder null – der Beamer und die Fire TV Sticks haben keine */
    fun sdCard(c: Context): File? {
        val card = removable(c).firstOrNull { !it.second }?.first
        // merken: Nur auf Geräten, die schon einmal eine Karte hatten, ist „nicht eingelegt“ eine sinnvolle Angabe
        if (card != null && !Store.sdSeen(c)) Store.setSdSeen(c)
        return card
    }

    /** eingehängte Wechselspeicher: Ordner und ob es USB ist */
    private fun removable(c: Context): List<Pair<File, Boolean>> {
        if (Build.VERSION.SDK_INT < 24) return emptyList()
        return runCatching {
            val sm = c.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            sm.storageVolumes.filter { it.isRemovable && !it.isPrimary && it.state == Environment.MEDIA_MOUNTED }.mapNotNull { v ->
                val id = v.uuid ?: return@mapNotNull null
                val usb = v.getDescription(c).orEmpty().contains("usb", ignoreCase = true) || usbMounted(id)
                ((if (Build.VERSION.SDK_INT >= 30) v.directory else null) ?: File("/storage/$id")) to usb
            }
        }.getOrDefault(emptyList())
    }

    /** USB-Speicher mit eigenem Namen verrät sich nur am Laufwerk: Gerätenummer 8 = USB, 179 = Speicherkarte */
    private fun usbMounted(id: String): Boolean = runCatching {
        File("/proc/self/mounts").useLines { rows -> rows.any { it.contains(id) && it.contains("public:8,") } }
    }.getOrDefault(false)

    /** liegt der Ordner im Gerät selbst (nicht auf SD-Karte/USB)? */
    fun isInternal(dir: File): Boolean {
        val p = dir.absolutePath
        return !p.startsWith("/storage/") || p.startsWith("/storage/emulated") || p.startsWith("/storage/self")
    }

    /** „Gerätespeicher“, „SD-Karte“ oder „USB-Speicher“ – je nachdem, wo [dir] liegt */
    fun storageName(c: Context, dir: File): String = when {
        isInternal(dir) -> "Gerätespeicher"
        removable(c).any { (root, usb) -> usb && isInside(dir, root) } -> "USB-Speicher"
        else -> "SD-Karte"
    }

    fun isInside(dir: File, root: File): Boolean {
        val d = dir.absolutePath
        val r = root.absolutePath.trimEnd('/')
        return (d == r) || d.startsWith("$r/")
    }

    /**
     * Fire TV (keine SD-Karte, Android < 11 – dort gibt es keine Speicherauswahl): immer der App-Ordner im internen
     * Speicher, ohne Nachfrage. Achtung: Beim Deinstallieren der App löscht Android ihn mit.
     */
    fun fireTvDir(c: Context): File? {
        if (!Build.MANUFACTURER.equals("Amazon", ignoreCase = true)) return null
        return c.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.also { it.mkdirs() }
    }

    /** Der festgelegte Download-Ordner – nur, wenn er gerade erreichbar ist (SD-Karte eingelegt). */
    private fun chosenDir(c: Context): File? {
        val path = Store.downloadDir(c) ?: return null
        if (needsAllFilesAccess()) return null
        return File(path).takeIf { it.isDirectory }
    }

    /** Vorhandener Video-Ordner auf einem Speicher („Videos“, „Movies“ …) oder null. */
    private fun findVideoDir(root: File): File? {
        val children = root.listFiles() ?: return null
        for (wanted in VIDEO_DIRS) {
            children.firstOrNull { it.isDirectory && it.name.equals(wanted, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    private fun appDirs(c: Context): List<Volume> {
        val out = ArrayList<Volume>()
        val dirs: Array<File?> = c.getExternalFilesDirs(Environment.DIRECTORY_MOVIES)
        var removable = 0
        for (i in dirs.indices) {
            val d = dirs[i] ?: continue
            val mounted = try {
                Environment.getExternalStorageState(d) == Environment.MEDIA_MOUNTED
            } catch (_: Exception) {
                false
            }
            if (!mounted) continue
            d.mkdirs()
            val label = if (i == 0) "Interner Speicher (App-Ordner)" else {
                removable++
                "SD-Karte / USB $removable (App-Ordner)"
            }
            out.add(Volume(label, d))
        }
        return out
    }

    /** Fertige Videodateien in allen Download-Ordnern, alphabetisch je Ordner. Liest das Dateisystem – nicht im Main-Thread aufrufen. */
    fun files(c: Context): List<File> {
        val out = ArrayList<File>()
        for (dir in scanDirs(c)) {
            val list = dir.listFiles() ?: continue
            list.filter { it.isFile && it.extension.lowercase() in VIDEO_EXT }
                .sortedBy { it.name.lowercase() }
                .forEach { out.add(it) }
        }
        // NAS (nur wenn eingerichtet und erreichbar); halbfertige .part-Dateien fallen über die Endung heraus
        if (Nas.enabled(c)) {
            var list = Nas.list(c)
            if (list != null && list.any { it.name.endsWith(".ts.alt") || it.name.endsWith(".ts.neu") }) {
                de.myiptv.tv.ui.TsRepair.tidy(list)
                list = Nas.list(c) ?: list
            }
            // liegengebliebene Aufnahmen (NAS war beim Abschluss weg) fertig benennen – dann gleich mit anzeigen
            if (list != null && list.any { it.name.endsWith(".ts.part") }) {
                de.myiptv.tv.ui.LiveRecorder.recoverParts(c, list)
                list = Nas.list(c) ?: list
            }
            list?.filter { it.name.substringAfterLast('.', "").lowercase() in VIDEO_EXT }
                ?.sortedBy { it.name.lowercase() }
                ?.forEach { out.add(NasFile(it.name, it.size, it.modified)) }
        }
        return out
    }

    /** angefangene Teil-Datei eines verworfenen Downloads löschen (auch auf dem NAS) – nicht im Main-Thread */
    fun deletePart(task: Task) {
        val partName = task.file.name + ".part"
        if (Nas.isNas(task.file)) Nas.delete(partName) else File(task.file.parentFile, partName).delete()
    }

    /** Stellt einen Download in die Warteschlange; false, wenn dieselbe Adresse schon lädt. */
    fun enqueue(c: Context, name: String, url: String, dir: File): Boolean {
        val active = tasks.any { it.url == url && (it.state == State.QUEUED || it.state == State.RUNNING) }
        if (active) return false
        val rawExt = url.substringBefore('?').substringAfterLast('.', "")
        val ext = if (rawExt.length in 2..4 && rawExt.all { it.isLetterOrDigit() }) rawExt.lowercase() else "mp4"
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(120).ifBlank { "Film" }
        // Gibt es schon eine fertige Datei mit diesem Namen, bekommt die neue eine Nummer.
        var file = File(dir, "$safe.$ext")
        var n = 2
        // NAS: gegen die zuletzt gelesene Ordnerliste und laufende Downloads prüfen (kein Netz im Main-Thread)
        val nasNames = if (Nas.isNas(dir)) Nas.cachedNames() + tasks.map { it.file.name } else emptySet()
        fun taken(f: File) = if (Nas.isNas(dir)) f.name in nasNames else f.exists()
        while (taken(file)) {
            file = File(dir, "$safe ($n).$ext")
            n++
        }
        val owner = de.myiptv.tv.ui.Owners.active(c) ?: ""
        tasks.add(Task(name, url, file).also { it.owner = owner })
        de.myiptv.tv.ui.Owners.setFile(c, file, owner)
        start(c)
        return true
    }

    /** Angehaltenen oder fehlgeschlagenen Download fortsetzen (an der Teil-Datei). */
    fun resume(c: Context, task: Task) {
        if (task.state != State.PAUSED && task.state != State.FAILED && task.state != State.CANCELLED) return
        if (task.isRecording) return // eine Live-Aufnahme lässt sich nicht nachholen
        task.cancel = false
        task.pause = false
        task.error = ""
        task.state = State.QUEUED
        start(c)
    }

    /** Download anhalten: die Teil-Datei bleibt liegen. Ein wartender hält sofort an, ein laufender beim nächsten Block. */
    fun pause(task: Task) {
        if (task.isRecording) return
        task.pause = true
        if (task.state == State.QUEUED) task.state = State.PAUSED
    }

    /** Download abbrechen und aus der Liste nehmen; die Teil-Datei wird gelöscht. Nicht im Main-Thread nötig. */
    fun abort(task: Task) {
        tasks.remove(task)
        if (task.state == State.RUNNING) {
            task.cancel = true // der Dienst löscht die Teil-Datei selbst
        } else {
            task.cancel = true
            task.state = State.CANCELLED
            Thread { deletePart(task) }.start() // NAS: Netzzugriff
        }
    }

    private fun start(c: Context) {
        ContextCompat.startForegroundService(c, Intent(c, DownloadService::class.java))
    }
}

/** Vordergrund-Dienst, der die Warteschlange nacheinander abarbeitet – läuft auch, wenn die App im Hintergrund ist. */
class DownloadService : Service() {
    private val lock = Any()
    private var running = false
    private var lastStartId = 0

    private class NoSpaceException : IOException("Nicht genug freier Speicher")

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification("Download wird vorbereitet …", 0, 0), type)
        Nas.init(this)
        // nur ein Stream erlaubt: vor Aufnahmen (eigenen und denen anderer Geräte) anhalten, danach weiter
        de.myiptv.tv.ui.RecShare.start(this)
        de.myiptv.tv.ui.RecShare.guard(this)
        synchronized(lock) {
            lastStartId = startId
            if (!running) {
                running = true
                Thread { work() }.start()
            }
        }
        return START_NOT_STICKY
    }

    private fun work() {
        while (true) {
            val task = synchronized(lock) {
                val next = Downloads.tasks.firstOrNull { it.state == Downloads.State.QUEUED }
                if (next == null) running = false
                next
            } ?: break
            // braucht gerade/gleich eine Aufnahme die Verbindung: angehalten, der Wächter setzt ihn danach fort
            if (runCatching { de.myiptv.tv.ui.RecShare.holdIfNeeded(this, task) }.getOrDefault(false)) continue
            download(task)
        }
        stopSelfResult(lastStartId)
    }

    /**
     * Lädt mit Fortsetzen: Bricht die Verbindung ab, bleibt die .part-Datei liegen und der nächste
     * Versuch fordert per HTTP-Range nur den Rest an. Bis zu 5 Versuche ohne Fortschritt.
     */
    /** Ziel eines Downloads: Teil-Datei im lokalen Ordner oder auf dem NAS */
    private interface Target {
        /** Länge der Teil-Datei, 0 = keine */
        fun partLength(): Long
        fun open(append: Boolean): java.io.OutputStream
        /** Teil-Datei → fertige Datei */
        fun commit()
        fun deletePart()
        /** freier Platz, Long.MAX_VALUE = unbekannt */
        fun free(): Long
    }

    private class LocalTarget(val file: File) : Target {
        val part = File(file.parentFile, file.name + ".part")
        override fun partLength() = if (part.exists()) part.length() else 0L
        override fun open(append: Boolean) = FileOutputStream(part, append)
        override fun commit() {
            if (!part.renameTo(file)) throw IOException("Datei konnte nicht gespeichert werden")
        }
        override fun deletePart() {
            part.delete()
        }
        @SuppressLint("UsableSpace")
        override fun free() = file.parentFile?.usableSpace ?: Long.MAX_VALUE
    }

    private class NasTarget(val name: String) : Target {
        val part = "$name.part"
        override fun partLength() = Nas.length(part).coerceAtLeast(0L)
        override fun open(append: Boolean) = java.io.BufferedOutputStream(Nas.openOutput(part, append), 1024 * 1024)
        override fun commit() = Nas.rename(part, name)
        override fun deletePart() {
            Nas.delete(part)
        }
        override fun free() = Nas.freeSpace().takeIf { it >= 0 } ?: Long.MAX_VALUE
    }

    private fun download(task: Downloads.Task) {
        task.state = Downloads.State.RUNNING
        val part: Target = if (Nas.isNas(task.file)) NasTarget(task.file.name) else LocalTarget(task.file)
        var attempts = 0
        while (true) {
            val before = part.partLength()
            try {
                transfer(task, part)
                part.commit()
                task.note = ""
                task.state = Downloads.State.DONE
                return
            } catch (e: Exception) {
                if (task.cancel) {
                    part.deletePart()
                    task.state = Downloads.State.CANCELLED
                    return
                }
                if (task.pause) {
                    task.note = ""
                    task.state = Downloads.State.PAUSED
                    return
                }
                if (e is HttpStatusException && e.code == 416) part.deletePart() // Teil-Datei passt nicht zum Server
                val after = part.partLength()
                if (after > before) attempts = 0 // es ging voran – Zähler zurücksetzen
                attempts++
                if (attempts > MAX_ATTEMPTS || e is NoSpaceException) {
                    task.note = ""
                    task.error = e.message ?: e.javaClass.simpleName
                    task.state = Downloads.State.FAILED
                    return
                }
                task.note = "Verbindung unterbrochen – Versuch $attempts von $MAX_ATTEMPTS"
                try {
                    Thread.sleep(3000L * attempts)
                } catch (_: InterruptedException) {
                    // egal, gleich weiter
                }
            }
        }
    }

    // Grobe Platzprüfung vor dem Download; Cache-Freigabe über getAllocatableBytes() ist hier nicht nötig.
    private fun transfer(task: Downloads.Task, part: Target) {
        var offset = part.partLength()
        val headers = if (offset > 0) mapOf("Range" to "bytes=$offset-") else emptyMap()
        val conn = Http.open(task.url, headers)
        try {
            val append = offset > 0 && conn.responseCode == 206
            if (!append) offset = 0L // Server kann kein Fortsetzen: von vorn
            val length = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            task.total = if (length >= 0) offset + length else -1L
            task.done = offset
            val free = part.free()
            if (length > 0 && free < length + 50L * 1024 * 1024) throw NoSpaceException()
            conn.inputStream.use { input ->
                part.open(append).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var lastUpdate = 0L
                    while (true) {
                        if (task.cancel) throw IOException("Abgebrochen")
                        if (task.pause) throw IOException("Angehalten")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        task.done += n
                        task.note = ""
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUpdate > 1000) {
                            lastUpdate = now
                            updateNotification(task)
                        }
                    }
                }
            }
            if (task.total > 0 && task.done < task.total) throw IOException("Verbindung abgebrochen")
        } finally {
            conn.disconnect()
        }
    }

    private fun updateNotification(task: Downloads.Task) {
        val percent = if (task.total > 0) (task.done * 100 / task.total).toInt() else 0
        val n = notification(task.name, if (task.total > 0) 100 else 0, percent)
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, n)
        } catch (_: Exception) {
            // Benachrichtigung ist nur Beiwerk
        }
    }

    private fun notification(text: String, max: Int, progress: Int): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("MyIPTV – Download")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(max, progress, max == 0)
            .build()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 1
        private const val MAX_ATTEMPTS = 5
    }
}
