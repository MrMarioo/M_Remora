package pl.mtech.mremora.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import pl.mtech.mremora.protocol.Bye;
import pl.mtech.mremora.protocol.FrameAck;
import pl.mtech.mremora.protocol.Heartbeat;
import pl.mtech.mremora.protocol.Hello;
import pl.mtech.mremora.protocol.InputAck;
import pl.mtech.mremora.protocol.InputEvents;
import pl.mtech.mremora.protocol.Message;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.MouseMove;
import pl.mtech.mremora.protocol.TileUpdate;
import pl.mtech.mremora.protocol.StreamConfig;
import pl.mtech.mremora.protocol.TransportState;
import pl.mtech.mremora.protocol.UdpSetup;
import pl.mtech.mremora.protocol.input.InputBatch;
import pl.mtech.mremora.protocol.input.InputEvent;
import pl.mtech.mremora.protocol.input.NumberedInput;
import pl.mtech.mremora.protocol.netty.ImpairmentSwitch;
import pl.mtech.mremora.protocol.udp.AckFrame;
import pl.mtech.mremora.protocol.udp.ProbePayload;
import pl.mtech.mremora.protocol.udp.RangeSet;
import pl.mtech.mremora.protocol.udp.TileFragment;
import pl.mtech.mremora.protocol.udp.UdpPacket;
import pl.mtech.mremora.protocol.udp.UdpPacket.Direction;
import pl.mtech.mremora.protocol.udp.UdpPacket.Type;
import pl.mtech.mremora.protocol.udp.UdpPacketCodec;
import pl.mtech.mremora.protocol.udp.UdpPeer;
import pl.mtech.mremora.testkit.MutableClock;
import pl.mtech.mremora.testkit.WireClient;

/**
 * The v3 handshake over loopback: {@code UdpSetup}, the UDP probe phase, then {@code TransportState}: UDP (the picture
 * as {@code TILE} packets) when a probe round trip succeeded, otherwise TCP (the v2 tile stream).
 */
class AgentServerV3Test {

    /** Generous upper bound for anything the server should do "now"; only reached when a test fails. */
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final Duration LONG = Duration.ofSeconds(60);
    /** Startup timeout for tests that do not measure it, so they need not wait 2 s. */
    private static final Duration SHORT_STARTUP = Duration.ofMillis(300);
    /** Time for datagrams already on their way to arrive before a "nothing more" window starts. */
    private static final Duration GRACE = Duration.ofMillis(300);
    private static final TransportState TCP = new TransportState(TransportState.Mode.TCP, 0);
    /** Falls back after 1 s without UDP progress (never less: a CI pause must not fake a fall); else production. */
    private static final SupervisorTimings FALL = new SupervisorTimings(Duration.ofSeconds(1), Duration.ofMillis(200),
            Duration.ofSeconds(2), 3, Duration.ofSeconds(10), Duration.ofSeconds(120), Duration.ofSeconds(30));
    /**
     * No fall by a stall within a test: the default here (the raw {@link UdpViewer} acknowledges nothing, so UDP never
     * makes progress), and for tests of the other causes of a fall.
     */
    /** Return times scaled (tcpProbe 200 ms, minReturn 1 s, unstable 3 s); the stall stays 1 s. */
    private static final SupervisorTimings RETURN = new SupervisorTimings(Duration.ofSeconds(1),
            Duration.ofMillis(200), Duration.ofMillis(200), 3, Duration.ofSeconds(1), Duration.ofSeconds(8),
            Duration.ofSeconds(3));
    private static final SupervisorTimings NO_STALL = new SupervisorTimings(LONG, Duration.ofMillis(200),
            Duration.ofSeconds(2), 3, Duration.ofSeconds(10), Duration.ofSeconds(120), Duration.ofSeconds(30));

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final RecordingUi ui = new RecordingUi();
    private final List<WireClient> clients = new ArrayList<>();
    private final List<UdpViewer> udpViewers = new ArrayList<>();
    /** Replaced by a test before {@link #startServer} when it needs another size. */
    private FakeScreen screen = new FakeScreen(32, 16);
    private AgentServer server;
    private int port;
    /** {@link System#nanoTime()} just before the latest {@link #loginV3()} connected. */
    private long loginStarted;

    @AfterEach
    void tearDown() {
        clients.forEach(WireClient::close);
        udpViewers.forEach(UdpViewer::close);
        if (server != null) {
            server.close();
        }
    }

    /** Offers v3 on any free port; long heartbeat and idle, so nothing arrives unasked. */
    private void startServer(Duration udpStartupTimeout) {
        startServer(0, udpStartupTimeout);
    }

    private void startServer(int tcpPort, Duration udpStartupTimeout) {
        startServer(tcpPort, udpStartupTimeout, NO_STALL, s -> { });
    }

    /** @param beforeStart further settings of the server before {@code start()} */
    private void startServer(int tcpPort, Duration udpStartupTimeout, SupervisorTimings timings,
                             Consumer<AgentServer> beforeStart) {
        AgentConfig config = new AgentConfig(tcpPort, Duration.ofSeconds(30), LONG, LONG, 30, 3);
        server = new AgentServer(config, screen, screen, new PairingCodes(clock, new Random(1)), ui);
        server.udpStartupTimeout(udpStartupTimeout);
        server.supervisorTimings(timings);
        beforeStart.accept(server);
        port = server.start();
    }

    private WireClient connect() {
        WireClient client = WireClient.connect(port);
        clients.add(client);
        return client;
    }

    /** Logs in as a v3 viewer and returns the agent's {@code UdpSetup}. */
    private V3Login loginV3() throws InterruptedException {
        loginStarted = System.nanoTime();
        WireClient client = connect();
        client.send(new Hello(3, Hello.Role.VIEWER, ui.lastCode()));
        assertThat(client.receive(WAIT)).isEqualTo(new Hello(3, Hello.Role.AGENT, ""));
        assertThat(client.receive(WAIT)).isEqualTo(screen.info());
        Message m = client.receive(WAIT);
        assertThat(m).isInstanceOf(UdpSetup.class);
        assertThat(ui.awaitCall("session ", WAIT)).isTrue();
        return new V3Login(client, (UdpSetup) m);
    }

    private record V3Login(WireClient tcp, UdpSetup setup) {}

    private UdpViewer udpViewer(UdpSetup setup) throws IOException {
        UdpViewer v = new UdpViewer(setup);
        udpViewers.add(v);
        return v;
    }

    /** Next message that is not a heartbeat. */
    private static Message next(WireClient client) {
        while (true) {
            Message m = client.receive(WAIT);
            if (!(m instanceof Heartbeat)) {
                return m;
            }
        }
    }

    /** Reads the parts of one frame up to {@code lastPart}. */
    private static List<TileUpdate> receiveFrame(WireClient client) {
        List<TileUpdate> parts = new ArrayList<>();
        while (parts.isEmpty() || !parts.getLast().lastPart()) {
            Message m = next(client);
            assertThat(m).isInstanceOf(TileUpdate.class);
            parts.add((TileUpdate) m);
        }
        return parts;
    }

