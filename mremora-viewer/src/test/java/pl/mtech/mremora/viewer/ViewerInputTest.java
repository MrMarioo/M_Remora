package pl.mtech.mremora.viewer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.OptionalLong;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import pl.mtech.mremora.protocol.InputEvents;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.TransportState.Mode;
import pl.mtech.mremora.protocol.input.InputBatch;
import pl.mtech.mremora.protocol.input.InputEvent;
import pl.mtech.mremora.protocol.input.InputOutbox;
import pl.mtech.mremora.protocol.input.InputSequencer;
import pl.mtech.mremora.protocol.input.NumberedInput;

/** {@link ViewerInput} with a manual loop and clock: channel choice, resends, acks and overflow. */
class ViewerInputTest {

    private static final long MS = 1_000_000L;
    /** Near the overflow of {@code long}: every time comparison must be overflow-safe. */
    private static final long T0 = Long.MAX_VALUE - 200 * MS;

    private final ManualLoop loop = new ManualLoop();
    private final RecordingOutput out = new RecordingOutput();
    private final ViewerInput input = new ViewerInput(loop, () -> loop.now, out);

    private static NumberedInput n(long number, InputEvent event) {
        return new NumberedInput(number, event);
    }

    @Test
    void v3InputGoesOverTcpBeforeTransportState() {
        input.move(3, 4);

        assertThat(out.tcp).containsExactly(new InputEvents(List.of(n(1, new InputEvent.Move(3, 4)))));
        assertThat(out.udp).isEmpty();
    }

    @Test
    void v3InputGoesOverUdpWhenUdpAnnounced() {
        input.onTransportState(Mode.UDP);
        input.button(MouseButton.Button.LEFT, true, 3, 4);

        assertThat(out.tcp).isEmpty();
        assertThat(out.udpBatches()).containsExactly(List.of(n(1, new InputEvent.Button(MouseButton.Button.LEFT, true, 3, 4))));
    }

    @Test
    void everySendCarriesAllPendingEvents() {
        input.onTransportState(Mode.UDP);
        input.move(1, 1);
        input.move(2, 2);

        assertThat(out.udpBatches()).containsExactly(
                List.of(n(1, new InputEvent.Move(1, 1))),
                List.of(n(1, new InputEvent.Move(1, 1)), n(2, new InputEvent.Move(2, 2))));
    }

    @Test
    void sendCoversAllPendingInAsManyBatchesAsNeeded() {
        // 100 moves (13 B each) do not fit in one 1169 B batch: a press must not wait behind them.
        input.onTransportState(Mode.UDP);
        for (int i = 0; i < 100; i++) {
            input.move(i, i);
        }
        out.clear();

        input.button(MouseButton.Button.RIGHT, true, 7, 7);

        assertThat(out.udp).hasSizeGreaterThanOrEqualTo(2);
        List<NumberedInput> covered = out.udpBatches().stream().flatMap(List::stream).toList();
        assertThat(covered).extracting(NumberedInput::number)
                .containsExactlyElementsOf(LongStream.rangeClosed(1, 101).boxed().toList());
        assertThat(covered.getLast().event()).isEqualTo(new InputEvent.Button(MouseButton.Button.RIGHT, true, 7, 7));
        assertThat(out.udp).allSatisfy(p -> assertThat(p.length).isLessThanOrEqualTo(InputEvents.MAX_BYTES));
    }

    @Test
    void modeChangeResendsPendingOnNewChannel() {
        input.onTransportState(Mode.UDP);
        input.move(1, 1);
        input.button(MouseButton.Button.LEFT, true, 1, 1);
        out.clear();

        input.onTransportState(Mode.TCP); // no time passes: sent at once

        assertThat(out.tcp).containsExactly(new InputEvents(List.of(
                n(1, new InputEvent.Move(1, 1)), n(2, new InputEvent.Button(MouseButton.Button.LEFT, true, 1, 1)))));
        assertThat(out.udp).isEmpty();
        out.clear();

        input.onTransportState(Mode.UDP); // and back
        assertThat(out.udpBatches()).hasSize(1);
        assertThat(out.tcp).isEmpty();
    }

