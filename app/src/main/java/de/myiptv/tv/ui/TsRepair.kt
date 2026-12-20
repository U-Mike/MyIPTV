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
 * Läuft im Hintergrund (Gerät und WLAN bleiben wach), Fortschritt in „Downloads“.
 */
object TsRepair {
    private const val TAG = "MyIPTV-Rec"

    class Job(val path: String, val title: String) {
        /** false = prüft noch, true = schreibt */
        @Volatile var writing = false
        @Volatile var percent = 0
        @Volatile var cancel = false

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

    /** Aufnahme von [LiveRecorder]: .ts mit Datum/Uhrzeit am Ende des Titels, z. B. „ZDF – heute (15.12.2026, 19.00)“ */
    fun isRecording(file: File, title: String): Boolean =
        file.extension.equals("ts", ignoreCase = true) && RECORDING_TITLE.containsMatchIn(title)

    private val RECORDING_TITLE = Regex("""\((\d{2}\.\d{2}\.\d{4}, \d{2}\.\d{2})\)(?: \(\d+\))?$""")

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
                val plan = TsFix.analyze(io) { done, total ->
                    job.percent = if (total > 0) (done * 100 / total).toInt() else 0
                    !job.cancel
                }
                Log.i(TAG, "Reparatur „${job.title}“: ${plan.jumps} Zeitsprünge (${(System.currentTimeMillis() - started) / 1000} s geprüft)")
                if (!plan.needed()) {
                    "„$title“: Zeitstempel sind in Ordnung – nichts zu reparieren"
                } else {
                    job.writing = true
                    job.percent = 0
                    TsFix.apply(io, plan) { done, total ->
                        job.percent = if (total > 0) (done * 100 / total).toInt() else 0
                        !job.cancel
                    }
                    Log.i(TAG, "Reparatur „${job.title}“ fertig nach ${(System.currentTimeMillis() - started) / 1000} s")
                    "✔ „$title“ repariert – Länge und Spulen stimmen jetzt"
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Reparatur „${job.title}“: $e")
            if (job.cancel) "Reparatur von „$title“ abgebrochen – lässt sich jederzeit neu starten"
            else "Reparatur von „$title“ gescheitert: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            runCatching { if (wifi?.isHeld == true) wifi.release() }
            runCatching { if (wake.isHeld) wake.release() }
            jobs.remove(job.path)
            LiveRecorder.notifyChanged()
        }
        main.post { runCatching { GlassToast.makeText(app, msg, GlassToast.LENGTH_LONG).show() } }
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
