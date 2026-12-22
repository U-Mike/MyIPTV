package de.myiptv.tv.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.TsExtractor;
import androidx.media3.extractor.ts.TsPayloadReader;

/**
 * Aufnahmen, in denen Bild oder Ton mittendrin das Format wechselt (22.12.2026): Nach einem Abriss sendet der Anbieter
 * den Sender manchmal anders weiter – andere Abtastrate, andere Bildgröße, MP2 statt AAC. Media3 stellt sich je Datei
 * nur einmal auf ein Format ein und verwirft danach den Ton; die Uhr des Players hängt am Ton, also steht das Bild, beim
 * Abspielen wie nach dem Spulen. Hier beginnt bei jedem Wechsel ein neuer Leser für dieselbe Spur, der das neue Format
 * meldet – der Player stellt den Decoder dann um wie bei jedem anderen Formatwechsel.
 * <p>
 * Nur für Dateien; Live-TV beginnt an so einer Stelle neu ({@link LiveSeam.Restart}).
 */
@UnstableApi
final class TsSwitch implements TsPayloadReader {

    static TsExtractor extractor(SubtitleParser.Factory parsers, boolean transcoding) {
        DefaultTsPayloadReaderFactory inner = new DefaultTsPayloadReaderFactory(0);
        return new TsExtractor(
            TsExtractor.MODE_SINGLE_PMT, transcoding ? 0 : TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA, parsers,
            new TimestampAdjuster(0),
            new Factory() {
                @NonNull
                @Override
                public android.util.SparseArray<TsPayloadReader> createInitialPayloadReaders() {
                    return inner.createInitialPayloadReaders();
                }

                @Nullable
                @Override
                public TsPayloadReader createPayloadReader(int streamType, @NonNull EsInfo esInfo) {
                    TsPayloadReader r = inner.createPayloadReader(streamType, esInfo);
                    return r != null && handles(streamType) ? new TsSwitch(inner, streamType, esInfo, r) : r;
                }
            },
            TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
    }

    private static boolean isVideo(int type) {
        return type == TsExtractor.TS_STREAM_TYPE_H264 || type == TsExtractor.TS_STREAM_TYPE_H265;
    }

    private static boolean handles(int type) {
        switch (type) {
            case TsExtractor.TS_STREAM_TYPE_MPA:
            case TsExtractor.TS_STREAM_TYPE_MPA_LSF:
            case TsExtractor.TS_STREAM_TYPE_AAC_ADTS:
            case TsExtractor.TS_STREAM_TYPE_AAC_LATM:
            case TsExtractor.TS_STREAM_TYPE_AC3:
            case TsExtractor.TS_STREAM_TYPE_E_AC3:
                return true;
            default:
                return isVideo(type);
        }
    }

    /** Beginnt eine Einheit nicht mit einem Ton-Kopf, muss dasselbe neue Format so oft hintereinander darin stehen */
    private static final int CONFIRM = 3;
    /** wie MAX_PID_PLUS_ONE in TsExtractor */
    private static final int IDS = 0x2000;

    private final DefaultTsPayloadReaderFactory factory;
    private final boolean video;
    private final EsInfo info;
    private TsPayloadReader reader;
    private int type;
    /** Format, auf das {@link #reader} eingestellt ist (siehe {@link TsFix#esFormat}), 0 = noch keins gesehen */
    private long format;
    private long candidate;
    private int seen;

    private TimestampAdjuster adjuster;
    private ExtractorOutput output;
    private int program;
    private int pid;

    private TsSwitch(DefaultTsPayloadReaderFactory factory, int type, EsInfo info, TsPayloadReader reader) {
        this.factory = factory;
        this.video = isVideo(type);
        this.type = type == TsExtractor.TS_STREAM_TYPE_MPA_LSF ? TsExtractor.TS_STREAM_TYPE_MPA : type;
        this.info = info;
        this.reader = reader;
    }

    @Override
    public void init(@NonNull TimestampAdjuster timestampAdjuster, @NonNull ExtractorOutput extractorOutput,
                     @NonNull TrackIdGenerator idGenerator) {
        adjuster = timestampAdjuster;
        output = extractorOutput;
        reader.init(timestampAdjuster, extractorOutput, idGenerator);
        // dieselben Kennungen noch einmal vergeben können: „Programm/Nummer“, weitere Spuren im Abstand IDS
        String id = idGenerator.getFormatId();
        int slash = id.indexOf('/');
        program = slash > 0 ? Integer.parseInt(id.substring(0, slash)) : 0;
        pid = idGenerator.getTrackId() % IDS;
    }

    @Override
    public void seek() {
        reader.seek();
        candidate = 0;
        seen = 0;
    }

    @Override
    public void consume(@NonNull ParsableByteArray data, @Flags int flags) throws ParserException {
        if ((flags & FLAG_PAYLOAD_UNIT_START_INDICATOR) != 0 && data.bytesLeft() > 0) {
            long f = formatAt(data.getData(), data.getPosition(), data.limit());
            if (f != 0 && f != format) {
                int t = (int) (f >>> 32);
                if (format != 0 || t != type) change(t);
                format = f;
            }
        }
        reader.consume(data, flags);
    }

    private long formatAt(byte[] b, int p, int end) {
        long f = TsFix.esFormat(b, p, end);
        if (f != 0 || video) {
            candidate = 0;
            seen = 0;
            return f;
        }
        // Einheit beginnt mitten in einem Tonstück: den nächsten Ton-Kopf suchen, aber nicht jedem Zufallstreffer glauben
        if (p + 9 > end || b[p] != 0 || b[p + 1] != 0 || b[p + 2] != 1) return 0;
        long found = 0;
        for (int q = p + 9 + (b[p + 8] & 0xFF); q + 7 <= end; q++) {
            long x = TsFix.audioFormat(b, q, end);
            if (x == 0) continue;
            if (x == format) {
                candidate = 0;
                seen = 0;
                return 0;
            }
            if (found == 0 || x == candidate) found = x;
        }
        if (found == 0) return 0;
        seen = found == candidate ? seen + 1 : 1;
        candidate = found;
        return seen >= CONFIRM ? found : 0;
    }

    /** neuer Leser für dieselbe Spur */
    private void change(int newType) throws ParserException {
        TsPayloadReader next = factory.createPayloadReader(newType, info);
        if (next == null) return;
        // letztes Bild des alten Formats noch ausgeben
        reader.consume(new ParsableByteArray(), FLAG_PAYLOAD_UNIT_START_INDICATOR);
        reader = next;
        type = newType;
        next.init(adjuster, output, new TrackIdGenerator(program, pid, IDS));
    }
}
