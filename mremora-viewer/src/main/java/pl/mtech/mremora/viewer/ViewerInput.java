package pl.mtech.mremora.viewer;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;
import pl.mtech.mremora.protocol.InputEvents;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.TransportState;
import pl.mtech.mremora.protocol.input.InputBatch;
import pl.mtech.mremora.protocol.input.InputEvent;
import pl.mtech.mremora.protocol.input.InputOutbox;
import pl.mtech.mremora.protocol.input.NumberedInput;

/**
 * Mouse input of protocol v3: numbered events kept in an {@link InputOutbox} until the agent acknowledges them
 * ({@link #onAck}, from {@code InputAck} over TCP or {@code INPUT_ACK} over UDP), sent over the channel of the last
 * {@code TransportState} ({@link #onTransportState}; TCP before the first): a UDP {@code INPUT} packet or a TCP
 * {@code InputEvents} message, both carrying an {@link InputBatch}.
 *
 * <p>On UDP every send - on a new event, on the resend timer and at once on a change of mode - covers all
 * unacknowledged events, oldest first, in as many batches of at most {@value InputEvents#MAX_BYTES} bytes as needed,
 * so a press never waits behind earlier moves. Without new events, unacknowledged ones are sent again after
 * {@link #resendNanos(OptionalLong)}: {@code clamp(2 x RTT + 25 ms, 50 ms, 300 ms)} with the RTT of the UDP probes,
 * 100 ms without one. In UDP mode without a usable UDP channel the batch goes over TCP (the agent skips numbers it
 * applied already).
 *
 * <p>On TCP (reliable while the connection lives) a new event sends only the events not yet sent over TCP in this TCP
 * period, and there is no resend timer; a change of mode to TCP starts a new period and sends all unacknowledged
 * events once (they may have been lost on UDP). An outbox overflow ({@link InputOutbox.Added#OVERFLOW}) ends the session with
 * {@code Bye("input overflow")}; afterwards, and after {@link #close()}, everything is ignored (also stray acks).
 *
 * <p>Threads: the {@link InputSink} methods may be called on any thread (the JavaFX one) and hop to the loop in order;
 * everything else runs on the loop (the connection's event loop), which owns all state.
 */
final class ViewerInput implements InputSink {

    /** Reason of the {@code Bye} that ends the session when the outbox overflows. */
    static final String OVERFLOW_REASON = "input overflow";
    /** Largest encoded batch, over both channels (one UDP packet's payload). */
    static final int MAX_BATCH_BYTES = InputEvents.MAX_BYTES;

    private static final long MS = 1_000_000L;
    static final long RESEND_WITHOUT_RTT_NANOS = 100 * MS;
    static final long RESEND_MIN_NANOS = 50 * MS;
    static final long RESEND_MAX_NANOS = 300 * MS;
    static final long RESEND_MARGIN_NANOS = 25 * MS;

    private static final Logger LOG = System.getLogger(ViewerInput.class.getName());

    /** The event loop owning this input (the connection's). */
    interface Loop {

        /** Runs {@code task} on the loop, after the tasks given before it. */
        void execute(Runnable task);

        /**
         * Runs {@code task} on the loop after {@code delayNanos}.
         *
         * @return cancels the timer (no effect once it ran)
         */
        Runnable schedule(Runnable task, long delayNanos);
    }

    /** The channels, called on the loop. */
    interface Output {

        /** Sends a batch over TCP ({@code InputEvents}). */
        void tcp(InputEvents batch);

        /**
         * Sends an encoded batch as a UDP {@code INPUT} packet.
         *
         * @return {@code false} when there is no usable UDP channel (nothing sent)
         */
        boolean udp(byte[] payload);

        /** RTT of the latest answered UDP probe, empty without one. */
        OptionalLong udpRttNanos();

        /** The outbox overflowed: end the session with {@code Bye(reason)}. */
        void overflow(String reason);
    }

    private final Loop loop;
    private final LongSupplier nanoTime;
    private final Output out;

    // Loop state.
    private final InputOutbox outbox = new InputOutbox();
    private TransportState.Mode mode = TransportState.Mode.TCP;
    /** Highest number sent over TCP in the current TCP period (0 = none); TCP mode only. */
    private long sentOnTcp;
    private Runnable cancelResend;
    private long lastSentNanos;
    private boolean closed;

    ViewerInput(Loop loop, LongSupplier nanoTime, Output out) {
        this.loop = Objects.requireNonNull(loop, "loop");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.out = Objects.requireNonNull(out, "out");
    }

    /** {@code clamp(2 x rtt + 25 ms, 50 ms, 300 ms)}, or 100 ms without an RTT. */
    static long resendNanos(OptionalLong rttNanos) {
        if (rttNanos.isEmpty()) {
            return RESEND_WITHOUT_RTT_NANOS;
        }
        long rtt = Math.min(Math.max(rttNanos.getAsLong(), 0), RESEND_MAX_NANOS);
        return Math.clamp(2 * rtt + RESEND_MARGIN_NANOS, RESEND_MIN_NANOS, RESEND_MAX_NANOS);
    }

    @Override
    public void move(int x, int y) {
        hop(() -> add(new InputEvent.Move(x, y)));
    }

    @Override
    public void button(MouseButton.Button button, boolean pressed, int x, int y) {
        hop(() -> add(new InputEvent.Button(button, pressed, x, y)));
    }