    private static BufferedImage filled(int width, int height, int rgb) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setRGB(x, y, rgb);
            }
        }
        return image;
    }

    private static boolean await(Supplier<Boolean> condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.get()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.get();
    }

    /** Waits until the UI shows a pairing code other than {@code used}: the previous session is over. */
    private void awaitNewCode(String used) throws InterruptedException {
        assertThat(await(() -> ui.calls().getLast().startsWith("code ")
                && !ui.calls().getLast().equals("code " + used))).isTrue();
    }

    /** Makes the agent learn the viewer's address and returns once it probed it. */
    private static void startProbing(UdpViewer v) throws IOException {
        v.send(Type.PROBE, ProbePayload.encode(System.nanoTime(), 8));
        assertThat(v.receiveUntil(p -> p.type() == Type.PROBE, WAIT)).isPresent();
    }

    @Test
    void v3ViewerGetsUdpSetup() throws InterruptedException {
        startServer(SHORT_STARTUP);

        UdpSetup setup = loginV3().setup();

        assertThat(server.udpPort()).isPositive();
        assertThat(setup.udpPort()).isEqualTo(server.udpPort());
        assertThat(setup.key()).hasSize(32);
    }

    @Test
    void withoutUdpTransportStateComesAfterTimeout() throws InterruptedException {
        startServer(UdpStartup.TIMEOUT);
        V3Login login = loginV3();

        assertThat(next(login.tcp())).isEqualTo(TCP);
        // Measured from before the login, so a slow test thread can only make it longer.
        Duration waited = Duration.ofNanos(System.nanoTime() - loginStarted);

        assertThat(waited).isGreaterThanOrEqualTo(Duration.ofMillis(1800));
        assertThat(receiveFrame(login.tcp())).isNotEmpty();
        assertThat(server.lastUdpOutcome()).contains(TransportState.Mode.TCP);
    }

    /** Answers the agent's first probe, so the probe phase decides UDP (long timeout: the reply decides). */
    private static void answerProbe(UdpViewer v) throws IOException {
        v.send(Type.PROBE, ProbePayload.encode(System.nanoTime(), 8));
        UdpPacket agentProbe = v.receiveUntil(p -> p.type() == Type.PROBE, WAIT).orElseThrow();
        long sent = ProbePayload.sentNanos(agentProbe.payload()).orElseThrow();
        v.send(Type.PROBE_REPLY, ProbePayload.encode(sent, 8));
    }

    /** The next message other than a heartbeat within {@code within}, or empty. */
    private static Optional<Message> nextWithin(WireClient client, Duration within) {
        long deadline = System.nanoTime() + within.toNanos();
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return Optional.empty();
            }
            Message m;
            try {
                m = client.receive(Duration.ofNanos(left));
            } catch (AssertionError e) {
                return Optional.empty(); // nothing within the window
            }
            if (!(m instanceof Heartbeat)) {
                return Optional.of(m);
            }
        }
    }

    /** {@code TILE} fragments arriving within {@code window}. */
    private static List<TileFragment> fragments(UdpViewer v, Duration window) throws IOException {
        List<TileFragment> out = new ArrayList<>();
        for (UdpPacket p : v.collect(window)) {
            if (p.type() == Type.TILE) {
                out.add(TileFragment.decode(p.payload()).orElseThrow());
            }
        }
        return out;
    }

    @Test
    void udpDecisionAnnouncesUdp() throws Exception {
        startServer(LONG);
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());

        answerProbe(v);

        assertThat(next(login.tcp())).isEqualTo(new TransportState(TransportState.Mode.UDP, 0));
        assertThat(server.lastUdpOutcome()).contains(TransportState.Mode.UDP);
        TileFragment first = v.receiveUntil(p -> p.type() == Type.TILE, WAIT)
                .flatMap(p -> TileFragment.decode(p.payload())).orElseThrow();
        assertThat(first.epoch()).isZero();
        assertThat(first.streamWidth()).isEqualTo(32);
        assertThat(first.streamHeight()).isEqualTo(16);
        assertThat(first.captureSeq()).isZero();
        // A change goes over UDP too (no FrameAck needed); nothing of the picture comes over TCP.
        screen.setImage(filled(32, 16, 0x336699));
        assertThat(v.receiveUntil(p -> p.type() == Type.TILE
                && TileFragment.decode(p.payload()).orElseThrow().captureSeq() == 1, WAIT)).isPresent();
        assertThat(nextWithin(login.tcp(), GRACE)).isEmpty();
        assertThat(await(() -> server.udpImageStats().orElseThrow().packetsSent() >= 2)).isTrue();
    }

    @Test
    void tcpDecisionStillV2() throws Exception {
        startServer(SHORT_STARTUP);
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        startProbing(v); // the agent probes the viewer, which never answers: TCP by the timeout

        assertThat(next(login.tcp())).isEqualTo(TCP);
        assertThat(server.lastUdpOutcome()).contains(TransportState.Mode.TCP);
        long first = receiveFrame(login.tcp()).getFirst().sequence();
        screen.setImage(filled(32, 16, 0x336699));
        login.tcp().send(new FrameAck(first));
        assertThat(receiveFrame(login.tcp()).getFirst().sequence()).isEqualTo(first + 1);
        assertThat(fragments(v, GRACE)).isEmpty();
    }

    @Test
    void sessionEndReleasesTheUdpCaptureThread() throws Exception {
        Set<Thread> before = captureThreads();
        startServer(LONG);
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        answerProbe(v);
        assertThat(next(login.tcp())).isEqualTo(new TransportState(TransportState.Mode.UDP, 0));
        // A viewer that never acknowledges: after two captures the gate stays closed and the thread parks.
        assertThat(v.receiveUntil(p -> p.type() == Type.TILE, WAIT)).isPresent();
        screen.setImage(filled(32, 16, 0x336699));
        assertThat(v.receiveUntil(p -> p.type() == Type.TILE
                && TileFragment.decode(p.payload()).orElseThrow().captureSeq() == 1, WAIT)).isPresent();
        Set<Thread> mine = captureThreads();
        mine.removeAll(before);
        assertThat(mine).hasSize(1);
        Thread capture = mine.iterator().next();
        assertThat(await(() -> capture.getState() == Thread.State.WAITING)).isTrue();
        int captures = screen.captures();
        Thread.sleep(GRACE.toMillis());
        assertThat(screen.captures()).isEqualTo(captures); // parked at the gate, not capturing
        assertThat(capture.getState()).isEqualTo(Thread.State.WAITING);

        ui.endSession();

        assertThat(login.tcp().receiveUntilClosed(WAIT)).containsExactly(new Bye("ended by user"));
        capture.join(WAIT.toMillis());
        assertThat(capture.isAlive()).isFalse();
        assertThat(screen.captures()).isEqualTo(captures);
        Thread.sleep(GRACE.toMillis());
        v.drain();
        assertThat(v.collect(Duration.ofMillis(1500))).isEmpty(); // no TILE, no probe after the end
    }

    private static Set<Thread> captureThreads() {
        Set<Thread> out = new HashSet<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().equals("mremora-capture") && t.isAlive()) {
                out.add(t);
            }
        }
        return out;
    }

    @Test
    void viewerLeavesDuringUdpWait() throws Exception {
        startServer(UdpStartup.TIMEOUT);
        String used = ui.lastCode();
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        startProbing(v);

        login.tcp().close();
        awaitNewCode(used);
        Thread.sleep(GRACE.toMillis());
        v.drain();

        assertThat(v.collect(Duration.ofMillis(2500))).noneMatch(p -> p.type() == Type.PROBE);
        assertThat(server.lastUdpOutcome()).isEmpty();
        UdpSetup second = loginV3().setup();
        assertThat(second.udpPort()).isEqualTo(server.udpPort());
    }

    @Test
    void endSessionDuringUdpWait() throws Exception {
        startServer(LONG);
        V3Login login = loginV3();

        ui.endSession();

        assertThat(login.tcp().receiveUntilClosed(WAIT)).containsExactly(new Bye("ended by user"));
        Thread.sleep(GRACE.toMillis());
        assertThat(screen.captures()).isZero();
        assertThat(server.lastUdpOutcome()).isEmpty();
    }

    @Test
    void endBeforeDecisionNeverStartsCapture() throws Exception {
        // The decision falls due soon after the end: a link left running would still start capture.
        startServer(UdpStartup.TIMEOUT);
        V3Login login = loginV3();

        ui.endSession();

        assertThat(login.tcp().receiveUntilClosed(WAIT)).containsExactly(new Bye("ended by user"));
        Thread.sleep(2500);
        assertThat(screen.captures()).isZero();
        assertThat(server.lastUdpOutcome()).isEmpty();
    }

    @Test
    void v2ViewerGetsNoUdpMessages() throws InterruptedException {
        startServer(SHORT_STARTUP);
        WireClient client = connect();

        client.send(new Hello(2, Hello.Role.VIEWER, ui.lastCode()));

        assertThat(client.receive(WAIT)).isEqualTo(new Hello(2, Hello.Role.AGENT, ""));
        assertThat(client.receive(WAIT)).isEqualTo(screen.info());
        assertThat(next(client)).isInstanceOf(TileUpdate.class);
    }

    @Test
    void udpBindFailureCapsAtV2() throws Exception {
        int free;
        try (ServerSocket probe = new ServerSocket(0)) {
            free = probe.getLocalPort();
        }
        try (DatagramSocket taken = new DatagramSocket(free)) {
            startServer(free, SHORT_STARTUP);

            assertThat(server.udpPort()).isEqualTo(-1);
            WireClient client = connect();
            client.send(new Hello(3, Hello.Role.VIEWER, ui.lastCode()));
            assertThat(client.receive(WAIT)).isEqualTo(new Hello(2, Hello.Role.AGENT, ""));
            assertThat(client.receive(WAIT)).isEqualTo(screen.info());
            assertThat(next(client)).isInstanceOf(TileUpdate.class);
        }
    }

    @Test
    void fixedPortBindsUdpOnTheSameNumber() throws Exception {
        int free;
        try (ServerSocket probe = new ServerSocket(0)) {
            free = probe.getLocalPort();
        }
        startServer(free, SHORT_STARTUP);

        assertThat(server.udpPort()).isEqualTo(free);
    }

    @Test
    void v2AgentOpensNoUdpPort() {
        AgentConfig config = new AgentConfig(0, Duration.ofSeconds(30), LONG, LONG, 30, 2);
        server = new AgentServer(config, screen, screen, new PairingCodes(clock, new Random(1)), ui);
        server.start();

        assertThat(server.udpPort()).isEqualTo(-1);
    }

    @Test
    void defaultAgentOpensNoUdpPort() {
        server = new AgentServer(AgentConfig.defaults(0), screen, screen, new PairingCodes(clock, new Random(1)), ui);
        server.start();

        assertThat(server.udpPort()).isEqualTo(-1);
    }

    @Test
    void deadUdpSocketCapsAtV2() throws Exception {
        startServer(SHORT_STARTUP);
        assertThat(server.udpPort()).isPositive();

        server.udpEndpoint().closeSocketUnexpectedly(); // as a fatal read error would

        assertThat(await(() -> server.udpPort() == -1)).isTrue();
        WireClient client = connect();
        client.send(new Hello(3, Hello.Role.VIEWER, ui.lastCode()));
        assertThat(client.receive(WAIT)).isEqualTo(new Hello(2, Hello.Role.AGENT, ""));
        assertThat(client.receive(WAIT)).isEqualTo(screen.info());
        assertThat(next(client)).isInstanceOf(TileUpdate.class);
    }

    @Test
    void sessionEndStopsProbes() throws Exception {
        startServer(SHORT_STARTUP);
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        startProbing(v);

        login.tcp().send(new Bye("closed by viewer"));
        assertThat(login.tcp().awaitClosed(WAIT)).isTrue();
        Thread.sleep(GRACE.toMillis());
        v.drain();

        assertThat(v.collect(Duration.ofMillis(1500))).noneMatch(p -> p.type() == Type.PROBE);
    }

    @Test
    void secondSessionGetsNewKey() throws Exception {
        startServer(SHORT_STARTUP);
        String used = ui.lastCode();
        V3Login first = loginV3();
        first.tcp().send(new Bye("closed by viewer"));
        assertThat(first.tcp().awaitClosed(WAIT)).isTrue();
        awaitNewCode(used);

        V3Login second = loginV3();

        assertThat(second.setup().sessionId()).isNotEqualTo(first.setup().sessionId());
        assertThat(second.setup().key()).isNotEqualTo(first.setup().key());
        assertThat(second.setup().udpPort()).isEqualTo(first.setup().udpPort());
        assertThat(next(second.tcp())).isEqualTo(TCP);
    }

    @Test
    void failedStartReleasesTheUdpPort() throws Exception {
        int taken;
        try (ServerSocket tcp = new ServerSocket(0)) {
            taken = tcp.getLocalPort();
            AgentConfig config = new AgentConfig(taken, Duration.ofSeconds(30), LONG, LONG, 30, 3);
            AgentServer failing = new AgentServer(config, screen, screen, new PairingCodes(clock, new Random(1)), ui);

            assertThatThrownBy(failing::start).isNotNull();
            failing.close();
        }

        try (DatagramSocket again = new DatagramSocket(taken)) {
            assertThat(again.getLocalPort()).isEqualTo(taken);
        }
    }

    @Test
    void closeReleasesTheUdpPort() throws Exception {
        startServer(SHORT_STARTUP);
        loginV3();
        int udp = server.udpPort();

        server.close();
        server = null;

        try (DatagramSocket again = new DatagramSocket(udp)) {
            assertThat(again.getLocalPort()).isEqualTo(udp);
        }
    }

    /** A press at (5, 6) and its release, numbered {@code first} and {@code first + 1}. */
    private static List<NumberedInput> click(long first) {
        return List.of(
                new NumberedInput(first, new InputEvent.Button(MouseButton.Button.LEFT, true, 5, 6)),
                new NumberedInput(first + 1, new InputEvent.Button(MouseButton.Button.LEFT, false, 5, 6)));
    }

    /** The next {@code InputAck} over TCP, skipping the picture and heartbeats. */
    private static InputAck nextInputAck(WireClient client) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (true) {
            Message m = client.receive(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
            if (m instanceof InputAck ack) {
                return ack;
            }
        }
    }

    /** The highest applied number of the next {@code INPUT_ACK} over UDP, or empty. */
    private static Optional<Long> nextUdpInputAck(UdpViewer v) throws IOException {
        return v.receiveUntil(p -> p.type() == Type.INPUT_ACK, WAIT).map(p -> {
            assertThat(p.payload()).hasSize(8);
            return ByteBuffer.wrap(p.payload()).getLong();
        });
    }

    private long presses() {
        return screen.calls().stream().filter("press LEFT"::equals).count();
    }

    @Test
    void v3TcpInputEventsAreAppliedAndAcked() throws Exception {
        startServer(LONG);
        V3Login login = loginV3();

        login.tcp().send(new InputEvents(List.of(new NumberedInput(1, new InputEvent.Move(3, 4)))));
        login.tcp().send(new InputEvents(click(2)));

        assertThat(nextInputAck(login.tcp())).isEqualTo(new InputAck(1));
        assertThat(nextInputAck(login.tcp())).isEqualTo(new InputAck(3));
        assertThat(screen.calls()).containsSubsequence("move 3,4", "move 5,6", "press LEFT", "move 5,6",
                "release LEFT");
    }

    @Test
    void v3UdpInputIsAppliedAndAckedOverUdp() throws Exception {
        startServer(LONG);
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        answerProbe(v); // the picture goes over UDP too: INPUT_ACK shares the peer's numbering with TILEs
        assertThat(next(login.tcp())).isEqualTo(new TransportState(TransportState.Mode.UDP, 0));

        v.send(Type.INPUT, InputBatch.encode(0, click(1), InputEvents.MAX_BYTES));

        assertThat(nextUdpInputAck(v)).contains(2L);
        assertThat(screen.calls()).containsSubsequence("move 5,6", "press LEFT", "move 5,6", "release LEFT");
        assertThat(nextWithin(login.tcp(), GRACE)).isEmpty(); // the ack goes back the way the batch came
    }

    @Test
    void malformedUdpInputIsIgnored() throws Exception {
        startServer(LONG);
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        startProbing(v);

        v.send(Type.INPUT, new byte[] {1, 2, 3});
        v.send(Type.INPUT, InputBatch.encode(0, click(1), InputEvents.MAX_BYTES));

        assertThat(nextUdpInputAck(v)).contains(2L);
        assertThat(presses()).isEqualTo(1);
    }

    @Test
    void duplicateAcrossChannelsAppliedOnce() throws Exception {
        startServer(LONG);
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        startProbing(v);

        v.send(Type.INPUT, InputBatch.encode(0, click(1), InputEvents.MAX_BYTES));
        assertThat(nextUdpInputAck(v)).contains(2L);
        login.tcp().send(new InputEvents(click(1)));

        // A repeat is still acknowledged (the viewer must stop re-sending), but not applied again.
        assertThat(nextInputAck(login.tcp())).isEqualTo(new InputAck(2));
        assertThat(presses()).isEqualTo(1);
        assertThat(screen.calls()).filteredOn("release LEFT"::equals).hasSize(1);
    }

    @Test
    void legacyMouseInV3IsProtocolError() throws Exception {
        startServer(LONG);
        V3Login login = loginV3();

        login.tcp().send(new MouseMove(1, 2));

        assertThat(login.tcp().receiveUntilClosed(WAIT)).containsExactly(new Bye("protocol error"));
        assertThat(screen.calls()).doesNotContain("move 1,2");
    }

    @Test
    void v2SessionStillAcceptsLegacyMouse() throws Exception {
        startServer(SHORT_STARTUP);
        WireClient client = connect();
        client.send(new Hello(2, Hello.Role.VIEWER, ui.lastCode()));
        assertThat(client.receive(WAIT)).isEqualTo(new Hello(2, Hello.Role.AGENT, ""));
        assertThat(client.receive(WAIT)).isEqualTo(screen.info());

        client.send(new MouseMove(7, 8));
        client.send(new MouseButton(MouseButton.Button.LEFT, true));

        assertThat(await(() -> screen.calls().containsAll(List.of("move 7,8", "press LEFT")))).isTrue();
    }

    @Test
    void v2SessionRejectsInputEvents() throws Exception {
        startServer(SHORT_STARTUP);
        WireClient client = connect();
        client.send(new Hello(2, Hello.Role.VIEWER, ui.lastCode()));
        assertThat(client.receive(WAIT)).isEqualTo(new Hello(2, Hello.Role.AGENT, ""));
        assertThat(client.receive(WAIT)).isEqualTo(screen.info());

        client.send(new InputEvents(click(1)));

        assertThat(client.receiveUntilClosed(WAIT)).filteredOn(m -> !(m instanceof TileUpdate))
                .containsExactly(new Bye("protocol error"));
        assertThat(presses()).isZero();
    }

    // --- Falling back to TCP on a live session ---

    private record LiveUdp(V3Login login, UdpViewer viewer, Responder responder) {}

    /** Logs in, decides UDP and keeps the UDP path alive with a {@link Responder}; returns once a TILE came. */
    private LiveUdp liveUdpSession() throws Exception {
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        answerProbe(v);
        assertThat(next(login.tcp())).isEqualTo(new TransportState(TransportState.Mode.UDP, 0));
        Responder r = new Responder(v);
        responders.add(r);
        assertThat(await(() -> !r.fragments.isEmpty())).isTrue();
        // UDP has worked (a rect reported done) before a test breaks it: a fall then goes to TCP_FALLBACK, not to
        // TCP_START as for a period that never worked (final review I-2). Grace for that ACK to reach the agent.
        assertThat(await(() -> r.doneReported.get() > 0)).isTrue();
        Thread.sleep(GRACE.toMillis());
        assertThat(server.currentTransport()).contains(TransportSupervisor.State.UDP);
        return new LiveUdp(login, v, r);
    }

    private final List<Responder> responders = new ArrayList<>();

    @AfterEach
    void stopResponders() {
        responders.forEach(Responder::close);
    }

    /** The {@code TransportState} of a fall: TCP with an epoch above {@code above}. */
    private static TransportState expectFallAnnounced(WireClient tcp, int above) {
        Message m = next(tcp);
        assertThat(m).isInstanceOf(TransportState.class);
        TransportState ts = (TransportState) m;
        assertThat(ts.mode()).isEqualTo(TransportState.Mode.TCP);
        assertThat(ts.epoch()).isGreaterThan(above);
        return ts;
    }

    /** The session still streams over TCP: acknowledging {@code frame} after a change brings the next frame. */
    private void assertStreamsOverTcp(WireClient tcp, List<TileUpdate> frame, int width, int height) {
        screen.setImage(filled(width, height, 0x336699));
        tcp.send(new FrameAck(frame.getFirst().sequence()));
        assertThat(receiveFrame(tcp).getFirst().sequence()).isEqualTo(frame.getFirst().sequence() + 1);
    }

    private static int maxEpoch(List<TileFragment> fragments) {
        return fragments.stream().mapToInt(TileFragment::epoch).max().orElseThrow();
    }

    @Test
    void fallbackAnnouncesTcpWithNewEpochAndCap() throws Exception {
        screen = new FakeScreen(1600, 900);
        ImpairmentSwitch[] block = new ImpairmentSwitch[1];
        startServer(0, LONG, FALL, s -> block[0] = s.udpSwitch());
        LiveUdp live = liveUdpSession();
        Thread.sleep(1500); // longer than the stall: a UDP path that makes progress does not fall
        assertThat(server.transportSwitches()).isEmpty();
        assertThat(server.currentTransport()).contains(TransportSupervisor.State.UDP);
        List<TileFragment> udp = List.copyOf(live.responder().fragments);
        assertThat(udp).allMatch(f -> f.streamWidth() == 1600 && f.streamHeight() == 900);

        block[0].blockInbound(true);
        block[0].blockOutbound(true);

        TransportState fell = expectFallAnnounced(live.login().tcp(), maxEpoch(udp));
        assertThat(fell.udpFailed()).as("follows a UDP failure").isTrue();
        assertThat(fell.reduced()).as("the cap really shrinks 1600x900").isTrue();
        List<TileUpdate> frame = receiveFrame(live.login().tcp());
        assertThat(frame.getFirst().streamWidth()).isEqualTo(1280); // 1600x900 capped to 1280x720
        assertThat(frame.getFirst().streamHeight()).isEqualTo(720);
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK);
        assertThat(server.currentTransport()).contains(TransportSupervisor.State.TCP_FALLBACK);
        assertStreamsOverTcp(live.login().tcp(), frame, 1600, 900);
    }

    /** The viewer already asks for at most 1280x720: the fallback cap changes nothing, so the fall is not "reduced". */
    @Test
    void fallbackWithSmallViewerConfigIsNotReduced() throws Exception {
        screen = new FakeScreen(1600, 900);
        ImpairmentSwitch[] block = new ImpairmentSwitch[1];
        startServer(0, LONG, FALL, s -> block[0] = s.udpSwitch());
        LiveUdp live = liveUdpSession();
        live.login().tcp().send(new StreamConfig(1024, 576));
        assertThat(await(() -> live.responder().fragments.stream()
                .anyMatch(f -> f.streamWidth() == 1024 && f.streamHeight() == 576))).isTrue();
        int udpEpoch = maxEpoch(live.responder().fragments);

        blockUdp(block[0], true);

        TransportState fell = expectFallAnnounced(live.login().tcp(), udpEpoch);
        assertThat(fell.udpFailed()).isTrue();
        assertThat(fell.reduced()).as("1024x576 fits the 1280x720 cap").isFalse();
        List<TileUpdate> frame = receiveFrame(live.login().tcp());
        assertThat(frame.getFirst().streamWidth()).isEqualTo(1024);
        assertThat(frame.getFirst().streamHeight()).isEqualTo(576);
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK);
    }

    /**
     * UDP was decided but never completed a rectangle (the raw viewer acknowledges nothing): the fall goes to
     * TCP_START at full resolution, yet it does follow a UDP failure.
     */
    @Test
    void initialPeriodFallToTcpStartIsUdpFailedNotReduced() throws Exception {
        screen = new FakeScreen(1600, 900);
        startServer(0, LONG, FALL, s -> { });
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        answerProbe(v);
        assertThat(next(login.tcp())).isEqualTo(new TransportState(TransportState.Mode.UDP, 0));

        TransportState fell = expectFallAnnounced(login.tcp(), 0);
        assertThat(fell.udpFailed()).as("UDP did break").isTrue();
        assertThat(fell.reduced()).as("TCP_START keeps full resolution").isFalse();
        List<TileUpdate> frame = receiveFrame(login.tcp());
        assertThat(frame.getFirst().streamWidth()).isEqualTo(1600);
        assertThat(frame.getFirst().streamHeight()).isEqualTo(900);
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_START);
    }

    @Test
    void deadAgentSocketMidSessionFallsBack() throws Exception {
        startServer(0, LONG, NO_STALL, s -> { }); // no stall: only the dead socket can make it fall
        LiveUdp live = liveUdpSession();
        int udpEpoch = maxEpoch(live.responder().fragments);

        server.udpEndpoint().closeSocketUnexpectedly();

        expectFallAnnounced(live.login().tcp(), udpEpoch);
        List<TileUpdate> frame = receiveFrame(live.login().tcp());
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK);
        assertStreamsOverTcp(live.login().tcp(), frame, 32, 16);
        assertThat(server.udpPort()).isEqualTo(-1);
        assertThat(server.currentTransport()).contains(TransportSupervisor.State.TCP_FALLBACK);
    }

    @Test
    void udpIoFailuresFallBackNotEnd() throws Exception {
        AtomicBoolean failing = new AtomicBoolean();
        AtomicInteger failures = new AtomicInteger();
        startServer(0, LONG, NO_STALL, s -> s.udpImageFaults(new UdpImageChannel.Faults() {
            @Override
            public void beforePoll() {
                if (failing.get()) {
                    failures.incrementAndGet();
                    throw new IllegalStateException("injected poll failure");
                }
            }
        }));
        LiveUdp live = liveUdpSession();
        int udpEpoch = maxEpoch(live.responder().fragments);

        failing.set(true); // the next poll (a probe reply pumps within 250 ms) starts the streak

        expectFallAnnounced(live.login().tcp(), udpEpoch); // not Bye("agent error")
        List<TileUpdate> frame = receiveFrame(live.login().tcp());
        assertThat(failures.get()).isEqualTo(UdpImageChannel.MAX_CONSECUTIVE_FAILURES); // then the channel closed
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK);
        assertStreamsOverTcp(live.login().tcp(), frame, 32, 16);
        assertThat(server.udpPort()).as("the socket itself is fine").isPositive();
    }

    private static Set<Thread> threadsNamed(String name) {
        Set<Thread> out = new HashSet<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().equals(name) && t.isAlive()) {
                out.add(t);
            }
        }
        return out;
    }

    @Test
    void captureThreadSwappedNotLeaked() throws Exception {
        Set<Thread> before = captureThreads();
        Set<Thread> transportBefore = threadsNamed("mremora-transport");
        ImpairmentSwitch[] block = new ImpairmentSwitch[1];
        startServer(0, LONG, RETURN, s -> block[0] = s.udpSwitch());
        LiveUdp live = liveUdpSession();
        WireClient tcp = live.login().tcp();
        Thread first = onlyNewCaptureThread(before);

        blockUdp(block[0], true); // 1: fall
        TransportState fell = expectFallAnnounced(tcp, 0);
        Thread second = awaitReplaced(before, first);
        blockUdp(block[0], false); // 2: return
        TransportState back = transportStateAckingFrames(tcp);
        assertThat(back.mode()).isEqualTo(TransportState.Mode.UDP);
        assertThat(await(() -> live.responder().fragments.stream().anyMatch(f -> f.epoch() == back.epoch())))
                .as("a TILE of the new UDP period, acknowledged by the responder").isTrue();
        Thread third = awaitReplaced(before, second);
        blockUdp(block[0], true); // 3: fall again
        expectFallAnnounced(tcp, back.epoch());
        Thread fourth = awaitReplaced(before, third);

        assertThat(fell.epoch()).isLessThan(back.epoch());
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to).containsExactly(
                TransportSupervisor.State.TCP_FALLBACK, TransportSupervisor.State.UDP,
                TransportSupervisor.State.TCP_FALLBACK);
        Set<Thread> mine = captureThreads();
        mine.removeAll(before);
        assertThat(mine).as("exactly one capture thread after three switches").containsExactly(fourth);

        ui.endSession();
        assertThat(tcp.receiveUntilClosed(WAIT)).filteredOn(m -> !(m instanceof TileUpdate))
                .containsExactly(new Bye("ended by user"));
        fourth.join(WAIT.toMillis());
        assertThat(fourth.isAlive()).isFalse();
        assertThat(await(() -> {
            Set<Thread> transport = threadsNamed("mremora-transport");
            transport.removeAll(transportBefore);
            return transport.isEmpty();
        })).as("the transport thread stops with the session").isTrue();
    }

    /** The single capture thread started since {@code before}. */
    private static Thread onlyNewCaptureThread(Set<Thread> before) {
        Set<Thread> mine = captureThreads();
        mine.removeAll(before);
        assertThat(mine).hasSize(1);
        return mine.iterator().next();
    }

    /** Waits until {@code old} has stopped and exactly one other capture thread runs; returns it. */
    private static Thread awaitReplaced(Set<Thread> before, Thread old) throws InterruptedException {
        old.join(WAIT.toMillis());
        assertThat(old.isAlive()).isFalse();
        assertThat(await(() -> {
            Set<Thread> mine = captureThreads();
            mine.removeAll(before);
            return mine.size() == 1;
        })).isTrue();
        Thread next = onlyNewCaptureThread(before);
        assertThat(next).isNotSameAs(old);
        return next;
    }

    private static void blockUdp(ImpairmentSwitch sw, boolean block) {
        sw.blockInbound(block);
        sw.blockOutbound(block);
    }

    /**
     * Reads TCP up to the next {@code TransportState}, acknowledging every frame on the way (a return waits for the
     * ack of the TCP frame in flight).
     */
    private static TransportState transportStateAckingFrames(WireClient tcp) {
        while (true) {
            Message m = next(tcp);
            switch (m) {
                case TransportState ts -> {
                    return ts;
                }
                case TileUpdate t when t.lastPart() -> tcp.send(new FrameAck(t.sequence()));
                default -> { }
            }
        }
    }

    /** Falls back by blocking UDP, then acknowledges the TCP frame; returns the fall's {@code TransportState}. */
    private TransportState fallByBlocking(LiveUdp live, ImpairmentSwitch sw) {
        blockUdp(sw, true);
        TransportState fell = expectFallAnnounced(live.login().tcp(), maxEpoch(live.responder().fragments));
        List<TileUpdate> frame = receiveFrame(live.login().tcp());
        live.login().tcp().send(new FrameAck(frame.getFirst().sequence()));
        return fell;
    }

    @Test
    void returnAnnouncesUdpWithNewEpochFullSize() throws Exception {
        screen = new FakeScreen(1600, 900);
        ImpairmentSwitch[] block = new ImpairmentSwitch[1];
        startServer(0, LONG, RETURN, s -> block[0] = s.udpSwitch());
        LiveUdp live = liveUdpSession();
        TransportState fell = fallByBlocking(live, block[0]);

        blockUdp(block[0], false);

        TransportState back = transportStateAckingFrames(live.login().tcp());
        assertThat(back.mode()).isEqualTo(TransportState.Mode.UDP);
        assertThat(back.epoch()).isGreaterThan(fell.epoch());
        assertThat(await(() -> live.responder().fragments.stream().anyMatch(f -> f.epoch() == back.epoch()))).isTrue();
        assertThat(live.responder().fragments).filteredOn(f -> f.epoch() == back.epoch())
                .allMatch(f -> f.streamWidth() == 1600 && f.streamHeight() == 900);
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK, TransportSupervisor.State.UDP);
        assertThat(server.currentTransport()).contains(TransportSupervisor.State.UDP);
        assertThat(nextWithin(live.login().tcp(), GRACE)).as("no TileUpdate after the return").isEmpty();
    }

    @Test
    void startBlockedStaysFullResolutionThenReturns() throws Exception {
        screen = new FakeScreen(1600, 900);
        ImpairmentSwitch[] block = new ImpairmentSwitch[1];
        startServer(0, SHORT_STARTUP, RETURN, s -> block[0] = s.udpSwitch());
        blockUdp(block[0], true);
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        Responder r = new Responder(v);
        responders.add(r);

        assertThat(next(login.tcp())).isEqualTo(TCP); // UDP did not work from the start
        List<TileUpdate> frame = receiveFrame(login.tcp());
        assertThat(frame.getFirst().streamWidth()).as("TCP_START keeps full resolution").isEqualTo(1600);
        assertThat(frame.getFirst().streamHeight()).isEqualTo(900);
        login.tcp().send(new FrameAck(frame.getFirst().sequence()));
        assertThat(server.currentTransport()).contains(TransportSupervisor.State.TCP_START);

        blockUdp(block[0], false);

        TransportState back = transportStateAckingFrames(login.tcp());
        assertThat(back.mode()).isEqualTo(TransportState.Mode.UDP);
        assertThat(back.epoch()).isPositive();
        assertThat(await(() -> r.fragments.stream().anyMatch(f -> f.epoch() == back.epoch()))).isTrue();
        assertThat(r.fragments).allMatch(f -> f.streamWidth() == 1600 && f.streamHeight() == 900);
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.UDP);
    }

    @Test
    void rectIdsContinueAcrossUdpPeriods() throws Exception {
        ImpairmentSwitch[] block = new ImpairmentSwitch[1];
        startServer(0, LONG, RETURN, s -> block[0] = s.udpSwitch());
        LiveUdp live = liveUdpSession();
        screen.setImage(filled(32, 16, 0x336699)); // a second capture: more than one rect in the first period
        assertThat(await(() -> live.responder().fragments.stream().anyMatch(f -> f.captureSeq() >= 1))).isTrue();
        fallByBlocking(live, block[0]);
        long lastOfFirst = live.responder().fragments.stream().mapToLong(TileFragment::rectId).max().orElseThrow();

        blockUdp(block[0], false);
        TransportState back = transportStateAckingFrames(live.login().tcp());
        assertThat(await(() -> live.responder().fragments.stream().anyMatch(f -> f.epoch() == back.epoch()))).isTrue();

        long firstOfSecond = live.responder().fragments.stream().filter(f -> f.epoch() == back.epoch())
                .mapToLong(TileFragment::rectId).min().orElseThrow();
        assertThat(firstOfSecond).as("the new sender continues the session's rectIds").isEqualTo(lastOfFirst + 1);
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK, TransportSupervisor.State.UDP);
    }

    @Test
    void returnWaitsForPendingFrameAck() throws Exception {
        ImpairmentSwitch[] block = new ImpairmentSwitch[1];
        startServer(0, LONG, RETURN, s -> block[0] = s.udpSwitch());
        LiveUdp live = liveUdpSession();
        blockUdp(block[0], true);
        expectFallAnnounced(live.login().tcp(), maxEpoch(live.responder().fragments));
        List<TileUpdate> frame = receiveFrame(live.login().tcp()); // not acknowledged yet

        blockUdp(block[0], false);

        // Rounds (3 x 200 ms) and minReturn (1 s) are long over after 3 s: only the pending FrameAck holds it back.
        assertThat(nextWithin(live.login().tcp(), Duration.ofSeconds(3))).isEmpty();
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK);
        assertThat(server.currentTransport()).contains(TransportSupervisor.State.TCP_FALLBACK);

        live.login().tcp().send(new FrameAck(frame.getFirst().sequence()));

        assertThat(transportStateAckingFrames(live.login().tcp()).mode()).isEqualTo(TransportState.Mode.UDP);
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK, TransportSupervisor.State.UDP);
    }

    @Test
    void smallViewerProbesDoNotReturn() throws Exception {
        ImpairmentSwitch[] block = new ImpairmentSwitch[1];
        startServer(0, LONG, RETURN, s -> block[0] = s.udpSwitch());
        LiveUdp live = liveUdpSession();
        fallByBlocking(live, block[0]);
        live.responder().smallProbes = true;

        blockUdp(block[0], false);

        // Agent rounds succeed, but no full-size viewer probe proves the viewer -> agent leg for full datagrams.
        assertThat(nextWithin(live.login().tcp(), Duration.ofSeconds(3))).isEmpty();
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK);

        live.responder().smallProbes = false; // the size is the only thing that held it back

        assertThat(transportStateAckingFrames(live.login().tcp()).mode()).isEqualTo(TransportState.Mode.UDP);
    }

    /**
     * A return the supervisor decided while the gate looked idle, but a TCP frame went out before the capture loop
     * stopped: the switch waits {@link AgentSession#CAPTURE_STOP_TIMEOUT} for its ack, then cancels - no UDP picture
     * opened, no {@code TransportState}, the TCP picture goes on. Driven directly on a TCP_START session (no
     * supervisor return within the test: UDP blocked, production return times).
     */
    @Test
    void returnCancelledWhileATcpFrameWaits() throws Exception {
        ImpairmentSwitch[] block = new ImpairmentSwitch[1];
        startServer(0, SHORT_STARTUP, NO_STALL, s -> block[0] = s.udpSwitch());
        blockUdp(block[0], true);
        V3Login login = loginV3();
        assertThat(next(login.tcp())).isEqualTo(TCP);
        List<TileUpdate> frame = receiveFrame(login.tcp()); // not acknowledged
        AgentSession session = server.eventLoop().submit(server::sessionOnLoop).get();
        AtomicInteger opened = new AtomicInteger();
        var outcome = new java.util.concurrent.CompletableFuture<AgentSession.SwitchOutcome>();
        long started = System.nanoTime();

        server.eventLoop().execute(() -> session.switchTransport(TransportSupervisor.State.UDP,
                pl.mtech.mremora.protocol.StreamConfig.FULL_RESOLUTION, () -> {
                    opened.incrementAndGet();
                    throw new IllegalStateException("must not open a UDP picture");
                }, outcome::complete));

        assertThat(outcome.get(WAIT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS))
                .isEqualTo(AgentSession.SwitchOutcome.ABORTED);
        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .isGreaterThanOrEqualTo(AgentSession.CAPTURE_STOP_TIMEOUT);
        assertThat(opened.get()).isZero();
        assertThat(nextWithin(login.tcp(), GRACE)).as("no TransportState").isEmpty();
        screen.setImage(filled(32, 16, 0x336699));
        login.tcp().send(new FrameAck(frame.getFirst().sequence()));
        assertThat(receiveFrame(login.tcp()).getFirst().sequence()).as("the TCP loop runs again")
                .isEqualTo(frame.getFirst().sequence() + 1);
        assertThat(server.transportSwitches()).isEmpty();
    }

    @Test
    void probesAreFullSizeInTcpMode() throws Exception {
        startServer(0, SHORT_STARTUP, RETURN, s -> { });
        V3Login login = loginV3();
        UdpViewer v = udpViewer(login.setup());
        startProbing(v); // the agent probes, the viewer never answers: TCP by the timeout
        assertThat(next(login.tcp())).isEqualTo(TCP);
        v.drain(); // startup probes (8 B) and anything sent before the decision

        List<UdpPacket> probes = v.collect(Duration.ofMillis(1000)).stream()
                .filter(p -> p.type() == Type.PROBE).toList();

        assertThat(probes).as("a probe every tcpProbe (200 ms)").hasSizeGreaterThanOrEqualTo(2);
        assertThat(probes).allMatch(p -> p.payload().length == UdpPacketCodec.MAX_PAYLOAD);
        assertThat(UdpPacketCodec.HEADER + UdpPacketCodec.MAX_PAYLOAD + UdpPacketCodec.MAC_LENGTH)
                .as("on the wire").isEqualTo(1200);
        // The viewer's full probe gets a small reply.
        v.send(Type.PROBE, ProbePayload.encode(System.nanoTime(), UdpPacketCodec.MAX_PAYLOAD));
        UdpPacket reply = v.receiveUntil(p -> p.type() == Type.PROBE_REPLY, WAIT).orElseThrow();
        assertThat(reply.payload()).hasSize(8);
    }

    @Test
    void deadSocketNeverReturns() throws Exception {
        startServer(0, LONG, RETURN, s -> { });
        LiveUdp live = liveUdpSession();
        server.udpEndpoint().closeSocketUnexpectedly();
        expectFallAnnounced(live.login().tcp(), maxEpoch(live.responder().fragments));
        List<TileUpdate> frame = receiveFrame(live.login().tcp());
        live.login().tcp().send(new FrameAck(frame.getFirst().sequence()));

        // Return times (3 rounds of 200 ms, minReturn 1 s) pass three times over: still TCP.
        assertThat(nextWithin(live.login().tcp(), Duration.ofSeconds(3))).isEmpty();
        assertThat(server.transportSwitches()).extracting(TransportSupervisor.Switch::to)
                .containsExactly(TransportSupervisor.State.TCP_FALLBACK);
        assertThat(server.currentTransport()).contains(TransportSupervisor.State.TCP_FALLBACK);
    }

    /**
     * In UDP the agent probes after every 200 ms without an ack-eliciting datagram (ticked every 50 ms: 200-250 ms
     * apart), so on a still screen about 4-5 probes a second reach the viewer - far more than the 1 s keepalive of
     * plan 2: at least 2 a second in the measured window. The upper bound (the idle allowance on the agent's own send
     * counter) is checked by {@code UdpImageEndToEndTest.assertIdleIsQuiet}; counted here at the responder, a
     * delayed read could push a burst into the window.
     */
    @Test
    void idleQuietAllowanceUpdated() throws Exception {
        startServer(0, LONG, NO_STALL, s -> { });
        LiveUdp live = liveUdpSession();
        Thread.sleep(GRACE.toMillis()); // the first frame is resolved: the screen is still from here on
        int before = live.responder().probes.get();
        long started = System.nanoTime();
        Thread.sleep(2000);
        int probes = live.responder().probes.get() - before;
        double seconds = (System.nanoTime() - started) / 1e9;

        assertThat(probes).as("agent probes in %.2f s", seconds)
                .isGreaterThanOrEqualTo((int) (2 * seconds));
        assertThat(server.transportSwitches()).isEmpty();
    }

    /**
     * Keeps the agent's UDP path alive like a viewer would, on its own thread: acknowledges every {@code TILE} and
     * agent probe (each with an {@code ACK} of the newest ranges; a rect is reported done once all its bytes came),
     * answers every agent probe and sends a full-size probe every {@link #FULL_PROBE_EVERY}.
     */
    private static final class Responder implements AutoCloseable {
        /** Below the scaled {@code tcpProbe} of {@link #RETURN} (200 ms), whose round window is 300 ms. */
        private static final Duration FULL_PROBE_EVERY = Duration.ofMillis(100);
        final List<TileFragment> fragments = new CopyOnWriteArrayList<>();
        final AtomicInteger probes = new AtomicInteger();
        /** Rects reported done to the agent so far. */
        final AtomicInteger doneReported = new AtomicInteger();
        /** Its own probes are 8 B instead of full size (a viewer that does not take part in the return test). */
        volatile boolean smallProbes;
        /** Payload length of every agent probe, in arrival order. */
        final List<Integer> probeLengths = new CopyOnWriteArrayList<>();
        private final UdpViewer viewer;
        private final RangeSet acked = new RangeSet();
        private final RangeSet done = new RangeSet();
        private final Map<Long, Integer> received = new HashMap<>();
        private final Thread thread;
        private volatile boolean stop;

        Responder(UdpViewer viewer) {
            this.viewer = viewer;
            this.thread = Thread.ofPlatform().name("udp-responder").daemon(true).start(this::run);
        }

        private void run() {
            try {
                long lastFullProbe = System.nanoTime() - FULL_PROBE_EVERY.toNanos();
                while (!stop) {
                    long now = System.nanoTime();
                    if (now - lastFullProbe >= FULL_PROBE_EVERY.toNanos()) {
                        // Like a viewer in a TCP period: full-size probes, well inside the agent's 1.5 x tcpProbe window.
                        viewer.send(Type.PROBE, ProbePayload.encode(now,
                                smallProbes ? UdpPeer.PROBE_LENGTH : UdpPacketCodec.MAX_PAYLOAD));
                        lastFullProbe = now;
                    }
                    Optional<UdpPacket> p = viewer.receive(Duration.ofMillis(20));
                    if (p.isPresent()) {
                        handle(p.get());
                    }
                }
            } catch (IOException e) {
                // socket closed: the test is over
            }
        }

        private void handle(UdpPacket p) throws IOException {
            switch (p.type()) {
                case TILE -> {
                    TileFragment f = TileFragment.decode(p.payload()).orElseThrow();
                    fragments.add(f);
                    if (received.merge(f.rectId(), f.data().length, Integer::sum) == f.totalLength()) {
                        done.add(f.rectId());
                        doneReported.incrementAndGet();
                    }
                }
                case PROBE -> {
                    probes.incrementAndGet();
                    probeLengths.add(p.payload().length);
                    long sent = ProbePayload.sentNanos(p.payload()).orElseThrow();
                    viewer.send(Type.PROBE_REPLY, ProbePayload.encode(sent, 8));
                }
                default -> {
                    return; // not ack-eliciting
                }
            }
            acked.add(p.number());
            viewer.send(Type.ACK, new AckFrame(0, acked.newest(AckFrame.MAX_RANGES),
                    done.newest(AckFrame.MAX_RANGES), List.of()).encode());
        }

        @Override
        public void close() {
            stop = true;
            try {
                thread.join(WAIT.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A raw UDP "viewer" on loopback speaking the signed packet format with the key of a {@code UdpSetup}. */
    private static final class UdpViewer {
        private final UdpPacketCodec codec;
        private final DatagramSocket socket;
        private final InetSocketAddress agent;
        private final int sessionId;
        private long nextNumber = 1;

        UdpViewer(UdpSetup setup) throws IOException {
            codec = new UdpPacketCodec(setup.key());
            sessionId = setup.sessionId();
            socket = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            agent = new InetSocketAddress(InetAddress.getLoopbackAddress(), setup.udpPort());
        }

        void send(Type type, byte[] payload) throws IOException {
            byte[] wire = codec.encode(new UdpPacket(type, Direction.VIEWER, sessionId, nextNumber++, payload));
            socket.send(new DatagramPacket(wire, wire.length, agent));
        }

        /** Next agent packet within {@code within}, or empty; undecodable datagrams are skipped. */
        Optional<UdpPacket> receive(Duration within) throws IOException {
            long deadline = System.nanoTime() + within.toNanos();
            while (true) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return Optional.empty();
                }
                byte[] buf = new byte[2048];
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                socket.setSoTimeout((int) Math.max(1, left / 1_000_000));
                try {
                    socket.receive(dp);
                } catch (SocketTimeoutException e) {
                    return Optional.empty();
                }
                Optional<UdpPacket> p = codec.decode(ByteBuffer.wrap(Arrays.copyOf(buf, dp.getLength())), sessionId,
                        Direction.AGENT);
                if (p.isPresent()) {
                    return p;
                }
            }
        }

        Optional<UdpPacket> receiveUntil(Predicate<UdpPacket> match, Duration within)
                throws IOException {
            long deadline = System.nanoTime() + within.toNanos();
            while (true) {
                Optional<UdpPacket> p = receive(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
                if (p.isEmpty() || match.test(p.get())) {
                    return p;
                }
            }
        }

        /** Every agent packet arriving within {@code window}. */
        List<UdpPacket> collect(Duration window) throws IOException {
            long deadline = System.nanoTime() + window.toNanos();
            List<UdpPacket> got = new ArrayList<>();
            while (true) {
                Optional<UdpPacket> p = receive(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
                if (p.isEmpty()) {
                    return got;
                }
                got.add(p.get());
            }
        }

        /** Discards what is already queued on the socket. */
        void drain() throws IOException {
            while (receive(Duration.ofMillis(20)).isPresent()) {
                // discard
            }
        }

        void close() {
            socket.close();
        }
    }
}
