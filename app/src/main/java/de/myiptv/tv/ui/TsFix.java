package de.myiptv.tv.ui;

import java.io.IOException;
import java.util.ArrayList;

/**
 * Durchgehende Zeitstempel für Live-Aufnahmen (MPEG-TS).
 * <p>
 * Reißt die Verbindung zum Anbieter während einer Aufnahme ab, verbindet der Zwischenspeicher neu – und viele
 * Anbieter starten den Stream dann neu: Die Zeitstempel (PCR, PTS, DTS) springen auf einen ganz anderen Wert. Der
 * Player rechnet die Länge aus erster und letzter PCR (Aufnahme vom 20.12.2026: angeblich 20 Stunden) und sucht
 * beim Spulen per Halbierung nach der PCR der Zielzeit – über einen Sprung hinweg findet er sie nicht und bleibt
 * hängen. Hier wird jeder Sprung herausgerechnet: Alles danach wird so verschoben, dass es nahtlos weiterläuft.
 * Kurze echte Lücken (bis {@link #PCR_FWD}) bleiben, wie sie sind.
 * <p>
 * Absichtlich reines Java ohne Android – so lässt es sich ohne Gerät prüfen. Verwendung:
 * {@link Stream} beim Aufnehmen (richtet die Pakete auch aus und wirft angeschnittene weg),
 * {@link #analyze}/{@link #apply} zum Reparieren vorhandener Dateien (an Ort und Stelle, Größe bleibt gleich).
 */
public final class TsFix {
    private TsFix() {
    }

    public static final int PACKET = 188;
    private static final byte SYNC = 0x47;
    private static final long WRAP = 1L << 33;
    private static final long MASK = WRAP - 1;
    private static final long SECOND = 90_000L;

    /** PCR darf so weit zurückgehen, ohne als Sprung zu gelten (sonst läuft sie nie rückwärts) */
    private static final long PCR_BACK = SECOND / 10;
    /** so weit darf die PCR vorspringen (Lücke durch Neuverbinden bei durchlaufendem Sender bleibt als Lücke) */
    private static final long PCR_FWD = 60 * SECOND;
    /**
     * PTS/DTS liegen üblicherweise etwas vor der PCR – so weit gelten sie als zur selben Zeitlinie gehörig. Vorn
     * etwas enger als bei der PCR: Ein PTS, der noch passt, gehört dann sicher zu einer PCR, die auch noch passt.
     */
    private static final long PES_BACK = SECOND;
    private static final long PES_FWD = PCR_FWD - SECOND;
    /** DTS eines Stroms darf so weit hinter seinen vorigen zurückfallen (sonst: Anbieter sendet Stück noch einmal) */
    private static final long PES_REPEAT = SECOND * 3 / 10;
    /** so viele Pakete höchstens auf die PCR einer neuen Zeitlinie warten (≈ 1,5 MB) */
    private static final int HOLD_MAX = 8000;
    /** üblicher Abstand zweier PCR (40 ms) und Vorlauf der PTS vor der PCR (0,5 s), solange nicht gemessen */
    private static final long DEFAULT_STEP = 3600;
    private static final long DEFAULT_LEAD = SECOND / 2;
    /**
     * Abstand an der Nahtstelle (100 ms): Ton und Bild der neuen Zeitlinie beginnen sonst teils minimal vor dem
     * Ende der alten (Test: Ton 16 ms zurück) – eine winzige Lücke stört den Player nicht, ein Rücksprung schon eher.
     */
    private static final long JUMP_GAP = SECOND / 10;

    /** bekommt jedes Paket (188 Bytes ab {@code off}) an Stelle {@code pos}, schon um {@code offset} verschoben */
    public interface PacketSink {
        void packet(byte[] buf, int off, long pos, long offset) throws IOException;
    }

    /** bekommt jedes gefundene Paket */
    public interface Visitor {
        void packet(byte[] buf, int off, long pos) throws IOException;

        /**
         * Angeschnittenes Paket (Verbindung abgerissen): nur die ersten {@code valid} Bytes gehören sicher dazu,
         * danach beginnt schon das nächste Paket. Beim Aufnehmen fällt es weg, beim Reparieren wird sein Kopf mit
         * verschoben (der Player liest es trotzdem).
         */
        default void cut(byte[] buf, int off, long pos, int valid) throws IOException {
        }
    }

    /** Lesen/Schreiben an beliebiger Stelle (Datei im Gerät oder auf dem NAS) */
    public interface RandomIo {
        long length() throws IOException;

        /** wie RandomAccessFile.read: liefert evtl. weniger, -1 am Ende */
        int read(long pos, byte[] b, int off, int len) throws IOException;

        void write(long pos, byte[] b, int off, int len) throws IOException;
    }

    /** Fortschritt; false = abbrechen */
    public interface Progress {
        boolean update(long done, long total);
    }

    // ------------------------------------------------------------------ Pakete finden

    /** Zustand der Paketsuche über mehrere Aufrufe */
    public static final class Sync {
        boolean synced;
        /** übersprungene Bytes (angeschnittene Pakete, Müll) */
        public long skipped;
    }

    /**
     * Sucht Pakete in buf[0, n) und gibt jedes gültige an {@code v} (Stelle = {@code base} + Index). Gültig heißt:
     * beginnt mit 0x47, und auch das nächste Paket beginnt mit 0x47 – sonst wurde es angeschnitten (Verbindung
     * abgerissen) und fällt weg. Nach einem Bruch gilt die Stelle wieder als gefunden, wenn drei Pakete in Folge
     * passen. Liefert, wie viele Bytes erledigt sind (Pakete und Übersprungenes); der Rest muss beim nächsten Aufruf
     * wieder vorn stehen. {@code eof}: danach kommt nichts mehr.
     */
    public static int scan(byte[] buf, int n, boolean eof, long base, Sync s, Visitor v) throws IOException {
        int i = 0;
        while (true) {
            if (s.synced) {
                if (i + PACKET > n) break;
                if (buf[i] != SYNC) {
                    s.synced = false;
                    continue;
                }
                if (i + PACKET < n) {
                    if (buf[i + PACKET] != SYNC) {
                        // dahinter kein Paket: dieses wurde angeschnitten – wo beginnt das nächste? (Folgt keins,
                        // ist der Rest nur Müll und darf mit verändert werden.)
                        int valid = PACKET;
                        for (int q = i + 1; q < i + PACKET; q++) {
                            if (buf[q] == SYNC && (q + PACKET >= n || buf[q + PACKET] == SYNC)) {
                                valid = q - i;
                                break;
                            }
                        }
                        v.cut(buf, i, base + i, valid);
                        s.synced = false;
                        s.skipped++;
                        i++;
                        continue;
                    }
                } else if (!eof) {
                    break; // auf das erste Byte des nächsten Pakets warten
                }
                v.packet(buf, i, base + i);
                i += PACKET;
            } else {
                int q = i;
                boolean found = false;
                while (q + 2 * PACKET < n) {
                    if (buf[q] == SYNC && buf[q + PACKET] == SYNC && buf[q + 2 * PACKET] == SYNC) {
                        found = true;
                        break;
                    }
                    q++;
                }
                if (!found && eof) {
                    // ganz am Ende reicht ein einzelnes vollständiges Paket
                    while (q + PACKET <= n) {
                        if (buf[q] == SYNC && (q + PACKET == n || buf[q + PACKET] == SYNC)) {
                            found = true;
                            break;
                        }
                        q++;
                    }
                }
                if (!found) {
                    if (eof) q = n;
                    s.skipped += q - i;
                    i = q;
                    break;
                }
                s.skipped += q - i;
                i = q;
                s.synced = true;
            }
        }
        return i;
    }

