package de.myiptv.tv.ui

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ProgressBar
import de.myiptv.tv.R

/**
 * Ersatz für den [LauncherService] auf Geräten, die fremde Bedienungshilfe-Dienste sperren (Fire TV Stick 4K mit
 * Fire OS 6): fragt alle 500 ms ab, welche App vorn ist (Nutzungsdaten). Kommt der Amazon-Startbildschirm nach vorn,
 * wird schwarz abgedeckt (blauer Lade-Ring) und MyIPTV geholt.
 * Voraussetzung (einmalig per adb): `appops set de.myiptv.tv GET_USAGE_STATS allow` und `… SYSTEM_ALERT_WINDOW allow`.
 */
class HomeWatchService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastPkg = ""
    private var lastCls = ""
    private var lastTs = 0L
    /** nach „Fire-TV-Startseite“: Amazon-Startbildschirm ist angekommen – jedes weitere Vorkommen = Home gedrückt */
    private var homeArrived = false
    private var cover: View? = null
    private val hideCoverRunnable = Runnable { hideCover() }

    private val poll = object : Runnable {
        override fun run() {
            check()
            handler.postDelayed(this, POLL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(1, notification())
        handler.post(poll)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        hideCover()
        super.onDestroy()
    }

    /** letzte App, die nach vorn gekommen ist, aus den Nutzungsdaten */
    private fun check() {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        // beim ersten Durchlauf weit zurückschauen: Nach dem Einschalten startet der Dienst erst mit
        // BOOT_COMPLETED (beim Fire TV teils > 1 Min.) – da ist der Amazon-Startbildschirm längst vorn
        val since = if (lastPkg.isEmpty()) now - 3_600_000 else now - 10_000
        val events = usm.queryEvents(since, now)
        val e = UsageEvents.Event()
        var pkg: String? = null
        var cls: String? = null
        var ts = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                pkg = e.packageName
                cls = e.className
                ts = e.timeStamp
            }
        }
        // neues Ereignis am Zeitstempel erkennen: Home auf dem Amazon-Startbildschirm meldet dieselbe Klasse erneut
        if (pkg == null || ts == lastTs) return
        val firstRun = lastTs == 0L
        val prevPkg = lastPkg
        lastTs = ts
        lastPkg = pkg
        lastCls = cls ?: ""
        val isAmazonHome = pkg == AMAZON_HOME && cls == AMAZON_HOME_ACTIVITY
        if (isAmazonHome && LauncherService.systemHomeWanted && !firstRun) {
            // gewollt geöffnet: das erste Mal stehen lassen, danach (Home gedrückt / aus anderer App zurück) umleiten
            // zurück aus den Fire-TV-Einstellungen: Startseite bleibt stehen
            if (!homeArrived || prevPkg == AMAZON_SETTINGS) { homeArrived = true; return }
            LauncherService.systemHomeWanted = false
        }
        when {
            pkg == packageName -> {
                LauncherService.systemHomeWanted = false
                homeArrived = false
                handler.removeCallbacks(hideCoverRunnable)
                handler.postDelayed(hideCoverRunnable, 300)
            }
            isAmazonHome && !LauncherService.systemHomeWanted -> {
                homeArrived = false
                showCover()
                val i = Intent(this, HomeActivity::class.java)
                    .setAction(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                runCatching { startActivity(i) }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun showCover() {
        if (cover == null) {
            val ring = ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.accent))
            }
            val size = (64 * resources.displayMetrics.density).toInt()
            val v = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                addView(ring, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
            }
            val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.OPAQUE,
            )
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            if (runCatching { wm.addView(v, lp) }.isSuccess) cover = v
        }
        handler.removeCallbacks(hideCoverRunnable)
        handler.postDelayed(hideCoverRunnable, 8000)
    }

    private fun hideCover() {
        val v = cover ?: return
        cover = null
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) }
    }

    @Suppress("DEPRECATION")
    private fun notification(): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Startbildschirm", NotificationManager.IMPORTANCE_MIN))
            Notification.Builder(this, CHANNEL)
        } else {
            Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        }
        return b.setSmallIcon(R.drawable.ic_launcher).setContentTitle("MyIPTV als Startbildschirm").build()
    }

    /** startet den Dienst nach dem Einschalten des Geräts */
    class BootReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BOOT_COMPLETED) startIfNeeded(context)
        }
    }

    companion object {
        private const val POLL_MS = 500L
        private const val CHANNEL = "home_watch"
        private const val AMAZON_HOME = "com.amazon.tv.launcher"
        private const val AMAZON_HOME_ACTIVITY = "$AMAZON_HOME.ui.HomeActivity_vNext"
        private const val AMAZON_SETTINGS = "com.amazon.tv.settings.v2"

        /**
         * Nur auf Fire TV, nur wenn der Bedienungshilfe-Dienst dort nicht läuft (sonst übernimmt der) und die
         * Nutzungsdaten freigegeben sind.
         */
        fun startIfNeeded(context: Context) {
            if (!Build.MANUFACTURER.equals("Amazon", ignoreCase = true)) return
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_accessibility_services") ?: ""
            if (enabled.contains(context.packageName)) return
            val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            @Suppress("DEPRECATION")
            val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            if (mode != AppOpsManager.MODE_ALLOWED) return
            val i = Intent(context, HomeWatchService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
            }
        }
    }
}
