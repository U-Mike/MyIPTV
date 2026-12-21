package de.myiptv.tv.ui

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Geplante Aufnahmen (aus der Programmübersicht). Gespeichert in eigenen Prefs, zur Startzeit weckt der
 * AlarmManager über [RecordingAlarmReceiver] den [RecordingService], der die Aufnahme ohne Player beginnt
 * ([LiveRecorder.startPlanned]). Wird nichts daraus, steht der Grund in „Downloads“ ([MissedRecordings]).
 * Nur ein Stream erlaubt → überschneidende Aufnahmen verschiedener Sender werden abgelehnt.
 */
object RecordingPlans {
    /**
     * Ausweichsender: Kommt vom geplanten Sender in den ersten Minuten nichts, nimmt [LiveRecorder] von diesem auf
     * (andere Fassung desselben Senders oder anderer Sender mit demselben Spiel).
     */
    data class Alt(val channel: String, val url: String)

    data class Plan(
        val id: Long,
        val channel: String,
        val title: String,
        val icon: String,
        /** Stream-Adresse (mit Zugangsdaten – bleibt nur in den App-Prefs) */
        val url: String,
        /** Beginn der Aufnahme (Sendungsbeginn − Vorlauf) */
        val start: Long,
        val end: Long,
        /** Sendungsbeginn (zum Wiedererkennen in der Programmübersicht) */
        val showStart: Long,
        val alts: List<Alt> = emptyList(),
    )

