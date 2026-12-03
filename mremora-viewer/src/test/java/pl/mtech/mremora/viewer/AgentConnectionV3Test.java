package pl.mtech.mremora.viewer;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import pl.mtech.mremora.agent.AgentConfig;
import pl.mtech.mremora.agent.AgentServer;
import pl.mtech.mremora.agent.PairingCodes;
import pl.mtech.mremora.protocol.Bye;
import pl.mtech.mremora.protocol.FrameUpdate;
import pl.mtech.mremora.protocol.Heartbeat;
import pl.mtech.mremora.protocol.InputAck;
import pl.mtech.mremora.protocol.InputEvents;
import pl.mtech.mremora.protocol.Message;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.MouseMove;
import pl.mtech.mremora.protocol.MouseWheel;
import pl.mtech.mremora.protocol.ScreenInfo;
import pl.mtech.mremora.protocol.StreamConfig;
import pl.mtech.mremora.protocol.TileUpdate;
import pl.mtech.mremora.protocol.TransportState;
import pl.mtech.mremora.protocol.UdpSetup;
import pl.mtech.mremora.protocol.input.InputBatch;
import pl.mtech.mremora.protocol.input.InputEvent;
import pl.mtech.mremora.protocol.input.InputOutbox;
import pl.mtech.mremora.protocol.input.NumberedInput;
import pl.mtech.mremora.protocol.netty.LinkImpairment;
import pl.mtech.mremora.protocol.udp.CompleteRect;
import pl.mtech.mremora.protocol.udp.UdpPacket;
import pl.mtech.mremora.protocol.udp.UdpPacket.Direction;
import pl.mtech.mremora.protocol.udp.UdpPacket.Type;
import pl.mtech.mremora.protocol.udp.UdpPeer;
import pl.mtech.mremora.testkit.MutableClock;

/** {@link AgentConnection} on protocol v3: the UDP channel beside the TCP session. */
class AgentConnectionV3Test {

    /** Generous upper bound for anything that should happen "now"; only reached when a test fails. */
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final TransportState TCP = new TransportState(TransportState.Mode.TCP, 0);
    private static final TransportState UDP = new TransportState(TransportState.Mode.UDP, 0);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final RecordingAgentUi ui = new RecordingAgentUi();
    private final FakeDesktop desktop = new FakeDesktop(32, 16);
    private final RecordingListener listener = new RecordingListener();
    private final List<AgentConnection> connections = new ArrayList<>();
    private AgentServer server;
    private FakeAgent fakeAgent;
    private int port;

    /** Set by the v1 pairings of the matrix: only a v1 session may deliver whole frames. */
    private boolean v1FramesExpected;

    @AfterEach
    void tearDown() throws Exception {
        if (!v1FramesExpected) {
            // Restored guard (final review, promoted minor): a v2/v3 session never delivers a v1 frame.
            assertThat(listener.frames).as("v1 frames in a non-v1 session").hasValue(0);
        }
        connections.forEach(AgentConnection::close);
        if (server != null) {
            server.close();
        }
        if (fakeAgent != null) {
            fakeAgent.close();
        }
    }

    private void startServer(int maxProtocolVersion) {
        AgentConfig defaults = AgentConfig.defaults(0);
        AgentConfig config = new AgentConfig(0, defaults.handshakeTimeout(), defaults.heartbeatInterval(),
                defaults.idleTimeout(), defaults.maxFps(), maxProtocolVersion);
        server = new AgentServer(config, desktop, desktop, new PairingCodes(clock, new Random(1)), ui);
        port = server.start();
    }

    private AgentConnection connect(int protocolVersion, LinkImpairment impairment) throws Exception {
        AgentConnection connection = AgentConnection.connect("127.0.0.1", port, ui.lastCode(), protocolVersion,
                listener, impairment).get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        connections.add(connection);
        return connection;
    }

