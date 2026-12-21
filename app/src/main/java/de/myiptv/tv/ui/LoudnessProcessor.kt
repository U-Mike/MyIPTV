package de.myiptv.tv.ui

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Lautstärke angleichen: Sender/Filme, die zu laut (oder zu leise) senden, werden auf eine gemeinsame
 * Lautheit geregelt. Misst die Lautheit in 50-ms-Blöcken (RMS), glättet sie über einige Sekunden und regelt
 * die Verstärkung sanft nach (−15 … +9 dB). Stille/sehr leise Stellen verändern die Messung nicht (sonst würde
 * jede Sprechpause hochgezogen). Ein Begrenzer verhindert Übersteuern bei lauten Spitzen.
 * [enabled] wirkt sofort (ausgeschaltet = Ton unverändert durchreichen).
 */
@UnstableApi
class LoudnessProcessor(private val enabled: () -> Boolean) : BaseAudioProcessor() {

    companion object {
        /** Ziel-Lautheit (RMS) ≈ −20 dBFS */
        private const val TARGET = 0.10f
        private const val MAX_GAIN = 2.8f     // +9 dB
        private const val MIN_GAIN = 0.18f    // −15 dB
        /** unterhalb ≈ −50 dBFS zählt der Block als Stille */
        private const val GATE = 0.003f
        private const val LIMIT = 0.92f
        private const val BLOCK_SEC = 0.05f
        /** Zeitkonstanten der Messung: anfangs schnell (Senderwechsel), danach ruhig */
        private const val TAU_FAST_SEC = 0.6f
        private const val TAU_SLOW_SEC = 4f
        private const val FAST_PHASE_SEC = 3f

        /** kürzere Unterbrechung: kein neuer Sender, nur das Tempo hat sich geändert ([LiveWatch] füllt den Vorrat auf) */
        private const val SAME_MS = 400L

        /** zuletzt gemessene Lautheit – der nächste Sender startet damit statt ganz von vorn */
        @Volatile private var lastLevel = TARGET
    }

    private var channels = 2
    private var blockFrames = 2400
    private var level = TARGET
    private var gain = 1f
    private var measuredSec = 0f
    private var block = FloatArray(0)

    /** wann zuletzt Ton kam (elapsedRealtime) */
    private var lastInputAt = 0L

    /** [measuredSec] vor dem Leeren, bis wieder Ton kommt; -1 = nicht geleert */
    private var measuredBefore = -1f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            return AudioFormat.NOT_SET
        }
        channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        blockFrames = (inputAudioFormat.sampleRate * BLOCK_SEC).toInt().coerceAtLeast(64)
        return inputAudioFormat
    }

    override fun onFlush() {
        // neuer Sender/Spulen: mit der letzten Messung weiter, aber anfangs schnell nachregeln
        if (measuredBefore < 0f) measuredBefore = measuredSec
        level = lastLevel
        gain = gainFor(level)
        measuredSec = 0f
    }

    override fun onReset() {
        measuredBefore = -1f
        lastInputAt = 0L
        level = lastLevel
        gain = gainFor(level)
        measuredSec = 0f
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val now = SystemClock.elapsedRealtime()
        if (measuredBefore >= 0f) {
            // derselbe Sender läuft nur in anderem Tempo weiter: ruhig bleiben, sonst schwankte die Lautstärke hörbar
            if (now - lastInputAt < SAME_MS) measuredSec = measuredBefore
            measuredBefore = -1f
        }
        lastInputAt = now
        val out = replaceOutputBuffer(remaining)
        if (!enabled()) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        val float = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val bytesPerSample = if (float) 4 else 2
        val totalSamples = remaining / bytesPerSample
        val src = inputBuffer.slice().order(ByteOrder.nativeOrder())
        if (block.size < totalSamples) block = FloatArray(totalSamples)
        for (i in 0 until totalSamples) {
            block[i] = if (float) src.getFloat(i * 4) else src.getShort(i * 2) / 32768f
        }
        inputBuffer.position(inputBuffer.limit())

        val sampleRate = inputAudioFormat.sampleRate.toFloat()
        val blockSamples = blockFrames * channels
        var start = 0
        while (start < totalSamples) {
            val end = minOf(start + blockSamples, totalSamples)
            // Lautheit und Spitze des Blocks
            var sum = 0.0
            var peak = 0f
            for (i in start until end) {
                val v = block[i]
                sum += v * v
                val a = abs(v)
                if (a > peak) peak = a
            }
            val rms = sqrt(sum / (end - start)).toFloat()
            val sec = (end - start) / channels / sampleRate
            if (rms > GATE) {
                val tau = if (measuredSec < FAST_PHASE_SEC) TAU_FAST_SEC else TAU_SLOW_SEC
                val k = 1f - exp(-sec / tau)
                level += (rms - level) * k
                measuredSec += sec
                lastLevel = level
            }
            // Ziel-Verstärkung, Begrenzer: laute Spitzen sofort abfangen
            var target = gainFor(level)
            if (peak * target > LIMIT) target = LIMIT / peak
            // sanft von der bisherigen zur neuen Verstärkung über den Block (kein Knacken)
            val from = gain
            val n = end - start
            for (i in start until end) {
                val g = from + (target - from) * ((i - start + 1).toFloat() / n)
                block[i] = (block[i] * g).coerceIn(-1f, 1f)
            }
            gain = target
            start = end
        }

        for (i in 0 until totalSamples) {
            if (float) out.putFloat(block[i])
            else out.putShort((block[i] * 32767f).toInt().coerceIn(-32768, 32767).toShort())
        }
        out.flip()
    }

    private fun gainFor(l: Float): Float = (TARGET / l.coerceAtLeast(1e-4f)).coerceIn(MIN_GAIN, MAX_GAIN)
}