    // ------------------------------------------------------------------ Zeitstempel lesen/schreiben

    /** PCR-Basis (90 kHz) des Pakets oder -1 */
    static long pcrOf(byte[] b, int o) {
        if ((b[o + 3] & 0x20) == 0) return -1; // kein Anpassungsfeld
        int afLen = b[o + 4] & 0xFF;
        if (afLen < 7 || (b[o + 5] & 0x10) == 0) return -1;
        return ((long) (b[o + 6] & 0xFF) << 25) | ((long) (b[o + 7] & 0xFF) << 17) | ((long) (b[o + 8] & 0xFF) << 9)
            | ((long) (b[o + 9] & 0xFF) << 1) | ((b[o + 10] & 0xFF) >> 7);
    }

    private static void writePcr(byte[] b, int o, long base) {
        b[o + 6] = (byte) (base >> 25);
        b[o + 7] = (byte) (base >> 17);
        b[o + 8] = (byte) (base >> 9);
        b[o + 9] = (byte) (base >> 1);
        b[o + 10] = (byte) (((base & 1) << 7) | (b[o + 10] & 0x7F));
    }

    /** Stelle des PES-Kopfs (00 00 01 …) am Anfang der Nutzdaten oder -1 */
    static int pesAt(byte[] b, int o) {
        if ((b[o + 1] & 0x40) == 0) return -1; // hier beginnt keine Einheit
        int pid = ((b[o + 1] & 0x1F) << 8) | (b[o + 2] & 0xFF);
        if (pid < 0x20 || pid == 0x1FFF) return -1; // Tabellen bzw. Füllpakete
        int afc = (b[o + 3] >> 4) & 3;
        if ((afc & 1) == 0) return -1; // keine Nutzdaten
        int p = o + 4;
        if ((afc & 2) != 0) p += 1 + (b[o + 4] & 0xFF);
        if (p + 9 > o + PACKET) return -1;
        if (b[p] != 0 || b[p + 1] != 0 || b[p + 2] != 1) return -1;
        int sid = b[p + 3] & 0xFF;
        // Ton, Bild, private Daten (AC3, Untertitel) – Ströme ohne optionalen Kopf haben keine Zeitstempel
        if (!(sid == 0xBD || (sid >= 0xC0 && sid <= 0xEF) || (sid >= 0xFA && sid <= 0xFD))) return -1;
        if ((b[p + 6] & 0xC0) != 0x80) return -1;
        return p;
    }

    /** 5-Byte-Zeitstempel bei q gültig (Markierungsbits)? */
    private static boolean tsValid(byte[] b, int q) {
        return (b[q] & 1) == 1 && (b[q + 2] & 1) == 1 && (b[q + 4] & 1) == 1;
    }

    private static long readTs(byte[] b, int q) {
        return ((long) ((b[q] >> 1) & 7) << 30) | ((long) (b[q + 1] & 0xFF) << 22) | ((long) ((b[q + 2] & 0xFF) >> 1) << 15)
            | ((long) (b[q + 3] & 0xFF) << 7) | ((b[q + 4] & 0xFF) >> 1);
    }

    private static void writeTs(byte[] b, int q, long ts) {
        b[q] = (byte) ((b[q] & 0xF1) | (int) (((ts >> 30) & 7) << 1));
        b[q + 1] = (byte) (ts >> 22);
        b[q + 2] = (byte) ((((ts >> 15) & 0x7F) << 1) | (b[q + 2] & 1));
        b[q + 3] = (byte) (ts >> 7);
        b[q + 4] = (byte) (((ts & 0x7F) << 1) | (b[q + 4] & 1));
    }

    /** Stelle des PTS (bzw. bei {@code dts} des DTS) im Paket oder -1 */
    private static int tsPos(byte[] b, int o, int p, boolean dts) {
        return tsPos(b, o, p, dts, PACKET);
    }

    private static int tsPos(byte[] b, int o, int p, boolean dts, int limit) {
        int flags = (b[p + 7] >> 6) & 3;
        int hdr = b[p + 8] & 0xFF;
        int q;
        if (dts) {
            if (flags != 3 || hdr < 10) return -1;
            q = p + 14;
        } else {
            if ((flags & 2) == 0 || hdr < 5) return -1;
            q = p + 9;
        }
        if (q + 5 > o + limit || !tsValid(b, q)) return -1;
        return q;
    }

    /** DTS, sonst PTS des Pakets (Beginn einer Einheit) oder -1 */
    static long pesTime(byte[] b, int o) {
        int p = pesAt(b, o);
        if (p < 0) return -1;
        int q = tsPos(b, o, p, true);
        if (q < 0) q = tsPos(b, o, p, false);
        return q < 0 ? -1 : readTs(b, q);
    }

    /** PTS des Pakets (Beginn einer Einheit) oder -1 */
    static long pesPts(byte[] b, int o) {
        int p = pesAt(b, o);
        int q = p < 0 ? -1 : tsPos(b, o, p, false);
        return q < 0 ? -1 : readTs(b, q);
    }

    /** alle Zeitstempel des Pakets um {@code offset} (90 kHz) verschieben */
    static void patch(byte[] b, int o, long offset) {
        patch(b, o, offset, PACKET);
    }

    /** dasselbe, nur in den ersten {@code limit} Bytes (angeschnittenes Paket) */
    static void patch(byte[] b, int o, long offset, int limit) {
        if (offset == 0 || limit < 12) return;
        long pcr = pcrOf(b, o);
        if (pcr >= 0) writePcr(b, o, (pcr + offset) & MASK);
        int p = pesAt(b, o);
        if (p < 0 || p + 9 > o + limit) return;
        int q = tsPos(b, o, p, false, limit);
        if (q >= 0) writeTs(b, q, (readTs(b, q) + offset) & MASK);
        q = tsPos(b, o, p, true, limit);
        if (q >= 0) writeTs(b, q, (readTs(b, q) + offset) & MASK);
    }

    static int pid(byte[] b, int o) {
        return ((b[o + 1] & 0x1F) << 8) | (b[o + 2] & 0xFF);
    }

    /** {@code v} (0 … 2^33) so entfalten, dass es am nächsten an {@code ref} liegt */
    static long unwrap(long v, long ref) {
        long u = (ref & ~MASK) | v;
        if (u - ref > WRAP / 2) u -= WRAP;
        else if (ref - u > WRAP / 2) u += WRAP;
        return u;
    }

    // ------------------------------------------------------------------ Zeitlinie