    @Test
    void v3SessionEstablishesUdp() throws Exception {
        startServer(3);

        AgentConnection connection = connect(3, LinkImpairment.NONE);

        assertThat(connection.protocolVersion()).isEqualTo(3);
        assertThat(poll(() -> !listener.transportStates().isEmpty(), WAIT)).isTrue();
        // Plan 2: a working UDP channel carries the picture (rectangles over UDP, no TileUpdate over TCP).
        assertThat(listener.transportStates()).containsExactly(UDP);
        assertThat(connection.transportState()).isEqualTo(UDP);
        assertThat(poll(() -> listener.udpRects() >= 1, WAIT)).isTrue();
        assertThat(poll(() -> connection.udpLink() != null && connection.udpLink().established(), WAIT)).isTrue();
        assertThat(connection.udpLink().lastRttNanos()).isPresent();
        assertThat(listener.tiles()).as("no TileUpdate over TCP").isZero();
        assertThat(listener.closedReasons()).isEmpty();
    }

    /**
     * Plan 3 (ruling E): a persistently failing UDP receiver closes the UDP link, not the session. The agent then sees
     * no ACKs and falls back (its stall, 1.5 s); the picture goes on over TCP.
     */
    @Test
    void persistentUdpReceiverFailureFallsBackNotCloses() throws Exception {
        startServer(3);
        AgentConnection connection = connect(3, LinkImpairment.NONE);
        assertThat(poll(() -> connection.udpLink() != null && connection.udpLink().established(), WAIT)).isTrue();
        assertThat(poll(() -> UDP.equals(connection.transportState()), WAIT)).isTrue();

        connection.udpLink().faults(new ViewerUdpLink.Faults() {
            @Override
            public void beforePacket() {
                throw new IllegalStateException("injected packet failure");
            }
        });

        // The agent's next packets (probes, probe replies, tiles) hit the failing receiver; the third closes the link.
        assertThat(poll(() -> connection.udpLink().closed(), WAIT)).isTrue();
        assertThat(poll(() -> connection.transportState().mode() == TransportState.Mode.TCP, WAIT)).isTrue();
        assertThat(connection.transportState().epoch()).isPositive();
        assertThat(poll(() -> listener.tiles() >= 1, WAIT)).as("the picture over TCP").isTrue();
        assertThat(listener.closedReasons()).isEmpty();
    }

    @Test
    void blockedUdpFallsBackAfterTimeout() throws Exception {
        startServer(3);
        long started = System.nanoTime();

        AgentConnection connection = connect(3, LinkImpairment.blocked());

        assertThat(poll(() -> !listener.transportStates().isEmpty(), WAIT)).isTrue();
        Duration waited = Duration.ofNanos(System.nanoTime() - started);
        assertThat(waited).isGreaterThanOrEqualTo(Duration.ofMillis(1800));
        assertThat(listener.transportStates()).containsExactly(TCP);
        assertThat(poll(() -> listener.tiles() >= 1, WAIT)).isTrue();
        assertThat(connection.udpLink()).isNotNull();
        assertThat(connection.udpLink().established()).isFalse();
    }

    @Test
    void realAgentAndRealViewerAgreeUdpWorks() throws Exception {
        startServer(3);

        connect(3, LinkImpairment.NONE);

        assertThat(poll(() -> !listener.transportStates().isEmpty(), WAIT)).isTrue();
        // UDP only when the agent accepted the viewer's PROBE_REPLY to an agent probe before the 2 s startup timeout;
        // the timeout itself decides TCP. (No wall-clock upper bound: the outcome already tells the two apart.)
        assertThat(poll(() -> server.lastUdpOutcome().isPresent(), WAIT)).isTrue();
        assertThat(server.lastUdpOutcome()).contains(TransportState.Mode.UDP);
        assertThat(listener.transportStates()).containsExactly(UDP); // plan 2: the picture goes over UDP
    }

    @Test
    void blockedViewerUdpMakesTheAgentDecideTcp() throws Exception {
        startServer(3);

        connect(3, LinkImpairment.blocked());

        assertThat(poll(() -> !listener.transportStates().isEmpty(), WAIT)).isTrue();
        assertThat(poll(() -> server.lastUdpOutcome().isPresent(), WAIT)).isTrue();
        assertThat(server.lastUdpOutcome()).contains(TransportState.Mode.TCP);
    }

    @Test
    void v3ViewerWithV2Agent() throws Exception {
        startServer(2);

        AgentConnection connection = connect(3, LinkImpairment.NONE);

        assertThat(connection.protocolVersion()).isEqualTo(2);
        assertThat(poll(() -> listener.tiles() >= 1, WAIT)).isTrue();
        assertThat(connection.udpLink()).isNull();
        assertThat(connection.transportState()).isNull();
        assertThat(listener.transportStates()).isEmpty();
    }

