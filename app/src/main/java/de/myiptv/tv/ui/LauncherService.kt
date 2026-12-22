package de.myiptv.tv.ui

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

/**
 * Macht MyIPTV zum Startbildschirm, obwohl Pocket TV (Google TV) und Fire TV (Amazon) ihren eigenen fest vorgeben
 * (abschalten lässt er sich nicht). Als Bedienungshilfe-Dienst:
 *  - Home-Taste: öffnet MyIPTV statt des System-Startbildschirms
 *  - der System-Startbildschirm erscheint (nach dem Einschalten, nach dem Beenden einer App): sofort MyIPTV
 *    nach vorn holen
 *  - Home lang drücken oder die freie Taste (Pocket TV, meldet sich als COPY): zwischen MyIPTV und dem
 *    System-Startbildschirm wechseln
 */
class LauncherService : AccessibilityService() {

    /** Paket des Fensters, das gerade vorn ist */
    private var foreground = ""

    private val handler = Handler(Looper.getMainLooper())

    /** schwarze Abdeckung über dem System-Startbildschirm, bis MyIPTV wieder vorn ist */
    private val cover = HomeCover(this, handler, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)

    /** wann sich zuletzt ein Fenster der Fire-TV-Einstellungen gemeldet hat */
    private var amazonSettingsAt = 0L

    override fun onServiceConnected() {
        instance = this
    }

    override fun onDestroy() {
        cover.hide()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // Tastatur, Systemleisten u. Ä. melden sich auch – nur echte App-Fenster zählen
        if (pkg == "com.android.systemui" || pkg.contains("inputmethod")) return
        // eigene Fenster zählen nur als echte Activity – die schwarze Abdeckung meldet sich auch als MyIPTV
        if (pkg == packageName && event.className?.toString()?.endsWith("Activity") != true) return
        val now = android.os.SystemClock.elapsedRealtime()
        // Fire TV: die Einstellungen öffnen sich als Fenster über dem Amazon-Startbildschirm, der sich dabei kurz
        // mitmeldet – diese Meldung direkt danach ist kein Home und darf nicht zu MyIPTV umleiten
        if (pkg == AMAZON_SETTINGS) amazonSettingsAt = now
        if (pkg == AMAZON_HOME && now - amazonSettingsAt < 2000) return
        foreground = pkg
        // Fire TV: die Einstellungen gehören zum selben Paket wie der Amazon-Startbildschirm – nur dessen
        // eigentliche Startseite gilt als System-Startbildschirm, sonst würden die Einstellungen sofort verdrängt
        // Google TV: nur die eigentliche Startseite – nicht dessen andere Seiten (z. B. die Ergebnisseite des Google
        // Assistant nach der Mikrofon-Taste), sonst sprang MyIPTV sofort zurück (Nutzerhinweis 01.12.2026)
        val cls = event.className?.toString().orEmpty()
        val isSystemHome = (pkg == GOOGLE_TV && (cls.isEmpty() || cls.endsWith("HomeActivity") || !cls.contains("Activity"))) ||
            (pkg == AMAZON_HOME && cls == AMAZON_HOME_ACTIVITY)
        when {
            pkg == packageName -> {
                systemHomeWanted = false
                // kurz warten, bis MyIPTV gezeichnet ist, dann die Abdeckung weg
                cover.hideIn(300)
            }
            // eine andere App kommt nach vorn (z. B. Fire-TV-Einstellungen): der Wunsch nach dem System-Startbildschirm
            // gilt nur bis dahin – sonst käme man beim Fire TV (Home kommt hier nicht an) nie mehr zu MyIPTV zurück
            // andere Apps/Fenster: nichts tun – ist die Fire-TV-Startseite gewünscht, bleibt das so, bis MyIPTV
            // selbst wieder vorn ist (z. B. über sein App-Symbol)
            !isSystemHome -> Unit
            !systemHomeWanted -> {
                // Fire TV: Nach Home darf MyIPTV erst nach ~5 s nach vorn (Android-Sperre) – so lange das
                // schwarz abdecken, statt des Amazon-Startbildschirms
                cover.show()
                openMyIptv()
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_HOME -> {
                if (event.action == KeyEvent.ACTION_UP) {
                    val long = event.eventTime - event.downTime >= LONG_PRESS_MS
                    if (long) toggle() else openMyIptv()
                }
                return true
            }
            KEYCODE_FREE -> {
                if (event.action == KeyEvent.ACTION_UP) toggle()
                return true
            }
        }
        return false
    }

    private fun toggle() {
        if (foreground == packageName) openSystemHome() else openMyIptv()
    }

    private fun openMyIptv() {
        systemHomeWanted = false
        foreground = packageName
        HomeCover.openMyIptv(this)
    }

    /** Google TV bzw. Amazon-Startbildschirm – je nachdem, welcher auf dem Gerät vorhanden ist */
    private fun openSystemHome() {
        cover.hide()
        systemHomeWanted = true
        for ((pkg, cls) in SYSTEM_HOME_ACTIVITIES) {
            val i = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .setComponent(ComponentName(pkg, cls))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { startActivity(i) }.isSuccess) {
                foreground = pkg
                return
            }
        }
        systemHomeWanted = false
    }

    override fun onInterrupt() = Unit

    companion object {
        /** true, solange der System-Startbildschirm ausdrücklich gewünscht ist – dann nicht wegschalten */
        @Volatile var systemHomeWanted = false
        private var instance: LauncherService? = null

        /** aus dem Menü: zum Startbildschirm des Geräts wechseln, ohne dass MyIPTV ihn gleich wieder verdrängt */
        fun openSystemHome(context: Context) {
            instance?.let { it.openSystemHome(); return }
            systemHomeWanted = true
            for ((pkg, cls) in SYSTEM_HOME_ACTIVITIES) {
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { context.startActivity(i) }.isSuccess) return
            }
            systemHomeWanted = false
        }

        private const val GOOGLE_TV = "com.google.android.apps.tv.launcherx"
        private const val AMAZON_HOME = "com.amazon.tv.launcher"
        private const val AMAZON_SETTINGS = "com.amazon.tv.settings.v2"
        private const val AMAZON_HOME_ACTIVITY = "$AMAZON_HOME.ui.HomeActivity_vNext"
        private val SYSTEM_HOME_ACTIVITIES = listOf(
            GOOGLE_TV to "$GOOGLE_TV.home.HomeActivity",
            AMAZON_HOME to AMAZON_HOME_ACTIVITY,
            // HY300Pro-Beamer (Android 11): eigener HTC-Startbildschirm – auf anderen Geräten nicht vorhanden,
            // dann wird der Eintrag einfach übersprungen
            "com.htc.htclauncherhighenglishd08" to "com.htc.activity.HomeActivity",
        )

        /** Home so lange gedrückt halten: Wechsel zum System-Startbildschirm */
        private const val LONG_PRESS_MS = 700L

        /** frei belegbare Taste der Pocket-TV-Fernbedienung (Linux KEY_COPY → Android KEYCODE_COPY) */
        private const val KEYCODE_FREE = 278 // KeyEvent.KEYCODE_COPY (erst ab Android 7 als Konstante)
    }
}