    /**
     * Entscheidet je Paket die Verschiebung und gibt die Pakete (verschoben, in Reihenfolge) an {@code out}.
     * Maßstab ist die PCR: springt sie zurück oder weit vor, beginnt eine neue Zeitlinie – die wird hinten an die
     * alte angehängt. Ab dem ersten Zeitstempel der neuen Zeitlinie werden die Pakete kurz zurückgehalten, bis
     * deren erste PCR und deren erster PTS/DTS bekannt sind: Die Verschiebung wird so gewählt, dass beides nach
     * dem Ende der alten Zeitlinie liegt (sonst liefe Ton oder Bild an der Nahtstelle kurz rückwärts). Gehört die
     * nächste PCR doch zur alten Zeitlinie (einzelner verirrter Zeitstempel), bleibt alles, wie es war.
     */
    public static final class Timeline implements Visitor {
        private final PacketSink out;
        private long offset;
        private boolean haveClock;
        /** letzte (verschobene) PCR, entfaltet */
        private long clock;
        /** größter (verschobener) PTS/DTS bisher, entfaltet; MIN_VALUE = noch keiner */
        private long lastPes = Long.MIN_VALUE;
        private long step = DEFAULT_STEP;
        private long lead = DEFAULT_LEAD;
        private boolean holding;
        /** Bezugswert zum Entfalten der Zeitstempel der neuen Zeitlinie (ihr erster) */
        private long ref;
        /** erste PCR bzw. kleinster PTS/DTS der neuen Zeitlinie (entfaltet um ref), MIN_VALUE = noch keine(r) */
        private long newPcr;
        private long newPes;
        private final ArrayList<byte[]> held = new ArrayList<>();
        private final ArrayList<Long> heldPos = new ArrayList<>();
        /** letzter (verschobener, entfalteter) DTS/PTS je Strom (PID); MIN_VALUE = noch keiner */
        private final long[] lastByPid = new long[8192];
        /** so viele Sprünge wurden herausgerechnet */
        public int jumps;

        public Timeline(PacketSink out) {
            this.out = out;
            java.util.Arrays.fill(lastByPid, Long.MIN_VALUE);
        }

        /** passt die PCR (roh) zur bisherigen Zeitlinie? */
        private boolean pcrFits(long pcr) {
            long d = unwrap((pcr + offset) & MASK, clock) - clock;
            return d >= -PCR_BACK && d <= PCR_FWD;
        }

        @Override
        public void packet(byte[] b, int o, long pos) throws IOException {
            if (holding) {
                hold(b, o, pos);
                return;
            }
            long pcr = pcrOf(b, o);
            if (pcr >= 0) {
                if (!haveClock) {
                    haveClock = true;
                    clock = (pcr + offset) & MASK;
                } else if (pcrFits(pcr)) {
                    long d = unwrap((pcr + offset) & MASK, clock) - clock;
                    if (d >= 900 && d <= 9000) step = (step * 7 + d) / 8;
                } else {
                    startHold(pcr);
                    hold(b, o, pos);
                    return;
                }
            } else if (haveClock) {
                long t = pesTime(b, o);
                if (t >= 0) {
                    long u = unwrap((t + offset) & MASK, clock);
                    long l = u - clock;
                    long prev = lastByPid[pid(b, o)];
                    if (l < -PES_BACK || l > PES_FWD || (prev != Long.MIN_VALUE && u < prev - PES_REPEAT)) {
                        // Zeitstempel einer anderen Zeitlinie (bzw. Stück noch einmal gesendet), PCR noch nicht da
                        startHold(t);
                        hold(b, o, pos);
                        return;
                    }
                    if (l >= 0 && l <= 5 * SECOND) lead = (lead * 15 + l) / 16;
                }
            }
            emit(b, o, pos);
        }

        private void startHold(long firstRaw) {
            holding = true;
            ref = firstRaw;
            newPcr = Long.MIN_VALUE;
            newPes = Long.MIN_VALUE;
        }

        private void hold(byte[] b, int o, long pos) throws IOException {
            byte[] copy = new byte[PACKET];
            System.arraycopy(b, o, copy, 0, PACKET);
            held.add(copy);
            heldPos.add(pos);
            long pcr = pcrOf(b, o);
            if (pcr >= 0) {
                if (pcrFits(pcr)) {
                    // doch die alte Zeitlinie (einzelner verirrter Zeitstempel): alles bleibt, wie es war
                    release();
                    return;
                }
                if (newPcr == Long.MIN_VALUE) newPcr = unwrap(pcr, ref);
            }
            long t = pesTime(b, o);
            if (t >= 0) {
                long u = unwrap(t, ref);
                if (newPes == Long.MIN_VALUE || u < newPes) newPes = u;
            }
            if ((newPcr != Long.MIN_VALUE && newPes != Long.MIN_VALUE) || held.size() >= HOLD_MAX) {
                // neue Zeitlinie hinter die alte legen: erste PCR nach der letzten, erster PTS/DTS nach dem letzten
                long shift = Long.MIN_VALUE;
                if (newPcr != Long.MIN_VALUE) shift = clock + step + JUMP_GAP - newPcr;
                if (newPes != Long.MIN_VALUE) {
                    long after = (lastPes != Long.MIN_VALUE ? lastPes : clock + lead) + JUMP_GAP;
                    shift = Math.max(shift, after - newPes);
                }
                offset = shift & MASK;
                jumps++;
                if (newPcr == Long.MIN_VALUE) clock += step + JUMP_GAP; // ohne PCR: Uhr nur weiterrücken
                release();
            }
        }

        private void release() throws IOException {
            holding = false;
            for (int i = 0; i < held.size(); i++) emit(held.get(i), 0, heldPos.get(i));
            held.clear();
            heldPos.clear();
        }

        private void emit(byte[] b, int o, long pos) throws IOException {
            patch(b, o, offset);
            if (haveClock) {
                long pcr = pcrOf(b, o);
                if (pcr >= 0) {
                    long u = unwrap(pcr, clock);
                    if (u > clock && u - clock <= PCR_FWD + DEFAULT_STEP + JUMP_GAP + 60 * SECOND) clock = u;
                }
                long t = pesTime(b, o);
                if (t >= 0) {
                    long u = unwrap(t, clock);
                    // nur Werte der laufenden Zeitlinie (verirrte Zeitstempel nicht zum Maßstab machen)
                    if (u - clock >= -PES_BACK && u - clock <= PES_FWD) {
                        if (lastPes == Long.MIN_VALUE || u > lastPes) lastPes = u;
                        lastByPid[pid(b, o)] = u;
                    }
                }
            }
            out.packet(b, o, pos, offset);
        }

        /** am Ende: Zurückgehaltenes mit der bisherigen Verschiebung ausgeben */
        public void finish() throws IOException {
            if (holding) release();
        }
    }

    // ------------------------------------------------------------------ Ersatzfilm des Anbieters

    /**
     * Lässt den Ersatzfilm des Anbieters weg. Fällt ein Sender aus (oder hat ein Event noch nicht begonnen), schickt der
     * Anbieter statt eines Fehlers einen kurzen Film: 2,7 MB, aber laut Zeitmarken 10 Minuten lang, 5 Bilder/s, Ton
     * 8000 Hz mono – in Sekunden geladen, dann Verbindungsende, und beim Neuverbinden von vorn. In der Aufnahme vom
     * 21.12.2026 steckte er 8-mal am Anfang und 168-mal in einer Störung (28 Std. falsche Zeit). Der Player bleibt nach
     * so einem Stück stehen: Er richtet den Ton einmal auf 8000 Hz ein und kann den richtigen danach nicht abspielen.
     * <p>
     * Erkannt wird er daran, dass kaum Daten auf viel Zeit kommen: Nach jedem Neubeginn (PCR springt, anderes
     * Bildformat) werden die Pakete zurückgehalten, bis entweder {@link #ENOUGH} Bytes da sind (echter Sender, etwa
     * 1–2 s) oder vorher schon {@link #SPAN} Zeit vergangen wäre (Ersatzfilm → alles bis zum nächsten Neubeginn weg).
     */
    public static final class Filler implements Visitor {
        private static final long SPAN = 60 * SECOND;
        /** weniger als 10 kB je Sekunde (80 kbit/s) – so wenig hat nicht einmal ein Standbild mit Ton */
        private static final long ENOUGH = 600_000L;
        private static final long PCR_JUMP = 10 * SECOND;
        private static final long SHORT = 5 * SECOND;