    @Test
    void v2ViewerWithV3Agent() throws Exception {
        startServer(3);

        AgentConnection connection = connect(2, LinkImpairment.NONE);

        assertThat(connection.protocolVersion()).isEqualTo(2);
        assertThat(poll(() -> listener.tiles() >= 1, WAIT)).isTrue();
        assertThat(connection.udpLink()).isNull();
        assertThat(listener.closedReasons()).isEmpty();
        connection.close();
        assertThat(listener.closedReasons()).containsExactly(AgentConnection.CLOSED_BY_VIEWER);
    }

    // --- Compatibility matrix: a click must reach the injector for every pairing. ---

    private void assertClickReachesInjector(AgentConnection connection) throws Exception {
        connection.input().button(MouseButton.Button.LEFT, true, 10, 5);
        connection.input().button(MouseButton.Button.LEFT, false, 10, 5);
        assertThat(poll(() -> desktop.calls().contains("release LEFT"), WAIT)).isTrue();
        assertThat(desktop.calls()).containsSubsequence("move 10,5", "press LEFT", "release LEFT");
        assertThat(listener.closedReasons()).isEmpty();
    }

    @Test
    void v3ViewerWithV2AgentClicksOverLegacyTcp() throws Exception {
        startServer(2);
        AgentConnection connection = connect(3, LinkImpairment.NONE);
        assertThat(connection.protocolVersion()).isEqualTo(2);

        assertClickReachesInjector(connection);
        assertThat(server.inputBatchesUdp()).isZero();
    }

    @Test
    void v2ViewerWithV3AgentClicksOverLegacyTcp() throws Exception {
        startServer(3);
        AgentConnection connection = connect(2, LinkImpairment.NONE);
        assertThat(connection.protocolVersion()).isEqualTo(2);

        assertClickReachesInjector(connection);
        assertThat(server.inputBatchesUdp()).isZero();
    }

    @Test
    void v1ViewerWithV3AgentNegotiatesV1() throws Exception {
        v1FramesExpected = true;
        startServer(3);
        AgentConnection connection = connect(1, LinkImpairment.NONE);
        assertThat(connection.protocolVersion()).isEqualTo(1);
        assertThat(connection.udpLink()).isNull();
        assertThat(poll(() -> listener.frames.get() >= 1, WAIT)).isTrue();
        assertThat(listener.tiles()).isZero();

        assertClickReachesInjector(connection);
    }

    @Test
    void v3ViewerWithV1AgentNegotiatesV1() throws Exception {
        v1FramesExpected = true;
        startServer(1);
        AgentConnection connection = connect(3, LinkImpairment.NONE);
        assertThat(connection.protocolVersion()).isEqualTo(1);
        assertThat(connection.udpLink()).isNull();
        assertThat(poll(() -> listener.frames.get() >= 1, WAIT)).isTrue();
        assertThat(listener.tiles()).isZero();

        assertClickReachesInjector(connection);
    }

    @Test
    void v3ViewerWithV3AgentSendsTheMouseOverUdp() throws Exception {
        startServer(3);
        AgentConnection connection = connect(3, LinkImpairment.NONE);
        assertThat(connection.protocolVersion()).isEqualTo(3);
        assertThat(poll(() -> UDP.equals(connection.transportState()), WAIT)).isTrue();

        assertClickReachesInjector(connection);
        assertThat(server.inputBatchesUdp()).as("mouse over UDP").isPositive();
    }

    @Test
    void viewerCloseClosesTheUdpLink() throws Exception {
        startServer(3);
        AgentConnection connection = connect(3, LinkImpairment.NONE);
        assertThat(poll(() -> connection.udpLink() != null && connection.udpLink().established(), WAIT)).isTrue();

        connection.close();

        assertThat(connection.udpLink().closed()).isTrue();
    }

    @Test
    void agentByeClosesTheUdpLink() throws Exception {
        startServer(3);
        AgentConnection connection = connect(3, LinkImpairment.NONE);
        assertThat(poll(() -> connection.udpLink() != null, WAIT)).isTrue();
        assertThat(poll(ui::sessionShown, WAIT)).isTrue();

        ui.endSession();

        assertThat(poll(() -> !listener.closedReasons().isEmpty(), WAIT)).isTrue();
        assertThat(poll(() -> connection.udpLink().closed(), WAIT)).isTrue();
    }

