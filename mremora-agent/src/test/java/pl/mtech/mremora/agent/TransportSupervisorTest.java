package pl.mtech.mremora.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.function.LongPredicate;
import org.junit.jupiter.api.Test;
import pl.mtech.mremora.agent.TransportSupervisor.State;
import pl.mtech.mremora.agent.TransportSupervisor.Switch;
import pl.mtech.mremora.protocol.StreamConfig;

/** Pure state machine on an artificial clock; ticks every 50 ms like the live link. */
class TransportSupervisorTest {

    private static final long MS = 1_000_000L;
    /** Every test crosses the {@code long} overflow of {@link System#nanoTime()} 5 s in. */
    private static final long T0 = Long.MAX_VALUE - 5_000 * MS;
    private static final long TICK_MS = 50;
    private static final long PROBE_MS = 200;
    private static final SupervisorTimings DEFAULT = SupervisorTimings.DEFAULT;

    private static long at(long ms) {
        return T0 + ms * MS;
    }

    /**
     * A supervisor at 0 ms. In {@link State#UDP} the period has already worked (a rect done at 0 ms), as in the middle
     * of a session: since final review I-2 a fall of a period that never got a done rect keeps full resolution
     * ({@link #fresh}).
     */
    private static TransportSupervisor supervisor(State initial) {
        TransportSupervisor s = fresh(initial);
        if (initial == State.UDP) {
            s.onRectDone(at(0));
        }
        return s;
    }

    /** A supervisor at 0 ms, nothing happened yet (the initial UDP period has no done rect). */
    private static TransportSupervisor fresh(State initial) {
        return new TransportSupervisor(initial, DEFAULT, at(0));
    }

    /** Ticks every 50 ms from {@code fromMs} to {@code toMs} (inclusive); the first switch, if any. */
    private static Optional<Switch> firstSwitch(TransportSupervisor s, long fromMs, long toMs, boolean inFlight) {
        for (long t = fromMs; t <= toMs; t += TICK_MS) {
            Optional<Switch> sw = s.tick(at(t), inFlight, false);
            if (sw.isPresent()) {
                return sw;
            }
        }
        return Optional.empty();
    }

    /**
     * Idle UDP (no TILE in flight): an agent probe at every {@code udpProbe} (200 ms) mark, its round trip completes
     * at once when {@code roundSucceeds}, then the tick. Stops at the first switch.
     */
    private static List<Switch> idleUdp(TransportSupervisor s, long fromMs, long toMs, LongPredicate roundSucceeds) {
        List<Switch> switches = new ArrayList<>();
        for (long t = fromMs; t <= toMs && switches.isEmpty(); t += TICK_MS) {
            if (t % PROBE_MS == 0) {
                s.onProbeSent(at(t));
                if (roundSucceeds.test(t)) {
                    s.onRoundTrip(at(t));
                }
            }
            s.tick(at(t), false, false).ifPresent(switches::add);
        }
        return switches;
    }

    /** One successful TCP round: a full viewer probe, then the agent's full probe and its reply 20 ms later. */
    private static void fullRound(TransportSupervisor s, long ms) {
        s.onViewerFullProbe(at(ms));
        s.onProbeSent(at(ms));
        s.onRoundTrip(at(ms + 20));
    }

    private static void fallNow(TransportSupervisor s, long ms) {
        s.onUdpFailure(at(ms));
        assertThat(s.tick(at(ms), false, false)).contains(new Switch(State.TCP_FALLBACK, at(ms)));
    }

    /** Full rounds every 2 s after the fall; no return 1 ms before {@code fall + interval}, a return exactly then. */
    private static void returnsExactlyAfter(TransportSupervisor s, long fallMs, long intervalMs) {
        long returnMs = fallMs + intervalMs;
        for (long r = fallMs + 2000; r + 20 < returnMs; r += 2000) {
            fullRound(s, r);
            assertThat(s.tick(at(r + 20), false, false)).isEmpty();
        }
        assertThat(s.tick(at(returnMs - 1), false, false)).as("before %d ms", intervalMs).isEmpty();
        assertThat(s.tick(at(returnMs), false, false)).contains(new Switch(State.UDP, at(returnMs)));
    }

    // --- UDP: fall-back ---

    @Test
    void stallAfterOneAndHalfSecondsWithTilesInFlight() {
        var s = supervisor(State.UDP);

        assertThat(firstSwitch(s, 0, 1450, true)).isEmpty();
        assertThat(s.tick(at(1500), true, false)).contains(new Switch(State.TCP_FALLBACK, at(1500)));

        assertThat(s.state()).isEqualTo(State.TCP_FALLBACK);
        assertThat(s.cap()).isEqualTo(TransportSupervisor.FALLBACK_CAP);
    }

