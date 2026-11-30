package pl.mtech.mremora.protocol.input;

import java.util.ArrayList;
import java.util.List;

/**
 * Viewer-side ring of input events not yet acknowledged by the agent. Numbers start at 1. When the ring is full the
 * oldest MOVE or WHEEL that is not the newest event of its own kind is dropped; BUTTON events are never dropped, so
 * a ring that can not make room reports {@link Added#OVERFLOW}. Single-threaded, no Netty; time is passed in.
 */
public final class InputOutbox {

    /** Most unacknowledged events kept. */
    public static final int LIMIT = 128;

    /** Result of {@link #add}. */
    public enum Added { OK, OVERFLOW }

    private final ArrayList<NumberedInput> ring = new ArrayList<>(LIMIT + 1);
    private long nextNumber = 1;
    private long wheelTotal;
    private long lastSentNanos;
    private boolean everSent;

    /** Adds an event, numbering it; on overflow nothing is added and no number is consumed. */
    public Added add(InputEvent e, long nowNanos) {
        NumberedInput n = new NumberedInput(nextNumber, e);
        ring.add(n);
        if (ring.size() > LIMIT) {
            int victim = evictable();
            if (victim < 0) {
                ring.removeLast();
                return Added.OVERFLOW;
            }
            ring.remove(victim);
        }
        nextNumber++;
        return Added.OK;
    }

    /** Index of the oldest MOVE/WHEEL that is not the newest of its kind, or -1. */
    private int evictable() {
        int newestMove = -1;
        int newestWheel = -1;
        for (int i = 0; i < ring.size(); i++) {
            InputEvent ev = ring.get(i).event();
            if (ev instanceof InputEvent.Move) {
                newestMove = i;
            } else if (ev instanceof InputEvent.Wheel) {
                newestWheel = i;
            }
        }
        for (int i = 0; i < ring.size(); i++) {
            InputEvent ev = ring.get(i).event();
            if ((ev instanceof InputEvent.Move && i != newestMove)
                    || (ev instanceof InputEvent.Wheel && i != newestWheel)) {
                return i;
            }
        }
        return -1;
    }

    /** Drops events numbered {@code <= highestApplied}; older or repeated acks have no effect. */
    public void acked(long highestApplied) {
        ring.removeIf(n -> n.number() <= highestApplied);
    }

    /** Unacknowledged events, ascending by number. */
    public List<NumberedInput> pending() {
        return List.copyOf(ring);
    }

    /** Total wheel notches since the session began. */
    public long totalWheelNotches() {
        return wheelTotal;
    }

    /** Adds {@code notches} to the running total and returns the wheel event carrying it (not added to the ring). */
    public InputEvent.Wheel wheel(int notches, int x, int y) {
        wheelTotal += notches;
        return new InputEvent.Wheel(wheelTotal, x, y);
    }

    /** True when events are pending and at least {@code resendNanos} passed since the last send. */
    public boolean resendDue(long nowNanos, long resendNanos) {
        return !ring.isEmpty() && (!everSent || nowNanos - lastSentNanos - resendNanos >= 0);
    }

    /** Remembers the time of the last transmission. */
    public void sent(long nowNanos) {
        lastSentNanos = nowNanos;
        everSent = true;
    }
}
