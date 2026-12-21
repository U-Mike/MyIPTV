package de.myiptv.tv.data

import android.content.Context
import android.util.Log
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtStatus
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbException
import jcifs.smb.SmbFile
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Properties

/**
 * Download-Speicher auf einem NAS (Windows-Dateifreigabe, SMB2/3) – eingerichtet je Gerät (eigene Prefs-Datei
 * „nas“: wird weder abgeglichen noch in die Sicherung geschrieben; Passwort per [Crypto] verschlüsselt).
 *
 * Damit der übrige Download-Code (Dateien, Fortschritt, Wiedergabestelle, „file:“-Prüfungen) unverändert bleibt,
 * erscheinen NAS-Dateien als Schein-Pfade unter [ROOT] („/~nas/Film.mkv“, Adresse „file:///~nas/Film.mkv“).
 * Der Player liest sie über [de.myiptv.tv.ui.NasDataSource], [NasFile] liefert Größe/Datum aus der Ordnerliste.
 * Alle Funktionen mit Netzzugriff nicht im Main-Thread aufrufen.
 */
object Nas {
    private const val TAG = "MyIPTV-Nas"
    const val PREFIX = "/~nas/"
    val ROOT = File("/~nas")

    /** so lange gilt die Ordnerliste (die Downloads-Seite fragt alle 1–5 s) */
    private const val LIST_MAX_AGE_MS = 10_000L

    class Config(val host: String, val share: String, val folder: String, val user: String, val password: String) {
        /** z. B. „\\192.168.178.50\home\FireTV4K“ */
        val label: String get() = "\\\\" + host + "\\" + share + (if (folder.isNotEmpty()) "\\" + folder.replace('/', '\\') else "")
    }

    class Entry(val name: String, val size: Long, val modified: Long)

    @Volatile private var app: Context? = null
    @Volatile private var ctx: Pair<String, CIFSContext>? = null
    @Volatile private var cache: List<Entry>? = null
    @Volatile private var cacheTime = 0L
    /** freier Platz auf dem NAS, -1 = unbekannt */
    @Volatile var freeBytes = -1L
        private set
    /** letzter Zugriff gescheitert (für die Anzeige „NAS nicht erreichbar“) */
    @Volatile var unreachable = false
        private set

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("nas", Context.MODE_PRIVATE)

    /** gespeicherte Einstellungen (auch wenn ausgeschaltet) – zum Vorbelegen des Formulars */
    fun stored(c: Context): Config? {
        val p = prefs(c)
        val host = p.getString("host", null) ?: return null
        val pass = p.getString("pass", null)?.let { Crypto.decrypt(it) } ?: ""
        return Config(host, p.getString("share", "") ?: "", p.getString("folder", "") ?: "", p.getString("user", "") ?: "", pass)
    }

    fun enabled(c: Context): Boolean = prefs(c).getBoolean("enabled", false) && prefs(c).contains("host")

