package de.myiptv.tv.ui

import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

/**
 * Live-TV im Sekundentakt beobachten ([tick], aus dem Player): Was steht im Bild, wenn gerade nichts kommt? Wann hilft nur
 * noch, ganz neu zu verbinden? Und den Vorrat gegen Abrisse auffüllen. Das Neuverbinden selbst macht [TimeshiftBuffer].
 *
 * Absichtlich ohne Android-Oberfläche – so lässt es sich mit dem echten Player ohne Gerät prüfen.
 */
@UnstableApi
class LiveWatch(private val act: Actions) {

    enum class Notice {
        /** Bild steht, weil keine Verbindung zum Sender besteht (wird weiter versucht) */
        LOST,

        /** der Anbieter schickt statt des Senders nur seinen Ersatzfilm */
        FILLER,
    }

    interface Actions {
        /** Hinweis im Bild zeigen, null = wegnehmen */
        fun notice(n: Notice?)

        /** Player ab dieser Byte-Stelle des Zwischenspeichers neu beginnen lassen */
        fun resumeAt(offset: Long)

        /** es kommen Daten, aber kein Bild: ganz neu verbinden */
        fun stuck()
    }

    companion object {
        private const val STUCK_MS = 20_000L

        /** steht das Bild so lange ohne Verbindung, erscheint der Hinweis */
        private const val NOTICE_MS = 2_000L

        /**
         * Vorrat auffüllen: 3 % langsamer abspielen, bis genug da ist – Tonhöhe bleibt gleich. (Media3 macht das bei
         * Live-Sendern genauso; der Anbieter liefert nur in Echtzeit, anders wächst der Vorrat nicht.)
         */
        private const val SLOW = 0.97f

        /** erst, wenn mindestens so viel fehlt */
        private const val MISSING_MS = 1_500L

        /**
         * es zählt der kleinste Stand aus so vielen Messungen (Sekunden): Mancher Sender schickt nur alle 10 s einen
         * Schub, das Tempo soll dann nicht ständig wechseln. Langsamer wird es schon nach [FIRST_SAMPLES].
         */
        private const val SAMPLES = 20
        private const val FIRST_SAMPLES = 5
    }

    /** gerade gezeigter Hinweis */
    var shown: Notice? = null
        private set
    private var loadingSince = 0L

    private val levels = LongArray(SAMPLES)
    private var measured = 0
    private var slowed = false

    /** das Gerät macht das Tempo nicht mit (Ton geht unverändert an den Verstärker) */
    private var refused = false

    /** neuer Sender bzw. neu verbunden */
    fun reset() {
        shown = null
        loadingSince = 0L
        measured = 0
        slowed = false
        refused = false
    }

    /** [target]: gewünschter Vorrat in ms, 0 = keinen aufbauen */
    fun tick(p: Player, b: TimeshiftBuffer, target: Long) {
        val now = SystemClock.elapsedRealtime()
        val at = b.resumeAt
        if (at >= 0L) {
            b.resumeAt = -1L
            show(null)
            loadingSince = 0L
            act.resumeAt(at)
            return
        }
        val loading = p.playbackState == Player.STATE_BUFFERING && p.playWhenReady
        if (!loading) {
            loadingSince = 0L
        } else if (loadingSince == 0L || b.waiting()) {
            loadingSince = now
        } else if (now - loadingSince >= STUCK_MS) {
            loadingSince = 0L
            show(null)
            act.stuck()
            return
        }
        show(
            when {
                b.filler && b.waiting() -> Notice.FILLER
                loading && b.waiting() && b.downFor(now) >= NOTICE_MS -> Notice.LOST
                else -> null
            }
        )
        refill(p, target)
    }

    private fun show(n: Notice?) {
        if (n == shown) return
        shown = n
        act.notice(n)
    }

    private fun refill(p: Player, target: Long) {
        if (!p.isPlaying) {
            measured = 0
            return
        }
        levels[measured % SAMPLES] = p.totalBufferedDuration
        measured++
        val slow = p.playbackParameters.speed < 1f
        if (slowed && !slow) {
            // nicht von hier zurückgestellt
            slowed = false
            refused = true
        }
        if (measured < FIRST_SAMPLES) return
        val have = (0 until minOf(measured, SAMPLES)).minOf { levels[it] }
        if (slow) {
            if (measured >= SAMPLES && have >= target) {
                slowed = false
                p.setPlaybackSpeed(1f)
            }
        } else if (!refused && target > 0L && have < target - MISSING_MS) {
            slowed = true
            p.setPlaybackSpeed(SLOW)
        }
    }
}