    @Test
    void sameModeIsNoChange() {
        input.move(1, 1);
        out.clear();

        input.onTransportState(Mode.TCP);

        assertThat(out.tcp).isEmpty();
    }

    @Test
    void resendAfterIntervalWithoutNewEvents() {
        input.onTransportState(Mode.UDP);
        input.move(5, 6);
        out.clear();

        loop.advance(99 * MS);
        assertThat(out.udp).isEmpty();
        loop.advance(MS); // 100 ms: no RTT measured yet
        assertThat(out.udpBatches()).containsExactly(List.of(n(1, new InputEvent.Move(5, 6))));
        out.clear();

        loop.advance(100 * MS); // and again while unacknowledged
        assertThat(out.udp).hasSize(1);
    }

    @Test
    void newEventsPostponeTheResend() {
        input.onTransportState(Mode.UDP);
        input.move(1, 1);
        loop.advance(60 * MS);
        input.move(2, 2); // sends both: the resend is due 100 ms after this
        out.clear();

        loop.advance(60 * MS);
        assertThat(out.udp).isEmpty();
        loop.advance(40 * MS);
        assertThat(out.udp).hasSize(1);
    }

    @Test
    void ackStopsResend() {
        input.onTransportState(Mode.UDP);
        input.move(1, 1);
        input.move(2, 2);
        out.clear();

        input.onAck(1);
        loop.advance(100 * MS);
        assertThat(out.udpBatches()).containsExactly(List.of(n(2, new InputEvent.Move(2, 2))));
        out.clear();

        input.onAck(2);
        assertThat(loop.scheduled()).as("no timer while nothing is pending").isZero();
        loop.advance(1000 * MS);
        assertThat(out.udp).isEmpty();
    }

    @Test
    void tcpSendsOnlyNewEvents() {
        input.move(1, 1);
        input.move(2, 2);
        input.button(MouseButton.Button.LEFT, true, 2, 2);

        assertThat(out.tcp).containsExactly(
                new InputEvents(0, List.of(n(1, new InputEvent.Move(1, 1)))),
                new InputEvents(1, List.of(n(2, new InputEvent.Move(2, 2)))), // prev: the pending event before it
                new InputEvents(2, List.of(n(3, new InputEvent.Button(MouseButton.Button.LEFT, true, 2, 2)))));
    }

    @Test
    void tcpHasNoResendTimer() {
        input.move(1, 1);

        assertThat(loop.scheduled()).isZero();
        out.clear();
        loop.advance(1000 * MS);
        assertThat(out.tcp).isEmpty();
    }

    @Test
    void modeChangeToTcpSendsAllPendingOnce() {
        input.onTransportState(Mode.UDP);
        input.move(1, 1);
        input.move(2, 2);
        assertThat(loop.scheduled()).isOne();
        out.clear();

        input.onTransportState(Mode.TCP);
        assertThat(out.tcp).containsExactly(new InputEvents(List.of(
                n(1, new InputEvent.Move(1, 1)), n(2, new InputEvent.Move(2, 2)))));
        assertThat(loop.scheduled()).as("the UDP resend timer is gone").isZero();
        out.clear();

        input.move(3, 3); // only the new one
        loop.advance(1000 * MS); // and nothing again
        assertThat(out.tcp).containsExactly(new InputEvents(2, List.of(n(3, new InputEvent.Move(3, 3)))));
        assertThat(out.udp).isEmpty();
    }

    @Test
    void newTcpPeriodResendsAfterUdp() {
        input.move(1, 1); // TCP period 1: sent
        input.onTransportState(Mode.UDP); // sent again over UDP
        input.onTransportState(Mode.TCP); // period 2: pending again, once
        assertThat(out.tcp).containsExactly(
                new InputEvents(List.of(n(1, new InputEvent.Move(1, 1)))),
                new InputEvents(List.of(n(1, new InputEvent.Move(1, 1)))));
        assertThat(out.udpBatches()).containsExactly(List.of(n(1, new InputEvent.Move(1, 1))));
    }