    @Test
    void ackProgressPostponesStall() {
        var s = supervisor(State.UDP);
        assertThat(firstSwitch(s, 0, 1000, true)).isEmpty();

        s.onAckProgress(at(1000), true);

        assertThat(firstSwitch(s, 1000, 3000, true)).contains(new Switch(State.TCP_FALLBACK, at(2500)));
    }

    @Test
    void probeAckCountsWhileNoTileInFlight() {
        var s = supervisor(State.UDP);
        assertThat(firstSwitch(s, 0, 950, true)).isEmpty();
        assertThat(s.tick(at(1000), false, false)).isEmpty();

        s.onAckProgress(at(1200), false);

        assertThat(firstSwitch(s, 1050, 4000, false)).contains(new Switch(State.TCP_FALLBACK, at(2700)));
    }

    @Test
    void probeAckWhileTilesInFlightIsNoProgress() {
        var s = supervisor(State.UDP);
        assertThat(firstSwitch(s, 0, 1000, true)).isEmpty();

        s.onAckProgress(at(1000), false);

        assertThat(firstSwitch(s, 1000, 3000, true)).contains(new Switch(State.TCP_FALLBACK, at(1500)));
    }

    @Test
    void probeAcksDoNotMaskLostTiles() {
        var s = supervisor(State.UDP);
        assertThat(s.tick(at(0), true, false)).isEmpty();
        s.onTileLost(at(100));

        Optional<Switch> fall = Optional.empty();
        for (long t = 50; t <= 3000 && fall.isEmpty(); t += TICK_MS) {
            if (t % 200 == 0) {
                s.onAckProgress(at(t), false);
            }
            fall = s.tick(at(t), true, false);
        }

        assertThat(fall).contains(new Switch(State.TCP_FALLBACK, at(1500)));
    }

    @Test
    void probeAckAndTileLossOfOneAckInEitherOrder() {
        for (boolean ackFirst : new boolean[] {true, false}) {
            var s = supervisor(State.UDP);
            assertThat(s.tick(at(0), true, false)).isEmpty();
            assertThat(s.tick(at(50), false, false)).isEmpty();      // quiet from 50 ms on
            if (ackFirst) {
                s.onAckProgress(at(100), false);
                s.onTileLost(at(100));
            } else {
                s.onTileLost(at(100));
                s.onAckProgress(at(100), false);
            }

            assertThat(firstSwitch(s, 100, 3000, false)).as("ackFirst %b", ackFirst)
                    .contains(new Switch(State.TCP_FALLBACK, at(1500)));
        }
    }

    @Test
    void lossRevertsBothIdleProgressesOfOneInstant() {
        var s = supervisor(State.UDP);
        assertThat(s.tick(at(0), true, false)).isEmpty();
        assertThat(s.tick(at(50), false, false)).isEmpty();
        s.onAckProgress(at(100), false);
        s.onRoundTrip(at(100));
        s.onTileLost(at(100));

        assertThat(firstSwitch(s, 100, 3000, false)).contains(new Switch(State.TCP_FALLBACK, at(1500)));
    }

    @Test
    void doneRectClearsLostTileAndProbeAcksCountAgain() {
        var s = supervisor(State.UDP);
        assertThat(s.tick(at(0), true, false)).isEmpty();
        s.onTileLost(at(100));
        s.onAckProgress(at(1000), true);
        s.onRectDone(at(1000)); // since Task 10: a done rect (not a packet ack) clears the loss
        assertThat(s.tick(at(1000), false, false)).isEmpty();
        s.onAckProgress(at(1050), false);                             // 50 ms quiet, but no loss pending

        assertThat(firstSwitch(s, 1050, 4000, false)).contains(new Switch(State.TCP_FALLBACK, at(2550)));
    }

    @Test
    void lostTilePendingBlocksClockRestartAndIdleRoundTrips() {
        // A path that drops only full datagrams: TILEs get lost, small round trips succeed. The picture stands still,
        // so neither the idle round trips nor the in-flight restart may keep UDP alive.
        var s = supervisor(State.UDP);
        assertThat(s.tick(at(0), true, false)).isEmpty();
        s.onTileLost(at(100));
        assertThat(s.tick(at(200), false, false)).isEmpty();
        s.onProbeSent(at(250));
        s.onRoundTrip(at(260));
        assertThat(s.tick(at(300), false, false)).isEmpty();

        assertThat(firstSwitch(s, 350, 3000, true)).contains(new Switch(State.TCP_FALLBACK, at(1500)));
    }

    @Test
    void supersededLossOnStillScreenRecoversOnProbes() {
        // The lost rectangle's tiles were already re-sent in a newer, acked capture: nothing is re-sent, the screen
        // is still. After a full probe interval of quiet the idle round trips count again.
        var s = supervisor(State.UDP);
        assertThat(s.tick(at(0), true, false)).isEmpty();
        s.onAckProgress(at(50), true);
        s.onTileLost(at(100));
        assertThat(s.tick(at(100), false, false)).isEmpty();

        assertThat(idleUdp(s, 150, 5000, t -> true)).isEmpty();
    }

