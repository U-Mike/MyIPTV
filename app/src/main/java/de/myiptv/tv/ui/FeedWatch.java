package de.myiptv.tv.ui;

import java.io.IOException;

/**
 * Aufnahme: Was tun, wenn unter der Adresse des Senders plötzlich ein anderes Programm kommt ({@link TsFix.Gate},
 * 22.12.2026)? Erst dreimal neu verbinden – der Anbieter verteilt auf mehrere Server, oft hat nur einer das falsche Bild.
 * Hilft das nicht, der Reihe nach die Ausweichsender (andere Fassungen des Senders, andere Sender mit demselben Spiel).
 * Bringt auch das nichts, wird genommen, was der gewählte Sender schickt, und nach 2, 5, 10 und 20 Minuten noch einmal
 * neu verbunden.
 * <p>
 * Absichtlich reines Java ohne Android – so lässt es sich mit künstlicher Uhr prüfen.
 */
final class FeedWatch {

    interface Actions {
        /** Verbindung zum jetzigen Sender trennen und neu aufbauen */
        void reconnect();

        /** auf den Ausweichsender {@code i} wechseln, -1 = zurück zum gewählten; false = Aufnahme inzwischen beendet */
        boolean switchTo(int i) throws IOException, InterruptedException;
    }

    private static final int TRIES = 3;
    /** so lange auf Brauchbares warten, bevor der nächste Schritt kommt */
    private static final long STEP_MS = 30_000L;
    private static final long[] AGAIN_MS = {2 * 60_000L, 5 * 60_000L, 10 * 60_000L, 20 * 60_000L};
    /** höchstens so oft je Aufnahme das ganze Verfahren */
    private static final int ROUNDS = 4;

    private static final int CALM = 0;
    private static final int RETRY = 1;
    private static final int SPARE = 2;
    private static final int TAKEN = 3;

    private final int spares;
    private final Actions act;
    private int phase = CALM;
    private int tries;
    private int spare = -1;
    /** Ausweichsender, bei dem die Aufnahme gerade bleibt, -1 = der gewählte */
    int current = -1;
    private long until;
    private boolean joined;
    private int rounds;
    private int again;
    private long nextAgain;

    FeedWatch(int spares, Actions act) {
        this.spares = spares;
        this.act = act;
    }

    /** gerade wird nach dem richtigen Programm gesucht */
    boolean searching() {
        return phase == RETRY || phase == SPARE;
    }

    /** aufgenommen wird etwas, das anders aufgebaut ist als bisher */
    boolean doubtful() {
        return phase == TAKEN;
    }

    /** eine neue Verbindung liefert Daten */
    void joined() {
        joined = true;
    }

    /** regelmäßig aufrufen; false = Aufnahme inzwischen beendet */
    boolean tick(long now, TsFix.Gate gate) throws IOException, InterruptedException {
        switch (phase) {
            case CALM:
                if (!gate.foreign()) return true;
                if (++rounds > ROUNDS) {
                    take(gate, now);
                    return true;
                }
                phase = RETRY;
                tries = 0;
                spare = -1;
                return step(now, gate);
            case RETRY:
            case SPARE:
                if (gate.passing()) {
                    current = phase == SPARE ? spare : current;
                    phase = CALM;
                    return true;
                }
                if ((joined && gate.foreign()) || now >= until) return step(now, gate);
                return true;
            default:
                if (gate.passing() && gate.original()) {
                    gate.watchAgain();
                    phase = CALM;
                } else if (again < AGAIN_MS.length && now >= nextAgain) {
                    again++;
                    if (again < AGAIN_MS.length) nextAgain = now + AGAIN_MS[again];
                    act.reconnect();
                }
                return true;
        }
    }

    private boolean step(long now, TsFix.Gate gate) throws IOException, InterruptedException {
        joined = false;
        until = now + STEP_MS;
        if (phase == RETRY && tries < TRIES) {
            tries++;
            act.reconnect();
            return true;
        }
        phase = SPARE;
        spare++;
        if (spare == current) spare++;
        if (spare < spares) {
            joined = true;
            return act.switchTo(spare);
        }
        boolean ok = tries == 0 || spares == 0 || act.switchTo(-1);
        current = -1;
        take(gate, now);
        return ok;
    }

    private void take(TsFix.Gate gate, long now) throws IOException {
        phase = TAKEN;
        again = 0;
        nextAgain = now + AGAIN_MS[0];
        gate.acceptAll();
    }
}
