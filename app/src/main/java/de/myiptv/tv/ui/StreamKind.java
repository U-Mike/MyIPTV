package de.myiptv.tv.ui;

import androidx.annotation.NonNull;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Woran erkennt man, was der Anbieter für einen Film schickt? (22.12.2026, „Spaziergang nach Syrakus“: der Player
 * meldete nur „Container unsupported“.) Reines Java, mit echten Dateien getestet.
 */
@UnstableApi
final class StreamKind {
    /** {@link #video}: ein Format, das der Player lesen kann */
    final boolean video;
    /** kurze Bezeichnung, z. B. „MP4“, „Textseite“ */
    final String name;

    private StreamKind(boolean video, String name) {
        this.video = video;
        this.name = name;
    }

    static final String TEXT = "Textseite";
    static final String EMPTY = "leer";
    static final String ZEROS = "nur Nullen";
    static final String UNKNOWN = "unbekannt";

    /** Anfang einer Datei ({@code n} gültige Bytes in {@code b}, am besten 64 kB) einordnen */
    static StreamKind of(byte[] b, int n) {
        if (n <= 0) return new StreamKind(false, EMPTY);
        int first = 0;
        while (first < n && b[first] == 0) first++;
        if (first == n) return new StreamKind(false, ZEROS);
        String at = videoAt(b, 0, n);
        if (at != null) return new StreamKind(true, at);
        String other = otherAt(b, n);
        if (other != null) return new StreamKind(false, other);
        if (isText(b, n)) return new StreamKind(false, TEXT);
        // steht das Video erst weiter hinten? (Müll davor – Matroska findet der Player nur im ersten kB)
        for (int i = 1; i + 12 <= n; i++) {
            if (at(b, i, n, 0x1A, 0x45, 0xDF, 0xA3) || (at(b, i + 4, n, 'f', 't', 'y', 'p') && b[i] == 0 && b[i + 1] == 0)) {
                return new StreamKind(false, "Video erst ab Byte " + i);
            }
        }
        return new StreamKind(false, UNKNOWN);
    }

    private static String videoAt(byte[] b, int i, int n) {
        if (at(b, i + 4, n, 'f', 't', 'y', 'p') || at(b, i + 4, n, 'm', 'o', 'o', 'v') || at(b, i + 4, n, 'm', 'd', 'a', 't')) {
            return "MP4";
        }
        if (at(b, i, n, 0x1A, 0x45, 0xDF, 0xA3)) return "Matroska";
        if (at(b, i, n, 'R', 'I', 'F', 'F') && at(b, i + 8, n, 'A', 'V', 'I', ' ')) return "AVI";
        if (at(b, i, n, 'F', 'L', 'V', 1)) return "FLV";
        if (at(b, i, n, 0, 0, 1, 0xBA)) return "MPEG-PS";
        for (int s = 0; s < 188; s++) {
            int ok = 0;
            while (ok < 5 && i + s + ok * 188 < n && b[i + s + ok * 188] == 0x47) ok++;
            if (ok == 5) return "MPEG-TS";
        }
        return null;
    }

    private static String otherAt(byte[] b, int n) {
        if (at(b, 0, n, 0x30, 0x26, 0xB2, 0x75)) return "WMV";
        if (at(b, 0, n, '.', 'R', 'M', 'F')) return "RealMedia";
        if (at(b, 0, n, 'R', 'a', 'r', '!')) return "RAR-Archiv";
        if (at(b, 0, n, 'P', 'K', 3, 4)) return "ZIP-Archiv";
        if (at(b, 0, n, 0x1F, 0x8B)) return "gepackt";
        if (at(b, 0x8001, n, 'C', 'D', '0', '0', '1')) return "DVD-Abbild";
        // 192-Byte-Pakete einer Blu-ray: vor jedem TS-Paket vier Byte Zeitstempel
        int ok = 0;
        while (ok < 5 && 4 + ok * 192 < n && b[4 + ok * 192] == 0x47) ok++;
        if (ok == 5) return "Blu-ray (M2TS)";
        return null;
    }

    private static boolean isText(byte[] b, int n) {
        int len = Math.min(n, 512);
        for (int i = 0; i < len; i++) {
            int c = b[i] & 0xFF;
            if (c < 0x20 && c != '\n' && c != '\r' && c != '\t' || c == 0x7F) return false;
        }
        // Umlaute sind erlaubt, reines Rauschen nicht: der Großteil muss einfache Schrift sein
        String s = new String(b, 0, len, StandardCharsets.ISO_8859_1);
        long plain = s.chars().filter(c -> c < 0x80).count();
        return plain * 10 >= len * 8L;
    }

    private static boolean at(byte[] b, int i, int n, int... want) {
        if (i < 0 || i + want.length > n) return false;
        for (int k = 0; k < want.length; k++) if ((b[i + k] & 0xFF) != want[k]) return false;
        return true;
    }

    /**
     * MP4 mit einer Kennung, die Media3 nicht in seiner Liste hat: Media3 lehnt die Datei dann ab, obwohl der Aufbau
     * ganz gewöhnlich ist. Hier genügt der übliche Dateianfang „ftyp“.
     */
    static final class AnyMp4 implements Extractor {
        private final Extractor inner;

        AnyMp4(Extractor inner) {
            this.inner = inner;
        }

        @Override
        public boolean sniff(@NonNull ExtractorInput input) throws IOException {
            if (inner.sniff(input)) return true;
            input.resetPeekPosition();
            byte[] head = new byte[8];
            return input.peekFully(head, 0, 8, true) && at(head, 4, 8, 'f', 't', 'y', 'p');
        }

        @Override
        public void init(@NonNull ExtractorOutput output) {
            inner.init(output);
        }

        @Override
        public int read(@NonNull ExtractorInput input, @NonNull PositionHolder seekPosition) throws IOException {
            return inner.read(input, seekPosition);
        }

        @Override
        public void seek(long position, long timeUs) {
            inner.seek(position, timeUs);
        }

        @Override
        public void release() {
            inner.release();
        }

        @NonNull
        @Override
        public Extractor getUnderlyingImplementation() {
            return inner.getUnderlyingImplementation();
        }
    }
}
