package de.myiptv.tv.ui

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.pm.PackageInfoCompat
import de.myiptv.tv.data.Http
import de.myiptv.tv.ui.GlassToast as Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Updates ohne PC (seit 18.12.2026): GitHub baut bei jeder Änderung auf `main` eine signierte APK
 * (`.github/workflows/build.yml`) und legt sie mit `version.json` als neuestes Release ab. Die Startseite fragt
 * beim Öffnen nach (höchstens alle [CHECK_EVERY_MS]), außerdem Einstellungen → „Nach Updates suchen“. Ist die
 * Version neuer, lädt die App die APK und übergibt sie dem PackageInstaller; Android zeigt dann seine Bestätigung
 * (eine Taste; ab Android 12 kann sie bei einem Selbst-Update entfallen). Signiert mit demselben Schlüssel wie die
 * PC-Builds → echtes Update: Einstellungen, Favoriten und per adb gesetzte Rechte bleiben erhalten.
 */
object AppUpdate {
    private const val INFO_URL = "https://github.com/U-Mike/MyIPTV/releases/latest/download/version.json"
    private const val CHECK_EVERY_MS = 6L * 60 * 60 * 1000
    private const val ACTION_STATUS = "de.myiptv.tv.action.UPDATE_STATUS"
    private const val DIR = "update"
    /** so lange nach dem Start einer Installation gilt „App ersetzt“ als unser Update (→ wieder öffnen) */
    private const val RELAUNCH_WINDOW_MS = 15L * 60 * 1000

    class Info(val code: Long, val name: String, val apk: String, val notes: String)

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("update", Context.MODE_PRIVATE)

    fun installedCode(c: Context): Long =
        PackageInfoCompat.getLongVersionCode(c.packageManager.getPackageInfo(c.packageName, 0))

    fun installedName(c: Context): String =
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "?"

    /** automatische Prüfung fällig? (Startseite, höchstens alle 6 Stunden) */
    fun checkDue(c: Context): Boolean =
        System.currentTimeMillis() - prefs(c).getLong("checked", 0L) > CHECK_EVERY_MS

    /** Angebot konnte nicht gezeigt werden (Menü offen, Ruheansicht …): beim nächsten Öffnen erneut fragen */
    fun recheckSoon(c: Context) = prefs(c).edit().remove("checked").apply()

    /** neueste Version auf GitHub; null = noch kein Release oder kein Netz */
    suspend fun fetch(c: Context): Info? = withContext(Dispatchers.IO) {
        try {
            val o = JSONObject(Http.getString(INFO_URL))
            prefs(c).edit().putLong("checked", System.currentTimeMillis()).apply()
            Info(
                code = o.getLong("versionCode"),
                name = o.optString("versionName"),
                apk = o.getString("apk"),
                notes = o.optString("notes").trim(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** APK in den Cache-Ordner laden, [progress] bekommt 0–100 (im Hauptthread) */
    suspend fun download(c: Context, info: Info, progress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(c.cacheDir, DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "MyIPTV-${info.code}.apk")
        val conn = Http.open(info.apk)
        try {
            // contentLengthLong erst ab Android 7 – die APK ist weit unter 2 GB
            val total = conn.contentLength.toLong()
            var done = 0L
            var last = -1
            conn.inputStream.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != last) {
                                last = pct
                                withContext(Dispatchers.Main) { progress(pct) }
                            }
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("Download unvollständig")
        } catch (e: Exception) {
            target.delete()
            throw e
        } finally {
            conn.disconnect()
        }
        target
    }

    /** darf MyIPTV Pakete installieren? Android 8+: je App erlauben; davor gilt „Apps unbekannter Herkunft“ */
    fun canInstall(c: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || c.packageManager.canRequestPackageInstalls()

    /** öffnet die Einstellung „Unbekannte Apps installieren“ für MyIPTV; false = gibt es auf dem Gerät nicht */
    fun openInstallPermission(c: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val tries = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.packageName)),
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
        )
        return tries.any { runCatching { c.startActivity(it) }.isSuccess }
    }

    /** übergibt die APK dem System-Installer (blockiert kurz – im Hintergrund aufrufen); Ergebnis: [StatusReceiver] */
    fun install(c: Context, apk: File) {
        val installer = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        params.setSize(apk.length())
        // Android 12+: Selbst-Update ohne Rückfrage, wenn das System es zulässt (sonst fragt es wie gewohnt)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("MyIPTV.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(c, StatusReceiver::class.java).setAction(ACTION_STATUS)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(c, id, intent, flags)
            prefs(c).edit().putLong("installing", System.currentTimeMillis()).apply()
            session.commit(pending.intentSender)
        }
    }

    /** Antwort des Installers: Android-Bestätigung zeigen oder Fehler melden */
    class StatusReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirm) }
                }
                // MyIPTV wird gerade ersetzt – ReplacedReceiver öffnet die neue Version
                PackageInstaller.STATUS_SUCCESS -> Unit
                // „Abbrechen“ in der Android-Bestätigung: nichts melden
                PackageInstaller.STATUS_FAILURE_ABORTED -> prefs(context).edit().remove("installing").apply()
                else -> {
                    prefs(context).edit().remove("installing").apply()
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    Toast.makeText(
                        context,
                        "Update fehlgeschlagen (Fehler $status)" + (msg?.let { ": $it" } ?: ""),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    /** nach dem eigenen Update: geladene APK löschen und MyIPTV wieder öffnen */
    class ReplacedReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
            File(context.cacheDir, DIR).listFiles()?.forEach { it.delete() }
            val started = prefs(context).getLong("installing", 0L)
            prefs(context).edit().remove("installing").apply()
            if (System.currentTimeMillis() - started > RELAUNCH_WINDOW_MS) return
            runCatching {
                context.startActivity(
                    Intent(context, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}