        private final Visitor out;
        private boolean holding = true;
        private boolean dropping;
        private boolean video;
        private long firstPcr = -1;
        private long lastPcr = -1;
        /** Zeit seit dem Neubeginn laut PCR */
        private long span;
        private long bytes;
        private long format;
        private long fillerFormat = -1;
        /** Kennung des Bildformats je Strom (PID) */
        private final long[] formats = new long[8192];
        private final ArrayList<byte[]> held = new ArrayList<>();
        private final ArrayList<Long> heldPos = new ArrayList<>();
        /** Tabellen (PAT, PMT) direkt vor dem Paket, mit dem ein neuer Abschnitt auffällt – sie gehören schon dazu */
        private final ArrayList<byte[]> tables = new ArrayList<>();
        private final ArrayList<Long> tablesPos = new ArrayList<>();
        /** weggelassene Bytes */
        public long dropped;

        public Filler(Visitor out) {
            this.out = out;
        }

        /** gerade kommt nur der Ersatzfilm */
        public boolean dropping() {
            return dropping;
        }

        @Override
        public void packet(byte[] b, int o, long pos) throws IOException {
            boolean fresh = false;
            long pcr = pcrOf(b, o);
            if (pcr >= 0 && lastPcr >= 0) {
                long d = unwrap(pcr, lastPcr) - lastPcr;
                if (d < -PCR_BACK || d > PCR_JUMP) fresh = true;
                else span += d;
            }
            if (pcr >= 0) lastPcr = pcr;
            long f = formatOf(b, o);
            if (f != 0) {
                int pid = pid(b, o);
                if (formats[pid] != 0 && formats[pid] != f) fresh = true;
                formats[pid] = f;
            }
            if (fresh) restart();
            if (pcr >= 0 && firstPcr < 0) firstPcr = pcr;
            if (f != 0) {
                format = f;
                video = true;
            }
            if (holding) {
                add(held, heldPos, b, o, pos);
                bytes += PACKET;
                if (bytes >= ENOUGH) {
                    pass();
                } else if (video && span >= SPAN) {
                    drop();
                }
            } else if (dropping) {
                dropped += PACKET;
                if (isTable(b, o)) {
                    add(tables, tablesPos, b, o, pos);
                } else {
                    tables.clear();
                    tablesPos.clear();
                }
            } else {
                out.packet(b, o, pos);
            }
        }

        /** neuer Abschnitt: über das noch Zurückgehaltene entscheiden, dann von vorn */
        private void restart() throws IOException {
            ArrayList<byte[]> t = new ArrayList<>();
            ArrayList<Long> tp = new ArrayList<>();
            if (holding) {
                int i = held.size();
                while (i > 0 && isTable(held.get(i - 1), 0)) i--;
                while (held.size() > i) {
                    t.add(held.remove(i));
                    tp.add(heldPos.remove(i));
                }
                settle();
            } else if (dropping) {
                t.addAll(tables);
                tp.addAll(tablesPos);
                dropped -= (long) PACKET * t.size();
            }
            tables.clear();
            tablesPos.clear();
            held.addAll(t);
            heldPos.addAll(tp);
            bytes = (long) PACKET * t.size();
            holding = true;
            dropping = false;
            video = false;
            firstPcr = -1;
            span = 0;
        }

        /** zurückgehaltenes Stück, das schon zu Ende ist: Ersatzfilm (auch ein abgebrochener) oder echt? */
        private void settle() throws IOException {
            boolean thin = video && span >= SHORT && bytes * SPAN < ENOUGH * span;
            boolean again = span < SHORT && fillerFormat == format && video;
            if (thin || again) drop();
            else pass();
        }

        private void drop() {
            dropped += (long) PACKET * held.size();
            fillerFormat = format;
            held.clear();
            heldPos.clear();
            holding = false;
            dropping = true;
        }

        private void pass() throws IOException {
            holding = false;
            for (int i = 0; i < held.size(); i++) out.packet(held.get(i), 0, heldPos.get(i));
            held.clear();
            heldPos.clear();
        }

        /** Ende: Zurückgehaltenes ausgeben, wenn es nicht der Ersatzfilm ist */
        public void finish() throws IOException {
            if (holding) settle();
        }

        private static void add(ArrayList<byte[]> list, ArrayList<Long> at, byte[] b, int o, long pos) {
            byte[] copy = new byte[PACKET];
            System.arraycopy(b, o, copy, 0, PACKET);
            list.add(copy);
            at.add(pos);
        }

        /** Beginn einer Tabelle (PAT, PMT, Senderliste) – kein Bild, kein Ton, kein Füllpaket */
        private static boolean isTable(byte[] b, int o) {
            int pid = pid(b, o);
            if (pid < 0x20) return true;
            if (pid == 0x1FFF || (b[o + 1] & 0x40) == 0 || (b[o + 3] & 0x10) == 0) return false;
            int p = o + 4;
            if ((b[o + 3] & 0x20) != 0) p += 1 + (b[o + 4] & 0xFF);
            return p + 4 < o + PACKET && b[p] == 0 && b[p + 1] == 2; // Zeiger 0, Tabelle 2 = PMT
        }

        /** Kennung des Bildformats, wenn in diesem Paket ein Bild mit Formatangabe (SPS) beginnt, sonst 0 */
        static long formatOf(byte[] b, int o) {
            int p = pesAt(b, o);
            if (p < 0 || (b[p + 3] & 0xF0) != 0xE0) return 0;
            int end = o + PACKET;
            for (int i = p + 9 + (b[p + 8] & 0xFF); i + 16 <= end; i++) {
                if (b[i] != 0 || b[i + 1] != 0 || b[i + 2] != 1) continue;
                int h = b[i + 3] & 0xFF;
                boolean avc = h == 0x67 || h == 0x47 || h == 0x27;
                if (!avc && !(h == 0x42 && b[i + 4] == 1)) continue;
                // Profil, Stufe und Bildgröße stehen in den ersten 12 Bytes
                long x = 1125899906842597L;
                for (int k = 3; k < 15; k++) x = x * 31 + b[i + k];
                return x == 0 ? 1 : x;
            }
            return 0;
        }
    }

    // ------------------------------------------------------------------ Stromnummern

    /**
     * Gleiche Stromnummern (PID) in der ganzen Datei. Nach einem Abriss kann der Anbieter von einem anderen Server senden,
     * der Bild und Ton unter anderen Nummern schickt. Der Player liest die Liste der Ströme (PMT) nur einmal am Anfang:
     * Ab da käme bei ihm nichts mehr an, weder beim Abspielen noch beim Spulen (22.12.2026). Hier bekommt jeder spätere
     * Strom die Nummer des entsprechenden ersten; was es am Anfang nicht gab, fällt weg.
     */
    public static final class Pids implements Visitor {
        private final Visitor out;
        private byte[] firstPat;
        private byte[] firstPmt;
        private int firstPmtPid = -1;
        private int pmtPid = -1;
        private int[][] first;
        private int firstPcrPid = -1;
        private int pcrPid = -1;
        /** neue Nummer → alte, -1 = weglassen; null = alles wie am Anfang */
        private int[] map;
        /** so oft kamen Bild und Ton plötzlich unter anderen Nummern */
        public int changes;

        public Pids(Visitor out) {
            this.out = out;
        }

