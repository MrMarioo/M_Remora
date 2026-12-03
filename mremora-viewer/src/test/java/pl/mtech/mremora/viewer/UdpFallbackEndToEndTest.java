package pl.mtech.mremora.viewer;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pl.mtech.mremora.agent.AgentConfig;
import pl.mtech.mremora.agent.AgentServer;
import pl.mtech.mremora.agent.AgentTestHooks;
import pl.mtech.mremora.agent.PairingCodes;
import pl.mtech.mremora.agent.SupervisorTimings;
import pl.mtech.mremora.agent.TransportSupervisor;
import pl.mtech.mremora.agent.TransportSupervisor.State;
import pl.mtech.mremora.agent.UdpImageStats;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.TransportState;
import pl.mtech.mremora.protocol.netty.ImpairmentSwitch;
import pl.mtech.mremora.protocol.netty.LinkImpairment;
import pl.mtech.mremora.testkit.MutableClock;

/**
 * The live v3 session falling from UDP to TCP and returning, end to end on real sockets: a real {@link AgentServer}
 * (UDP impaired at runtime through {@link AgentServer#udpSwitch()}) and a real {@link ViewerSession} (its own
 * {@link ImpairmentSwitch}). Every test checks that the event it is about really happened (the agent's
 * {@link AgentServer#transportSwitches()}, the viewer's counters) and that the picture ends pixel exact.
 *
 * <p>Times: the supervisor's {@code stall} stays at least 1 s (a CI pause must not fake a fall); only the return
 * times are scaled ({@link #TIMINGS}: probes every 200 ms, return interval 1 s doubling up to 8 s, unstable within
 * 3 s), on both sides together: the agent through {@link AgentServer#supervisorTimings}, the viewer through
 * {@link ViewerUdpLink#tcpProbeInterval} (set per test, restored afterwards) - otherwise the agent's 1.5 x tcpProbe
 * window never sees a viewer probe and no return happens.
 *
 * <p>Content as in {@link UdpImageEndToEndTest}: noise of square blocks of one fixed 64-colour palette (every tile
 * LOSSLESS, so pixel exact). The {@link #BIG_W}x{@link #BIG_H} screen in 8x8 blocks is halved exactly by the fall's
 * 1280x720 cap (a 2:1 bilinear downscale only averages equal pixels); the small 800x600 screen in 4x4 blocks fits
 * under the cap, so a fall keeps its size with a new epoch.
 */
class UdpFallbackEndToEndTest {

    private static final Duration WAIT = Duration.ofSeconds(5);
    /** Limit of one fall/return scenario. */
    private static final Duration SCENARIO = Duration.ofSeconds(20);
    private static final Duration TCP_PROBE = Duration.ofMillis(200);
    private static final SupervisorTimings TIMINGS = new SupervisorTimings(Duration.ofMillis(1500),
            Duration.ofMillis(200), TCP_PROBE, 3, Duration.ofSeconds(1), Duration.ofSeconds(8), Duration.ofSeconds(3));
    private static final int BIG_W = 2560;
    private static final int BIG_H = 1440;
    private static final int SMALL_W = 800;
    private static final int SMALL_H = 600;
    /** Like {@code UdpImageEndToEndTest.LOSSY_FULL_FRAME}: a full 800x600 4x4 frame under 5% loss, about 7.6 s. */
    private static final Duration LOSSY_FULL_FRAME = Duration.ofMillis((long) (110 * 1000.0 / 60 * 2.5) + 3000);
    private static final int[] PALETTE = palette();

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final RecordingAgentUi ui = new RecordingAgentUi();
    private final List<Thread> background = new ArrayList<>();
    private int width;
    private int height;
    private int block;
    private FakeDesktop desktop;
    private CompositingListener listener = new CompositingListener();
    private AgentServer server;
    private ImpairmentSwitch agentSwitch;
    private ImpairmentSwitch viewerSwitch;
    private int port;
    private ViewerSession session;