    @Test
    void supersededLossOnStillScreenRecoversWithRealRtt() {
        // Review scenario: probes every 200 ms, answered (round trip + probe ack) after an RTT of 50..80 ms, so ticks
        // fall between a probe and its reply. Probes are not TILEs, so their flight must not hide the replies.
        var random = new Random(7);
        var s = supervisor(State.UDP);
        assertThat(s.tick(at(0), true, false)).isEmpty();
        s.onAckProgress(at(40), true);
        s.onTileLost(at(40));                                         // superseded: nothing is re-sent
        s.onTileLost(at(45));
        long replyAt = -1;
        List<Switch> switches = new ArrayList<>();
        int replies = 0;
        for (long t = 50; t <= 20_000 && switches.isEmpty(); t++) {
            if (t == replyAt) {
                s.onAckProgress(at(t), false);
                s.onRoundTrip(at(t));
                replies++;
            }
            if (t % PROBE_MS == 0) {
                s.onProbeSent(at(t));
                replyAt = t + 50 + random.nextInt(31);
            }
            if (t % TICK_MS == 0) {
                s.tick(at(t), false, false).ifPresent(switches::add);
            }
        }

        assertThat(switches).isEmpty();
        assertThat(replies).isGreaterThan(90);
    }

    @Test
    void doneRectAndLossOfOneAckInEitherOrder() {
        for (boolean ackFirst : new boolean[] {true, false}) {
            var s = supervisor(State.UDP);
            assertThat(s.tick(at(0), true, false)).isEmpty();
            if (ackFirst) {
                s.onAckProgress(at(1000), true);
                s.onRectDone(at(1000));
                s.onTileLost(at(1000));
            } else {
                s.onTileLost(at(1000));
                s.onAckProgress(at(1000), true);
                s.onRectDone(at(1000));
            }
            assertThat(s.tick(at(1000), false, false)).isEmpty();

            // The done rect wins: new tiles in flight restart the clock.
            assertThat(firstSwitch(s, 1050, 4000, true)).as("ackFirst %b", ackFirst)
                    .contains(new Switch(State.TCP_FALLBACK, at(2550)));
        }
    }

    @Test
    void udpFailureFallsBackImmediately() {
        var s = supervisor(State.UDP);

        s.onUdpFailure(at(100));

        assertThat(s.state()).isEqualTo(State.TCP_FALLBACK);
        assertThat(s.cap()).isEqualTo(TransportSupervisor.FALLBACK_CAP);
        assertThat(s.tick(at(120), true, false)).contains(new Switch(State.TCP_FALLBACK, at(100)));
        assertThat(s.tick(at(170), true, false)).isEmpty();
        s.onUdpFailure(at(200));
        assertThat(s.tick(at(220), true, false)).isEmpty();
    }

    @Test
    void clockStartsWhenTilesAppearAfterSilence() {
        var s = supervisor(State.UDP);
        assertThat(idleUdp(s, 0, 9950, t -> true)).isEmpty();

        // Tiles in flight from 10 s on; the probe round trips go on but no longer count.
        Optional<Switch> fall = Optional.empty();
        for (long t = 10_000; t <= 13_000 && fall.isEmpty(); t += TICK_MS) {
            if (t % PROBE_MS == 0) {
                s.onProbeSent(at(t));
                s.onRoundTrip(at(t));
            }
            fall = s.tick(at(t), true, false);
        }

        assertThat(fall).contains(new Switch(State.TCP_FALLBACK, at(11_500)));
    }

    @Test
    void idleAgentToViewerLossFallsBack() {
        var s = supervisor(State.UDP);

        assertThat(idleUdp(s, 0, 5000, t -> false)).containsExactly(new Switch(State.TCP_FALLBACK, at(1500)));
    }

    @Test
    void sixMissedRoundsSurviveSevenFall() {
        var s = supervisor(State.UDP);
        LongPredicate rounds = t -> t == 0 || t == 1400 || t > 2800;   // misses 200..1200 (6), 1600..2800 (7)

        assertThat(idleUdp(s, 0, 5000, rounds)).containsExactly(new Switch(State.TCP_FALLBACK, at(2900)));
    }

    @Test
    void viewerProbesAloneAreNotProgress() {
        var s = supervisor(State.UDP);

        Optional<Switch> fall = Optional.empty();
        for (long t = 0; t <= 3000 && fall.isEmpty(); t += TICK_MS) {
            if (t % PROBE_MS == 0) {
                s.onViewerFullProbe(at(t));
            }
            fall = s.tick(at(t), false, false);
        }

        assertThat(fall).contains(new Switch(State.TCP_FALLBACK, at(1500)));
    }