    private const val PREFS = "recordings"
    private const val KEY = "plans"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun plans(c: Context): List<Plan> {
        val raw = prefs(c).getString(KEY, null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Plan(
                    o.getLong("id"), o.optString("channel"), o.optString("title"), o.optString("icon"),
                    o.getString("url"), o.getLong("start"), o.getLong("end"), o.optLong("showStart"),
                    altsOf(o.optJSONArray("alts")),
                )
            }.sortedBy { it.start }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun altsOf(a: JSONArray?): List<Alt> =
        if (a == null) emptyList()
        else (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Alt(it.optString("channel"), it.optString("url")) }

    /** Adressen aller geplanten Aufnahmen (zwischengespeichert – wird beim Zeichnen von Listen oft gefragt) */
    @Volatile private var urlCache: Set<String>? = null

    fun urls(c: Context): Set<String> = urlCache ?: plans(c).mapTo(HashSet()) { it.url }.also { urlCache = it }

    @Synchronized
    private fun save(c: Context, list: List<Plan>) {
        urlCache = list.mapTo(HashSet()) { it.url }
        // gelbe Punkte überall auffrischen
        LiveRecorder.notifyChanged()
        val a = JSONArray()
        for (p in list) {
            val alts = JSONArray()
            for (x in p.alts) alts.put(JSONObject().put("channel", x.channel).put("url", x.url))
            a.put(
                JSONObject()
                    .put("id", p.id).put("channel", p.channel).put("title", p.title).put("icon", p.icon)
                    .put("url", p.url).put("start", p.start).put("end", p.end).put("showStart", p.showStart)
                    .put("alts", alts),
            )
        }
        prefs(c).edit { putString(KEY, a.toString()) }
    }

    /** geplant für diesen Sender und diese Sendung? */
    fun find(c: Context, url: String, showStart: Long): Plan? =
        plans(c).firstOrNull { it.url == url && it.showStart == showStart }

    /**
     * Aufnahme planen. Rückgabe: null = geplant, sonst der Grund, warum nicht (Überschneidung mit anderem Sender).
     * [alts]: Sender, auf die sie ausweichen darf, wenn vom gewählten nichts kommt.
     */
    // synchronisiert: Aufträge anderer Geräte (RecShare) planen aus einem Hintergrund-Thread
    @Synchronized
    fun add(
        c: Context, channel: String, title: String, icon: String, url: String, showStart: Long, showEnd: Long,
        alts: List<Alt> = emptyList(),
    ): String? {
        val start = showStart - LiveRecorder.PRE_PAD_MS
        val end = showEnd + LiveRecorder.POST_PAD_MS
        val list = plans(c)
        if (list.any { it.url == url && it.showStart == showStart }) return null
        // nur ein Stream: andere Sender dürfen sich nicht überschneiden (Vor-/Nachlauf darf es)
        val clash = list.firstOrNull { it.url != url && it.showStart < showEnd && it.end - LiveRecorder.POST_PAD_MS > showStart }
        if (clash != null) {
            return "Überschneidet sich mit der geplanten Aufnahme „${clash.title}“ " +
                "(${LiveRecorder.timeText(clash.showStart)}–${LiveRecorder.timeText(clash.end - LiveRecorder.POST_PAD_MS)}).\n\n" +
                "Dein Zugang erlaubt nur einen Sender gleichzeitig."
        }
        LiveRecorder.active?.let { r ->
            if (r.url != url && r.endWall > showStart + 60_000L) {
                return "Bis ${LiveRecorder.timeText(r.endWall)} läuft die Aufnahme „${r.title}“.\n\n" +
                    "Dein Zugang erlaubt nur einen Sender gleichzeitig."
            }
        }
        // Aufnahmen der anderen Geräte (geteilte Liste): derselbe Zugang verträgt auch dort keine zweite
        RecShare.overlapping(url, start, end)?.let { f ->
            return if (RecShare.sameShow(f, url, showStart)) {
                "„${f.title}“ wird schon auf „${f.deviceName}“ aufgenommen."
            } else {
                "Überschneidet sich mit der Aufnahme „${f.title}“ auf „${f.deviceName}“ " +
                    "(${LiveRecorder.timeText(f.start)}–${LiveRecorder.timeText(f.end)} mit Vor- und Nachlauf).\n\n" +
                    "Dein Zugang erlaubt nur einen Sender gleichzeitig – plane solche Sendungen auf demselben Gerät."
            }
        }
        val plan = Plan(System.currentTimeMillis(), channel, title, icon, url, start, end, showStart, alts)
        save(c, list + plan)
        arm(c, plan)
        MissedRecordings.replanned(c, title)
        return null
    }

    @Synchronized
    fun remove(c: Context, id: Long) {
        val list = plans(c)
        val p = list.firstOrNull { it.id == id } ?: return
        save(c, list - p)
        disarm(c, p.id)
    }

    /** Plan ansehen, ohne ihn herauszunehmen (Rückfrage bei den anderen Geräten vor dem Start, [RecShare]) */
    fun peek(c: Context, id: Long): Plan? = plans(c).firstOrNull { it.id == id }

    /** zur Startzeit vom Dienst aufgerufen: Plan aus der Liste nehmen und zurückgeben */
    @Synchronized
    fun take(c: Context, id: Long): Plan? {
        val list = plans(c)
        val p = list.firstOrNull { it.id == id } ?: return null
        save(c, list - p)
        disarm(c, p.id)
        return p
    }

    /**
     * Wecker neu stellen (App-Start, Neustart des Geräts, im Standby alle 15 Min. mit [RecSharePollReceiver]): schon
     * begonnene Sendungen sofort starten, vergangene mit Grund vermerken – vorher verschwanden sie ohne ein Wort.
     */
    // synchronisiert: läuft auch im Hintergrund-Thread des Abholens, während der Dienst einen Plan herausnimmt
    @Synchronized
    fun rearmAll(c: Context) {
        MissedRecordings.checkInterrupted(c)
        val now = System.currentTimeMillis()
        val (gone, keep) = plans(c).partition { it.end <= now }
        if (gone.isNotEmpty()) {
            save(c, keep)
            for (p in gone) {
                disarm(c, p.id)
                MissedRecordings.missed(c, p)
            }
        }
        keep.forEach { arm(c, it) }
    }

    private fun alarmManager(c: Context) = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun serviceIntent(c: Context, id: Long) =
        Intent(c, RecordingService::class.java).setAction(RecordingService.ACTION_PLAN).putExtra(RecordingService.EXTRA_ID, id)

    /** Wecker, der den Dienst selbst startet (so bis v1.1.17) – nur noch Rückfall in [startService]; null = keiner gestellt */
    private fun servicePending(c: Context, id: Long, flag: Int): PendingIntent? {
        val flags = flag or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(c, id.toInt(), serviceIntent(c, id), flags)
        else PendingIntent.getService(c, id.toInt(), serviceIntent(c, id), flags)
    }

    /** Wecker für Plan [id]; [spare] = der zweite, kurz danach */
    private fun pending(c: Context, id: Long, spare: Boolean = false): PendingIntent = PendingIntent.getBroadcast(
        c, id.toInt(),
        Intent(c, RecordingAlarmReceiver::class.java)
            .setAction(if (spare) ACTION_ALARM_SPARE else ACTION_ALARM)
            .putExtra(RecordingService.EXTRA_ID, id)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun arm(c: Context, p: Plan) {
        val am = alarmManager(c)
        val at = maxOf(p.start, System.currentTimeMillis() + 1_000L)
        val pi = pending(c, p.id)
        disarmOld(c, p.id)
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                armSpare(c, p.id, at + SPARE_MS)
            }
        } catch (_: SecurityException) {
            am.set(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    /**
     * Zweiter Wecker, als Uhr-Wecker: Den ersten darf Android im Ruhezustand bis zu 9 Min. verschieben, wenn die App
     * kurz vorher schon geweckt hat (Aufträge abholen). Der Vorlauf der Aufnahme deckt den Abstand.
     */
    private fun armSpare(c: Context, id: Long, at: Long) {
        runCatching {
            val show = PendingIntent.getActivity(c, 0, Intent(c, HomeActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            alarmManager(c).setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pending(c, id, spare = true))
        }
    }

    private fun disarm(c: Context, id: Long) {
        alarmManager(c).cancel(pending(c, id))
        alarmManager(c).cancel(pending(c, id, spare = true))
        disarmOld(c, id)
    }

    /** vor dem Update (bis v1.1.17) gestellten Wecker löschen, sonst weckten beide */
    private fun disarmOld(c: Context, id: Long) {
        servicePending(c, id, PendingIntent.FLAG_NO_CREATE)?.let {
            alarmManager(c).cancel(it)
            it.cancel()
        }
    }

    /** vom Wecker: Dienst starten, der Plan [id] aufnimmt */
    internal fun startService(c: Context, id: Long) {
        try {
            ContextCompat.startForegroundService(c, serviceIntent(c, id))
        } catch (e: Exception) {
            // Android lässt den Start aus dem Hintergrund gerade nicht zu: der Wecker soll den Dienst selbst starten
            Log.w("MyIPTV-Rec", "Aufnahme-Dienst nicht gestartet: $e")
            val pi = servicePending(c, id, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
            runCatching { alarmManager(c).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 1_000L, pi) }
        }
    }

    private const val ACTION_ALARM = "de.myiptv.tv.RECORD_ALARM"
    private const val ACTION_ALARM_SPARE = "de.myiptv.tv.RECORD_ALARM_SPARE"

    /** Abstand des zweiten Weckers (kürzer als der Vorlauf [LiveRecorder.PRE_PAD_MS]) */
    private const val SPARE_MS = 30_000L
}

/**
 * Wecker einer geplanten Aufnahme. Bewusst ein Empfänger und nicht gleich der Dienst: Android hält das Gerät nach
 * einem Wecker nur wach, solange onReceive läuft – ein direkt gestarteter Dienst konnte erst anlaufen, wenn das Gerät
 * das nächste Mal aufwachte. [RecordingWake] überbrückt die Zeit, bis [RecordingService] selbst wach hält.
 */
class RecordingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val id = intent.getLongExtra(RecordingService.EXTRA_ID, 0L)
        // zweiter Wecker, Aufnahme läuft schon (oder Plan gelöscht)
        if (RecordingPlans.peek(app, id) == null) return
        RecordingWake.hold(app)
        RecordingPlans.startService(app, id)
    }
}

/** hält das Gerät vom Wecker bis zum Start des [RecordingService] wach (höchstens [HOLD_MS]) */
internal object RecordingWake {
    private const val HOLD_MS = 2 * 60_000L
    private var lock: PowerManager.WakeLock? = null

    @Synchronized
    fun hold(c: Context) {
        val l = lock ?: (c.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyIPTV:Wecker")
            .apply { setReferenceCounted(false) }
            .also { lock = it }
        l.acquire(HOLD_MS)
    }

    @Synchronized
    fun release() {
        runCatching { lock?.let { if (it.isHeld) it.release() } }
    }
}

/**
 * Markierungen für Aufnahmen: rot = läuft gerade, gelb = geplant. Zustand als Bits ([REC], [PLAN]), dazu die
 * passende Grafik (ein Punkt bzw. beide nebeneinander).
 */
object RecDots {
    const val REC = 1
    const val PLAN = 2

    /** auf einem ANDEREN Gerät (geteilte Liste, [RecShare]): Ring statt Punkt – nur in der Programmübersicht */
    const val F_REC = 4
    const val F_PLAN = 8

    /** Zustand für einen Sender, der unter diesen Adressen läuft (Fassungen FHD/HD …) */
    fun stateOf(c: Context, urls: Collection<String>): Int {
        var s = 0
        if (LiveRecorder.active?.url?.let { it in urls } == true) s = s or REC
        if (RecordingPlans.urls(c).any { it in urls }) s = s or PLAN
        return s
    }

    /** Zustand insgesamt (Startseiten-Kachel, Kategorie „Sendungen“) */
    fun anyState(c: Context): Int =
        (if (LiveRecorder.active != null) REC else 0) or (if (RecordingPlans.urls(c).isNotEmpty()) PLAN else 0)

    /** Grafik für Listen (Kategorie, Reiter); 0 = keine */
    fun drawable(state: Int): Int = when (state) {
        REC -> de.myiptv.tv.R.drawable.rec_dot
        PLAN -> de.myiptv.tv.R.drawable.plan_dot
        REC or PLAN -> de.myiptv.tv.R.drawable.dots_both
        else -> 0
    }

    /** Grafik unten rechts auf der Live-TV-Kachel; 0 = keine */
    fun cornerDrawable(state: Int): Int = when (state) {
        REC -> de.myiptv.tv.R.drawable.rec_dot_corner
        PLAN -> de.myiptv.tv.R.drawable.plan_dot_corner
        REC or PLAN -> de.myiptv.tv.R.drawable.both_dot_corner
        else -> 0
    }

    const val RED = 0xFFE53935.toInt()
    const val YELLOW = 0xFFFDD835.toInt()
}

/**
 * Unten rechts auf der Live-TV-Kachel (als foreground): Punkte für eigene Aufnahmen (rot läuft, gelb geplant) wie
 * bisher, dazu Ringe für Aufnahmen anderer Geräte ([RecDots.F_REC], [RecDots.F_PLAN]) – Reihenfolge von rechts
 * wie in der Programmübersicht, halb durchsichtig.
 */
class RecCornerMarks(c: Context, private val state: Int) : android.graphics.drawable.Drawable() {
    private val density = c.resources.displayMetrics.density
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private var alphaFactor = 255

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val r = 4f * density // 8 dp wie die bisherigen Punkte
        var cx = b.right - 12f * density - r
        val cy = b.bottom - 12f * density - r
        fun mark(color: Int, ring: Boolean) {
            paint.color = color
            paint.alpha = paint.alpha * alphaFactor / 255
            if (ring) {
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = 1.6f * density
                canvas.drawCircle(cx, cy, r - paint.strokeWidth / 2, paint)
            } else {
                paint.style = android.graphics.Paint.Style.FILL
                canvas.drawCircle(cx, cy, r, paint)
            }
            cx -= 12f * density
        }
        if (state and RecDots.REC != 0) mark(DOT_RED, false)
        if (state and RecDots.PLAN != 0) mark(DOT_YELLOW, false)
        // Ringe etwas kräftiger, sonst verschwinden die dünnen Linien
        if (state and RecDots.F_REC != 0) mark(RING_RED, true)
        if (state and RecDots.F_PLAN != 0) mark(RING_YELLOW, true)
    }

    override fun setAlpha(alpha: Int) {
        alphaFactor = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT

    private companion object {
        const val DOT_RED = 0x99E53935.toInt()
        const val DOT_YELLOW = 0x99FDD835.toInt()
        const val RING_RED = 0xCCE53935.toInt()
        const val RING_YELLOW = 0xCCFDD835.toInt()
    }
}

/** Nach dem Neustart des Geräts sind alle Wecker weg – geplante Aufnahmen neu stellen. */
class RecordingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            RecordingPlans.rearmAll(context)
            // Aufträge anderer Geräte wieder regelmäßig abholen
            runCatching { RecShare.schedulePoll(context, keep = true) }
        }
    }
}