    @Test
    void udpResendUsesTheProbeRtt() {
        out.rtt = OptionalLong.of(100 * MS);
        input.onTransportState(Mode.UDP);
        input.move(1, 1);
        out.clear();

        loop.advance(224 * MS);
        assertThat(out.udp).isEmpty();
        loop.advance(MS); // 2 x 100 ms + 25 ms
        assertThat(out.udp).hasSize(1);
    }

    @Test
    void resendIntervalIsClamped() {
        assertThat(ViewerInput.resendNanos(OptionalLong.empty())).isEqualTo(100 * MS);
        assertThat(ViewerInput.resendNanos(OptionalLong.of(5 * MS))).isEqualTo(50 * MS);
        assertThat(ViewerInput.resendNanos(OptionalLong.of(50 * MS))).isEqualTo(125 * MS);
        assertThat(ViewerInput.resendNanos(OptionalLong.of(200 * MS))).isEqualTo(300 * MS);
    }

    @Test
    void udpWithoutAUsableLinkGoesOverTcp() {
        out.udpUsable = false;
        input.onTransportState(Mode.UDP);

        input.move(1, 1);

        assertThat(out.tcp).containsExactly(new InputEvents(List.of(n(1, new InputEvent.Move(1, 1)))));
    }

    @Test
    void wheelCarriesTheRunningTotal() {
        input.wheel(2, 1, 1);
        input.wheel(-3, 1, 1);

        assertThat(out.tcp.stream().flatMap(m -> m.events().stream()).toList()).containsExactly(
                n(1, new InputEvent.Wheel(2, 1, 1)), n(2, new InputEvent.Wheel(-1, 1, 1)));
    }

    @Test
    void buttonOverflowEndsSession() {
        for (int i = 0; i < InputOutbox.LIMIT; i++) {
            input.button(MouseButton.Button.LEFT, i % 2 == 0, 1, 1);
        }
        assertThat(out.overflows).isEmpty();

        input.button(MouseButton.Button.LEFT, true, 1, 1);

        assertThat(out.overflows).containsExactly(ViewerInput.OVERFLOW_REASON);
        assertThat(ViewerInput.OVERFLOW_REASON).isEqualTo("input overflow");
        assertThat(loop.scheduled()).isZero();
        out.clear();
        input.move(2, 2); // ignored from now on
        input.onAck(5);
        input.onTransportState(Mode.UDP);
        loop.advance(1000 * MS);
        assertThat(out.tcp).isEmpty();
        assertThat(out.udp).isEmpty();
        assertThat(out.overflows).isEmpty();
    }

    @Test
    void moveOntoFullButtonsOverflows() {
        for (int i = 0; i < InputOutbox.LIMIT; i++) {
            input.button(MouseButton.Button.LEFT, i % 2 == 0, 1, 1);
        }

        input.move(2, 2);

        assertThat(out.overflows).containsExactly(ViewerInput.OVERFLOW_REASON);
    }

    @Test
    void strayAckAfterCloseIsIgnored() {
        input.move(1, 1);
        input.close();
        out.clear();

        input.onAck(1);
        input.onAck(99);
        input.move(2, 2);
        loop.advance(1000 * MS);

        assertThat(out.tcp).isEmpty();
        assertThat(loop.scheduled()).isZero();
    }

    @Test
    void sinkCallsHopToTheLoop() {
        loop.inline = false;
        input.move(1, 1);
        assertThat(out.tcp).isEmpty();

        loop.runPending();

        assertThat(out.tcp).hasSize(1);
    }

