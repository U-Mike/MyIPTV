package de.myiptv.tv.ui

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import de.myiptv.tv.data.Nas
import de.myiptv.tv.data.Store
import de.myiptv.tv.data.StreamItem
import jcifs.smb.SmbRandomAccessFile
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/**
 * Reparatur vorhandener Aufnahmen mit springenden Zeitstempeln (Nutzer 20.12.2026: Aufnahme 5,4 GB, angeblich
 * 20 Std. lang, Spulen blieb hängen). Neue Aufnahmen schreibt [LiveRecorder] schon richtig ([TsFix.Stream]); ältere
 * werden hier an Ort und Stelle korrigiert: erst lesen und prüfen ([TsFix.analyze]), dann ab der ersten Sprungstelle
 * die Zeitstempel verschieben ([TsFix.apply]). Die Größe bleibt gleich; abgebrochen → einfach noch einmal starten.
 * Steckt der Ersatzfilm des Anbieters darin ([TsFix.Filler], Aufnahme vom 21.12.2026), muss etwas heraus: Dann entsteht
 * daneben eine bereinigte Datei, die erst am Ende den Platz der alten einnimmt.
 * Läuft im Hintergrund (Gerät und WLAN bleiben wach), Fortschritt in „Downloads“.
 */
object TsRepair {
    private const val TAG = "MyIPTV-Rec"

    class Job(val path: String, val title: String) {
        /** false = prüft noch, true = schreibt */
        @Volatile var writing = false
        @Volatile var percent = 0
        @Volatile var cancel = false

        /** wird neu geschrieben (Ersatzfilm entfernen) – [writing] ist dann auch gesetzt */
        @Volatile var copying = false

        val label: String get() = (if (writing) "🛠 Repariert " else "🛠 Prüft ") + "$percent %"
    }

    private val jobs = ConcurrentHashMap<String, Job>()
    private val main = Handler(Looper.getMainLooper())

    fun job(file: File): Job? = jobs[file.absolutePath]

    fun anyRunning(): Boolean = jobs.isNotEmpty()

    /** Datei eines Abspiel-Eintrags („file:“-Adresse), sonst null */
    fun fileOf(item: StreamItem): File? {
        if (!item.url.startsWith("file:")) return null
        return Uri.parse(item.url).path?.let { File(it) }
    }

    /**
     * Länge, die der Player meldet, ist für diese Aufnahme unmöglich (Zeitstempel springen): länger als die Sendung
     * samt Vor-/Nachlauf plus eine Stunde – ohne bekannte Sendezeit länger als 10 Stunden.
     */
    fun implausible(c: Context, title: String, durationMs: Long): Boolean {
        if (durationMs <= 0L) return false
        val info = Store.recordingInfo(c, title)
        val limit = if (info != null && info.end > info.start) {
            info.end - info.start + LiveRecorder.PRE_PAD_MS + LiveRecorder.POST_PAD_MS + 3600_000L
        } else {
            10 * 3600_000L
        }
        return durationMs > limit
    }

    /** Reparatur im Hintergrund starten; false = läuft schon */
    fun start(c: Context, file: File, title: String): Boolean {
        val app = c.applicationContext
        val job = Job(file.absolutePath, title)
        if (jobs.putIfAbsent(job.path, job) != null) return false
        Thread({ run(app, file, job) }, "Reparatur").start()
        LiveRecorder.notifyChanged()
        return true
    }