    @BeforeEach
    void scaleViewerProbes() {
        ViewerUdpLink.tcpProbeInterval(TCP_PROBE);
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            for (Thread t : background) {
                t.interrupt();
                t.join(WAIT.toMillis());
            }
            if (session != null) {
                session.disconnect().get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            }
        } finally {
            try {
                if (server != null) {
                    server.close();
                }
            } finally {
                ViewerUdpLink.tcpProbeInterval(ViewerUdpLink.TCP_PROBE);
            }
        }
    }

    /** A fall while the screen changes: the TCP picture at the 1280x720 cap, still blocked, no return. */
    @ParameterizedTest
    @ValueSource(strings = {"in", "out", "both"})
    void fallbackEachDirection(String direction) throws Exception {
        bigScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(BIG_W, BIG_H, a, 1, WAIT.multipliedBy(2));
        awaitUdpWorked();
        assertThat(server.currentTransport()).contains(State.UDP);

        Changer changer = startChanging(a, 100);
        block(direction, true);
        List<TransportSupervisor.Switch> switches = awaitSwitches(1);
        int[] last = changer.stop();
        expect(BIG_W / 2, BIG_H / 2, last, 2, WAIT);
        assertFallenOnce(switches, ViewerSession.FALLBACK_LABEL);
    }

    /** As {@link #fallbackEachDirection} on a still screen: the 200 ms UDP probe detects the fall. */
    @ParameterizedTest
    @ValueSource(strings = {"in", "out", "both"})
    void idleFallbackEachDirection(String direction) throws Exception {
        bigScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(BIG_W, BIG_H, a, 1, WAIT.multipliedBy(2));
        awaitUdpWorked();

        block(direction, true);
        List<TransportSupervisor.Switch> switches = awaitSwitches(1);
        expect(BIG_W / 2, BIG_H / 2, a, 2, WAIT);
        assertFallenOnce(switches, ViewerSession.FALLBACK_LABEL);
    }

    @Test
    void returnAfterUnblock() throws Exception {
        bigScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(BIG_W, BIG_H, a, 1, WAIT.multipliedBy(2));
        awaitUdpWorked();

        block("both", true);
        awaitSwitches(1);
        expect(BIG_W / 2, BIG_H / 2, a, 2, WAIT);
        block("both", false);
        List<TransportSupervisor.Switch> switches = awaitSwitches(2);
        assertThat(switches).extracting(TransportSupervisor.Switch::to)
                .containsExactly(State.TCP_FALLBACK, State.UDP);
        expect(BIG_W, BIG_H, a, 1, WAIT.multipliedBy(2)); // the return's full frame, full resolution

        long udpBefore = stats().packetsSent();
        int[] b = withRegion(a, 0, 0, 640, 480, 2);
        show(b);
        expect(BIG_W, BIG_H, b, 1, WAIT);
        assertThat(stats().packetsSent()).as("the change went over UDP").isGreaterThan(udpBefore);
        awaitLabel("UDP");
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /**
     * Pre-final check: the production times agree end to end - {@link SupervisorTimings#DEFAULT} on the agent and the
     * viewer's unscaled 2 s TCP probe ({@link ViewerUdpLink#TCP_PROBE}). Blocking UDP both ways during changes falls
     * back within about one stall (1.5 s); unblocking 8 s after the fall returns no earlier than the minimum return
     * interval (10 s after the fall) and after 3 rounds of 2 s; the picture is exact at the end. Opt-in
     * ({@code -Dmremora.slowSims=true}): about 25 s.
     */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "mremora.slowSims", matches = "true")
    void productionDefaultsFallAndReturn() throws Exception {
        ViewerUdpLink.tcpProbeInterval(ViewerUdpLink.TCP_PROBE); // unscaled
        bigScreen();
        int[] a = noise(1);
        show(a);
        startAgent(LinkImpairment.NONE, Duration.ofSeconds(2), SupervisorTimings.DEFAULT, s -> { });
        openViewer();
        expect(BIG_W, BIG_H, a, 1, WAIT.multipliedBy(2));
        awaitUdpWorked();

        Changer changer = startChanging(a, 100);
        long blocked = System.nanoTime();
        block("both", true);
        TransportSupervisor.Switch fall = awaitSwitches(1).getFirst();
        int[] last = changer.stop();
        long fallMs = TimeUnit.NANOSECONDS.toMillis(fall.nowNanos() - blocked);
        assertThat(fall.to()).isEqualTo(State.TCP_FALLBACK);
        expect(BIG_W / 2, BIG_H / 2, last, 2, WAIT);

        long unblockAt = fall.nowNanos() + TimeUnit.SECONDS.toNanos(8);
        Thread.sleep(Math.max(0, TimeUnit.NANOSECONDS.toMillis(unblockAt - System.nanoTime())));
        long unblocked = System.nanoTime();
        block("both", false);
        List<TransportSupervisor.Switch> switches = awaitSwitches(2);
        TransportSupervisor.Switch back = switches.get(1);
        long returnAfterFallMs = TimeUnit.NANOSECONDS.toMillis(back.nowNanos() - fall.nowNanos());
        long returnAfterUnblockMs = TimeUnit.NANOSECONDS.toMillis(back.nowNanos() - unblocked);
        System.out.printf(Locale.ROOT, "UdpFallbackEndToEndTest [production defaults]: fall %d ms after the block; "
                + "return %d ms after the fall, %d ms after the unblock%n", fallMs, returnAfterFallMs,
                returnAfterUnblockMs);
        assertThat(switches).extracting(TransportSupervisor.Switch::to).containsExactly(State.TCP_FALLBACK, State.UDP);
        assertThat(fallMs).as("fall after the block (ms)").isLessThanOrEqualTo(1500 + WAIT.toMillis());
        assertThat(returnAfterFallMs).as("minReturn 10 s").isGreaterThanOrEqualTo(10_000);
        assertThat(returnAfterUnblockMs).as("3 rounds of 2 s: the third reply at least 4 s after the first")
                .isGreaterThanOrEqualTo(4_000);
        expect(BIG_W, BIG_H, last, 1, WAIT.multipliedBy(2)); // the return's full frame
        awaitLabel("UDP");
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /**
     * A view resize in UDP (epoch > 0), then a fall to the same stream size (the cap does not change it): the TCP
     * picture of the new epoch must show, not be skipped as stale (the "frozen picture" of task 8).
     */
    @Test
    void resizeInUdpThenFall() throws Exception {
        bigScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(BIG_W, BIG_H, a, 1, WAIT.multipliedBy(2));
        session.viewChanged(BIG_W / 2.0, BIG_H / 2.0, 1); // StreamConfig(1280, 720): epoch 1 over UDP
        expect(BIG_W / 2, BIG_H / 2, a, 2, WAIT);
        assertThat(server.currentTransport()).contains(State.UDP);

        block("both", true);
        List<TransportSupervisor.Switch> switches = awaitSwitches(1);
        int[] b = withRegion(a, 320, 320, 1280, 640, 2);
        show(b);
        expect(BIG_W / 2, BIG_H / 2, b, 2, WAIT);
        assertFallenOnce(switches, ViewerSession.FALLBACK_FULL_LABEL); // the viewer already asked for 1280x720
    }

    /**
     * UDP rectangles of the old epoch that arrive after {@code TransportState(TCP)} are dropped, never painted over
     * the TCP picture. A runtime block does not purge datagrams already held by the impairment's delay
     * (ImpairedDatagramHandler checks the switches only on entry), but a stall-driven fall comes at least
     * {@code stall} (more than the round trip) after the last ACK, when the delay queue has long drained. So the fall
     * is forced at once by a failing UDP picture (an I/O failure of UDP, the socket stays open) while the agent's
     * 500 ms delay still holds a change: those datagrams reach the viewer about 0.4 s after the fall.
     */
    @Test
    void lateUdpAfterFallbackDoesNotOverpaint() throws Exception {
        smallScreen();
        AtomicBoolean failing = new AtomicBoolean();
        int[] a = noise(1);
        show(a);
        // Round trip 1 s (500 ms each way): a 3 s stall and a 5 s start-up keep the delay from causing a fall.
        startAgent(new LinkImpairment(0, 0, Duration.ofMillis(500), Duration.ZERO, false, false, 1),
                Duration.ofSeconds(5), withStall(Duration.ofSeconds(3)),
                s -> AgentTestHooks.failUdpPictureWhile(s, failing::get));
        openViewer();
        expect(SMALL_W, SMALL_H, a, 1, WAIT.multipliedBy(2));
        assertThat(server.currentTransport()).contains(State.UDP);
        // The viewer's done reports need 500 ms to reach the agent: only then has this UDP period worked, so the fall
        // goes to TCP_FALLBACK and not to TCP_START as for a period that never worked (final review I-2).
        Thread.sleep(1000);

        int[] b = withRegion(a, 0, 0, 512, 384, 2); // overlaps c everywhere it changes
        showAndAwaitSending(b);
        Thread.sleep(100); // b's few rectangles leave the pacer; they sit in the 500 ms delay
        int[] c = noise(3);
        failing.set(true);
        show(c);
        List<TransportSupervisor.Switch> switches = awaitSwitches(1);
        assertThat(switches).extracting(TransportSupervisor.Switch::to).containsExactly(State.TCP_FALLBACK);
        expect(SMALL_W, SMALL_H, c, 1, WAIT);

        awaitTrue(() -> session.staleEpochRectsDropped() >= 1, WAIT, "a late UDP rectangle dropped as stale");
        Thread.sleep(1000); // past the delay: every held datagram has arrived
        Snapshot now = listener.snapshot();
        assertThat(mismatched(now, SMALL_W, SMALL_H, c, 1)).as("pixels overpainted after the fall").isZero();
        System.out.printf(Locale.ROOT, "UdpFallbackEndToEndTest [late UDP]: %d stale rectangles dropped%n",
                session.staleEpochRectsDropped());
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /**
     * A drag across the fall: on the big screen the fall halves the stream (1280x720), but input stays in agent screen
     * pixels, so the release lands at the viewer's last position and no button is left held.
     */
    @Test
    void dragAcrossFallbackNoStuckButton() throws Exception {
        bigScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(BIG_W, BIG_H, a, 1, WAIT.multipliedBy(2));
        InputTranslator input = session.input();
        input.setViewport(Viewport.fit(BIG_W, BIG_H, BIG_W, BIG_H)); // view pixel = agent screen pixel

        int x = 1500; // beyond the 1280x720 fallback stream: screen pixels, not stream pixels
        int y = 900;
        input.pressed(MouseButton.Button.LEFT, x, y);
        awaitTrue(() -> desktop.calls().contains("press LEFT"), WAIT, "press applied");
        assertThat(server.inputBatchesUdp()).as("press over UDP").isPositive();
        for (int i = 0; i < 20; i++) {
            input.moved(++x, y);
            Thread.sleep(10);
        }
        block("both", true);
        long deadline = System.nanoTime() + SCENARIO.toNanos();
        while (!ViewerSession.FALLBACK_LABEL.equals(session.transportLabel())) {
            assertThat(deadline - System.nanoTime()).as("fall within %s", SCENARIO).isPositive();
            input.moved(++x, ++y);
            Thread.sleep(20);
        }
        long tcpAtFall = server.inputBatchesTcp();
        for (int i = 0; i < 10; i++) {
            input.moved(++x, y);
            Thread.sleep(10);
        }
        expect(BIG_W / 2, BIG_H / 2, a, 2, WAIT); // the stream is halved now; the drag goes on in screen pixels
        input.released(MouseButton.Button.LEFT, x, y);
        awaitTrue(() -> desktop.calls().contains("release LEFT"), WAIT, "release applied");
        assertThat(server.inputBatchesTcp()).as("input over TCP after the fall").isGreaterThan(tcpAtFall);

        List<String> calls = desktop.calls();
        assertThat(calls.stream().filter("press LEFT"::equals).count()).as("presses").isEqualTo(1);
        assertThat(calls.stream().filter("release LEFT"::equals).count()).as("releases").isEqualTo(1);
        int release = calls.indexOf("release LEFT");
        String lastMove = null;
        for (int i = release - 1; i >= 0 && lastMove == null; i--) {
            if (calls.get(i).startsWith("move ")) {
                lastMove = calls.get(i);
            }
        }
        assertThat(lastMove).as("cursor at the release").isEqualTo("move " + x + "," + y);
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(State.TCP_FALLBACK);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    @Test
    void continuousScrollDuringFailure() throws Exception {
        smallScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(SMALL_W, SMALL_H, a, 1, WAIT);
        InputTranslator input = session.input();
        input.setViewport(Viewport.fit(SMALL_W, SMALL_H, SMALL_W, SMALL_H));

        int notches = 0;
        for (int i = 0; i < 10; i++) { // over UDP
            input.scrolled(-40, 40, 200, 200); // one notch down
            notches++;
            Thread.sleep(20);
        }
        block("both", true);
        long deadline = System.nanoTime() + SCENARIO.toNanos();
        // 800x600 fits the 1280x720 cap: a fall, but not a reduced picture
        while (!ViewerSession.FALLBACK_FULL_LABEL.equals(session.transportLabel())) {
            assertThat(deadline - System.nanoTime()).as("fall within %s", SCENARIO).isPositive();
            input.scrolled(-40, 40, 200, 200);
            notches++;
            Thread.sleep(20);
        }
        for (int i = 0; i < 25; i++) { // over TCP
            input.scrolled(-40, 40, 200, 200);
            notches++;
            Thread.sleep(20);
        }
        int expected = notches;
        awaitTrue(() -> wheelSum() == expected, WAIT, "all " + expected + " notches applied");
        assertThat(server.inputBatchesUdp()).as("wheel over UDP").isPositive();
        assertThat(server.inputBatchesTcp()).as("wheel over TCP").isPositive();
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(State.TCP_FALLBACK);
        expect(SMALL_W, SMALL_H, a, 1, WAIT); // the picture over TCP, pixel exact
        assertThat(server.currentTransport()).contains(State.TCP_FALLBACK);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /** 5% loss each way, 20 s of changes: UDP keeps making progress, so never a switch. */
    @Test
    void lossyUdpStaysUdp() throws Exception {
        smallScreen();
        int[] screen = noise(1);
        connect(new LinkImpairment(0.05, 0.01, Duration.ofMillis(20), Duration.ofMillis(10), false, false, 0),
                screen);
        expect(SMALL_W, SMALL_H, screen, 1, LOSSY_FULL_FRAME);

        var rnd = new Random(5);
        long end = System.nanoTime() + SCENARIO.toNanos();
        int seed = 10;
        while (end - System.nanoTime() > 0) {
            screen = withRegion(screen, rnd.nextInt(150) * 4, rnd.nextInt(112) * 4, 200, 152, seed++);
            show(screen);
            Thread.sleep(250);
        }
        expect(SMALL_W, SMALL_H, screen, 1, LOSSY_FULL_FRAME);
        UdpImageStats stats = stats();
        System.out.printf(Locale.ROOT, "UdpFallbackEndToEndTest [lossy]: %s, %d changes%n", stats, seed - 10);
        assertThat(stats.injectorDrops()).as("injector dropped datagrams").isPositive();
        assertThat(stats.packetsLost()).as("sender detected losses").isPositive();
        assertThat(server.transportSwitches()).as("switches under 5%% loss").isEmpty();
        assertThat(server.currentTransport()).contains(State.UDP);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /**
     * Before the final review: {@link #lossyUdpStaysUdp} on Mario's screen size, 2560x1440 (8x8 noise blocks): 5% loss
     * each way, 20 s of changes, no switch. Opt-in ({@code -Dmremora.slowSims=true}).
     */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "mremora.slowSims", matches = "true")
    void lossyUdpStaysUdpOnFullHdPlus() throws Exception {
        bigScreen();
        int[] screen = noise(1);
        connect(new LinkImpairment(0.05, 0.01, Duration.ofMillis(20), Duration.ofMillis(10), false, false, 0),
                screen);
        Duration converge = Duration.ofSeconds(60);
        expect(BIG_W, BIG_H, screen, 1, converge);

        var rnd = new Random(5);
        long end = System.nanoTime() + SCENARIO.toNanos();
        int seed = 10;
        while (end - System.nanoTime() > 0) {
            screen = withRegion(screen, rnd.nextInt(240) * 8, rnd.nextInt(135) * 8, 640, 360, seed++);
            show(screen);
            Thread.sleep(250);
        }
        expect(BIG_W, BIG_H, screen, 1, converge);
        UdpImageStats stats = stats();
        System.out.printf(Locale.ROOT, "UdpFallbackEndToEndTest [lossy 2560x1440]: %s, %d changes%n", stats,
                seed - 10);
        assertThat(stats.injectorDrops()).as("injector dropped datagrams").isPositive();
        assertThat(server.transportSwitches()).as("switches under 5%% loss").isEmpty();
        assertThat(server.currentTransport()).contains(State.UDP);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /**
     * Measurement only (pre-Task-12, final review M-4), no assertion on falls: 2560x1440 under 10% loss each way, 60 s
     * of changes after the first picture, then the tail until the last picture. Prints every switch (time from the
     * connect), and per phase (convergence, changes, tail) the longest gap between applied batches, overall and
     * within UDP periods. Opt-in ({@code -Dmremora.measureLoss10=true});
     * {@code -Dmremora.measureLoss10.seed} picks the impairment seed.
     */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "mremora.measureLoss10", matches = "true")
    void measureTenPercentLossOnFullHdPlus() throws Exception {
        long impairmentSeed = Long.getLong("mremora.measureLoss10.seed", 0);
        bigScreen();
        int[] screen = noise(1);
        long connectAt = System.nanoTime();
        connect(new LinkImpairment(0.10, 0.01, Duration.ofMillis(20), Duration.ofMillis(10), false, false,
                impairmentSeed), screen);
        Duration converge = Duration.ofSeconds(90);
        listener.await(BIG_W, BIG_H, expected(BIG_W, BIG_H, screen, 1), converge); // measured, not asserted
        long start = System.nanoTime();

        var rnd = new Random(5);
        long end = start + Duration.ofSeconds(60).toNanos();
        int seed = 10;
        while (end - System.nanoTime() > 0) {
            screen = withRegion(screen, rnd.nextInt(240) * 8, rnd.nextInt(135) * 8, 640, 360, seed++);
            show(screen);
            Thread.sleep(250);
        }
        long stop = System.nanoTime();
        listener.await(BIG_W, BIG_H, expected(BIG_W, BIG_H, screen, 1), converge); // the tail, measured
        long tailEnd = System.nanoTime();

        List<TransportSupervisor.Switch> switches = server.transportSwitches();
        List<Long> applied = listener.appliedNanos();
        String tag = "measure10 [seed " + impairmentSeed + "]";
        System.out.printf(Locale.ROOT, "%s: convergence %d ms, changes 60 s, tail %d ms%n", tag,
                (start - connectAt) / 1_000_000, (tailEnd - stop) / 1_000_000);
        printLongestGap(tag + " convergence", applied, switches, connectAt, start);
        printLongestGap(tag + " changes", applied, switches, start, stop);
        printLongestGap(tag + " tail", applied, switches, stop, tailEnd);
        UdpImageStats stats = stats();
        System.out.printf(Locale.ROOT, "%s: %s, %d changes%n", tag, stats, seed - 10);
        for (TransportSupervisor.Switch sw : switches) {
            System.out.printf(Locale.ROOT, "%s:   switch to %s at %+d ms from connect%n", tag, sw.to(),
                    (sw.nowNanos() - connectAt) / 1_000_000);
        }
        System.out.printf(Locale.ROOT, "%s: %d switches; now %s%n", tag, switches.size(),
                server.currentTransport().orElse(null));
        assertThat(stats.injectorDrops()).as("injector dropped datagrams").isPositive();
        assertThat(stats.packetsLost()).as("sender detected losses").isPositive();
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /**
     * Prints the longest gap between applied batches within {@code [from, to]} (the first gap counts from
     * {@code from}, the last up to {@code to}), overall and within UDP periods.
     */
    private static void printLongestGap(String what, List<Long> applied, List<TransportSupervisor.Switch> switches,
                                        long from, long to) {
        long longest = 0;
        long longestAt = 0;
        long longestUdp = 0;
        long prev = from;
        List<Long> points = new ArrayList<>();
        for (long t : applied) {
            if (t - from >= 0 && t - to <= 0) {
                points.add(t);
            }
        }
        points.add(to);
        for (long t : points) {
            long gap = t - prev;
            if (gap > longest) {
                longest = gap;
                longestAt = prev - from;
            }
            if (gap > longestUdp && udpThroughout(switches, prev, t)) {
                longestUdp = gap;
            }
            prev = t;
        }
        System.out.printf(Locale.ROOT, "%s: %d batches, longest gap %d ms (at +%d ms), within UDP %d ms%n", what,
                points.size() - 1, longest / 1_000_000, longestAt / 1_000_000, longestUdp / 1_000_000);
    }

    /** Whether the picture was over UDP for the whole of {@code [from, to]} (the session started over UDP). */
    private static boolean udpThroughout(List<TransportSupervisor.Switch> switches, long from, long to) {
        State state = State.UDP;
        for (TransportSupervisor.Switch sw : switches) {
            if (sw.nowNanos() - from <= 0) {
                state = sw.to();
            } else if (sw.nowNanos() - to < 0) {
                return false; // a switch inside the gap
            }
        }
        return state == State.UDP;
    }

    /**
     * Only datagrams above 1000 B are lost (small probes and the short last fragment of each rect pass, full fragments
     * and full-size probes do not): no rect completes, so the session must fall back - acks of tail fragments are no
     * progress without a done rect - and must not return, because the full-size return probes do not pass either.
     */
    @Test
    void largeOnlyDropFallsBackAndStaysTcp() throws Exception {
        smallScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(SMALL_W, SMALL_H, a, 1, WAIT);

        agentSwitch.dropOutboundAbove(1000);
        long dropped = System.nanoTime();
        int[] b = noise(2);
        show(b);
        List<TransportSupervisor.Switch> switches = awaitSwitches(1);
        long fallMillis = TimeUnit.NANOSECONDS.toMillis(switches.getFirst().nowNanos() - dropped);
        System.out.printf(Locale.ROOT, "UdpFallbackEndToEndTest [large only]: fall %d ms after the drop%n",
                fallMillis);
        assertThat(switches.getFirst().to()).isEqualTo(State.TCP_FALLBACK);
        assertThat(fallMillis).as("fall within stall + margin (ms)")
                .isLessThanOrEqualTo(TIMINGS.stall().toMillis() + WAIT.toMillis());
        expect(SMALL_W, SMALL_H, b, 1, WAIT);

        // Several return intervals' worth: 1 s minimum + 3 rounds of 200 ms, three times over.
        Thread.sleep(5000);
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .as("no return while full-size datagrams are lost").containsExactly(State.TCP_FALLBACK);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /**
     * The large-only drop with mixed content: a solid 64 px tile changes every 100 ms - a single small datagram, so
     * its rects complete and report progress - while the noisy rest of the screen never gets through. The sender's
     * full-size black-hole verdict (16 full-size TILEs lost since the last full-size ack, which is a stall old) makes
     * the session fall back anyway; the whole picture then arrives over TCP, pixel exact.
     */
    @Test
    void mixedContentLargeOnlyDropFallsBack() throws Exception {
        smallScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(SMALL_W, SMALL_H, a, 1, WAIT);

        agentSwitch.dropOutboundAbove(1000);
        long dropped = System.nanoTime();
        int[] b = noise(2);
        int color = 0x102030;
        long rects0 = stats().rectsSent();
        long deadline = System.nanoTime() + SCENARIO.toNanos();
        int[] shown = b;
        while (server.transportSwitches().isEmpty()) {
            assertThat(deadline - System.nanoTime()).as("fall within %s", SCENARIO).isPositive();
            shown = withSolidTile(b, color);
            color += 0x010101;
            show(shown);
            Thread.sleep(100);
        }
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(State.TCP_FALLBACK);
        System.out.printf(Locale.ROOT, "UdpFallbackEndToEndTest [mixed content]: fall %d ms after the drop%n",
                TimeUnit.NANOSECONDS.toMillis(server.transportSwitches().getFirst().nowNanos() - dropped));
        assertThat(stats().rectsSent() - rects0).as("small rects kept going out over UDP").isGreaterThan(5);
        expect(SMALL_W, SMALL_H, shown, 1, WAIT);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /** {@code base} with the 64 px tile at the origin filled with {@code rgb}. */
    private int[] withSolidTile(int[] base, int rgb) {
        int[] out = base.clone();
        for (int y = 0; y < 64; y++) {
            java.util.Arrays.fill(out, y * width, y * width + 64, rgb);
        }
        return out;
    }

    /**
     * Final review I-2: the large-only drop from the very start. The small startup probes pass, so UDP is decided, but
     * no rect is ever done: the fall keeps full resolution (TCP_START, like v2 when UDP never worked) and the picture
     * arrives over TCP at full size, pixel exact. No return: the full-size return probes do not pass either.
     */
    @Test
    void largeOnlyDropFromTheStartKeepsFullResolution() throws Exception {
        // 768x576 = 12x9 whole tiles: no thin edge rect that would fit in one small datagram and be done over UDP.
        screen(768, 576, 4);
        int[] a = noise(1);
        show(a);
        startAgent(LinkImpairment.NONE, Duration.ofSeconds(2), TIMINGS, s -> { });
        agentSwitch.dropOutboundAbove(1000); // before the viewer connects
        openViewer();

        List<TransportSupervisor.Switch> switches = awaitSwitches(1);
        assertThat(switches).extracting(TransportSupervisor.Switch::to).containsExactly(State.TCP_START);
        expect(768, 576, a, 1, WAIT); // full resolution over TCP
        awaitLabel(ViewerSession.FALLBACK_FULL_LABEL); // UDP did break, the picture is not reduced
        Thread.sleep(3000); // 1 s minimum + 3 rounds of 200 ms, more than twice over
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .as("no return while full-size datagrams are lost").containsExactly(State.TCP_START);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /**
     * Blocks and unblocks over and over, each fall within the scaled 3 s "unstable" of the return before it: the
     * session lives through it, and the return interval doubles 1 → 2 → 4 → 8 s (the cap), seen as growing gaps from
     * each fall to the following return. Five cycles reach the cap and keep the class under about two minutes.
     */
    @Test
    void flappingUdpSessionSurvives() throws Exception {
        smallScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(SMALL_W, SMALL_H, a, 1, WAIT);
        awaitUdpWorked();

        int cycles = 5;
        for (int i = 0; i < cycles; i++) {
            block("both", true);
            awaitSwitches(2 * i + 1);
            block("both", false);
            awaitSwitches(2 * i + 2); // re-blocked at once: the next fall comes within "unstable" of this return
        }
        List<TransportSupervisor.Switch> switches = server.transportSwitches();
        assertThat(switches).hasSize(2 * cycles);
        long[] gaps = new long[cycles];
        for (int i = 0; i < cycles; i++) {
            assertThat(switches.get(2 * i).to()).isEqualTo(State.TCP_FALLBACK);
            assertThat(switches.get(2 * i + 1).to()).isEqualTo(State.UDP);
            gaps[i] = TimeUnit.NANOSECONDS.toMillis(switches.get(2 * i + 1).nowNanos() - switches.get(2 * i).nowNanos());
        }
        System.out.printf(Locale.ROOT, "UdpFallbackEndToEndTest [flapping]: fall-to-return gaps (ms) %s%n",
                Arrays.toString(gaps));
        for (int i = 0; i < 3; i++) { // 1 → 2 → 4 → 8 s: each at least 1.5 times the one before
            assertThat(gaps[i + 1]).as("gap %d after gap %d ms", i + 1, gaps[i]).isGreaterThanOrEqualTo(gaps[i] * 3 / 2);
        }
        assertThat(gaps[4]).as("capped gap").isGreaterThanOrEqualTo(gaps[3] - 500);
        assertThat(gaps[cycles - 1]).as("last gap above the first").isGreaterThan(gaps[0]);

        int[] b = noise(2);
        show(b);
        expect(SMALL_W, SMALL_H, b, 1, WAIT);
        assertThat(server.currentTransport()).contains(State.UDP);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    @Test
    void noProbingAfterUdpGone() throws Exception {
        smallScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(SMALL_W, SMALL_H, a, 1, WAIT);
        awaitUdpWorked();
        AgentTestHooks.UdpSocket socket = AgentTestHooks.udpSocket(server);

        socket.closeUnexpectedly();
        List<TransportSupervisor.Switch> switches = awaitSwitches(1);
        assertThat(switches).extracting(TransportSupervisor.Switch::to).containsExactly(State.TCP_FALLBACK);
        int[] b = noise(2);
        show(b);
        expect(SMALL_W, SMALL_H, b, 1, WAIT);

        long before = socket.datagramsSent();
        Thread.sleep(2000); // ten scaled TCP probe intervals
        assertThat(socket.datagramsSent()).as("datagrams sent after the socket died").isEqualTo(before);
        assertThat(server.udpImageStats()).as("server runs without UDP").isEmpty();
        assertThat(server.transportSwitches()).hasSize(1);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    @Test
    void sessionEndAfterSwitchThenNewSessionGetsUdp() throws Exception {
        bigScreen();
        int[] a = noise(1);
        String firstCode = connect(LinkImpairment.NONE, a);
        expect(BIG_W, BIG_H, a, 1, WAIT.multipliedBy(2));

        block("both", true);
        awaitSwitches(1);
        session.disconnect().get(WAIT.toMillis(), TimeUnit.MILLISECONDS); // Bye right behind the switch
        session = null;
        block("both", false);
        awaitTrue(() -> threads("mremora-capture") == 0 && threads("mremora-transport") == 0, WAIT,
                "capture and transport threads of the ended session stopped");
        awaitTrue(() -> !firstCode.equals(ui.lastCode()), WAIT, "a new pairing code shown");

        listener = new CompositingListener();
        openViewer();
        expect(BIG_W, BIG_H, a, 1, WAIT.multipliedBy(2));
        assertThat(server.lastUdpOutcome()).contains(TransportState.Mode.UDP);
        assertThat(server.currentTransport()).contains(State.UDP);
        assertThat(server.transportSwitches()).as("switches of the new session").isEmpty();
        assertThat(threads("mremora-capture")).as("capture threads").isEqualTo(1);
        assertThat(threads("mremora-transport")).as("transport threads").isZero();
    }

    /** A persistent receive failure on the viewer closes its UDP link only; the session goes on over TCP. */
    @Test
    void viewerLinkFailureFallsBackNotCloses() throws Exception {
        smallScreen();
        int[] a = noise(1);
        connect(LinkImpairment.NONE, a);
        expect(SMALL_W, SMALL_H, a, 1, WAIT);
        awaitUdpWorked();
        ViewerUdpLink link = session.udpLink();
        assertThat(link).isNotNull();

        link.faults(new ViewerUdpLink.Faults() {
            @Override
            public void beforePacket() {
                throw new IllegalStateException("test fault: viewer UDP packet");
            }
        });
        int[] b = noise(2);
        show(b);
        awaitTrue(link::closed, WAIT, "viewer UDP link closed");
        List<TransportSupervisor.Switch> switches = awaitSwitches(1);
        assertThat(switches).extracting(TransportSupervisor.Switch::to).containsExactly(State.TCP_FALLBACK);
        expect(SMALL_W, SMALL_H, b, 1, WAIT);
        awaitLabel(ViewerSession.FALLBACK_FULL_LABEL); // 800x600 fits the cap
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    // ---------------------------------------------------------------------------------------------------------------

    private void bigScreen() {
        screen(BIG_W, BIG_H, 8);
    }

    private void smallScreen() {
        screen(SMALL_W, SMALL_H, 4);
    }

    private void screen(int w, int h, int blockSize) {
        width = w;
        height = h;
        block = blockSize;
        desktop = new FakeDesktop(w, h);
    }

    private static SupervisorTimings withStall(Duration stall) {
        return new SupervisorTimings(stall, TIMINGS.udpProbe(), TIMINGS.tcpProbe(), TIMINGS.returnRounds(),
                TIMINGS.minReturn(), TIMINGS.maxReturn(), TIMINGS.unstable());
    }

    /** Starts the agent showing {@code first}, then connects; returns the pairing code used. */
    private String connect(LinkImpairment impairment, int[] first) throws Exception {
        show(first);
        startAgent(impairment, Duration.ofSeconds(2), TIMINGS, s -> { });
        String code = ui.lastCode();
        openViewer();
        return code;
    }

    private void startAgent(LinkImpairment impairment, Duration udpStartup, SupervisorTimings timings,
                            Consumer<AgentServer> beforeStart) {
        AgentConfig defaults = AgentConfig.defaults(0);
        server = new AgentServer(new AgentConfig(0, defaults.handshakeTimeout(), defaults.heartbeatInterval(),
                defaults.idleTimeout(), defaults.maxFps(), 3), desktop, desktop,
                new PairingCodes(clock, new Random(1)), ui);
        server.udpImpairment(impairment);
        agentSwitch = server.udpSwitch();
        server.udpStartupTimeout(udpStartup);
        server.supervisorTimings(timings);
        beforeStart.accept(server);
        port = server.start();
    }

    private void openViewer() throws Exception {
        viewerSwitch = new ImpairmentSwitch();
        session = ViewerSession.open("127.0.0.1", port, ui.lastCode(), 3, Runnable::run, listener, viewerSwitch)
                .get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        assertThat(session.protocolVersion()).isEqualTo(3);
    }

    /**
     * Blocks ({@code on}) or unblocks UDP: {@code in}/{@code out} as seen from the agent ({@code in}: the viewer's
     * datagrams, e.g. ACKs and probe replies, are lost on arrival at the agent; {@code out}: the agent's datagrams are
     * lost as they leave), {@code both}: both directions on both sides.
     */
    private void block(String direction, boolean on) {
        switch (direction) {
            case "in" -> agentSwitch.blockInbound(on);
            case "out" -> agentSwitch.blockOutbound(on);
            case "both" -> {
                agentSwitch.blockInbound(on);
                agentSwitch.blockOutbound(on);
                viewerSwitch.blockInbound(on);
                viewerSwitch.blockOutbound(on);
            }
            default -> throw new IllegalArgumentException(direction);
        }
    }

    /** Waits until the agent recorded at least {@code count} switches; returns them. */
    private List<TransportSupervisor.Switch> awaitSwitches(int count) throws InterruptedException {
        awaitTrue(() -> server.transportSwitches().size() >= count, SCENARIO, count + " transport switch(es)");
        return server.transportSwitches();
    }

    /** One fall, the picture over TCP at the fall's cap, the viewer telling the user with {@code label}. */
    private void assertFallenOnce(List<TransportSupervisor.Switch> switches, String label)
            throws InterruptedException {
        assertThat(switches).extracting(TransportSupervisor.Switch::to).containsExactly(State.TCP_FALLBACK);
        assertThat(server.currentTransport()).contains(State.TCP_FALLBACK);
        awaitLabel(label);
        assertThat(listener.closedReason()).as("session still open").isNull();
    }

    /**
     * Waits until the agent got the first done report. The picture shows on the viewer before that report is sent (up
     * to 25 ms later), so a test that breaks UDP right after {@link #expect} may cut it off; UDP then never worked for
     * the agent and the fall goes to TCP_START instead of TCP_FALLBACK.
     */
    private void awaitUdpWorked() throws InterruptedException {
        awaitTrue(() -> AgentTestHooks.udpWorked(server), WAIT, "done report at the agent");
    }

    private void awaitLabel(String label) throws InterruptedException {
        awaitTrue(() -> label.equals(session.transportLabel()), WAIT, "transport label " + label);
    }

    private static void awaitTrue(BooleanSupplier condition, Duration timeout, String what)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(deadline - System.nanoTime()).as("%s within %s", what, timeout).isPositive();
            Thread.sleep(10);
        }
    }

    private UdpImageStats stats() {
        return server.udpImageStats().orElseThrow();
    }

    /** Sum of the notches the agent's injector scrolled. */
    private int wheelSum() {
        return desktop.calls().stream().filter(c -> c.startsWith("wheel "))
                .mapToInt(c -> Integer.parseInt(c.substring("wheel ".length()))).sum();
    }

    /** Live threads whose name is {@code name}. */
    private static long threads(String name) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && name.equals(t.getName())).count();
    }

    private void show(int[] pixels) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        System.arraycopy(pixels, 0, ((DataBufferInt) image.getRaster().getDataBuffer()).getData(), 0, pixels.length);
        desktop.setImage(image);
    }

    /** Shows {@code pixels} and waits until the agent sent a packet more, i.e. the change is in flight. */
    private void showAndAwaitSending(int[] pixels) throws InterruptedException {
        long before = stats().packetsSent();
        show(pixels);
        awaitTrue(() -> stats().packetsSent() > before, WAIT, "change sent");
    }

    /** Redraws a random block-aligned region every {@code periodMillis} on a background thread. */
    private Changer startChanging(int[] base, long periodMillis) {
        Changer changer = new Changer(base, periodMillis);
        Thread t = Thread.ofPlatform().name("test-changer").daemon(true).start(changer);
        changer.thread = t;
        background.add(t);
        return changer;
    }

    private final class Changer implements Runnable {

        private final long periodMillis;
        private volatile int[] last;
        private Thread thread;

        Changer(int[] base, long periodMillis) {
            this.last = base;
            this.periodMillis = periodMillis;
        }

        @Override
        public void run() {
            var rnd = new Random(7);
            int seed = 100;
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    int w = width / 4;
                    int h = height / 4;
                    int x = rnd.nextInt((width - w) / block) * block;
                    int y = rnd.nextInt((height - h) / block) * block;
                    int[] next = withRegion(last, x, y, w, h, seed++);
                    show(next);
                    last = next;
                    Thread.sleep(periodMillis);
                }
            } catch (InterruptedException e) {
                // stopped
            }
        }

        /** Stops changing; returns the screen shown last. */
        int[] stop() throws InterruptedException {
            thread.interrupt();
            thread.join(WAIT.toMillis());
            assertThat(thread.isAlive()).as("changer stopped").isFalse();
            return last;
        }
    }

    /** Waits until the composite shows {@code source} sampled every {@code step} px at the given stream size. */
    private void expect(int w, int h, int[] source, int step, Duration timeout) throws InterruptedException {
        int[] expected = expected(w, h, source, step);
        Snapshot last = listener.await(w, h, expected, timeout);
        assertThat(last).as("any picture within %s", timeout).isNotNull();
        assertThat(last.width()).as("stream width").isEqualTo(w);
        assertThat(last.height()).as("stream height").isEqualTo(h);
        assertThat(mismatched(last, w, h, source, step)).as("pixels differing from the agent's screen after %s",
                timeout).isZero();
    }

    private int[] expected(int w, int h, int[] source, int step) {
        int[] expected = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                expected[y * w + x] = 0xFF000000 | source[y * step * width + x * step];
            }
        }
        return expected;
    }

    private int mismatched(Snapshot s, int w, int h, int[] source, int step) {
        assertThat(s).isNotNull();
        assertThat(s.width()).isEqualTo(w);
        assertThat(s.height()).isEqualTo(h);
        int[] expected = expected(w, h, source, step);
        int n = 0;
        for (int i = 0; i < expected.length; i++) {
            if (s.argb()[i] != expected[i]) {
                n++;
            }
        }
        return n;
    }

    /** 64 distinct colours, fixed (as in {@link UdpImageEndToEndTest}). */
    private static int[] palette() {
        var rnd = new Random(64);
        int[] p = new int[64];
        for (int i = 0; i < p.length; i++) {
            p[i] = (i * 4) << 16 | rnd.nextInt(256) << 8 | rnd.nextInt(256);
        }
        return p;
    }

    /** Full-screen noise of the screen's blocks from {@link #PALETTE}. */
    private int[] noise(int seed) {
        return withRegion(new int[width * height], 0, 0, width, height, seed);
    }

    /** A copy of {@code base} with the block-aligned region redrawn as noise of {@code seed}. */
    private int[] withRegion(int[] base, int x0, int y0, int w, int h, int seed) {
        int[] px = base.clone();
        for (int y = y0; y < Math.min(height, y0 + h); y++) {
            for (int x = x0; x < Math.min(width, x0 + w); x++) {
                long hash = (x / block * 0x9E3779B97F4A7C15L) ^ (y / block * 0xBF58476D1CE4E5B9L)
                        ^ (seed * 0x94D049BB133111EBL);
                hash ^= hash >>> 31;
                hash *= 0xD6E8FEB86659FD93L;
                hash ^= hash >>> 32;
                px[y * width + x] = PALETTE[(int) (hash & 63)];
            }
        }
        return px;
    }

    private record Snapshot(int width, int height, int[] argb) {}

    /**
     * Applies each batch's patches to one composite, as the session view does: a new stream size starts from an
     * empty image, the same size keeps it (also across epochs). Called on the decoder threads (TCP and UDP).
     */
    private static final class CompositingListener implements ViewerSession.Listener {

        private int width;
        private int height;
        private int[] composite;
        private String closedReason;
        /** {@link System#nanoTime()} of every applied batch (measurements). */
        private final List<Long> appliedNanos = new ArrayList<>();

        @Override
        public void onFrame(DecodedFrame frame) {
            throw new AssertionError("v1 frame on a v3 session");
        }

        @Override
        public synchronized void onTiles(DecodedTiles tiles) {
            if (composite == null || tiles.streamWidth() != width || tiles.streamHeight() != height) {
                width = tiles.streamWidth();
                height = tiles.streamHeight();
                composite = new int[width * height];
            }
            for (DecodedTiles.Patch p : tiles.patches()) {
                for (int row = 0; row < p.height(); row++) {
                    System.arraycopy(p.argb(), row * p.width(), composite, (p.y() + row) * width + p.x(), p.width());
                }
            }
            appliedNanos.add(System.nanoTime());
            notifyAll();
        }

        @Override
        public synchronized void onClosed(String reason) {
            closedReason = reason;
            notifyAll();
        }

        synchronized String closedReason() {
            return closedReason;
        }

        synchronized List<Long> appliedNanos() {
            return List.copyOf(appliedNanos);
        }

        synchronized Snapshot snapshot() {
            return composite == null ? null : new Snapshot(width, height, composite.clone());
        }

        /** Until the composite equals {@code expected} or {@code timeout} passes; the last composite, if any. */
        synchronized Snapshot await(int w, int h, int[] expected, Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (true) {
                if (composite != null && width == w && height == h && Arrays.equals(composite, expected)) {
                    break;
                }
                long left = deadline - System.nanoTime();
                if (left <= 0 || closedReason != null) {
                    break;
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            return snapshot();
        }
    }
}