    @Test
    void secondUdpSetupIsIgnored() throws Exception {
        try (DatagramSocket udpAgent = new DatagramSocket(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))) {
            AgentConnection connection = connectToFake(3);
            byte[] key = new byte[UdpSetup.KEY_LENGTH];
            Arrays.fill(key, (byte) 5);
            fakeAgent.wire().send(new UdpSetup(udpAgent.getLocalPort(), 1, key));
            assertThat(poll(() -> connection.udpLink() != null, WAIT)).isTrue();
            ViewerUdpLink first = connection.udpLink();

            fakeAgent.wire().send(new UdpSetup(udpAgent.getLocalPort(), 2, key));
            fakeAgent.wire().send(TCP); // TCP is ordered: once this arrived, the second UdpSetup was handled

            assertThat(poll(() -> connection.transportState() != null, WAIT)).isTrue();
            assertThat(connection.udpLink()).isSameAs(first);
            assertThat(first.closed()).isFalse();
            assertThat(listener.closedReasons()).isEmpty();
        }
    }

    @Test
    void v2SessionIgnoresUdpMessages() throws Exception {
        AgentConnection connection = connectToFake(2);
        fakeAgent.wire().send(new UdpSetup(4000, 1, new byte[UdpSetup.KEY_LENGTH]));
        fakeAgent.wire().send(TCP);
        fakeAgent.wire().send(new TileUpdate(0, 32, 16, true, 0, List.of()));

        assertThat(poll(() -> listener.tiles() >= 1, WAIT)).isTrue();
        assertThat(connection.udpLink()).isNull();
        assertThat(connection.transportState()).isNull();
        assertThat(listener.transportStates()).isEmpty();
        assertThat(listener.closedReasons()).isEmpty();
    }

    // Task 9 (plan 3): the viewer's probes follow the transport - full size every tcpProbe in TCP, small in UDP.

    @AfterEach
    void resetTcpProbe() {
        ViewerUdpLink.tcpProbeInterval(ViewerUdpLink.TCP_PROBE);
    }

    private static List<UdpPacket> viewerProbes(RawUdpAgent udp, Duration window) throws IOException {
        return udp.collect(window).stream().filter(p -> p.type() == Type.PROBE).toList();
    }

    @Test
    void probesAreFullSizeInTcpModeAndSmallInUdp() throws Exception {
        assertThat(ViewerUdpLink.TCP_PROBE).isEqualTo(Duration.ofSeconds(2));
        ViewerUdpLink.tcpProbeInterval(Duration.ofMillis(200)); // scaled like the agent's in the tests
        try (RawUdpAgent udp = new RawUdpAgent()) {
            AgentConnection connection = connectToUdpFake(udp);
            List<UdpPacket> inUdp = viewerProbes(udp, Duration.ofMillis(1500));
            assertThat(inUdp).as("the 1 s keepalive").isNotEmpty()
                    .allMatch(p -> p.payload().length == UdpPeer.PROBE_LENGTH);

            fakeAgent.wire().send(new TransportState(TransportState.Mode.TCP, 1)); // a fall
            assertThat(poll(() -> connection.transportState().mode() == TransportState.Mode.TCP, WAIT)).isTrue();
            udp.collect(Duration.ofMillis(100)); // a small probe may still be on its way
            List<UdpPacket> inTcp = viewerProbes(udp, Duration.ofMillis(1000));
            assertThat(inTcp).as("every 200 ms").hasSizeGreaterThanOrEqualTo(3)
                    .allMatch(p -> p.payload().length == UdpPeer.FULL_PROBE_LENGTH);
            udp.answer(inTcp.getLast());
            assertThat(connection.udpLink().lastRttNanos()).isPresent();

            fakeAgent.wire().send(new TransportState(TransportState.Mode.UDP, 2)); // the return
            assertThat(poll(() -> connection.transportState().mode() == TransportState.Mode.UDP, WAIT)).isTrue();
            udp.collect(Duration.ofMillis(300));
            assertThat(viewerProbes(udp, Duration.ofMillis(1500))).isNotEmpty()
                    .allMatch(p -> p.payload().length == UdpPeer.PROBE_LENGTH);
            assertThat(listener.closedReasons()).isEmpty();
        }
    }

    @Test
    void tcpFromStartProbesFullSizeWithoutAnyReply() throws Exception {
        ViewerUdpLink.tcpProbeInterval(Duration.ofMillis(200));
        try (RawUdpAgent udp = new RawUdpAgent()) {
            AgentConnection connection = connectToFake(3);
            fakeAgent.wire().send(udp.setup());
            assertThat(udp.receiveUntil(p -> p.type() == Type.PROBE, WAIT)).isPresent(); // startup probe, unanswered
            fakeAgent.wire().send(TCP);
            assertThat(poll(() -> TCP.equals(connection.transportState()), WAIT)).isTrue();
            udp.collect(Duration.ofMillis(250)); // fast startup probes still on their way

            List<UdpPacket> probes = viewerProbes(udp, Duration.ofMillis(1000));

            assertThat(connection.udpLink().established()).isFalse();
            assertThat(probes).hasSizeGreaterThanOrEqualTo(3)
                    .allMatch(p -> p.payload().length == UdpPeer.FULL_PROBE_LENGTH);
        }
    }

    // Task 7 (plan 3): v3 input - numbered events over the channel of the last TransportState.

    @Test
    void v3InputGoesOverTcpBeforeTransportState() throws Exception {
        AgentConnection connection = connectToFake(3);

        connection.input().button(MouseButton.Button.LEFT, true, 3, 4);

        InputEvents first = (InputEvents) receiveTcpUntil(InputEvents.class::isInstance).getLast();
        assertThat(first.events()).containsExactly(
                new NumberedInput(1, new InputEvent.Button(MouseButton.Button.LEFT, true, 3, 4)));
        // The TCP InputAck stops the resends (100 ms without an RTT).
        fakeAgent.wire().send(new InputAck(1));
        Thread.sleep(150);
        drainTcpWithSentinel();
        Thread.sleep(500); // > 4 resend intervals
        assertThat(drainTcpWithSentinel()).noneMatch(InputEvents.class::isInstance);
        assertThat(listener.closedReasons()).isEmpty();
    }

    @Test
    void v3InputGoesOverUdpWhenUdpAnnounced() throws Exception {
        try (RawUdpAgent udp = new RawUdpAgent()) {
            AgentConnection connection = connectToUdpFake(udp);

            connection.input().move(5, 6);

            UdpPacket input = udp.receiveUntil(p -> p.type() == Type.INPUT, WAIT).orElseThrow();
            assertThat(InputBatch.decode(input.payload()).orElseThrow().events())
                    .containsExactly(new NumberedInput(1, new InputEvent.Move(5, 6)));
            // The UDP INPUT_ACK reaches the outbox: no more resends.
            udp.send(Type.INPUT_ACK, ByteBuffer.allocate(8).putLong(1).array());
            udp.collect(Duration.ofMillis(350)); // a resend may already be on its way
            assertThat(udp.collect(Duration.ofMillis(700))).noneMatch(p -> p.type() == Type.INPUT);
            // Nothing went over TCP.
            assertThat(drainTcpWithSentinel()).noneMatch(InputEvents.class::isInstance);
            assertThat(listener.closedReasons()).isEmpty();
        }
    }

    @Test
    void modeChangeResendsPendingOnNewChannel() throws Exception {
        try (RawUdpAgent udp = new RawUdpAgent()) {
            AgentConnection connection = connectToUdpFake(udp);
            connection.input().button(MouseButton.Button.RIGHT, true, 7, 8);
            udp.receiveUntil(p -> p.type() == Type.INPUT, WAIT).orElseThrow(); // never acknowledged

            fakeAgent.wire().send(TCP);

            InputEvents resent = (InputEvents) receiveTcpUntil(InputEvents.class::isInstance).getLast();
            assertThat(resent.events()).containsExactly(
                    new NumberedInput(1, new InputEvent.Button(MouseButton.Button.RIGHT, true, 7, 8)));
            assertThat(listener.closedReasons()).isEmpty();
        }
    }

    @Test
    void buttonOverflowEndsSession() throws Exception {
        AgentConnection connection = connectToFake(3); // never acknowledges

        for (int i = 0; i <= InputOutbox.LIMIT; i++) {
            connection.input().button(MouseButton.Button.LEFT, i % 2 == 0, 1, 1);
        }

        assertThat(poll(() -> !listener.closedReasons().isEmpty(), WAIT)).isTrue();
        assertThat(listener.closedReasons()).containsExactly("input overflow");
        assertThat(fakeAgent.wire().receiveUntilClosed(WAIT)).contains(new Bye("input overflow"));
    }

    @Test
    void v2InputUnchanged() throws Exception {
        AgentConnection connection = connectToFake(2);

        connection.input().button(MouseButton.Button.LEFT, true, 3, 4);
        connection.input().wheel(2, 3, 4);
        connection.input().move(5, 6);
        connection.input().releaseInPlace(MouseButton.Button.LEFT, 5, 6);
        connection.sendStreamConfig(new StreamConfig(16, 8)); // sentinel

        assertThat(receiveTcpUntil(StreamConfig.class::isInstance))
                .filteredOn(m -> !(m instanceof Heartbeat))
                .containsExactly(new MouseMove(3, 4), new MouseButton(MouseButton.Button.LEFT, true),
                        new MouseWheel(2), new MouseMove(5, 6), new MouseButton(MouseButton.Button.LEFT, false),
                        new StreamConfig(16, 8));
    }

    @Test
    void v3ClickReachesTheRealAgentWithUdp() throws Exception {
        startServer(3);
        AgentConnection connection = connect(3, LinkImpairment.NONE);
        assertThat(poll(() -> UDP.equals(connection.transportState()), WAIT)).isTrue();
        // The real agent counts no INPUT packets: the channel itself is proven by v3InputGoesOverUdpWhenUdpAnnounced
        // (raw UDP agent); here the real agent applies the numbered events.

        connection.input().button(MouseButton.Button.LEFT, true, 10, 5);
        connection.input().button(MouseButton.Button.LEFT, false, 10, 5);

        assertThat(poll(() -> desktop.calls().contains("release LEFT"), WAIT)).isTrue();
        assertThat(desktop.calls()).containsSubsequence("move 10,5", "press LEFT", "move 10,5", "release LEFT");
        assertThat(listener.closedReasons()).isEmpty();
    }

    @Test
    void v3ClickReachesTheRealAgentWithBlockedUdp() throws Exception {
        startServer(3);
        AgentConnection connection = connect(3, LinkImpairment.blocked());
        assertThat(poll(() -> TCP.equals(connection.transportState()), WAIT)).isTrue();

        connection.input().button(MouseButton.Button.LEFT, true, 10, 5);
        connection.input().button(MouseButton.Button.LEFT, false, 10, 5);

        assertThat(poll(() -> desktop.calls().contains("release LEFT"), WAIT)).isTrue();
        assertThat(desktop.calls()).containsSubsequence("move 10,5", "press LEFT", "move 10,5", "release LEFT");
        assertThat(listener.closedReasons()).isEmpty();
    }

    /** A v3 fake agent whose UDP channel ({@code udp}) is established and announced. */
    private AgentConnection connectToUdpFake(RawUdpAgent udp) throws Exception {
        AgentConnection connection = connectToFake(3);
        fakeAgent.wire().send(udp.setup());
        UdpPacket probe = udp.receiveUntil(p -> p.type() == Type.PROBE, WAIT).orElseThrow();
        udp.answer(probe);
        assertThat(poll(() -> connection.udpLink() != null && connection.udpLink().established(), WAIT)).isTrue();
        fakeAgent.wire().send(UDP);
        assertThat(poll(() -> UDP.equals(connection.transportState()), WAIT)).isTrue();
        return connection;
    }

    /** Messages from the viewer up to and including the first matching one (heartbeats included). */
    private List<Message> receiveTcpUntil(Predicate<Message> match) {
        List<Message> received = new ArrayList<>();
        Message m;
        do {
            m = fakeAgent.wire().receive(WAIT);
            received.add(m);
        } while (!match.test(m));
        return received;
    }

    /** Everything the viewer sent until now: asks it for a stream config and reads up to that. */
    private List<Message> drainTcpWithSentinel() {
        AgentConnection connection = connections.getLast();
        StreamConfig sentinel = new StreamConfig(1 + connections.size(), 1);
        connection.sendStreamConfig(sentinel);
        return receiveTcpUntil(sentinel::equals);
    }

    /** Connects to a scripted agent answering with {@code version}. */
    private AgentConnection connectToFake(int version) throws Exception {
        fakeAgent = new FakeAgent();
        CompletableFuture<AgentConnection> future = AgentConnection.connect("127.0.0.1", fakeAgent.port(), "123456",
                3, listener, LinkImpairment.NONE);
        fakeAgent.handshake(version, new ScreenInfo(32, 16, 100), WAIT);
        AgentConnection connection = future.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        connections.add(connection);
        return connection;
    }

    private static boolean poll(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            Thread.sleep(10);
        }
        return true;
    }

    /** Records tiles, transport states and close reasons; called on the connection's thread. */
    private static final class RecordingListener implements AgentConnection.Listener {

        private final AtomicInteger tiles = new AtomicInteger();
        private final AtomicInteger frames = new AtomicInteger();
        private final AtomicInteger udpRects = new AtomicInteger();
        private final List<TransportState> transportStates = new ArrayList<>();
        private final List<String> closedReasons = new ArrayList<>();

        @Override
        public void onFrame(FrameUpdate frame) {
            frames.incrementAndGet(); // only a v1 session delivers whole frames (the v1 pairings of the matrix)
        }

        @Override
        public void onTiles(TileUpdate part) {
            tiles.incrementAndGet();
        }

        @Override
        public void onUdpRect(CompleteRect rect) {
            udpRects.incrementAndGet();
        }

        @Override
        public synchronized void onTransportState(TransportState state) {
            transportStates.add(state);
        }

        @Override
        public synchronized void onClosed(String reason) {
            closedReasons.add(reason);
        }

        int tiles() {
            return tiles.get();
        }

        int udpRects() {
            return udpRects.get();
        }

        synchronized List<TransportState> transportStates() {
            return List.copyOf(transportStates);
        }

        synchronized List<String> closedReasons() {
            return List.copyOf(closedReasons);
        }
    }

    /** The agent's UDP end over a raw loopback socket: answers probes on request, records the viewer's packets. */
    private static final class RawUdpAgent implements AutoCloseable {
        private static final int SESSION_ID = 0x0123_4567;
        private final byte[] key = new byte[UdpSetup.KEY_LENGTH];
        private final DatagramSocket socket;
        private final UdpPeer peer;
        private SocketAddress viewer;

        RawUdpAgent() throws IOException {
            Arrays.fill(key, (byte) 0x3C);
            socket = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            peer = new UdpPeer(Direction.AGENT, SESSION_ID, key);
        }

        UdpSetup setup() {
            return new UdpSetup(socket.getLocalPort(), SESSION_ID, key);
        }

        void answer(UdpPacket probe) {
            peer.answer(probe).ifPresent(this::sendRaw);
        }

        void send(Type type, byte[] payload) {
            sendRaw(peer.seal(type, payload));
        }

        private void sendRaw(byte[] wire) {
            try {
                socket.send(new DatagramPacket(wire, wire.length, viewer));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        Optional<UdpPacket> receiveUntil(Predicate<UdpPacket> match, Duration within) throws IOException {
            long deadline = System.nanoTime() + within.toNanos();
            while (true) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return Optional.empty();
                }
                Optional<UdpPacket> p = receive(left);
                if (p.isPresent() && match.test(p.get())) {
                    return p;
                }
            }
        }

        List<UdpPacket> collect(Duration window) throws IOException {
            long deadline = System.nanoTime() + window.toNanos();
            List<UdpPacket> got = new ArrayList<>();
            while (true) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return got;
                }
                receive(left).ifPresent(got::add);
            }
        }

        private Optional<UdpPacket> receive(long withinNanos) throws IOException {
            byte[] buf = new byte[2048];
            DatagramPacket dp = new DatagramPacket(buf, buf.length);
            socket.setSoTimeout((int) Math.max(1, withinNanos / 1_000_000));
            try {
                socket.receive(dp);
            } catch (SocketTimeoutException e) {
                return Optional.empty();
            }
            Optional<UdpPacket> p = peer.open(ByteBuffer.wrap(buf, 0, dp.getLength()));
            if (p.isPresent()) {
                viewer = dp.getSocketAddress();
            }
            return p;
        }

        @Override
        public void close() {
            socket.close();
        }
    }
}