    private fun run(app: Context, file: File, job: Job) {
        val wake = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyIPTV:Reparatur").apply { setReferenceCounted(false); acquire(4 * 3600_000L) }
        @Suppress("DEPRECATION")
        val wifi = runCatching {
            (app.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MyIPTV:Reparatur").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        val title = de.myiptv.tv.data.Titles.clean(job.title)
        val msg = try {
            val started = System.currentTimeMillis()
            open(file).use { io ->
                val size = io.length()
                val report = TsFix.Report()
                val plan = TsFix.analyze(io, report) { done, total ->
                    job.percent = if (total > 0) (done * 100 / total).toInt() else 0
                    !job.cancel
                }
                Log.i(TAG, "Reparatur „${job.title}“: ${plan.jumps} Zeitsprünge (${(System.currentTimeMillis() - started) / 1000} s geprüft)")
                if (plan.rewrite) {
                    job.writing = true
                    job.copying = true
                    job.percent = 0
                    val again = TsFix.Report()
                    val removed = rewrite(app, file, io, job, again)
                    share(app, file, job, size = size, text = again.text())
                    Log.i(TAG, "Reparatur „${job.title}“: $removed Bytes Ersatzfilm entfernt, fertig nach ${(System.currentTimeMillis() - started) / 1000} s")
                    if (removed > 0) "✔ „$title“ repariert – der Ersatzfilm des Anbieters ist entfernt"
                    else "✔ „$title“ repariert – Bild und Ton haben jetzt durchgehend dieselbe Nummer"
                } else if (!plan.needed()) {
                    share(app, file, job, size = size, text = report.text())
                    if (report.formatChanges > 0) "„$title“: Das Bild- oder Tonformat wechselt mittendrin, das spielt der Player jetzt ab – nichts zu reparieren"
                    else "„$title“: Zeitstempel sind in Ordnung – nichts zu reparieren"
                } else {
                    job.writing = true
                    job.percent = 0
                    TsFix.apply(io, plan) { done, total ->
                        job.percent = if (total > 0) (done * 100 / total).toInt() else 0
                        !job.cancel
                    }
                    share(app, file, job, size = size, text = report.text())
                    Log.i(TAG, "Reparatur „${job.title}“ fertig nach ${(System.currentTimeMillis() - started) / 1000} s")
                    "✔ „$title“ repariert – Länge und Spulen stimmen jetzt"
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Reparatur „${job.title}“: $e")
            if (job.cancel) "Reparatur von „$title“ abgebrochen – lässt sich jederzeit neu starten"
            else "Reparatur von „$title“ gescheitert, die Aufnahme ist unverändert: " +
                (e as? Refused)?.message.let { it ?: if (Nas.isNas(file)) Nas.explain(e) else "Lesen oder Schreiben ging nicht." }
        } finally {
            runCatching { if (wifi?.isHeld == true) wifi.release() }
            runCatching { if (wake.isHeld) wake.release() }
            jobs.remove(job.path)
            LiveRecorder.notifyChanged()
        }
        main.post { runCatching { GlassToast.makeText(app, msg, GlassToast.LENGTH_LONG).show() } }
    }

    /**
     * Was in der Aufnahme auffiel (Zeiten, Formate – keine Inhalte), ins private Repo für geteilte Aufnahmen, wenn es
     * eingerichtet ist: So lässt sich ein Fehler auch ohne PC und ohne die Datei klären.
     */
    private fun share(app: Context, file: File, job: Job, size: Long, text: String) {
        Log.i(TAG, "Prüfbericht „${job.title}“:\n$text")
        runCatching { RecShare.putReport(app, file.name, "${job.title}\n$size Bytes\n$text") }
    }

    /** Grund, der so angezeigt werden darf */
    private class Refused(message: String) : java.io.IOException(message)

    /** Endung der bereinigten Datei, solange sie entsteht, und der alten, während sie ersetzt wird */
    private const val NEW = ".neu"
    private const val OLD = ".alt"
    private const val WRITE_TRIES = 6

    /** Aufnahme ohne Ersatzfilm neu schreiben und die alte Datei ersetzen; liefert die weggelassenen Bytes */
    private fun rewrite(app: Context, file: File, source: Io, job: Job, report: TsFix.Report): Long {
        val nas = Nas.isNas(file)
        val temp = File(file.path + NEW)
        val size = source.length()
        val free = if (nas) Nas.freeSpace(app) else file.parentFile?.usableSpace ?: -1L
        if (free in 0 until size + 200L * 1024 * 1024) {
            throw Refused("Dafür müssen vorübergehend ${size / 1_000_000_000 + 1} GB frei sein" + (if (nas) " (NAS)." else "."))
        }
        remove(temp)
        var removed = 0L
        var written = 0L
        try {
            // NAS kurz weg: neu verbinden und dasselbe Stück an derselben Stelle noch einmal
            Steady(file, source).use { input ->
                Steady(temp, null).use { output ->
                    removed = TsFix.rewrite(input, { b, n ->
                        output.write(written, b, 0, n)
                        written += n
                    }, report) { done, total ->
                        job.percent = if (total > 0) (done * 100 / total).toInt() else 0
                        !job.cancel
                    }
                }
            }
            if (written == 0L) throw Refused("Sie enthält nur den Ersatzfilm des Anbieters, keine Sendung.")
            val length = if (nas) Nas.length(temp.name) else temp.length()
            if (length != written) throw java.io.IOException("unvollständig: $length statt $written")
            // die alte Datei erst weglegen, dann die neue an ihre Stelle, dann die alte löschen
            val old = File(file.path + OLD)
            remove(old)
            move(file, old)
            try {
                move(temp, file)
            } catch (e: Exception) {
                runCatching { move(old, file) }
                throw e
            }
            runCatching { remove(old) }
        } catch (e: Exception) {
            runCatching { remove(temp) }
            throw e
        }
        // die gemerkte Stelle zählte den Ersatzfilm mit
        val item = StreamItem(de.myiptv.tv.data.Kind.MOVIE, file.absolutePath, job.title, url = Uri.fromFile(file).toString())
        Store.setPosition(app, null, item, 0L)
        Store.activeProfile(app)?.let { p ->
            if (Store.continueList(app, p).any { it.item.favKey == item.favKey }) Store.updateContinue(app, p, item, 0L, 0L)
        }
        return removed
    }

    private fun move(from: File, to: File) {
        if (Nas.isNas(from)) Nas.rename(from.name, to.name)
        else if (!from.renameTo(to)) throw java.io.IOException("Umbenennen ging nicht")
    }

    private fun remove(file: File) {
        if (!Nas.isNas(file)) file.delete()
        else if (Nas.length(file.name) >= 0) Nas.delete(file.name)
    }

    /**
     * Reste einer Reparatur, bei der das Gerät ausging: war die alte Datei gerade weggelegt, zurückholen; eine
     * halbfertige neue (seit 30 Minuten unverändert) löschen. Beim Lesen der NAS-Liste, nicht im Main-Thread.
     */
    fun tidy(list: List<Nas.Entry>) {
        val names = list.mapTo(HashSet()) { it.name }
        for (e in list) {
            val old = e.name.endsWith(".ts$OLD")
            if (!old && !e.name.endsWith(".ts$NEW")) continue
            val name = e.name.dropLast(if (old) OLD.length else NEW.length)
            if (jobs.containsKey(File(Nas.ROOT, name).absolutePath)) continue
            val copy = list.firstOrNull { it.name == name + NEW }
            // dort arbeitet vielleicht gerade ein anderes Gerät
            if (copy != null && System.currentTimeMillis() - copy.modified < 30 * 60_000L) continue
            runCatching {
                if (old && name !in names) Nas.rename(e.name, name) else Nas.delete(e.name)
                Log.i(TAG, "Rest einer Reparatur aufgeräumt: ${e.name}")
            }
        }
    }

    /** Datei, die nach einem Abriss der Verbindung (NAS) neu geöffnet wird */
    private class Steady(private val file: File, private var io: Io?) : Io {
        private fun <T> steady(block: (Io) -> T): T {
            var tries = 0
            while (true) {
                try {
                    val x = io ?: openOnce(file).also { io = it }
                    return block(x)
                } catch (e: java.io.IOException) {
                    if (++tries >= WRITE_TRIES) throw e
                    Log.w(TAG, "Reparatur: $tries. Fehlschlag, neuer Versuch: ${e.javaClass.simpleName}")
                    runCatching { io?.close() }
                    io = null
                    Thread.sleep(2000L * tries)
                    if (tries >= 2 && Nas.isNas(file)) Nas.reconnect()
                }
            }
        }

        override fun length(): Long = steady { it.length() }
        override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int = steady { it.read(pos, b, off, len) }
        override fun write(pos: Long, b: ByteArray, off: Int, len: Int) = steady { it.write(pos, b, off, len) }
        override fun close() {
            runCatching { io?.close() }
            io = null
        }
    }

    private interface Io : TsFix.RandomIo, Closeable

    /** öffnen; scheitert das (Datei noch vom Player geöffnet, NAS gerade weg), bis zu dreimal neu versuchen */
    private fun open(file: File): Io {
        var last: Exception? = null
        for (attempt in 0 until 3) {
            if (attempt > 0) Thread.sleep(3000L)
            try {
                return openOnce(file)
            } catch (e: Exception) {
                Log.w(TAG, "Reparatur: Öffnen gescheitert (${attempt + 1}.): ${e.message}")
                last = e
            }
        }
        throw last ?: java.io.IOException("Datei nicht zu öffnen")
    }

    private fun openOnce(file: File): Io =
        if (Nas.isNas(file)) {
            val sf = Nas.smbFile(file.name)
            val raf = try {
                SmbRandomAccessFile(sf, "rw")
            } catch (e: Exception) {
                runCatching { sf.close() }
                throw e
            }
            object : Io {
                override fun length(): Long = raf.length()
                override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int {
                    raf.seek(pos)
                    return raf.read(b, off, len)
                }
                override fun write(pos: Long, b: ByteArray, off: Int, len: Int) {
                    raf.seek(pos)
                    raf.write(b, off, len)
                }
                override fun close() {
                    runCatching { raf.close() }
                    runCatching { sf.close() }
                }
            }
        } else {
            val raf = RandomAccessFile(file, "rw")
            object : Io {
                override fun length(): Long = raf.length()
                override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int {
                    raf.seek(pos)
                    return raf.read(b, off, len)
                }
                override fun write(pos: Long, b: ByteArray, off: Int, len: Int) {
                    raf.seek(pos)
                    raf.write(b, off, len)
                }
                override fun close() = raf.close()
            }
        }
}
