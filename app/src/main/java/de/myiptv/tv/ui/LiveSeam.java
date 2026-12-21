package de.myiptv.tv.ui;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Live schauen über Verbindungsabrisse hinweg: macht für den Player aus mehreren Verbindungen zum Anbieter EINEN
 * durchgehenden Strom (21.12.2026; der Anbieter trennt laufende Sender alle paar Minuten).
 * <p>
 * Der {@link TimeshiftBuffer} verbindet nach einem Abriss selbst neu und schreibt einfach weiter; {@link #join} sagt, ab
 * welcher Stelle die neue Verbindung beginnt. Dort kann stehen:
 * <ul>
 * <li>noch einmal, was schon da ist (der Anbieter schickt beim Verbinden etwas Vorlauf) – es wird am Inhalt erkannt und
 * ausgelassen, danach geht es genau beim nächsten Bild und Ton weiter, auch wenn die Zeitstempel neu beginnen;</li>
 * <li>ein Stück später – es wird hinten angehängt, die Zeitstempel werden passend verschoben;</li>
 * <li>der Ersatzfilm des Anbieters ({@link TsFix.Filler}) – er wird ausgelassen, bis wieder der Sender kommt;</li>
 * <li>ein anderes Bild- oder Tonformat – das kann der Player nicht mitten im Strom, er muss dort neu beginnen
 * ({@link Restart}).</li>
 * </ul>
 * Damit an der Naht kein halbes Bild steht, geht jede Einheit (ein Bild bzw. ein Stück Ton) erst weiter, wenn sie ganz da
 * ist, und die Paketzähler laufen durch – an einer Lücke im Zähler verwirft der Player sonst ein Bild.
 * <p>
 * Absichtlich reines Java ohne Android – so lässt es sich ohne Gerät prüfen. Aufnahmen laufen nicht hierdurch
 * ({@link LiveRecorder} liest selbst aus dem Zwischenspeicher).
 */
final class LiveSeam {

    /** bekommt jedes Paket (188 Bytes ab {@code off}) */
    interface Sink {
        void packet(byte[] b, int off) throws IOException;
    }

    /** Ab der Byte-Stelle {@link #offset} muss der Player neu beginnen. */
    static final class Restart extends IOException {
        final long offset;
        /** gezeigt wird nur der Ersatzfilm: gleich umschalten, nicht erst an seinem Ende */
        final boolean now;

        Restart(long offset, boolean now) {
            super("Neubeginn ab " + offset);
            this.offset = offset;
            this.now = now;
        }
    }

    private static final int PACKET = TsFix.PACKET;
    private static final long SECOND = 90_000L;
    private static final long MASK = (1L << 33) - 1;
    private static final long NONE = Long.MIN_VALUE;

    // Ersatzfilm: kaum Daten auf viel Zeit (Maße wie in TsFix.Filler). Ein echter Sender steht meist schon nach
    // ENOUGH_FAST fest – der Film hätte bis dahin viel mehr Zeit hinter sich.
    private static final int ENOUGH = 600_000;
    private static final int ENOUGH_FAST = 250_000;
    private static final long FAST_SPAN = 10 * SECOND;
    private static final long FILM_SPAN = 60 * SECOND;
    private static final long FILM_SHORT = 5 * SECOND;

    // so viel der neuen Verbindung ansehen, um schon Bekanntes zu erkennen
    private static final int LOOK_UNITS = 6;
    private static final int LOOK_BYTES = 4_000_000;
    private static final long LOOK_SPAN = 3 * SECOND;

    /** nach einer Lücke mit dem Bild erst bei einem vollständigen Bild (Schlüsselbild) weiter, höchstens so lange warten */
    private static final long WAIT_KEY = 5 * SECOND / 2;
    /** Einheit ohne Ende (Strom mit nur einem Anfang): ab hier Pakete direkt weitergeben */
    private static final int UNIT_MAX = 6_000_000;
    /** so viele Einheiten je Strom merken (≥ 80 s Bild) */
    private static final int RING = 4096;

    /** erste Verbindung: gleich weitergeben, dabei auf den Ersatzfilm achten */
    private static final int FIRST = 0;
    private static final int PLAY = 1;
    /** neue Verbindung: erst ansehen, was kommt */
    private static final int HOLD = 2;
    /** Ersatzfilm: auslassen bis zur nächsten Verbindung */
    private static final int DROP = 3;

    /** ein Strom (PID): Bild, Ton, Untertitel, Tabelle */
    private static final class Stream {
        boolean pes;
        boolean video;
        boolean audio;
        /** Kennung des Formats (Bildgröße/Profil bzw. Abtastrate/Kanäle), 0 = unbekannt */
        long sig;

        // Paketzähler: zuletzt ausgegebener und Verschiebung für die laufende Verbindung
        int cc = -1;
        int ccShift;
        boolean ccNew = true;

        /** Zeit (DTS) der letzten ausgegebenen Einheit (entfaltet, Zeitlinie der Ausgabe) und spätester Anzeigezeitpunkt */
        long last = NONE;
        long lastShown = NONE;
        long step = 3600;
        /** schon Ausgegebenes auslassen (nach dem Neuverbinden) */
        boolean skipping;
        /** dabei zuletzt wiedererkannt: diese der gemerkten Einheiten */
        int seenAt;
        boolean waitKey;
        long waitSince = NONE;

        // laufende Einheit
        boolean open;
        /** schon ausgegeben – was ohne neuen Anfang noch kommt, geht direkt weiter */
        boolean done;
        boolean direct;
        byte[] data = new byte[PACKET * 16];
        int len;
        long time;
        long shown;
        int expected;
        int got;
        boolean key;

        // zuletzt ausgegebene Einheiten (nur Bild und Ton)
        long[] ringTime;
        int[] ringCrc;
        int[] ringSize;
        /** davor fehlt ein Stück (dort wurde angehängt) */
        boolean[] ringGap;
        boolean gapNext;
        int ringCount;
        int ringNext;

        int at(int i) {
            return (ringNext - ringCount + i + RING) % RING;
        }

        void remember(long t, int crc, int size) {
            if (ringTime == null) {
                ringTime = new long[RING];
                ringCrc = new int[RING];
                ringSize = new int[RING];
                ringGap = new boolean[RING];
            }
            ringTime[ringNext] = t;
            ringCrc[ringNext] = crc;
            ringSize[ringNext] = size;
            ringGap[ringNext] = gapNext;
            gapNext = false;
            ringNext = (ringNext + 1) % RING;
            if (ringCount < RING) ringCount++;
        }
    }

    /** eine vollständige Einheit der neuen Verbindung */
    private static final class Unit {
        int pid;
        boolean video;
        boolean audio;
        long time = -1;
        long shown = -1;
        long sig;
        boolean key;
        int expected;
        int got;
        int size;
        final CRC32 sum = new CRC32();
        int crc;
    }

    private final Sink out;
    private final TsFix.Timeline timeline;
    private final Stream[] streams = new Stream[8192];
    private final ArrayList<Stream> known = new ArrayList<>();

    private TsFix.Sync sync = new TsFix.Sync();
    private final byte[] buf = new byte[256 * 1024];
    private int n;
    private final TsFix.Visitor visitor = (b, o, pos) -> onPacket(b, o);

    private int phase = FIRST;
    /** wird auf alle Zeitstempel der laufenden Verbindung addiert */
    private long shift;
    /** letzte ausgegebene PCR (vor {@link TsFix.Timeline}) */
    private long lastPcr = -1;

    // laufende Verbindung: wie viel kam, für wie viel Zeit
    private long joinAt;
    private long bytes;
    private long span;
    private long pcr = -1;
    private long firstPcr = -1;
    private boolean video;
    private boolean audio;
    private long format;
    private boolean real;
    /** Strom, an dem beim Auslassen von schon Bekanntem die Stelle verfolgt wird (Bild, bei Radio Ton) */
    private Stream guide;
    /** er ist am Ende des Bekannten angekommen, ab jetzt gilt die Zeit */
    private boolean caughtUp;
    private int lost;
    private byte[] held = new byte[0];
    private int heldLen;
    private int heldUnits;
    private int heldAudio;

    /** der Player zeigt den Ersatzfilm (erste Verbindung) */
    private boolean filmShown;
    private boolean filler;
    private long filmFormat;

    // Nähte, an denen Zeit fehlt: Stelle im Player (ms) und im Zwischenspeicher
    private long firstOut = NONE;
    private long lastSeen;
    private long lastOut;
    private long seamPending = -1;
    private long[] seams = new long[0];

    /** überbrückte Abrisse: genau weiter bzw. angehängt */
    int exact;
    int appended;

    LiveSeam(Sink out) {
        this.out = out;
        timeline = new TsFix.Timeline((b, o, pos, offset) -> deliver(b, o));
    }

    /** es kommt gerade nur der Ersatzfilm des Anbieters */
    boolean filler() {
        return filler;
    }

    /**
     * Nähte, an denen ein Stück der Sendung fehlt, paarweise: Stelle im Player (ms) und Byte-Stelle, ab der es weiterging.
     * Wird nie verändert, nur ersetzt.
     */
    long[] seams() {
        return seams;
    }

    /** Daten der laufenden Verbindung, beliebig gestückelt */
    void feed(byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int k = Math.min(len, buf.length - n);
            System.arraycopy(b, off, buf, n, k);
            n += k;
            off += k;
            len -= k;
            int used = TsFix.scan(buf, n, false, 0, sync, visitor);
            System.arraycopy(buf, used, buf, 0, n - used);
            n -= used;
        }
    }

    /** Ab hier (Byte-Stelle {@code pos}) kommt eine neue Verbindung. */
    void join(long pos) throws IOException {
        TsFix.scan(buf, n, true, 0, sync, visitor);
        n = 0;
        sync = new TsFix.Sync();
        if (phase == HOLD) settle();
        else if (phase == FIRST && thin()) film();
        // angefangene Einheiten der alten Verbindung: das Ende fehlt
        for (Stream s : known) cut(s);
        phase = HOLD;
        joinAt = pos;
        bytes = 0;
        span = 0;
        pcr = -1;
        firstPcr = -1;
        video = false;
        audio = false;
        format = 0;
        real = false;
        heldLen = 0;
        heldUnits = 0;
        heldAudio = 0;
    }

    private void onPacket(byte[] b, int o) throws IOException {
        switch (phase) {
            case FIRST:
                note(b, o);
                if (isFilm()) {
                    film();
                    for (Stream s : known) cut(s);
                    return;
                }
                if (bytes >= ENOUGH) phase = PLAY;
                play(b, o);
                break;
            case PLAY:
                play(b, o);
                break;
            case HOLD:
                hold(b, o);
                break;
            default:
        }
    }

    // ------------------------------------------------------------------ echter Sender oder Ersatzfilm

    private void note(byte[] b, int o) {
        bytes += PACKET;
        long c = TsFix.pcrOf(b, o);
        if (c >= 0) {
            if (firstPcr < 0) firstPcr = c;
            if (pcr >= 0) {
                long d = TsFix.unwrap(c, pcr) - pcr;
                if (d > 0 && d <= 10 * SECOND) span += d;
            }
            pcr = c;
        }
        int p = TsFix.pesAt(b, o);
        if (p < 0) return;
        int sid = b[p + 3] & 0xFF;
        if (isVideo(sid)) {
            video = true;
            long f = TsFix.Filler.formatOf(b, o);
            if (f != 0) format = f;
        } else if (isAudio(sid)) {
            audio = true;
        }
    }

    private boolean isFilm() {
        return video && span >= FILM_SPAN && bytes < ENOUGH;
    }

    private boolean isReal() {
        return bytes >= ENOUGH || (bytes >= ENOUGH_FAST && span <= FAST_SPAN) || (!video && audio && span >= SECOND);
    }

    /** Verbindung schon zu Ende, bevor es feststand: (abgebrochener) Ersatzfilm? */
    private boolean thin() {
        if (!video) return false;
        if (span < FILM_SHORT) return format != 0 && format == filmFormat;
        return bytes < ENOUGH && bytes * FILM_SPAN < ENOUGH * span;
    }

    private void film() {
        if (phase == FIRST) filmShown = true;
        filler = true;
        filmFormat = format;
        phase = DROP;
        heldLen = 0;
    }

    private void hold(byte[] b, int o) throws IOException {
        if (heldLen + PACKET > held.length) held = Arrays.copyOf(held, Math.max(512 * 1024, held.length * 2));
        System.arraycopy(b, o, held, heldLen, PACKET);
        heldLen += PACKET;
        note(b, o);
        int p = TsFix.pesAt(b, o);
        if (p >= 0) {
            if (video ? isVideo(b[p + 3] & 0xFF) : isAudio(b[p + 3] & 0xFF)) heldUnits++;
            Stream s = streams[TsFix.pid(b, o)];
            if (s != null && s.audio) heldAudio++;
        }
        if (!real) {
            if (isReal()) {
                real = true;
            } else {
                if (isFilm()) film();
                return;
            }
        }
        // auch der Ton muss dabei sein, sonst ließe sich nur nach dem Bild anhängen
        boolean enough = heldUnits > LOOK_UNITS && (heldAudio > 2 || !hadAudio());
        if (enough || heldLen >= LOOK_BYTES || span >= LOOK_SPAN) enter();
    }

    private boolean hadAudio() {
        for (Stream s : known) if (s.audio && s.last != NONE) return true;
        return false;
    }

    /** die Verbindung riss schon wieder ab, bevor über sie entschieden war */
    private void settle() throws IOException {
        if (heldLen == 0) return;
        if (real) enter();
        else if (thin()) film();
        // sonst weniger als eine Sekunde: zu wenig, um den Anschluss zu bestimmen
    }

    // ------------------------------------------------------------------ Naht

    /** Es kommt wieder der Sender: Anschluss bestimmen, dann das Zurückgehaltene abspielen. */
    private void enter() throws IOException {
        List<Unit> units = unitsOf(held, heldLen);
        filler = false;
        if (filmShown) throw new Restart(joinAt, true);
        if (changed(units)) throw new Restart(joinAt, false);
        long same = overlap(units);
        boolean played = false;
        for (Stream s : known) if (s.last != NONE) played = true;
        if (same != NONE) {
            shift = same;
            exact++;
        } else if (played) {
            shift = append(units);
            appended++;
            seamPending = joinAt;
        }
        guide = null;
        caughtUp = false;
        lost = 0;
        for (Stream s : known) {
            if (same == NONE && played) s.gapNext = true;
            s.skipping = same != NONE && s.last != NONE;
            s.waitKey = same == NONE && played && s.video;
            s.waitSince = NONE;
            s.seenAt = -1;
            if (s.skipping && s.ringCount > 0 && (guide == null || (s.video && !guide.video))) guide = s;
        }
        phase = PLAY;
        int len = heldLen;
        heldLen = 0;
        for (int i = 0; i < len; i += PACKET) play(held, i);
        if (held.length > 1024 * 1024) held = new byte[0];
    }

    /** anderes Bild- oder Tonformat bzw. andere Ströme als bisher? */
    private boolean changed(List<Unit> units) {
        boolean oldVideo = false;
        boolean oldAudio = false;
        for (Stream s : known) {
            if (s.last == NONE) continue;
            oldVideo |= s.video;
            oldAudio |= s.audio;
        }
        if (!oldVideo && !oldAudio) return false;
        boolean newVideo = false;
        boolean newAudio = false;
        boolean sameAudio = false;
        for (Unit u : units) {
            Stream s = streams[u.pid];
            boolean was = s != null && s.last != NONE && s.video == u.video && s.audio == u.audio;
            if (u.video) {
                newVideo = true;
                if (!was) return true;
            } else {
                newAudio = true;
                sameAudio |= was;
            }
            if (was && s.sig != 0 && u.sig != 0 && s.sig != u.sig) return true;
        }
        return (oldVideo && !newVideo && newAudio) || (oldAudio && newAudio && !sameAudio);
    }

    /**
     * Schickt die neue Verbindung noch einmal, was schon da ist? Dann die Verschiebung ihrer Zeitstempel zur bisherigen
     * Zeitlinie, sonst {@link #NONE}. Entscheidend ist der Inhalt: Der Anbieter kann mit neuen Zeitstempeln beginnen, und
     * gleiche Zeitstempel können zu etwas Neuem gehören.
     */
    private long overlap(List<Unit> units) {
        long best = NONE;
        long bestScore = 0;
        ArrayList<Long> tried = new ArrayList<>();
        // am ehesten läuft die Zeitlinie einfach weiter
        tried.add(shift);
        long score = matches(units, shift);
        if (score > bestScore) {
            best = shift;
            bestScore = score;
        }
        int looked = 0;
        for (Unit u : units) {
            if (best == shift || looked >= 40 || tried.size() > 24) break;
            Stream s = streams[u.pid];
            if (u.time < 0 || u.size < 100 || s == null || s.ringCount == 0) continue;
            looked++;
            for (int k = s.ringCount - 1; k >= 0 && tried.size() <= 24; k--) {
                int i = s.at(k);
                if (s.ringCrc[i] != u.crc || s.ringSize[i] != u.size) continue;
                long c = (s.ringTime[i] - u.time) & MASK;
                if (tried.contains(c)) continue;
                tried.add(c);
                score = matches(units, c);
                if (score > bestScore) {
                    best = c;
                    bestScore = score;
                }
            }
        }
        return best;
    }

    /**
     * Bytes, die bei dieser Verschiebung mit schon Ausgegebenem übereinstimmen; 0 = passt nicht. Maßgeblich ist das Bild
     * (bei Radio der Ton): Den Ton kann der Anbieter beim neuen Verbinden anders in Stücke teilen, ohne dass es etwas
     * bedeutet. Stimmt er überein, zählt er mit – bei stehendem Bild findet nur er die richtige Stelle. Es genügt, dass
     * drei Bilder hintereinander passen: Danach kann eine Stelle kommen, die beim vorigen Abriss verloren ging.
     */
    private long matches(List<Unit> units, long by) {
        boolean pictures = false;
        for (Unit u : units) pictures |= u.video;
        int run = 0;
        int within = 0;
        long size = 0;
        long extra = 0;
        boolean counting = true;
        for (Unit u : units) {
            Stream s = streams[u.pid];
            if (u.time < 0 || s == null || s.ringCount == 0) continue;
            long t = TsFix.unwrap((u.time + by) & MASK, s.last);
            if (t > s.last || t < s.ringTime[s.at(0)]) continue;
            boolean hit = false;
            for (int k = s.ringCount - 1; k >= 0; k--) {
                int i = s.at(k);
                if (s.ringTime[i] < t) break;
                if (s.ringTime[i] == t && s.ringCrc[i] == u.crc && s.ringSize[i] == u.size) {
                    hit = true;
                    break;
                }
            }
            if (u.video != pictures) {
                if (hit) extra += u.size;
            } else if (counting) {
                within++;
                if (hit) {
                    run++;
                    size += u.size;
                } else if (run >= 3) {
                    counting = false;
                } else {
                    run = 0;
                    size = 0;
                }
            }
        }
        return run >= 3 || (run > 0 && run == within && size >= 20_000) ? size + extra : 0;
    }

    /** neue Verbindung hinten anhängen: Bild, Ton und PCR beginnen frühestens nach dem Ende des Bisherigen */
    private long append(List<Unit> units) {
        long s = NONE;
        long end = NONE;
        long start = NONE;
        long ref = NONE;
        for (Stream x : known) {
            if (x.last == NONE) continue;
            end = Math.max(end, x.last + x.step);
            Unit first = null;
            for (Unit u : units) {
                if (u.time < 0 || streams[u.pid] != x) continue;
                // Bild: ab dem ersten vollständigen Bild
                if (first == null || (x.video && u.key && !first.key)) first = u;
                if (first.key || !x.video) break;
            }
            if (first == null) continue;
            if (ref == NONE) ref = first.time;
            long t = TsFix.unwrap(first.time, ref);
            if (start == NONE || t < start) start = t;
            s = Math.max(s, x.last + x.step - t);
            // Bilder werden in anderer Reihenfolge gezeigt als gesendet: auch die Anzeige darf nicht zurückspringen
            if (x.video && first.shown >= 0 && x.lastShown != NONE) {
                s = Math.max(s, x.lastShown + x.step - TsFix.unwrap(first.shown, t));
            }
        }
        if (s == NONE) {
            if (end == NONE) return shift;
            for (Unit u : units) if (u.time >= 0 && start == NONE) start = u.time;
            return start == NONE ? shift : (end - start) & MASK;
        }
        if (lastPcr >= 0 && firstPcr >= 0) {
            long c = TsFix.unwrap(lastPcr, end) + 900 - TsFix.unwrap(firstPcr, ref);
            // nur, wenn die PCR wie üblich dicht bei Bild und Ton liegt
            if (c > s && c - s < 5 * SECOND) s = c;
        }
        return s & MASK;
    }

    // ------------------------------------------------------------------ Pakete weitergeben

    private Stream stream(int pid) {
        Stream s = streams[pid];
        if (s == null) {
            s = new Stream();
            streams[pid] = s;
            known.add(s);
        }
        return s;
    }

    /** angefangene Einheit verwerfen */
    private static void cut(Stream s) {
        s.open = false;
        s.done = false;
        s.len = 0;
        s.ccNew = true;
    }

    private void play(byte[] b, int o) throws IOException {
        int pid = TsFix.pid(b, o);
        if (pid == 0x1FFF) return; // Füllpaket
        Stream s = stream(pid);
        boolean payload = (b[o + 3] & 0x10) != 0;
        boolean start = payload && (b[o + 1] & 0x40) != 0;
        int p = start ? TsFix.pesAt(b, o) : -1;
        if (p >= 0 && !s.pes) {
            s.pes = true;
            int sid = b[p + 3] & 0xFF;
            s.video = isVideo(sid);
            s.audio = isAudio(sid) || (sid == 0xBD && audioSig(b, o, p) != 0);
        }
        if (!s.pes || s.direct) {
            // Tabellen usw.
            write(s, b, o);
            return;
        }
        if (start) {
            finish(s);
            s.open = true;
            s.done = false;
            s.len = 0;
            s.got = 0;
            s.time = p >= 0 ? TsFix.pesTime(b, o) : -1;
            s.shown = p >= 0 ? TsFix.pesPts(b, o) : -1;
            int length = p >= 0 ? ((b[p + 4] & 0xFF) << 8) | (b[p + 5] & 0xFF) : 0;
            s.expected = length == 0 ? 0 : length + 6;
            long sig = p < 0 ? 0 : s.video ? TsFix.Filler.formatOf(b, o) : s.audio ? audioSig(b, o, p) : 0;
            if (sig != 0) s.sig = sig;
            s.key = s.video && (sig != 0 || randomAccess(b, o));
        } else if (!s.open) {
            // mitten in einer Einheit (Anfang der Verbindung) bzw. nur PCR
            if (payload) s.ccNew = true;
            else if (!s.skipping && !s.waitKey) write(s, b, o);
            return;
        } else if (s.done) {
            // Länge stimmte nicht: Rest direkt hinterher
            write(s, b, o);
            return;
        }
        if (s.len + PACKET > s.data.length) s.data = Arrays.copyOf(s.data, s.data.length * 2);
        System.arraycopy(b, o, s.data, s.len, PACKET);
        s.len += PACKET;
        if (payload) s.got += o + PACKET - payloadAt(b, o);
        if (s.expected > 0 && s.got >= s.expected) {
            finish(s);
        } else if (s.len >= UNIT_MAX) {
            finish(s);
            s.direct = true;
        }
    }

    /** Einheit ist vollständig: ausgeben – oder auslassen, wenn sie schon da war bzw. auf ein ganzes Bild gewartet wird */
    private void finish(Stream s) throws IOException {
        if (!s.open || s.done) return;
        int crc = 0;
        int size = 0;
        if (s.video || s.audio) {
            CRC32 c = new CRC32();
            for (int i = 0; i < s.len; i += PACKET) size += sum(c, s.data, i, i == 0);
            crc = (int) c.getValue();
            if (s.skipping && s == guide) follow(s, crc, size);
        }
        long t = timeOf(s);
        boolean drop = false;
        if (s.skipping) {
            if (t == NONE || t <= s.last || (guide != null && !caughtUp)) drop = true;
            else s.skipping = false;
        } else if (s.waitKey) {
            if (s.key) {
                s.waitKey = false;
            } else {
                if (s.waitSince == NONE) s.waitSince = t;
                if (t == NONE || t - s.waitSince < WAIT_KEY) drop = true;
                else s.waitKey = false;
            }
        }
        if (drop) {
            cut(s);
            return;
        }
        if (t != NONE && (s.video || s.audio)) s.remember(t, crc, size);
        s.done = true;
        for (int i = 0; i < s.len; i += PACKET) write(s, s.data, i);
        s.len = 0;
        if (t != NONE) {
            if (s.last != NONE) {
                long d = t - s.last;
                if (d > 0 && d <= SECOND) s.step = d;
            }
            s.last = t;
            long shown = s.shown < 0 ? t : TsFix.unwrap((s.shown + shift) & MASK, t);
            // (nach einem Rücksprung innerhalb der Verbindung von vorn)
            if (shown > s.lastShown || s.lastShown - shown > 10 * SECOND) s.lastShown = shown;
            if (t > lastOut || lastOut - t > 60 * SECOND) lastOut = t;
        }
    }

    /** Zeit der laufenden Einheit in der Zeitlinie der Ausgabe */
    private long timeOf(Stream s) {
        return s.time < 0 ? NONE : TsFix.unwrap((s.time + shift) & MASK, s.last != NONE ? s.last : lastOut);
    }

    /**
     * Beim Auslassen Einheit für Einheit mitgehen: Fehlt im schon Gezeigten ein Stück (früherer Abriss, dort wurde
     * zusammengerückt), schickt der Anbieter es jetzt womöglich nach – es wird mit ausgelassen, und dahinter gilt eine
     * andere Verschiebung. Neu ist erst, was nach dem letzten Bekannten kommt.
     */
    private void follow(Stream s, int crc, int size) {
        if (s.time < 0 || caughtUp) return;
        int k = s.seenAt + 1;
        if (s.seenAt < 0) {
            long t = timeOf(s);
            while (k < s.ringCount && s.ringTime[s.at(k)] < t) k++;
        }
        for (int j = k; j < Math.min(k + 8, s.ringCount); j++) {
            int i = s.at(j);
            if (s.ringCrc[i] != crc || s.ringSize[i] != size) continue;
            s.seenAt = j;
            shift = (s.ringTime[i] - s.time) & MASK;
            if (j == s.ringCount - 1) caughtUp = true;
            return;
        }
        boolean gap = s.seenAt >= 0 && s.seenAt + 1 < s.ringCount && s.ringGap[s.at(s.seenAt + 1)];
        if (gap ? ++lost > RING : timeOf(s) > s.last) caughtUp = true;
    }

    private void write(Stream s, byte[] b, int o) throws IOException {
        TsFix.patch(b, o, shift);
        long c = TsFix.pcrOf(b, o);
        if (c >= 0) lastPcr = c;
        boolean payload = (b[o + 3] & 0x10) != 0;
        int cc = b[o + 3] & 0x0F;
        if (s.ccNew) {
            s.ccNew = false;
            s.ccShift = s.cc < 0 ? 0 : (s.cc + (payload ? 1 : 0) - cc) & 0x0F;
        }
        cc = (cc + s.ccShift) & 0x0F;
        s.cc = cc;
        b[o + 3] = (byte) ((b[o + 3] & 0xF0) | cc);
        timeline.packet(b, o, 0);
    }

    /** letzte Station: Zeiten der Nähte festhalten (0 ms = erster Zeitstempel, den der Player bekommt) */
    private void deliver(byte[] b, int o) throws IOException {
        long t = TsFix.pesTime(b, o);
        if (t >= 0) {
            if (firstOut == NONE) {
                firstOut = t;
                lastSeen = t;
            }
            lastSeen = TsFix.unwrap(t, lastSeen);
            if (seamPending >= 0) {
                long[] x = Arrays.copyOf(seams, seams.length + 2);
                x[seams.length] = Math.max(0L, (lastSeen - firstOut) / 90);
                x[seams.length + 1] = seamPending;
                seamPending = -1;
                seams = x;
            }
        }
        out.packet(b, o);
    }

    // ------------------------------------------------------------------ Pakete lesen

    private static boolean isVideo(int sid) {
        return (sid & 0xF0) == 0xE0;
    }

    private static boolean isAudio(int sid) {
        return (sid & 0xE0) == 0xC0;
    }

    private static boolean randomAccess(byte[] b, int o) {
        return (b[o + 3] & 0x20) != 0 && (b[o + 4] & 0xFF) > 0 && (b[o + 5] & 0x40) != 0;
    }

    /** Beginn der Nutzdaten (Ende des Pakets = keine) */
    private static int payloadAt(byte[] b, int o) {
        if ((b[o + 3] & 0x10) == 0) return o + PACKET;
        int p = o + 4;
        if ((b[o + 3] & 0x20) != 0) p += 1 + (b[o + 4] & 0xFF);
        return Math.min(p, o + PACKET);
    }

    /** Nutzdaten eines Pakets (ohne den Kopf mit den Zeitstempeln) in die Prüfsumme; liefert ihre Länge */
    private static int sum(CRC32 c, byte[] b, int o, boolean first) {
        int p = payloadAt(b, o);
        if (first) {
            int q = TsFix.pesAt(b, o);
            if (q >= 0) p = Math.min(q + 9 + (b[q + 8] & 0xFF), o + PACKET);
        }
        int len = o + PACKET - p;
        if (len > 0) c.update(b, p, len);
        return Math.max(len, 0);
    }

    /**
     * Kennung des Tonformats (Profil, Abtastrate, Kanäle), wenn die Einheit mit einem Ton-Kopf beginnt, sonst 0. AC3 nur
     * als „AC3“: wechselnde Kanalzahl kommt dort im laufenden Programm vor, und der Player macht sie mit.
     */
    private static long audioSig(byte[] b, int o, int p) {
        int q = p + 9 + (b[p + 8] & 0xFF);
        if (q + 7 > o + PACKET) return 0;
        int b0 = b[q] & 0xFF;
        int b1 = b[q + 1] & 0xFF;
        int b2 = b[q + 2] & 0xFF;
        int b3 = b[q + 3] & 0xFF;
        if (b0 == 0x0B && b1 == 0x77) return 0x0B77;
        if (b0 != 0xFF) return 0;
        if ((b1 & 0xF6) == 0xF0) return 0x1_0000_0000L | (long) (b1 & 0x08) << 16 | (long) (b2 & 0xFD) << 8 | (b3 & 0xC0);
        if ((b1 & 0xE0) == 0xE0 && (b1 & 0x06) != 0) {
            return 0x2_0000_0000L | (long) (b1 & 0x1E) << 16 | (long) (b2 & 0x0C) << 8 | ((b3 & 0xC0) == 0xC0 ? 1 : 0);
        }
        return 0;
    }

    /** vollständige Bild- und Toneinheiten in einem Stück Pakete, in der Reihenfolge ihres Endes */
    private static List<Unit> unitsOf(byte[] b, int len) {
        ArrayList<Unit> done = new ArrayList<>();
        Unit[] open = new Unit[8192];
        for (int o = 0; o < len; o += PACKET) {
            int pid = TsFix.pid(b, o);
            boolean payload = (b[o + 3] & 0x10) != 0;
            boolean start = payload && (b[o + 1] & 0x40) != 0;
            Unit u = open[pid];
            if (start) {
                if (u != null) close(u, done);
                open[pid] = null;
                int p = TsFix.pesAt(b, o);
                if (p < 0) continue;
                int sid = b[p + 3] & 0xFF;
                u = new Unit();
                u.pid = pid;
                u.video = isVideo(sid);
                u.audio = isAudio(sid) || (sid == 0xBD && audioSig(b, o, p) != 0);
                if (!u.video && !u.audio) continue;
                u.time = TsFix.pesTime(b, o);
                u.shown = TsFix.pesPts(b, o);
                u.sig = u.video ? TsFix.Filler.formatOf(b, o) : audioSig(b, o, p);
                u.key = u.video && (u.sig != 0 || randomAccess(b, o));
                int length = ((b[p + 4] & 0xFF) << 8) | (b[p + 5] & 0xFF);
                u.expected = length == 0 ? 0 : length + 6;
                open[pid] = u;
            }
            if (u == null || !payload) continue;
            u.size += sum(u.sum, b, o, start);
            u.got += o + PACKET - payloadAt(b, o);
            if (u.expected > 0 && u.got >= u.expected) {
                close(u, done);
                open[pid] = null;
            }
        }
        return done;
    }

    private static void close(Unit u, List<Unit> done) {
        u.crc = (int) u.sum.getValue();
        done.add(u);
    }
}
