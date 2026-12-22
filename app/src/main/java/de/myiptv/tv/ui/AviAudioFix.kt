package de.myiptv.tv.ui

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.avi.AviExtractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.EOFException

/**
 * AC3-Ton in AVI-Dateien (alte XviD-Filme, z. B. „Untote wie wir“): Die AVI-Stücke haben feste Länge
 * (1920 Byte = 40 ms je Videobild) und schneiden AC3-Frames mitten durch. Media3 gibt jedes Stück als
 * einen Frame weiter → FFmpeg meldet Dekodierfehler, beim Durchreichen an den Receiver springt der Ton
 * jede Sekunde 0,2 s (Ruckeln). Hier werden die Stücke wieder zu ganzen AC3-Frames zusammengesetzt.
 * Betrifft nur AVI-Dateien mit AC3-Ton; alle anderen Formate laufen unverändert.
 */
@UnstableApi
object AviAudioFix {
    /** Abtastwerte je AC3-Frame (6 Blöcke × 256) */
    private const val AC3_SAMPLES = 1536

    /** dazu: Dateien im TS-Format (Aufnahmen) mit wechselndem Bild-/Tonformat, siehe [TsSwitch] */
    fun extractorsFactory(): ExtractorsFactory = Factory(DefaultExtractorsFactory())

    private class Factory(private val inner: DefaultExtractorsFactory) : ExtractorsFactory {
        private var parsers: SubtitleParser.Factory = androidx.media3.extractor.text.DefaultSubtitleParserFactory()
        private var transcoding = true

        override fun createExtractors(): Array<Extractor> = wrap(inner.createExtractors(), false)

        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            wrap(inner.createExtractors(uri, responseHeaders), uri.scheme == "file")

        @Deprecated("Media3")
        @Suppress("DEPRECATION")
        override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
            inner.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
            transcoding = textTrackTranscodingEnabled
            return this
        }

        override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
            inner.setSubtitleParserFactory(subtitleParserFactory)
            parsers = subtitleParserFactory
            return this
        }

        override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory {
            inner.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
            return this
        }

        private fun wrap(list: Array<Extractor>, file: Boolean): Array<Extractor> = Array(list.size) { i ->
            val e = list[i]
            val impl = e.underlyingImplementation
            if (impl is AviExtractor) Ac3AviExtractor(e)
            // MP4 mit unbekannter Kennung trotzdem lesen
            else if (impl is androidx.media3.extractor.mp4.Mp4Extractor) StreamKind.AnyMp4(e)
            else if (file && impl is androidx.media3.extractor.ts.TsExtractor) TsSwitch.extractor(parsers, transcoding)
            else e
        }
    }

    private class Ac3AviExtractor(private val inner: Extractor) : Extractor {
        private val tracks = ArrayList<Ac3Track>()

        override fun sniff(input: ExtractorInput): Boolean = inner.sniff(input)

        override fun init(output: ExtractorOutput) {
            inner.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val t = output.track(id, type)
                    return if (type == C.TRACK_TYPE_AUDIO) Ac3Track(t).also { tracks += it } else t
                }

                override fun endTracks() = output.endTracks()
                override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
            })
        }

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = inner.read(input, seekPosition)

        override fun seek(position: Long, timeUs: Long) {
            tracks.forEach { it.reset() }
            inner.seek(position, timeUs)
        }

        override fun release() = inner.release()
        override fun getUnderlyingImplementation(): Extractor = inner.underlyingImplementation
    }

    /** Sammelt die Bytes der AVI-Stücke und gibt ganze AC3-Frames mit passender Zeit weiter. */
    private class Ac3Track(private val out: TrackOutput) : TrackOutput {
        private var active = false
        private var sampleRate = 48000
        private var buf = ByteArray(16 * 1024)
        private var len = 0
        /** Zeit des Frames, der am Anfang von [buf] (aus dem vorigen Stück) beginnt */
        private var carryTimeUs = C.TIME_UNSET
        private var lastFrameSize = 0
        private val scratch = ParsableByteArray()
        private val header = ByteArray(6)

        fun reset() {
            len = 0
            carryTimeUs = C.TIME_UNSET
        }

        override fun durationUs(durationUs: Long) = out.durationUs(durationUs)

        override fun format(format: Format) {
            active = format.sampleMimeType == MimeTypes.AUDIO_AC3
            if (format.sampleRate > 0) sampleRate = format.sampleRate
            out.format(format)
        }

        private fun ensure(extra: Int) {
            if (len + extra > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + extra))
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            if (!active || sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
                return out.sampleData(input, length, allowEndOfInput, sampleDataPart)
            }
            ensure(length)
            val n = input.read(buf, len, length)
            if (n == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return n
                throw EOFException()
            }
            len += n
            return n
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            if (!active || sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
                out.sampleData(data, length, sampleDataPart)
                return
            }
            ensure(length)
            data.readBytes(buf, len, length)
            len += length
        }

        private fun frameSizeAt(pos: Int): Int {
            System.arraycopy(buf, pos, header, 0, 6)
            return Ac3Util.parseAc3SyncframeSize(header)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            if (!active) {
                out.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                return
            }
            val end = len - offset
            val chunkStart = (end - size).coerceAtLeast(0)
            val frameUs = AC3_SAMPLES * 1_000_000L / sampleRate
            // Zeit eines Frames, der an Byte-Stelle p beginnt (konstante Bitrate innerhalb des Stücks)
            fun timeAt(p: Int): Long = when {
                p < chunkStart -> if (carryTimeUs != C.TIME_UNSET) carryTimeUs else timeUs
                lastFrameSize > 0 -> timeUs + (p - chunkStart).toLong() * frameUs / lastFrameSize
                else -> timeUs
            }
            var pos = 0
            while (true) {
                // Sync-Wort 0x0B77 suchen (kaputte Stellen überspringen)
                while (pos + 1 < end && !(buf[pos] == 0x0B.toByte() && buf[pos + 1] == 0x77.toByte())) pos++
                if (end - pos < 6) break
                val fs = frameSizeAt(pos)
                if (fs <= 6) {
                    pos++
                    continue
                }
                if (pos + fs > end) break
                lastFrameSize = fs
                scratch.reset(buf, pos + fs)
                scratch.position = pos
                out.sampleData(scratch, fs, TrackOutput.SAMPLE_DATA_PART_MAIN)
                out.sampleMetadata(timeAt(pos), C.BUFFER_FLAG_KEY_FRAME, fs, 0, null)
                pos += fs
            }
            pos = pos.coerceAtMost(end)
            carryTimeUs = timeAt(pos)
            // Rest (angefangener Frame) für das nächste Stück aufheben; bei Unsinn nicht endlos wachsen
            val rest = len - pos
            if (rest > 64 * 1024) {
                len = 0
                carryTimeUs = C.TIME_UNSET
                return
            }
            System.arraycopy(buf, pos, buf, 0, rest)
            len = rest
        }
    }
}