    @Test
    void fivePercentLossNoFalseFallback() {
        // 5% loss per direction → a round is lost with p = 1 - 0.95² = 0.0975.
        for (int seed = 1; seed <= 20; seed++) {
            var s = supervisor(State.UDP);
            var random = new Random(seed);
            int[] lost = {0};

            List<Switch> switches = idleUdp(s, 0, 600_000, t -> {
                boolean ok = random.nextDouble() >= 0.0975;
                lost[0] += ok ? 0 : 1;
                return ok;
            });

            assertThat(switches).as("seed %d", seed).isEmpty();
            assertThat(lost[0]).as("seed %d lost rounds of 3000", seed).isBetween(200, 390);
        }
    }

    // --- states and their parameters ---

    @Test
    void capOnlyAfterMidSessionFall() {
        var start = supervisor(State.TCP_START);
        assertThat(start.cap()).isEqualTo(StreamConfig.FULL_RESOLUTION);
        assertThat(start.probesFullSize()).isTrue();
        assertThat(start.probeIntervalNanos()).isEqualTo(Duration.ofSeconds(2).toNanos());

        var udp = supervisor(State.UDP);
        assertThat(udp.cap()).isEqualTo(StreamConfig.FULL_RESOLUTION);
        assertThat(udp.probesFullSize()).isFalse();
        assertThat(udp.probeIntervalNanos()).isEqualTo(Duration.ofMillis(200).toNanos());

        fallNow(udp, 100);
        assertThat(udp.cap()).isEqualTo(new StreamConfig(1280, 720));
        assertThat(udp.probesFullSize()).isTrue();
        assertThat(udp.probeIntervalNanos()).isEqualTo(Duration.ofSeconds(2).toNanos());
    }

    // --- TCP: return ---

    @Test
    void returnAfterThreeFullRounds() {
        var s = supervisor(State.TCP_START);
        assertThat(s.tick(at(11_000), false, false)).isEmpty();

        fullRound(s, 11_000);
        assertThat(s.tick(at(11_020), false, false)).isEmpty();
        fullRound(s, 13_000);
        assertThat(s.tick(at(13_020), false, false)).isEmpty();
        fullRound(s, 15_000);

        assertThat(s.tick(at(15_020), false, false)).contains(new Switch(State.UDP, at(15_020)));
        assertThat(s.state()).isEqualTo(State.UDP);
        assertThat(s.cap()).isEqualTo(StreamConfig.FULL_RESOLUTION);
        assertThat(s.probesFullSize()).isFalse();
    }

    @Test
    void missedReplyResetsRounds() {
        var s = supervisor(State.TCP_START);
        fullRound(s, 11_000);
        fullRound(s, 13_000);
        s.onViewerFullProbe(at(15_000));
        s.onProbeSent(at(15_000));                                   // never answered
        assertThat(s.tick(at(15_020), false, false)).isEmpty();

        fullRound(s, 17_000);                                         // its probe resets the count, its reply is 1
        assertThat(s.tick(at(17_020), false, false)).isEmpty();
        fullRound(s, 19_000);
        assertThat(s.tick(at(19_020), false, false)).isEmpty();
        fullRound(s, 21_000);

        assertThat(s.tick(at(21_020), false, false)).contains(new Switch(State.UDP, at(21_020)));
    }

    @Test
    void roundNeedsViewerFullProbe() {
        var s = supervisor(State.TCP_START);
        for (long ms = 11_000; ms <= 19_000; ms += 2000) {
            s.onProbeSent(at(ms));
            s.onRoundTrip(at(ms + 20));
            assertThat(s.tick(at(ms + 20), false, false)).as("%d ms", ms).isEmpty();
        }

        fullRound(s, 21_000);
        fullRound(s, 23_000);
        fullRound(s, 25_000);

        assertThat(s.tick(at(25_020), false, false)).contains(new Switch(State.UDP, at(25_020)));
    }

    @Test
    void roundWithoutViewerProbeResetsRounds() {
        var s = supervisor(State.TCP_START);
        fullRound(s, 11_000);
        fullRound(s, 13_000);
        s.onProbeSent(at(16_100));
        s.onRoundTrip(at(16_120));                                    // last viewer probe 3.12 s old: streak broken
        assertThat(s.tick(at(16_120), false, false)).isEmpty();
        fullRound(s, 18_000);
        assertThat(s.tick(at(18_020), false, false)).isEmpty();
        fullRound(s, 20_000);
        assertThat(s.tick(at(20_020), false, false)).isEmpty();
        fullRound(s, 22_000);

        assertThat(s.tick(at(22_020), false, false)).contains(new Switch(State.UDP, at(22_020)));
    }

