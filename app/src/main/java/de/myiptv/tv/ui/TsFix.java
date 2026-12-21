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

    // ------------------------------------------------------------------ Aufnehmen

    /**
     * Beim Aufnehmen: nimmt beliebige Stücke des Streams, gibt nur ganze, gültige Pakete mit durchgehenden
     * Zeitstempeln an {@code out} (angeschnittene Pakete an Abrissstellen fallen weg – die Datei besteht danach
     * lückenlos aus 188-Byte-Paketen).
     */
    public static final class Stream {
        private final Timeline timeline;
        private final Filler filler;
        private final Sync sync = new Sync();
        private final byte[] buf = new byte[256 * 1024];
        private int n;
        private long base;

        public Stream(PacketSink out) {
            timeline = new Timeline(out);
            filler = new Filler(timeline);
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
            timeline.finish();
        }

        public int jumps() {
            return timeline.jumps;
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
        /** Ersatzfilm des Anbieters gefunden: an Ort und Stelle geht nichts, die Datei muss neu geschrieben werden */
        public final boolean filler;

        Plan(long[] pos, long[] offset, int jumps, boolean filler) {
            this.filler = filler;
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
    public static Plan analyze(RandomIo io, Progress p) throws IOException {
        final long len = io.length();
        final ArrayList<long[]> changes = new ArrayList<>();
        final long[] last = {0};
        Timeline t = new Timeline((b, o, pos, off) -> {
            if (off != last[0]) {
                changes.add(new long[]{pos, off});
                last[0] = off;
            }
        });
        Filler f = new Filler(t);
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
            if (f.dropped > 0) return new Plan(new long[0], new long[0], 0, true);
            if (p != null && !p.update(pos, len)) throw new IOException("abgebrochen");
        }
        f.finish();
        if (f.dropped > 0) return new Plan(new long[0], new long[0], 0, true);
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

    /** Datei ohne Ersatzfilm und mit durchgehenden Zeitstempeln neu schreiben; liefert die weggelassenen Bytes */
    public static long rewrite(RandomIo io, Sink sink, Progress p) throws IOException {
        final long len = io.length();
        final byte[] out = new byte[PACKET * 5577]; // knapp 1 MB
        final int[] n = {0};
        Stream s = new Stream((b, o, pos, off) -> {
            System.arraycopy(b, o, out, n[0], PACKET);
            n[0] += PACKET;
            if (n[0] == out.length) {
                sink.write(out, n[0]);
                n[0] = 0;
            }
        });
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