        @Override
        public void packet(byte[] b, int o, long pos) throws IOException {
            int pid = pid(b, o);
            boolean start = (b[o + 1] & 0x40) != 0;
            if (pid == 0 && start) {
                int p = pmtOf(b, o);
                if (p > 0) {
                    pmtPid = p;
                    if (firstPmtPid < 0) {
                        firstPmtPid = p;
                        firstPat = copy(b, o);
                    } else if (p != firstPmtPid) {
                        table(firstPat, b, o, pos);
                        return;
                    }
                }
            } else if (pid == pmtPid && pid > 0) {
                if (start) {
                    int[] pcr = {-1};
                    int[][] s = streamsOf(b, o, pcr);
                    if (s != null && first == null) {
                        first = s;
                        firstPcrPid = pcr[0];
                        firstPmt = copy(b, o);
                    } else if (s != null) {
                        compare(s, pcr[0]);
                    }
                }
                if (map != null || pid != firstPmtPid) {
                    if (start && firstPmt != null) table(firstPmt, b, o, pos);
                    return;
                }
            } else if (map != null && pid != 0x1FFF) {
                int to = map[pid];
                long pcr = pid == pcrPid ? pcrOf(b, o) : -1;
                if (pcr >= 0 && to != firstPcrPid) clock(pcr, pos);
                if (to < 0) return;
                if (to != pid) {
                    byte[] c = copy(b, o);
                    setPid(c, to);
                    out.packet(c, 0, pos);
                    return;
                }
            }
            out.packet(b, o, pos);
        }

        /** Tabelle vom Anfang an Stelle der jetzigen (Paketzähler bleibt) */
        private void table(byte[] t, byte[] b, int o, long pos) throws IOException {
            byte[] c = t.clone();
            c[3] = (byte) ((c[3] & 0xF0) | (b[o + 3] & 0x0F));
            out.packet(c, 0, pos);
        }

        /** Uhr (PCR) unter der Nummer vom Anfang: eigenes Paket ohne Nutzdaten */
        private void clock(long pcr, long pos) throws IOException {
            byte[] c = new byte[PACKET];
            java.util.Arrays.fill(c, (byte) 0xFF);
            c[0] = SYNC;
            c[1] = 0;
            setPid(c, firstPcrPid);
            c[3] = 0x20;
            c[4] = (byte) (PACKET - 5);
            c[5] = 0x10;
            c[10] = 0x7E;
            c[11] = 0;
            writePcr(c, 0, pcr);
            out.packet(c, 0, pos);
        }