    @Test
    void viewerProbeOlderThanWindowResets() {
        var s = supervisor(State.TCP_START);
        s.onViewerFullProbe(at(10_000));
        s.onProbeSent(at(12_900));
        s.onRoundTrip(at(13_000));                                    // 3.0 s = 1.5 × tcpProbe: counts (1)
        s.onProbeSent(at(13_000));
        s.onRoundTrip(at(13_001));                                    // 3.001 s: reset (0)
        s.onViewerFullProbe(at(13_500));
        s.onProbeSent(at(13_900));
        s.onRoundTrip(at(14_000));                                    // 1
        s.onProbeSent(at(14_900));
        s.onRoundTrip(at(15_000));                                    // 2
        assertThat(s.tick(at(15_000), false, false)).isEmpty();
        s.onProbeSent(at(15_900));
        s.onRoundTrip(at(16_000));                                    // 3

        assertThat(s.tick(at(16_000), false, false)).contains(new Switch(State.UDP, at(16_000)));
    }

    /**
     * TCP rounds on a 1 ms clock: the agent probes at 11 s + 2 s × k (reply 20 ms later), the viewer's full probes
     * arrive at the given instants, ticks every 10 ms. The first switch, if any, until {@code toMs}.
     */
    private static Optional<Switch> tcpRounds(TransportSupervisor s, Set<Long> viewerMs, long toMs) {
        for (long t = 0; t <= toMs; t++) {
            if (viewerMs.contains(t)) {
                s.onViewerFullProbe(at(t));
            }
            if (t >= 11_000 && (t - 11_000) % 2000 == 0) {
                s.onProbeSent(at(t));
            }
            if (t >= 11_020 && (t - 11_020) % 2000 == 0) {
                s.onRoundTrip(at(t));
            }
            if (t % 10 == 0) {
                Optional<Switch> sw = s.tick(at(t), false, false);
                if (sw.isPresent()) {
                    return sw;
                }
            }
        }
        return Optional.empty();
    }

    @Test
    void viewerPhaseJitterAroundReplyStillReturns() {
        // Viewer probes alternate 100 ms after / before the agent's reply: some intervals hold none, others two.
        var viewer = new HashSet<Long>();
        for (int k = 0; k < 10; k++) {
            viewer.add(11_020 + 2000L * k + (k % 2 == 0 ? 100 : -100));
        }
        var s = supervisor(State.TCP_START);

        // k = 0 has no viewer probe yet (reset), k = 1, 2, 3 count.
        assertThat(tcpRounds(s, viewer, 40_000)).contains(new Switch(State.UDP, at(17_020)));
    }

    @Test
    void viewerPhaseSweepAndDriftStillReturn() {
        // Same period, every phase across the interval, ±30 ms jitter: the 3rd round returns.
        var random = new Random(3);
        for (long phase = 0; phase < 2000; phase += 50) {
            var viewer = new HashSet<Long>();
            for (long v = 9000 + phase; v < 40_000; v += 2000) {
                viewer.add(v + random.nextInt(61) - 30);
            }
            var s = supervisor(State.TCP_START);
            assertThat(tcpRounds(s, viewer, 40_000)).as("phase %d", phase)
                    .contains(new Switch(State.UDP, at(15_020)));
        }

        // Viewer period 2037 ms drifts through the whole interval over 60 rounds: every round must count.
        var drift = new HashSet<Long>();
        for (long v = 9000; v < 140_000; v += 2037) {
            drift.add(v);
        }
        var s = new TransportSupervisor(State.TCP_START, new SupervisorTimings(Duration.ofMillis(1500),
                Duration.ofMillis(200), Duration.ofSeconds(2), 60, Duration.ofSeconds(10), Duration.ofSeconds(120),
                Duration.ofSeconds(30)), at(0));
        assertThat(tcpRounds(s, drift, 140_000)).contains(new Switch(State.UDP, at(11_020 + 59 * 2000)));
    }

    @Test
    void switchForgetsProbesOfThePreviousMode() {
        var s = supervisor(State.UDP);
        s.onProbeSent(at(0));                                         // a small UDP-era probe
        fallNow(s, 100);
        s.onViewerFullProbe(at(140));
        s.onRoundTrip(at(150));                                       // its late reply is no full round
        fullRound(s, 6000);
        fullRound(s, 8000);

        assertThat(s.tick(at(10_100), false, false)).isEmpty();
        fullRound(s, 10_200);
        assertThat(s.tick(at(10_220), false, false)).contains(new Switch(State.UDP, at(10_220)));
    }

    @Test
    void returnWaitsForMinInterval() {
        var s = supervisor(State.UDP);
        fallNow(s, 0);

        returnsExactlyAfter(s, 0, 10_000);
    }

    @Test
    void returnWaitsForTcpFrameAck() {
        var s = supervisor(State.TCP_START);
        fullRound(s, 11_000);
        fullRound(s, 13_000);
        fullRound(s, 15_000);

        assertThat(s.tick(at(15_020), false, true)).isEmpty();
        assertThat(s.tick(at(15_070), false, true)).isEmpty();
        assertThat(s.tick(at(15_120), false, false)).contains(new Switch(State.UDP, at(15_120)));
    }