    /** A single-threaded "event loop" driven by the test: tasks run inline (or queued), timers by {@link #advance}. */
    /**
     * Final review C-1, end to end against the agent's {@link InputSequencer}: with more than 89 events pending a send
     * is several {@code INPUT} packets. The first one (here holding the press of a drag) is lost, the second arrives:
     * it must not be applied past the lost one. After the resend everything is applied, nothing lost.
     */
    @Test
    void lostFirstPacketOfASendLosesNothingAfterTheResend() {
        InputSequencer agent = new InputSequencer();
        input.onTransportState(Mode.UDP);
        input.button(MouseButton.Button.LEFT, true, 0, 0); // number 1: the press, the oldest pending event
        for (int i = 0; i < 99; i++) {
            input.move(i, i);
        }
        out.clear();
        input.move(500, 500); // number 101: this send is 2 packets
        assertThat(out.udp).hasSize(2);

        InputBatch.Batch second = InputBatch.decode(out.udp.get(1)).orElseThrow(); // the first one is lost
        assertThat(second.prev()).isPositive();
        assertThat(agent.accept(second.prev(), second.events())).as("not applied without the first").isEmpty();
        input.onAck(agent.highestApplied()); // INPUT_ACK(0): nothing dropped from the outbox

        out.clear();
        loop.advance(100 * MS); // the resend: every pending event again
        List<NumberedInput> applied = new ArrayList<>();
        for (byte[] packet : out.udp) {
            InputBatch.Batch b = InputBatch.decode(packet).orElseThrow();
            int before = (int) agent.highestApplied();
            agent.accept(b.prev(), b.events());
            b.events().stream().filter(e -> e.number() > before).forEach(applied::add);
        }
        assertThat(applied).extracting(NumberedInput::number)
                .containsExactlyElementsOf(LongStream.rangeClosed(1, 101).boxed().toList());
        assertThat(applied.getFirst().event()).isEqualTo(new InputEvent.Button(MouseButton.Button.LEFT, true, 0, 0));
    }

    private static final class ManualLoop implements ViewerInput.Loop {
        long now = T0;
        boolean inline = true;
        private final List<Runnable> queued = new ArrayList<>();
        private final List<Timer> timers = new ArrayList<>();

        private record Timer(long due, Runnable task, boolean[] cancelled) {}

        @Override
        public void execute(Runnable task) {
            if (inline) {
                task.run();
            } else {
                queued.add(task);
            }
        }

        @Override
        public Runnable schedule(Runnable task, long delayNanos) {
            Timer t = new Timer(now + delayNanos, task, new boolean[1]);
            timers.add(t);
            return () -> t.cancelled[0] = true;
        }

        void runPending() {
            List<Runnable> tasks = List.copyOf(queued);
            queued.clear();
            tasks.forEach(Runnable::run);
        }

        int scheduled() {
            timers.removeIf(t -> t.cancelled[0]);
            return timers.size();
        }

        /** Moves the clock forward, firing due timers in order. */
        void advance(long nanos) {
            long target = now + nanos;
            while (true) {
                Timer next = null;
                for (Iterator<Timer> it = timers.iterator(); it.hasNext(); ) {
                    Timer t = it.next();
                    if (t.cancelled[0]) {
                        it.remove();
                    } else if (t.due - target <= 0 && (next == null || t.due - next.due < 0)) {
                        next = t;
                    }
                }
                if (next == null) {
                    break;
                }
                timers.remove(next);
                now = next.due;
                next.task.run();
            }
            now = target;
        }
    }

    private static final class RecordingOutput implements ViewerInput.Output {
        final List<InputEvents> tcp = new ArrayList<>();
        final List<byte[]> udp = new ArrayList<>();
        final List<String> overflows = new ArrayList<>();
        OptionalLong rtt = OptionalLong.empty();
        boolean udpUsable = true;

        @Override
        public void tcp(InputEvents batch) {
            tcp.add(batch);
        }

        @Override
        public boolean udp(byte[] payload) {
            if (!udpUsable) {
                return false;
            }
            udp.add(payload);
            return true;
        }

        @Override
        public OptionalLong udpRttNanos() {
            return rtt;
        }

        @Override
        public void overflow(String reason) {
            overflows.add(reason);
        }

        List<List<NumberedInput>> udpBatches() {
            return udp.stream().map(p -> InputBatch.decode(p).orElseThrow().events()).toList();
        }

        void clear() {
            tcp.clear();
            udp.clear();
            overflows.clear();
        }
    }
}