        private void compare(int[][] now, int nowPcr) {
            int[] m = new int[8192];
            for (int i = 0; i < m.length; i++) m[i] = i;
            boolean[] used = new boolean[first.length];
            boolean[] done = new boolean[now.length];
            // gleiche Nummer, dann gleiche Art der Daten (z. B. AAC), dann wenigstens Bild zu Bild und Ton zu Ton
            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < now.length; i++) {
                    if (done[i] || now[i][2] == 0) continue;
                    for (int k = 0; k < first.length; k++) {
                        if (used[k] || first[k][2] != now[i][2]) continue;
                        if (round == 0 && first[k][0] != now[i][0]) continue;
                        if (round == 1 && first[k][1] != now[i][1]) continue;
                        used[k] = true;
                        done[i] = true;
                        m[now[i][0]] = first[k][0];
                        break;
                    }
                }
            }
            boolean other = nowPcr != firstPcrPid;
            for (int i = 0; i < now.length; i++) if (done[i] && m[now[i][0]] != now[i][0]) other = true;
            if (!other) {
                map = null;
                pcrPid = nowPcr;
                return;
            }
            for (int i = 0; i < now.length; i++) {
                if (done[i]) continue;
                // neuer Strom: unter seiner Nummer nur, wenn die am Anfang nicht vergeben war
                boolean taken = now[i][2] != 0;
                for (int[] f : first) taken |= f[0] == now[i][0];
                if (taken) m[now[i][0]] = -1;
            }
            if (map == null || !java.util.Arrays.equals(map, m)) changes++;
            map = m;
            pcrPid = nowPcr;
        }

        private static byte[] copy(byte[] b, int o) {
            byte[] c = new byte[PACKET];
            System.arraycopy(b, o, c, 0, PACKET);
            return c;
        }

        private static void setPid(byte[] b, int pid) {
            b[1] = (byte) ((b[1] & 0xE0) | (pid >> 8));
            b[2] = (byte) pid;
        }

        /** Beginn der Tabelle {@code id} im Paket, wenn sie ganz darin steht, sonst -1 */
        private static int section(byte[] b, int o, int id) {
            if ((b[o + 3] & 0x10) == 0) return -1;
            int p = o + 4;
            if ((b[o + 3] & 0x20) != 0) p += 1 + (b[o + 4] & 0xFF);
            if (p >= o + PACKET) return -1;
            p += 1 + (b[p] & 0xFF);
            if (p + 12 > o + PACKET || (b[p] & 0xFF) != id) return -1;
            int len = ((b[p + 1] & 0x0F) << 8) | (b[p + 2] & 0xFF);
            return len >= 9 && p + 3 + len <= o + PACKET ? p : -1;
        }

        /** Nummer der Stromliste des ersten Programms */
        private static int pmtOf(byte[] b, int o) {
            int p = section(b, o, 0);
            if (p < 0) return -1;
            int end = p + 3 + (((b[p + 1] & 0x0F) << 8) | (b[p + 2] & 0xFF)) - 4;
            for (int i = p + 8; i + 4 <= end; i += 4) {
                if (((b[i] & 0xFF) << 8 | (b[i + 1] & 0xFF)) != 0) return ((b[i + 2] & 0x1F) << 8) | (b[i + 3] & 0xFF);
            }
            return -1;
        }

        /** Ströme der Liste: {Nummer, Art der Daten, 1 = Bild / 2 = Ton / 0 = anderes}; null = nicht lesbar */
        private static int[][] streamsOf(byte[] b, int o, int[] pcr) {
            int p = section(b, o, 2);
            if (p < 0) return null;
            int end = p + 3 + (((b[p + 1] & 0x0F) << 8) | (b[p + 2] & 0xFF)) - 4;
            pcr[0] = ((b[p + 8] & 0x1F) << 8) | (b[p + 9] & 0xFF);
            int i = p + 12 + (((b[p + 10] & 0x0F) << 8) | (b[p + 11] & 0xFF));
            ArrayList<int[]> list = new ArrayList<>();
            while (i + 5 <= end) {
                int type = b[i] & 0xFF;
                int pid = ((b[i + 1] & 0x1F) << 8) | (b[i + 2] & 0xFF);
                int len = ((b[i + 3] & 0x0F) << 8) | (b[i + 4] & 0xFF);
                if (type == 6) {
                    // DVB: Tonart steht in der Beschreibung
                    for (int d = i + 5; d + 2 <= Math.min(end, i + 5 + len); d += 2 + (b[d + 1] & 0xFF)) {
                        int tag = b[d] & 0xFF;
                        if (tag == 0x6A) type = 0x81;
                        else if (tag == 0x7A) type = 0x87;
                    }
                }
                list.add(new int[]{pid, type, kindOf(type)});
                i += 5 + len;
            }
            return list.isEmpty() ? null : list.toArray(new int[0][]);
        }

        private static int kindOf(int type) {
            switch (type) {
                case 0x01: case 0x02: case 0x10: case 0x1B: case 0x24:
                    return 1;
                case 0x03: case 0x04: case 0x0F: case 0x11: case 0x81: case 0x87:
                    return 2;
                default:
                    return 0;
            }
        }
    }

    // ------------------------------------------------------------------ Bild- und Tonformat

    /**
     * Format einer Einheit, deren Kopf (00 00 01 …) bei {@code p} beginnt: oben die Art wie in der Stromliste (0x0F AAC,
     * 0x1B H.264 …), unten eine Kennung aus Abtastrate/Kanälen bzw. Profil/Bildgröße. 0 = hier nicht zu erkennen.
     */
    static long esFormat(byte[] b, int p, int end) {
        if (p < 0 || p + 9 > end || b[p] != 0 || b[p + 1] != 0 || b[p + 2] != 1) return 0;
        int sid = b[p + 3] & 0xFF;
        int q = p + 9 + (b[p + 8] & 0xFF);
        if ((sid & 0xF0) == 0xE0) {
            for (int i = q; i + 16 <= end; i++) {
                if (b[i] != 0 || b[i + 1] != 0 || b[i + 2] != 1) continue;
                int h = b[i + 3] & 0xFF;
                boolean avc = h == 0x67 || h == 0x47 || h == 0x27;
                if (!avc && !(h == 0x42 && b[i + 4] == 1)) continue;
                int x = 17;
                for (int k = 3; k < 15; k++) x = x * 31 + b[i + k];
                return ((avc ? 0x1BL : 0x24L) << 32) | (x & 0xFFFFFFFFL);
            }
            return 0;
        }
        return (sid & 0xE0) == 0xC0 || sid == 0xBD || sid == 0xFD ? audioFormat(b, q, end) : 0;
    }

    /** Tonformat, wenn bei {@code q} ein Ton-Kopf beginnt, sonst 0 */
    static long audioFormat(byte[] b, int q, int end) {
        if (q + 7 > end) return 0;
        int b0 = b[q] & 0xFF;
        int b1 = b[q + 1] & 0xFF;
        int b2 = b[q + 2] & 0xFF;
        int b3 = b[q + 3] & 0xFF;
        // AC3 und LATM: Wechsel darin macht der Player selbst mit
        if (b0 == 0x0B && b1 == 0x77) return ((b[q + 5] & 0xFF) >> 3 > 10 ? 0x87L : 0x81L) << 32;
        if (b0 == 0x56 && (b1 & 0xE0) == 0xE0) return 0x11L << 32;
        if (b0 != 0xFF || (b1 & 0xE0) != 0xE0) return 0;
        int rate = (b2 >> 2) & 15;
        if ((b1 & 0xF6) == 0xF0) {
            if (rate > 12) return 0;
            return (0x0FL << 32) | (b1 & 8) << 12 | (b2 >> 6) << 8 | rate << 4 | (b2 & 1) << 2 | b3 >> 6;
        }
        // MPEG-Ton: Version, Ebene, Abtastrate, mono
        if ((b1 & 6) == 0 || (b1 & 0x18) == 8 || (b2 >> 4) == 15 || (b2 >> 4) == 0 || (rate & 3) == 3) return 0;
        return (0x03L << 32) | (b1 & 0x1E) << 8 | (rate & 3) << 4 | (b3 >> 6 == 3 ? 1 : 0);
    }

    // ------------------------------------------------------------------ Auffälligkeiten

    /**
     * Schreibt beim Prüfen/Reparieren mit, was in der Aufnahme passiert (Lücken, andere Formate, andere Stromnummern) –
     * mit Spielzeit und Byte-Stelle, zur Fehlersuche ohne die Datei selbst. Keine Bild- oder Toninhalte.
     */
    public static final class Report implements PacketSink {
        private static final int MAX = 300;
        private final ArrayList<String> lines = new ArrayList<>();
        private final long[] formats = new long[8192];
        private final long[] lastPes = new long[8192];
        private final long[] units = new long[8192];
        private long firstTime = -1;
        private long clock = -1;
        private long lastOffset;
        Pids pids;
        private int seenChanges;
        /** so oft wechselt das Bild- oder Tonformat */
        public int formatChanges;
        private int more;

        Report() {
            java.util.Arrays.fill(lastPes, -1);
        }

        private void add(long pos, String what) {
            if (lines.size() >= MAX) {
                more++;
                return;
            }
            long s = clock >= 0 && firstTime >= 0 ? Math.max(0, clock - firstTime) / SECOND : 0;
            lines.add(String.format(java.util.Locale.ROOT, "%d:%02d:%02d @%d %s", s / 3600, s / 60 % 60, s % 60, pos, what));
        }

        @Override
        public void packet(byte[] b, int o, long pos, long offset) {
            if (offset != lastOffset) {
                add(pos, "Zeitsprung herausgerechnet: " + unwrap((offset - lastOffset) & MASK, 0) / 90 + " ms");
                lastOffset = offset;
            }
            if (pids != null && pids.changes != seenChanges) {
                seenChanges = pids.changes;
                add(pos, "andere Stromnummern");
            }
            int pid = pid(b, o);
            long pcr = pcrOf(b, o);
            if (pcr >= 0) {
                if (firstTime < 0) firstTime = pcr;
                long u = clock < 0 ? pcr : unwrap(pcr, clock);
                if (clock >= 0 && u - clock > SECOND) add(pos, "Lücke " + (u - clock) / 90 + " ms");
                if (u > clock) clock = u;
            }
            int p = pesAt(b, o);
            if (p < 0) return;
            units[pid]++;
            long t = pesTime(b, o);
            if (t >= 0 && clock >= 0) {
                t = unwrap(t, clock);
                if (lastPes[pid] >= 0 && Math.abs(t - lastPes[pid]) > SECOND) {
                    add(pos, "PID " + pid + ": Zeit " + (t - lastPes[pid]) / 90 + " ms weiter");
                }
                lastPes[pid] = t;
            }
            long f = esFormat(b, p, o + PACKET);
            if (f != 0 && f != formats[pid]) {
                if (formats[pid] != 0) formatChanges++;
                formats[pid] = f;
                add(pos, "PID " + pid + ": Format " + Long.toHexString(f));
            }
        }

        public String text() {
            StringBuilder s = new StringBuilder();
            for (String l : lines) s.append(l).append('\n');
            if (more > 0) s.append("… und ").append(more).append(" weitere\n");
            for (int i = 0; i < 8192; i++) {
                if (units[i] == 0) continue;
                s.append("PID ").append(i).append(": ").append(units[i]).append(" Einheiten, letzte ")
                    .append(lastPes[i] < 0 || firstTime < 0 ? -1 : (lastPes[i] - firstTime) / SECOND).append(" s\n");
            }
            return s.toString();
        }
    }

    // ------------------------------------------------------------------ falsches Programm

    /**
     * Passt auf, ob nach einem Abriss (oder mittendrin) noch derselbe Sender kommt. In der Aufnahme vom 22.12.2026 schickte
     * der Anbieter nach zweieinhalb Stunden Football unter derselben Adresse bis zum Ende Matratzenwerbung. Am Inhalt lässt
     * sich das nicht erkennen, aber daran, dass Bild, Ton oder Stromnummern anders aufgebaut sind als bisher. Verdächtiges
     * wird zurückgehalten, bis {@link FeedWatch} entschieden hat (neu verbinden, anderer Sender – oder doch nehmen).
     */
    static final class Gate implements Visitor {
        /** so viel gilt als eingespielt, erst danach fällt ein Wechsel mitten in der Verbindung auf */
        private static final long SETTLED = 20_000_000L;
        private static final int PROBE = 2_000_000;
        private static final int SUSPECT_MAX = 12_000_000;

        private final Visitor out;
        private final boolean on;
        private final java.util.HashSet<Long> known = new java.util.HashSet<>();
        private final long[] byPid = new long[8192];
        private final java.util.HashSet<Long> section = new java.util.HashSet<>();
        private long passed;
        private long sincePassed;
        private boolean checking;
        private boolean foreign;
        /** beim nächsten Beginn zählt der bisherige Aufbau nicht (Ausweichsender) */
        private boolean other;
        /** alles nehmen (nichts Besseres gefunden) */
        private boolean all;
        private boolean original = true;
        private java.util.HashSet<Long> rejected = new java.util.HashSet<>();
        private byte[] probe = new byte[0];
        private int probeLen;
        private byte[] suspect = new byte[0];
        private int suspectLen;

        Gate(Visitor out, boolean on) {
            this.out = out;
            this.on = on;
        }

        boolean foreign() {
            return foreign;
        }

        /** seit dem letzten Beginn einer Verbindung kommt Brauchbares durch */
        boolean passing() {
            return !foreign && !checking && sincePassed > 0;
        }

        /** wieder derselbe Aufbau wie vor dem ersten Verdacht */
        boolean original() {
            return original;
        }

        /** hier beginnt eine neue Verbindung; {@code other}: von einem anderen Sender */
        void section(boolean other) {
            if (!on) return;
            this.other = other;
            foreign = false;
            checking = passed > 0;
            sincePassed = 0;
            probeLen = 0;
            section.clear();
            java.util.Arrays.fill(byPid, 0);
        }

        /** nichts Besseres gefunden: Zurückgehaltenes und alles Weitere nehmen */
        void acceptAll() throws IOException {
            all = true;
            if (foreign) {
                foreign = false;
                original = false;
                release();
            }
        }

        void watchAgain() {
            all = false;
        }

        private void release() throws IOException {
            int n = suspectLen;
            suspectLen = 0;
            for (int i = 0; i < n; i += PACKET) pass(suspect, i, 0);
            suspect = new byte[0];
        }

        private void pass(byte[] b, int o, long pos) throws IOException {
            passed += PACKET;
            sincePassed += PACKET;
            out.packet(b, o, pos);
        }

        /** Aufbau-Merkmal des Pakets: Bild- oder Tonformat bzw. Stromliste; 0 = keins */
        private static long trait(byte[] b, int o) {
            int p = pesAt(b, o);
            if (p >= 0) {
                long f = esFormat(b, p, o + PACKET);
                // Stereo/Mehrkanal wechselt auch im laufenden Programm
                return f == 0 || isVideo(f) ? f : f & ~0xFL;
            }
            if ((b[o + 1] & 0x40) == 0) return 0;
            int pid = pid(b, o);
            if (pid < 0x10 || pid == 0x1FFF) return 0;
            int[] pcr = {-1};
            int[][] s = Pids.streamsOf(b, o, pcr);
            if (s == null) return 0;
            long x = pcr[0];
            for (int[] t : s) if (t[2] == 1) x = x * 8209 + t[0] * 31L + t[1];
            return Long.MIN_VALUE | x;
        }

        private static boolean isVideo(long f) {
            return f > 0 && (f >>> 32 == 0x1B || f >>> 32 == 0x24);
        }

        @Override
        public void packet(byte[] b, int o, long pos) throws IOException {
            if (!on) {
                out.packet(b, o, pos);
                return;
            }
            if (foreign) {
                doubt(b, o);
                return;
            }
            long t = trait(b, o);
            if (checking) {
                if (t != 0) section.add(t);
                if (probeLen + PACKET > probe.length) probe = java.util.Arrays.copyOf(probe, Math.max(256 * 1024, probe.length * 2));
                System.arraycopy(b, o, probe, probeLen, PACKET);
                probeLen += PACKET;
                if (probeLen >= PROBE || complete()) decide();
                return;
            }
            if (t != 0 && !all) {
                int pid = pid(b, o);
                boolean changed = t > 0 && byPid[pid] != 0 && byPid[pid] != t && !known.contains(t);
                if (changed && passed > SETTLED) {
                    section.clear();
                    section.add(t);
                    reject();
                    doubt(b, o);
                    return;
                }
                if (t > 0) byPid[pid] = t;
                known.add(t);
            }
            pass(b, o, pos);
        }

        private boolean complete() {
            boolean v = false;
            boolean a = false;
            boolean l = false;
            for (long t : section) {
                if (t < 0) l = true;
                else if (isVideo(t)) v = true;
                else a = true;
            }
            return v && a && l;
        }

        /** Bild und Stromliste müssen bekannt sein, vom Ton wenigstens einer */
        private boolean same() {
            boolean sound = false;
            boolean soundKnown = false;
            for (long t : section) {
                boolean k = known.contains(t);
                if (t < 0 || isVideo(t)) {
                    if (!k) return false;
                } else {
                    sound = true;
                    soundKnown |= k;
                }
            }
            return !sound || soundKnown;
        }

        private void decide() throws IOException {
            checking = false;
            boolean same = same();
            // vom Ausweichsender kommt genau dasselbe wie das eben Abgelehnte: auch nicht nehmen
            if (other ? section.equals(rejected) : !same && !all) {
                reject();
                for (int i = 0; i < probeLen; i += PACKET) doubt(probe, i);
                probeLen = 0;
                return;
            }
            if (other) {
                known.clear();
                known.addAll(section);
            }
            original = same || other;
            if (all && !same) release();
            suspectLen = 0;
            suspect = new byte[0];
            int n = probeLen;
            probeLen = 0;
            for (int i = 0; i < n; i += PACKET) pass(probe, i, 0);
            probe = new byte[0];
        }

        private void reject() {
            foreign = true;
            rejected = new java.util.HashSet<>(section);
        }

        private void doubt(byte[] b, int o) {
            if (other || suspectLen + PACKET > SUSPECT_MAX) return;
            if (suspectLen + PACKET > suspect.length) {
                suspect = java.util.Arrays.copyOf(suspect, Math.min(SUSPECT_MAX + PACKET, Math.max(512 * 1024, suspect.length * 2)));
            }
            System.arraycopy(b, o, suspect, suspectLen, PACKET);
            suspectLen += PACKET;
        }

        /** Ende der Aufnahme: noch nicht Entschiedenes lieber behalten */
        void finish() throws IOException {
            if (!on) return;
            if (checking && probeLen > 0) decide();
            if (foreign) acceptAll();
        }
    }

    // ------------------------------------------------------------------ Aufnehmen

    /**
     * Beim Aufnehmen: nimmt beliebige Stücke des Streams, gibt nur ganze, gültige Pakete mit durchgehenden
     * Zeitstempeln an {@code out} (angeschnittene Pakete an Abrissstellen fallen weg – die Datei besteht danach
     * lückenlos aus 188-Byte-Paketen).
     */
    public static final class Stream {
        private final Timeline timeline;
        private final Filler filler;
        private final Pids pids;
        private final Sync sync = new Sync();
        private final byte[] buf = new byte[256 * 1024];
        private int n;
        private long base;

        final Gate gate;

        public Stream(PacketSink out) {
            this(out, false);
        }

        /** {@code guard}: auf ein falsches Programm achten ({@link Gate}, nur beim Aufnehmen) */
        public Stream(PacketSink out, boolean guard) {
            timeline = new Timeline(out);
            pids = new Pids(timeline);
            gate = new Gate(pids, guard);
            filler = new Filler(gate);
        }

        /** ab hier kommen die Daten einer neuen Verbindung; {@code other}: von einem anderen Sender */
        public void join(boolean other) throws IOException {
            scan(buf, n, true, base, sync, filler);
            base += n;
            n = 0;
            sync.synced = false;
            filler.restart();
            gate.section(other);
        }

        public void feed(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                int k = Math.min(len, buf.length - n);
                System.arraycopy(b, off, buf, n, k);
                n += k;
                off += k;
                len -= k;
                int used = scan(buf, n, false, base, sync, filler);
                System.arraycopy(buf, used, buf, 0, n - used);
                n -= used;
                base += used;
            }
        }

        /** Ende: restliche Pakete ausgeben */
        public void finish() throws IOException {
            scan(buf, n, true, base, sync, filler);
            base += n;
            n = 0;
            filler.finish();
            gate.finish();
            timeline.finish();
        }

        public int jumps() {
            return timeline.jumps;
        }

        /** so oft kamen Bild und Ton unter anderen Nummern */
        public int pidChanges() {
            return pids.changes;
        }

        /** so viele Bytes Ersatzfilm wurden weggelassen */
        public long filler() {
            return filler.dropped;
        }

        /** gerade kommt nur der Ersatzfilm */
        public boolean fillerNow() {
            return filler.dropping();
        }

        public long skipped() {
            return sync.skipped;
        }
    }

    // ------------------------------------------------------------------ Reparieren

    /** Ergebnis der Prüfung: ab Stelle pos[i] gilt Verschiebung offset[i] (leer = alles in Ordnung) */
    public static final class Plan {
        public final long[] pos;
        public final long[] offset;
        public final int jumps;
        /**
         * Ersatzfilm des Anbieters oder andere Stromnummern gefunden: an Ort und Stelle geht nichts, die Datei muss neu
         * geschrieben werden
         */
        public final boolean rewrite;

        Plan(long[] pos, long[] offset, int jumps, boolean rewrite) {
            this.rewrite = rewrite;
            this.pos = pos;
            this.offset = offset;
            this.jumps = jumps;
        }

        public boolean needed() {
            return pos.length > 0;
        }

        /** so viele Bytes muss {@link #apply} lesen und schreiben */
        public long bytesToWrite(long length) {
            return pos.length == 0 ? 0 : length - pos[0];
        }
    }

    private static final int CHUNK = 1024 * 1024;

    private static int readFully(RandomIo io, long pos, byte[] b, int len) throws IOException {
        int done = 0;
        while (done < len) {
            int k = io.read(pos + done, b, done, len - done);
            if (k <= 0) break;
            done += k;
        }
        return done;
    }

    /** Datei lesen und feststellen, wo die Zeitstempel springen (schreibt nichts) */
    public static Plan analyze(RandomIo io, Report report, Progress p) throws IOException {
        final long len = io.length();
        final ArrayList<long[]> changes = new ArrayList<>();
        final long[] last = {0};
        Timeline t = new Timeline((b, o, pos, off) -> {
            if (off != last[0]) {
                changes.add(new long[]{pos, off});
                last[0] = off;
            }
            if (report != null) report.packet(b, o, pos, off);
        });
        Pids pids = new Pids(t);
        if (report != null) report.pids = pids;
        Filler f = new Filler(pids);
        Sync s = new Sync();
        byte[] buf = new byte[CHUNK];
        long pos = 0;
        while (pos < len) {
            int n = readFully(io, pos, buf, (int) Math.min(CHUNK, len - pos));
            if (n <= 0) break;
            boolean eof = pos + n >= len;
            int used = scan(buf, n, eof, pos, s, f);
            if (used <= 0) break;
            pos += used;
            if (f.dropped > 0 || pids.changes > 0) return new Plan(new long[0], new long[0], 0, true);
            if (p != null && !p.update(pos, len)) throw new IOException("abgebrochen");
        }
        f.finish();
        if (f.dropped > 0 || pids.changes > 0) return new Plan(new long[0], new long[0], 0, true);
        t.finish();
        long[] ps = new long[changes.size()];
        long[] os = new long[changes.size()];
        for (int i = 0; i < ps.length; i++) {
            ps[i] = changes.get(i)[0];
            os[i] = changes.get(i)[1];
        }
        return new Plan(ps, os, t.jumps, false);
    }

    /** Ziel der neu geschriebenen Datei */
    public interface Sink {
        void write(byte[] b, int len) throws IOException;
    }

    /**
     * Datei ohne Ersatzfilm, mit durchgehenden Zeitstempeln und Stromnummern neu schreiben; liefert die weggelassenen
     * Bytes (Ersatzfilm)
     */
    public static long rewrite(RandomIo io, Sink sink, Report report, Progress p) throws IOException {
        final long len = io.length();
        final byte[] out = new byte[PACKET * 5577]; // knapp 1 MB
        final int[] n = {0};
        Stream s = new Stream((b, o, pos, off) -> {
            if (report != null) report.packet(b, o, pos, off);
            System.arraycopy(b, o, out, n[0], PACKET);
            n[0] += PACKET;
            if (n[0] == out.length) {
                sink.write(out, n[0]);
                n[0] = 0;
            }
        });
        if (report != null) report.pids = s.pids;
        byte[] buf = new byte[CHUNK];
        long pos = 0;
        while (pos < len) {
            int k = readFully(io, pos, buf, (int) Math.min(CHUNK, len - pos));
            if (k <= 0) throw new IOException("Datei endet zu früh");
            s.feed(buf, 0, k);
            pos += k;
            if (p != null && !p.update(pos, len)) throw new IOException("abgebrochen");
        }
        s.finish();
        if (n[0] > 0) sink.write(out, n[0]);
        return s.filler();
    }

    /** Verschiebungen aus {@code plan} an Ort und Stelle schreiben (ab der ersten Sprungstelle; Größe bleibt gleich) */
    public static void apply(RandomIo io, Plan plan, Progress p) throws IOException {
        if (!plan.needed()) return;
        final long len = io.length();
        final long start = plan.pos[0];
        Sync s = new Sync();
        s.synced = true; // die erste Sprungstelle ist ein gültiges Paket
        byte[] buf = new byte[CHUNK];
        final int[] idx = {0};
        final boolean[] dirty = {false};
        Visitor v = new Visitor() {
            private long offsetAt(long pos) {
                while (idx[0] + 1 < plan.pos.length && plan.pos[idx[0] + 1] <= pos) idx[0]++;
                return plan.pos[idx[0]] <= pos ? plan.offset[idx[0]] : 0;
            }

            @Override
            public void packet(byte[] b, int o, long pos) {
                long off = offsetAt(pos);
                if (off != 0) {
                    patch(b, o, off);
                    dirty[0] = true;
                }
            }

            @Override
            public void cut(byte[] b, int o, long pos, int valid) {
                // sein Kopf gehört noch zum Stück davor – sonst sähe der Player hier einen Zeitstempel der alten Zeitlinie
                long off = offsetAt(pos);
                if (off != 0) {
                    patch(b, o, off, valid);
                    dirty[0] = true;
                }
            }
        };
        long pos = start;
        while (pos < len) {
            int n = readFully(io, pos, buf, (int) Math.min(CHUNK, len - pos));
            if (n <= 0) break;
            boolean eof = pos + n >= len;
            dirty[0] = false;
            int used = scan(buf, n, eof, pos, s, v);
            if (used <= 0) break;
            if (dirty[0]) io.write(pos, buf, 0, used);
            pos += used;
            if (p != null && !p.update(pos - start, len - start)) throw new IOException("abgebrochen");
        }
    }
}