    @Test
    void flappingDoublesBackoffToCap() {
        var s = supervisor(State.UDP);
        long fall = 0;
        fallNow(s, fall);

        for (long interval : new long[] {10_000, 20_000, 40_000, 80_000, 120_000, 120_000}) {
            returnsExactlyAfter(s, fall, interval);
            s.onRectDone(at(fall + interval + 500));                   // UDP worked in this period
            fall = fall + interval + 1000;                            // falls again within 30 s of the return
            fallNow(s, fall);
        }
    }

    @Test
    void stableUdpResetsBackoff() {
        var s = supervisor(State.UDP);
        fallNow(s, 0);
        returnsExactlyAfter(s, 0, 10_000);
        s.onRectDone(at(10_500));
        fallNow(s, 11_000);
        returnsExactlyAfter(s, 11_000, 20_000);                       // doubled
        s.onRectDone(at(31_000));

        assertThat(idleUdp(s, 31_000, 61_000, t -> true)).isEmpty();  // UDP held 30 s
        fallNow(s, 61_000);

        returnsExactlyAfter(s, 61_000, 10_000);
    }

    @Test
    void returnAbortedKeepsTcpAndRetriesNextTick() {
        var start = supervisor(State.TCP_START);
        fullRound(start, 11_000);
        fullRound(start, 13_000);
        fullRound(start, 15_000);
        assertThat(start.tick(at(15_020), false, false)).contains(new Switch(State.UDP, at(15_020)));

        start.returnAborted(at(15_030));

        assertThat(start.state()).isEqualTo(State.TCP_START);
        assertThat(start.cap()).isEqualTo(StreamConfig.FULL_RESOLUTION);
        assertThat(start.probesFullSize()).isTrue();
        assertThat(start.tick(at(15_070), false, false)).contains(new Switch(State.UDP, at(15_070)));

        var fallen = supervisor(State.UDP);
        fallNow(fallen, 0);
        returnsExactlyAfter(fallen, 0, 10_000);

        fallen.returnAborted(at(10_010));

        assertThat(fallen.state()).isEqualTo(State.TCP_FALLBACK);
        assertThat(fallen.cap()).isEqualTo(TransportSupervisor.FALLBACK_CAP);
        assertThat(fallen.tick(at(10_060), false, false)).contains(new Switch(State.UDP, at(10_060)));
    }

    @Test
    void returnAbortedIgnoredWithoutPendingReturn() {
        var start = supervisor(State.TCP_START);
        start.returnAborted(at(100));
        assertThat(start.state()).isEqualTo(State.TCP_START);

        var udp = supervisor(State.UDP);
        udp.returnAborted(at(100));
        assertThat(udp.state()).isEqualTo(State.UDP);
    }

    @Test
    void noReturnAfterUdpGone() {
        var s = supervisor(State.UDP);
        s.udpGone();
        fallNow(s, 0);

        for (long ms = 2000; ms <= 200_000; ms += 2000) {
            fullRound(s, ms);
            assertThat(s.tick(at(ms + 20), false, false)).as("%d ms", ms).isEmpty();
        }
        assertThat(s.state()).isEqualTo(State.TCP_FALLBACK);
    }

    /**
     * Ruling T9b: a UDP period begun by a return that never got a rect done proves nothing about UDP: its fall
     * goes back to the TCP state before the return (TCP_START keeps full resolution); the back-off still doubles like
     * for any fall within {@code unstable} of a return (flap protection is independent of the resolution rule).
     * Both shapes: nothing in flight with the probes dying, and TILEs in flight that are never acknowledged.
     */
    @Test
    void fallBeforeFirstDoneRectReturnsToPreviousTcpState() {
        var start = supervisor(State.TCP_START);
        fullRound(start, 11_000);
        fullRound(start, 13_000);
        fullRound(start, 15_000);
        assertThat(start.tick(at(15_020), false, false)).contains(new Switch(State.UDP, at(15_020)));

        List<Switch> fell = idleUdp(start, 15_050, 20_000, t -> false); // no TILE in flight, every probe lost
        assertThat(fell).extracting(Switch::to).containsExactly(State.TCP_START);
        assertThat(start.cap()).isEqualTo(StreamConfig.FULL_RESOLUTION);
        assertThat(start.probesFullSize()).isTrue();
        long startFall = (fell.getFirst().nowNanos() - T0) / MS;
        returnsExactlyAfter(start, startFall, 20_000); // fell within 30 s of the return: doubled

        var fallen = supervisor(State.UDP);
        fallNow(fallen, 0);
        returnsExactlyAfter(fallen, 0, 10_000);
        Optional<Switch> again = firstSwitch(fallen, 10_050, 13_000, true); // TILEs in flight, never acked
        assertThat(again).map(Switch::to).contains(State.TCP_FALLBACK);
        assertThat(fallen.cap()).isEqualTo(TransportSupervisor.FALLBACK_CAP);
        long fallenAgain = (again.orElseThrow().nowNanos() - T0) / MS;
        returnsExactlyAfter(fallen, fallenAgain, 20_000); // within 30 s of the return: doubled
    }