    @Override
    public void wheel(int notches, int x, int y) {
        hop(() -> {
            if (!closed) {
                add(outbox.wheel(notches, x, y));
            }
        });
    }

    /** Loop: the agent announced {@code mode}; a change sends every unacknowledged event over it at once. */
    void onTransportState(TransportState.Mode mode) {
        Objects.requireNonNull(mode, "mode");
        if (closed || mode == this.mode) {
            return;
        }
        this.mode = mode;
        sentOnTcp = 0; // a new TCP period (or none): everything pending goes out on the new channel
        if (mode == TransportState.Mode.TCP) {
            cancelResend(); // no resends on TCP
        }
        sendAll(nanoTime.getAsLong());
    }

    /** Loop: the agent applied every event up to {@code highestApplied}. */
    void onAck(long highestApplied) {
        if (closed) {
            return;
        }
        outbox.acked(highestApplied);
        if (outbox.pending().isEmpty()) {
            cancelResend();
        }
    }

    /** Loop: the session ended; stops the timer and ignores everything from now on. Idempotent. */
    void close() {
        closed = true;
        cancelResend();
    }

    private void hop(Runnable task) {
        try {
            loop.execute(task);
        } catch (RejectedExecutionException e) {
            // The connection already ended and its thread is gone.
        }
    }

    /** Loop: numbers and sends a new event; an overflow ends the session. */
    private void add(InputEvent event) {
        if (closed) {
            return;
        }
        long now = nanoTime.getAsLong();
        if (outbox.add(event, now) == InputOutbox.Added.OVERFLOW) {
            LOG.log(Level.WARNING, "More than {0} unacknowledged buttons; ending the session", InputOutbox.LIMIT);
            close();
            out.overflow(OVERFLOW_REASON);
            return;
        }
        sendAll(now);
    }

    /**
     * Loop: UDP - every unacknowledged event, oldest first, in as many batches as needed, then arms the resend timer;
     * TCP - only the unacknowledged events not yet sent over TCP in this period, no timer.
     */
    private void sendAll(long now) {
        List<NumberedInput> all = outbox.pending();
        List<NumberedInput> pending = all;
        if (mode == TransportState.Mode.TCP) {
            pending = pending.stream().filter(n -> n.number() > sentOnTcp).toList();
            if (!pending.isEmpty()) {
                long prev = prevOf(all, pending.getFirst().number());
                for (int from = 0; from < pending.size(); ) {
                    int count = batchSize(pending, from);
                    List<NumberedInput> batch = pending.subList(from, from + count);
                    out.tcp(new InputEvents(prev, batch));
                    prev = batch.getLast().number();
                    from += count;
                }
                sentOnTcp = pending.getLast().number();
                outbox.sent(now);
                lastSentNanos = now;
            }
            return;
        }
        if (pending.isEmpty()) {
            return;
        }
        for (int from = 0; from < pending.size(); ) {
            int count = batchSize(pending, from);
            List<NumberedInput> batch = pending.subList(from, from + count);
            long prev = from == 0 ? 0 : pending.get(from - 1).number(); // the agent applies it only after prev
            if (!out.udp(InputBatch.encode(prev, batch, MAX_BATCH_BYTES))) {
                out.tcp(new InputEvents(prev, batch));
            }
            from += count;
        }
        outbox.sent(now);
        lastSentNanos = now;
        if (cancelResend == null) {
            armResend(currentResendNanos());
        }
    }

    /** The pending event just before {@code first} in {@code all} (the outbox, oldest first), 0 when it is the oldest. */
    private static long prevOf(List<NumberedInput> all, long first) {
        long prev = 0;
        for (NumberedInput n : all) {
            if (n.number() >= first) {
                break;
            }
            prev = n.number();
        }
        return prev;
    }

    /** How many events from {@code from} fit in one batch ({@value #MAX_BATCH_BYTES} bytes, 255 events). */
    private static int batchSize(List<NumberedInput> pending, int from) {
        int size = InputBatch.HEADER_BYTES;
        int count = 0;
        for (int i = from; i < pending.size() && count < InputBatch.MAX_EVENTS; i++) {
            int next = size + InputBatch.encodedSize(pending.get(i));
            if (next > MAX_BATCH_BYTES) {
                break;
            }
            size = next;
            count++;
        }
        return count; // >= 1: one event is at most 21 bytes
    }

    private long currentResendNanos() {
        return resendNanos(out.udpRttNanos()); // UDP only: TCP has no resend timer
    }

    private void armResend(long delayNanos) {
        cancelResend = loop.schedule(this::resendTimerFired, Math.max(0, delayNanos));
    }

    private void cancelResend() {
        if (cancelResend != null) {
            cancelResend.run();
            cancelResend = null;
        }
    }

    /** Loop: resends when due, otherwise (a send since) waits for the rest of the interval. */
    private void resendTimerFired() {
        cancelResend = null;
        if (closed || mode == TransportState.Mode.TCP || outbox.pending().isEmpty()) {
            return;
        }
        long now = nanoTime.getAsLong();
        long interval = currentResendNanos();
        if (outbox.resendDue(now, interval)) {
            sendAll(now);
        } else {
            armResend(lastSentNanos + interval - now);
        }
    }
}