    /** Einstellungen nur innerhalb dieses Geräts speichern */
    fun save(c: Context, cfg: Config, enabled: Boolean) {
        prefs(c).edit()
            .putBoolean("enabled", enabled)
            .putString("host", cfg.host)
            .putString("share", cfg.share)
            .putString("folder", cfg.folder)
            .putString("user", cfg.user)
            .putString("pass", Crypto.encrypt(cfg.password) ?: "")
            .apply()
        resetConnections()
        invalidate()
    }

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("enabled", on).apply()
        invalidate()
    }

    fun config(c: Context): Config? = if (enabled(c)) stored(c) else null

    /** App-Kontext merken (Player/Download-Dienst können ohne vorherige Ordnerliste starten) */
    fun init(c: Context) {
        if (app == null) app = c.applicationContext
    }

    fun isNas(file: File): Boolean = file.path.startsWith(PREFIX) || file.path == ROOT.path

    /** Pfad einer „file:“-Adresse (Uri.path) */
    fun isNasPath(path: String?): Boolean = path != null && path.startsWith(PREFIX)

    fun label(c: Context): String = "NAS " + (stored(c)?.label ?: "")

    fun invalidate() {
        synchronized(this) {
            generation++
            cache = null
            cacheTime = 0L
        }
    }

    /** zählt bei jeder Änderung hoch; eine Listenabfrage, die davor begann, wird nicht gemerkt */
    @Volatile private var generation = 0

    private fun context(cfg: Config): CIFSContext {
        val key = cfg.host + "|" + cfg.user + "|" + cfg.password.hashCode()
        ctx?.let { if (it.first == key) return it.second }
        val props = Properties().apply {
            setProperty("jcifs.smb.client.minVersion", "SMB202")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            setProperty("jcifs.smb.client.dfs.disabled", "true")
            setProperty("jcifs.resolveOrder", "DNS")
            setProperty("jcifs.smb.client.responseTimeout", "20000")
            setProperty("jcifs.smb.client.soTimeout", "30000")
            setProperty("jcifs.smb.client.connTimeout", "8000")
        }
        val base = BaseContext(PropertyConfiguration(props))
        val c = base.withCredentials(NtlmPasswordAuthenticator(null, cfg.user, cfg.password))
        ctx = key to c
        return c
    }

    private fun dirUrl(cfg: Config): String {
        val folder = cfg.folder.trim('/', '\\').replace('\\', '/')
        return "smb://" + cfg.host + "/" + cfg.share.trim('/', '\\') + "/" + (if (folder.isEmpty()) "" else "$folder/")
    }

    private fun dir(cfg: Config): SmbFile = SmbFile(dirUrl(cfg), context(cfg))

    private fun requireConfig(): Config =
        app?.let { config(it) } ?: throw IOException("NAS nicht eingerichtet")

    /** Datei (oder Teil-Datei) im NAS-Ordner */
    fun smbFile(name: String): SmbFile = SmbFile(dir(requireConfig()), name)

    /**
     * Zugang prüfen: anmelden, Ordner anlegen falls nötig, Schreiben testen. Liefert null bei Erfolg, sonst
     * eine lesbare Fehlermeldung.
     */
    fun test(c: Context, cfg: Config): String? = try {
        app = c.applicationContext
        resetConnections()
        val d = dir(cfg)
        if (!d.exists()) d.mkdirs()
        val probe = SmbFile(d, ".myiptv-test")
        probe.openOutputStream(false).use { it.write(1) }
        probe.delete()
        null
    } catch (e: Exception) {
        Log.w(TAG, "Test gescheitert", e)
        val msg = (e.message ?: e.javaClass.simpleName)
        when {
            msg.contains("Logon failure", true) || msg.contains("LOGON_FAILURE", true) -> "Benutzername oder Passwort falsch"
            msg.contains("BAD_NETWORK_NAME", true) || msg.contains("network name cannot be found", true) -> "Freigabe „${cfg.share}“ gibt es nicht"
            msg.contains("ACCESS_DENIED", true) || msg.contains("Access is denied", true) -> "Kein Schreibrecht im Ordner"
            msg.contains("Failed to connect", true) || msg.contains("timed out", true) -> "NAS ${cfg.host} nicht erreichbar"
            else -> msg
        }
    }

    /** Warum das Schreiben auf dem NAS nicht ging, in Worten (für die Meldung einer gescheiterten Aufnahme) */
    fun explain(e: Throwable?): String {
        var x = e
        while (x != null) {
            val msg = x.message ?: ""
            when {
                x is SmbException && x.ntStatus == STATUS_DISK_FULL -> return "Der Speicher auf dem NAS ist voll."
                msg.contains("Logon failure", true) || msg.contains("LOGON_FAILURE", true) ->
                    return "Das NAS lehnt Benutzername oder Passwort ab."
                msg.contains("BAD_NETWORK_NAME", true) || msg.contains("network name cannot be found", true) ->
                    return "Die Freigabe auf dem NAS gibt es nicht."
                msg.contains("ACCESS_DENIED", true) || msg.contains("Access is denied", true) ->
                    return "Auf dem NAS fehlt das Schreibrecht im Ordner."
            }
            x = x.cause.takeIf { it !== x }
        }
        return "Das NAS war nicht erreichbar."
    }

    /** STATUS_DISK_FULL (kennt jcifs nicht mit Namen) */
    private const val STATUS_DISK_FULL = 0xC000007F.toInt()

    /** Ordnerinhalt (zwischengespeichert), null = NAS nicht erreichbar/nicht eingerichtet */
    fun list(c: Context, force: Boolean = false): List<Entry>? {
        app = c.applicationContext
        val cfg = config(c) ?: return null
        val now = System.currentTimeMillis()
        if (!force) cache?.let { if (now - cacheTime < LIST_MAX_AGE_MS) return it }
        val gen = generation
        return try {
            val d = dir(cfg)
            val out = d.listFiles().filter { !it.isDirectory }.map { Entry(it.name, it.length(), it.lastModified()) }
            freeBytes = runCatching { d.diskFreeSpace }.getOrDefault(-1L)
            val fresh = synchronized(this) {
                // inzwischen gelöscht/umbenannt → diese Liste ist veraltet, nicht merken
                (gen == generation).also { if (it) { cache = out; cacheTime = now } }
            }
            if (!fresh) return list(c, force = true)
            unreachable = false
            out
        } catch (e: Exception) {
            Log.w(TAG, "Liste gescheitert: ${e.message}")
            unreachable = true
            cache = null
            null
        }
    }

    /** zuletzt bekannte Dateinamen (ohne Netz) */
    fun cachedNames(): Set<String> = cache?.mapTo(HashSet()) { it.name } ?: emptySet()

    /** false nur, wenn die zuletzt gelesene Ordnerliste die Datei nicht enthält (ohne Liste: vielleicht) */
    fun mayExist(name: String): Boolean = cache?.any { it.name == name } ?: true

    fun length(name: String): Long = try {
        smbFile(name).use { if (it.exists()) it.length() else -1L }
    } catch (_: Exception) {
        -1L
    }

    /**
     * Löscht und prüft danach mit frischer Abfrage, ob die Datei wirklich weg ist (bis zu 4 Versuche): Ein noch
     * offener Lesezugriff lässt die Datei auf dem NAS als „Löschen ausstehend“ stehen, ein abgerissene
     * Verbindung wirft beim ersten Versuch. Erfolg = Datei nicht mehr vorhanden.
     */
    fun delete(name: String): Boolean {
        var last: Exception? = null
        for (attempt in 0 until 4) {
            if (attempt > 0) {
                // Datei noch da oder „Zugriff verweigert“: meist hält die App selbst noch einen alten Zugriff
                // (Test 16.12.2026: Film verschwand erst beim Neustart der App). Alle eigenen Verbindungen
                // schließen – das NAS gibt dann deren Zugriffe frei und führt ein vorgemerktes Löschen aus.
                // Laufende Aufnahme/Download verbinden sich selbst neu.
                resetConnections()
                Thread.sleep(700L * attempt)
            }
            try {
                smbFile(name).use { f ->
                    try {
                        f.delete()
                    } catch (e: SmbException) {
                        if (isNotFound(e)) return@use
                        val attrs = runCatching { "0x" + Integer.toHexString(f.attributes) }.getOrDefault("?")
                        Log.w(TAG, "Löschen: Status 0x${Integer.toHexString(e.ntStatus)}, Attribute $attrs: $name")
                        if (e.ntStatus != NtStatus.NT_STATUS_ACCESS_DENIED) throw e
                        // schreibgeschützt? Schutz aufheben und noch einmal
                        f.setReadWrite()
                        f.delete()
                    }
                }
                val gone = smbFile(name).use { !it.exists() }
                dropFromCache(name)
                if (gone) {
                    Log.i(TAG, "Gelöscht: $name")
                    return true
                }
                Log.w(TAG, "Noch vorhanden nach Löschen (Versuch ${attempt + 1}): $name")
                last = null
            } catch (e: Exception) {
                Log.w(TAG, "Löschen gescheitert (Versuch ${attempt + 1}): $name – ${e.message}")
                last = e
            }
        }
        invalidate()
        return false
    }

    /**
     * Neu verbinden (Aufnahme: Schreiben scheitert wiederholt) – nach Standby des Geräts oder Ruhezustand des NAS
     * sind die alten Verbindungen oft tot, ohne dass es jemand merkt.
     */
    fun reconnect() = resetConnections()

    /** alle Verbindungen dieses Zugangs schließen; die nächste Abfrage baut neu auf */
    private fun resetConnections() {
        val old = ctx ?: return
        ctx = null
        Log.i(TAG, "NAS-Verbindungen werden neu aufgebaut")
        runCatching { old.second.close() }
    }

    private fun isNotFound(e: SmbException): Boolean =
        e.ntStatus == NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND || e.ntStatus == NtStatus.NT_STATUS_OBJECT_PATH_NOT_FOUND ||
            e.ntStatus == NtStatus.NT_STATUS_NO_SUCH_FILE

    /** gelöschte Datei sofort aus der Liste nehmen und laufende ältere Listenabfragen verwerfen */
    private fun dropFromCache(name: String) {
        synchronized(this) {
            generation++
            cache = cache?.filter { it.name != name }
        }
    }

    /**
     * Schreiben mit voller Freigabe (Lesen/Schreiben/Löschen): jcifs öffnet sonst nur mit „andere dürfen lesen“.
     * Reißt die Verbindung ab, bleibt der alte Zugriff auf dem NAS eine Weile offen – mit der engen Freigabe
     * sperrte er das Wiederöffnen („being used by another process“) bis zum Ende der Aufnahme.
     */
    fun openOutput(name: String, append: Boolean): OutputStream = smbFile(name).openOutputStream(append, SHARE_ALL)

    private const val SHARE_ALL = 7 // FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE

    fun rename(from: String, to: String) {
        smbFile(from).use { src -> smbFile(to).use { dst -> src.renameTo(dst) } }
        invalidate()
    }

    fun freeSpace(c: Context): Long {
        init(c)
        return freeSpace()
    }

    fun freeSpace(): Long = try {
        dir(requireConfig()).use { it.diskFreeSpace }.also { freeBytes = it }
    } catch (_: Exception) {
        -1L
    }
}

/** Datei auf dem NAS als Schein-[File]: Größe/Datum aus der Ordnerliste, [delete] löscht auf dem NAS (nicht im Main-Thread). */
class NasFile(name: String, private val size: Long, private val modified: Long) : File(Nas.ROOT, name) {
    override fun length(): Long = size
    override fun lastModified(): Long = modified
    override fun isFile(): Boolean = true
    override fun exists(): Boolean = true
    override fun delete(): Boolean = Nas.delete(name)
}