    @Test
    void fallAfterADoneRectInAReturnPeriodBacksOffAsBefore() {
        var s = supervisor(State.TCP_START);
        fullRound(s, 11_000);
        fullRound(s, 13_000);
        fullRound(s, 15_000);
        assertThat(s.tick(at(15_020), false, false)).contains(new Switch(State.UDP, at(15_020)));
        s.onAckProgress(at(15_100), true);
        s.onRectDone(at(15_100));

        fallNow(s, 16_000);

        assertThat(s.state()).isEqualTo(State.TCP_FALLBACK);
        returnsExactlyAfter(s, 16_000, 20_000); // fell within 30 s of the return: doubled
    }

    /**
     * A path where full rounds pass but TILEs never get through: every return falls before a done rect. The state stays
     * TCP_START (full resolution) and the intervals double up to the cap like any flapping: 10, 20, 40, 80, 120, 120 s.
     */
    @Test
    void tilelessReturnsBackOff() {
        var s = supervisor(State.TCP_START);
        long fall = 0;
        for (long interval : new long[] {10_000, 20_000, 40_000, 80_000, 120_000, 120_000}) {
            returnsExactlyAfter(s, fall, interval);
            long returned = fall + interval;
            Optional<Switch> fell = firstSwitch(s, returned + TICK_MS, returned + 3_000, true); // TILEs never acked
            assertThat(fell).map(Switch::to).contains(State.TCP_START);
            assertThat(s.cap()).isEqualTo(StreamConfig.FULL_RESOLUTION);
            fall = (fell.orElseThrow().nowNanos() - T0) / MS;
        }
    }

    // --- Progress = done rects (ruling after Task 10: the MTU black hole) ---

    /**
     * Only large datagrams are dropped: every rect's short tail fragment gets through and is acknowledged, while its big
     * fragments are declared lost in the same ACK. The viewer never completes a rect. Tail acks must not keep UDP
     * alive: the fall comes one stall after the first loss. From the start of the session (no rect ever done) the fall
     * keeps full resolution (TCP_START, final review I-2); in the middle of a session it goes to TCP_FALLBACK.
     */
    @Test
    void tailAcksWithLargeTilesLostFallsBack() {
        assertThat(tailAcksOnly(fresh(State.UDP), 0)).contains(new Switch(State.TCP_START, at(1_500)));
        assertThat(tailAcksOnly(supervisor(State.UDP), 100)).contains(new Switch(State.TCP_FALLBACK, at(1_600)));
    }

    /** From {@code fromMs}: every 100 ms the tail of a rect is acked and its big fragments lost. */
    private static Optional<Switch> tailAcksOnly(TransportSupervisor s, long fromMs) {
        Optional<Switch> fell = Optional.empty();
        for (long t = fromMs; t <= 5_000 && fell.isEmpty(); t += TICK_MS) {
            if (t % 100 == 0) {
                s.onAckProgress(at(t), true); // the tail fragment
                s.onTileLost(at(t));          // its big fragments, same ACK
            }
            fell = s.tick(at(t), true, false);
        }
        return fell;
    }

    /**
     * A clean path whose viewer refuses every rect (its window is not open yet, or it is slow): packets are acked,
     * rects only come back dropped, nothing is lost. Not a network failure: no fall.
     */
    @Test
    void viewerReportingOnlyDroppedRectsNoLossDoesNotFall() {
        var s = supervisor(State.UDP);
        for (long t = 0; t <= 20_000; t += TICK_MS) {
            if (t % 100 == 0) {
                s.onAckProgress(at(t), true); // packets acked; the ACK reports the rects dropped, none done
            }
            assertThat(s.tick(at(t), true, false)).as("%d ms", t).isEmpty();
        }
    }

    /** Losses on a working path: done rects keep coming, so UDP stays (and tile acks count again after each). */
    @Test
    void lossWithDoneRectsFlowingStaysUdp() {
        var s = supervisor(State.UDP);
        for (long t = 0; t <= 20_000; t += TICK_MS) {
            if (t % 100 == 0) {
                s.onAckProgress(at(t), true);
                s.onTileLost(at(t));
            }
            if (t % 700 == 0) {
                s.onRectDone(at(t)); // a rect completes now and then, despite the losses
            }
            assertThat(s.tick(at(t), true, false)).as("%d ms", t).isEmpty();
        }
    }

    /** Nothing comes back at all while TILEs are in flight: the fall comes at the stall. */
    @Test
    void blackoutFallsBack() {
        var s = supervisor(State.UDP);
        s.onAckProgress(at(0), true);
        s.onRectDone(at(0));

        assertThat(firstSwitch(s, 50, 5_000, true)).contains(new Switch(State.TCP_FALLBACK, at(1_550)));
    }

    /** Rule 9b keys on the first done rect: acked TILEs without one do not make the return period real. */
    @Test
    void returnPeriodIsRealOnlyWithADoneRect() {
        var acksOnly = supervisor(State.TCP_START);
        fullRound(acksOnly, 11_000);
        fullRound(acksOnly, 13_000);
        fullRound(acksOnly, 15_000);
        assertThat(acksOnly.tick(at(15_020), false, false)).contains(new Switch(State.UDP, at(15_020)));
        acksOnly.onAckProgress(at(15_100), true); // packets acked, no rect done
        fallNow(acksOnly, 15_200, State.TCP_START);
        assertThat(acksOnly.cap()).isEqualTo(StreamConfig.FULL_RESOLUTION);

        var done = supervisor(State.TCP_START);
        fullRound(done, 11_000);
        fullRound(done, 13_000);
        fullRound(done, 15_000);
        assertThat(done.tick(at(15_020), false, false)).contains(new Switch(State.UDP, at(15_020)));
        done.onAckProgress(at(15_100), true);
        done.onRectDone(at(15_100));
        fallNow(done, 15_200, State.TCP_FALLBACK);
        assertThat(done.cap()).isEqualTo(TransportSupervisor.FALLBACK_CAP);
    }

    private static void fallNow(TransportSupervisor s, long ms, State to) {
        s.onUdpFailure(at(ms));
        assertThat(s.tick(at(ms), false, false)).contains(new Switch(to, at(ms)));
    }

    // --- Full-size black hole (guard replacement before the final review) ---

    /**
     * Mixed content on a large-only drop path: small rects complete every 100 ms (progress, and they clear the loss
     * guard), while the sender says full-size datagrams never arrive (from 1 600 ms on). That verdict falls back at once,
     * whatever else makes progress.
     */
    @Test
    void mixedContentLargeOnlyDropFallsBack() {
        var s = supervisor(State.UDP);
        Optional<Switch> fell = Optional.empty();
        for (long t = 0; t <= 10_000 && fell.isEmpty(); t += TICK_MS) {
            if (t % 100 == 0) {
                s.onAckProgress(at(t), true);
                s.onRectDone(at(t)); // the small area completes
                s.onTileLost(at(t)); // the large area's fragments do not
            }
            fell = s.tick(at(t), true, false, t >= 1_600);
        }
        assertThat(fell).contains(new Switch(State.TCP_FALLBACK, at(1_600)));
    }

    /** Without the verdict the same mixed content lives on: the done-rect progress rule alone cannot see it. */
    @Test
    void mixedContentWithoutTheVerdictStaysUdp() {
        var s = supervisor(State.UDP);
        for (long t = 0; t <= 20_000; t += TICK_MS) {
            if (t % 100 == 0) {
                s.onAckProgress(at(t), true);
                s.onRectDone(at(t));
                s.onTileLost(at(t));
            }
            assertThat(s.tick(at(t), true, false, false)).as("%d ms", t).isEmpty();
        }
    }

    /** In TCP the verdict means nothing (no UDP picture to fall from). */
    @Test
    void verdictIgnoredOutsideUdp() {
        var s = supervisor(State.TCP_START);
        assertThat(s.tick(at(100), false, false, true)).isEmpty();
        assertThat(s.state()).isEqualTo(State.TCP_START);
    }

    /**
     * Final review I-2: UDP decided at the start but no rect ever done (e.g. an MTU black hole from the start): the
     * fall keeps full resolution like v2 (TCP_START, Mario's rule), with the back-off reset as for any first fall.
     */
    @Test
    void initialUdpPeriodWithoutDoneRectFallsToTcpStart() {
        var s = fresh(State.UDP);
        s.onAckProgress(at(100), true); // tails acked, nothing done
        s.onTileLost(at(100));

        assertThat(firstSwitch(s, 150, 5_000, true)).map(Switch::to).contains(State.TCP_START);
        assertThat(s.cap()).isEqualTo(StreamConfig.FULL_RESOLUTION);
        assertThat(s.probesFullSize()).isTrue();
    }

    /** The same initial period with a done rect falls to TCP_FALLBACK (720p) as before. */
    @Test
    void initialUdpPeriodWithADoneRectFallsToTcpFallback() {
        var s = fresh(State.UDP);
        s.onRectDone(at(100));

        assertThat(firstSwitch(s, 150, 5_000, true)).map(Switch::to).contains(State.TCP_FALLBACK);
        assertThat(s.cap()).isEqualTo(TransportSupervisor.FALLBACK_CAP);
    }
}
