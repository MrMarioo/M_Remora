package pl.mtech.mremora.agent;

import io.netty.channel.EventLoop;
import io.netty.util.concurrent.ScheduledFuture;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import pl.mtech.mremora.protocol.TransportState;
import pl.mtech.mremora.protocol.input.InputBatch;
import pl.mtech.mremora.protocol.input.NumberedInput;
import pl.mtech.mremora.protocol.udp.UdpPacket;
import pl.mtech.mremora.protocol.udp.UdpPacket.Direction;
import pl.mtech.mremora.protocol.udp.UdpPeer;

/**
 * The UDP side of one v3 session on the agent: answers the viewer's probes, learns the viewer's address from its
 * newest authenticated packet, probes that address (first probe at once, then every {@link UdpPeer#PROBE_FAST}
 * until the decision, then every {@link UdpPeer#PROBE_SLOW} as NAT keepalive) and decides UDP vs TCP within the
 * startup timeout.
 *
 * <p>Once the session streams its picture over UDP, a {@link UdpImageChannel} is attached ({@link #attachImage}): it
 * seals with this link's {@link #peer()} (one packet numbering for probes and fragments), gets the viewer's {@code ACK}
 * and {@code PROBE_REPLY} packets, and is closed together with the link. Without one (TCP picture, or before the
 * decision) {@code ACK}s are ignored.
 *
 * <p>Once decided, the session may hand the link its {@link TransportSupervisor} ({@link #supervise}): the link then
 * ticks it every {@link #DECISION_TICK} with the image channel's {@code TILE}s-in-flight flag, replaces the
 * {@link UdpPeer#PROBE_SLOW} keepalive by a probe after every {@link TransportSupervisor#probeIntervalNanos()} without
 * an ack-eliciting datagram to the viewer (a {@code TILE} or a probe) - full size ({@link UdpPeer#FULL_PROBE_LENGTH})
 * while {@link TransportSupervisor#probesFullSize()}, none once the socket is gone - reports its probes, their round
 * trips and the viewer's full-size probes, and passes the ACK outcomes and {@code TILE} losses of the image channel
 * on (with its newly done rectangles and, at every tick, its full-size black-hole verdict). A new image channel may
 * replace a closed one (a return to UDP). Without a supervisor nothing of this runs.
 *
 * <p>The viewer's {@code INPUT} batches go to the session's input handler ({@link #onInput}) whatever carries the
 * picture; the handler's ack callback (any thread) answers with an {@code INPUT_ACK} sealed on the loop.
 *
 * <p>All state lives on the endpoint's event loop. {@link #start()} and {@link #close()} may be called from any
 * thread (they hop to the loop and wait), as may {@link #sendInputAck} (it hops without waiting); everything else
 * must be called on the loop. {@code onDecided} is called
 * exactly once on the loop, unless the link is closed first - after {@link #close()} nothing fires.
 */
final class UdpSessionLink {

    static final Duration DECISION_TICK = Duration.ofMillis(50);

    private static final Logger LOG = System.getLogger(UdpSessionLink.class.getName());

    private final UdpEndpoint endpoint;
    private final EventLoop loop;
    private final byte[] key;
    private final LongSupplier nanoTime;
    private final Duration startupTimeout;
    private final Consumer<TransportState.Mode> onDecided;
    private final UdpPeer peer;

    // Event-loop state.
    private boolean started;
    private boolean closed;
    private boolean decided;
    private UdpStartup startup;
    private ScheduledFuture<?> decisionTick;
    private ScheduledFuture<?> probeTimer;
    private InetSocketAddress viewer;
    /** Highest packet number accepted from the viewer; {@code -1} before the first. */
    private long highestReceived = -1;
    private long lastRttNanos = -1;
    /** The picture over UDP; {@code null} unless the session decided UDP. */
    private UdpImageChannel image;
    /** Gets each decoded {@code INPUT} batch and its ack callback; {@code null} until {@link #onInput}. */
    private BiConsumer<InputBatch.Batch, Consumer<Long>> inputHandler;
    /** Authenticated {@code INPUT} packets whose payload did not decode. */
    private long malformedInputs;
    /** The session's transport supervisor once {@link #supervise} was called; {@code null} before or without. */
    private TransportSupervisor supervisor;
    private BooleanSupplier tcpFrameOutstanding;
    private Consumer<TransportSupervisor.Switch> onSwitch;
    private ScheduledFuture<?> superviseTick;
    /** {@link System#nanoTime()} of the latest ack-eliciting datagram to the viewer (a probe or a TILE). */
    private long lastElicitingSentNanos;
    /** The agent's UDP socket died ({@link #udpGone}): no return to UDP and no more probes this session. */
    private boolean udpGone;
    /** Consecutive failed supervisor ticks; the first is logged as a WARNING, the rest at DEBUG. */
    private int tickFailures;

    /**
     * @param nanoTime monotonic clock of the startup timeout ({@code System::nanoTime}; a fake in tests). Probe
     *                 timestamps and RTTs always use {@link System#nanoTime()}.
     */
    UdpSessionLink(UdpEndpoint endpoint, int sessionId, byte[] key, LongSupplier nanoTime, Duration startupTimeout,
                   Consumer<TransportState.Mode> onDecided) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.loop = endpoint.eventLoop();
        this.key = Objects.requireNonNull(key, "key").clone();
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.startupTimeout = Objects.requireNonNull(startupTimeout, "startupTimeout");
        this.onDecided = Objects.requireNonNull(onDecided, "onDecided");
        this.peer = new UdpPeer(Direction.AGENT, sessionId, this.key);
    }

    /** The endpoint's event loop, which owns all of the link's state. */
    EventLoop eventLoop() {
        return loop;
    }

    /** A copy of the session key. */
    byte[] key() {
        return key.clone();
    }

    /**
     * Event loop: the session's peer, which numbers and signs every packet to the viewer. Shared with the image
     * channel, so it must only be used on the loop.
     */
    UdpPeer peer() {
        return peer;
    }

    /**
     * Event loop: hands the viewer's {@code ACK}/{@code PROBE_REPLY} packets to {@code channel} from now on and closes
     * it with the link (at once if the link is already closed). A closed channel may be replaced (a later UDP period).
     *
     * @throws IllegalStateException when another channel is attached and still open
     */
    void attachImage(UdpImageChannel channel) {
        Objects.requireNonNull(channel, "channel");
        if (image != null && image != channel && !image.isClosed()) {
            throw new IllegalStateException("an image channel is already attached");
        }
        image = channel;
        if (closed) {
            channel.close();
        }
    }

    /**
     * Event loop, after the decision: from now on ticks {@code supervisor} every {@link #DECISION_TICK} and feeds it
     * (see the class description). {@code onSwitch} gets each decided switch on the loop; the supervisor is in the
     * new state already. A no-op after {@link #close()}.
     *
     * @param tcpFrameOutstanding whether a TCP frame waits for its {@code FrameAck}, read at every tick on the loop
     * @throws IllegalStateException when a supervisor is already attached
     */
    void supervise(TransportSupervisor supervisor, BooleanSupplier tcpFrameOutstanding,
                   Consumer<TransportSupervisor.Switch> onSwitch) {
        Objects.requireNonNull(supervisor, "supervisor");
        Objects.requireNonNull(tcpFrameOutstanding, "tcpFrameOutstanding");
        Objects.requireNonNull(onSwitch, "onSwitch");
        if (this.supervisor != null) {
            throw new IllegalStateException("a supervisor is already attached");
        }
        if (closed) {
            return;
        }
        this.supervisor = supervisor;
        this.tcpFrameOutstanding = tcpFrameOutstanding;
        this.onSwitch = onSwitch;
        if (udpGone) {
            supervisor.udpGone();
        }
        cancel(probeTimer); // the supervisor's probes replace the keepalive
        lastElicitingSentNanos = System.nanoTime();
        long tick = DECISION_TICK.toNanos();
        superviseTick = loop.scheduleAtFixedRate(this::superviseTick, tick, tick, TimeUnit.NANOSECONDS);
    }

    /**
     * Event loop: the {@code rectId} a new image channel of this session starts at - the last channel's
     * {@link UdpImageChannel#nextRectId()}, {@code 1} before the first.
     */
    long nextRectId() {
        return image == null ? 1 : image.nextRectId();
    }

    /** Event loop: an image-channel ACK newly acknowledged packets ({@link TransportSupervisor#onAckProgress}). */
    void ackProgress(long nowNanos, boolean tileAcked) {
        if (supervisor != null) {
            supervisor.onAckProgress(nowNanos, tileAcked);
        }
    }

    /** Event loop: an image-channel ACK reported a newly done rectangle ({@link TransportSupervisor#onRectDone}). */
    void rectDone(long nowNanos) {
        if (supervisor != null) {
            supervisor.onRectDone(nowNanos);
        }
    }

    /** Tests: whether the supervisor saw a rectangle done in the current UDP period. Event loop. */
    boolean udpWorked() {
        return supervisor != null && supervisor.doneThisPeriod();
    }

    /** Event loop: the image channel declared a {@code TILE} lost. */
    void tileLost(long nowNanos) {
        if (supervisor != null) {
            supervisor.onTileLost(nowNanos);
        }
    }

    /** Event loop: UDP I/O failed (e.g. the image channel gave up); with a supervisor in UDP a fall back to TCP. */
    void udpFailure() {
        if (supervisor != null) {
            supervisor.onUdpFailure(System.nanoTime());
        }
    }

    /**
     * Event loop: the agent's UDP socket died. A fall back to TCP (with a supervisor in UDP) and no return for the
     * rest of the session, also for a supervisor attached later.
     */
    void udpGone() {
        udpGone = true;
        if (supervisor != null) {
            supervisor.udpGone();
            supervisor.onUdpFailure(System.nanoTime());
        }
    }

    /**
     * Event loop: hands every later {@code INPUT} batch to {@code handler} with a callback that sends
     * {@code INPUT_ACK(highestApplied)} back over UDP; the callback may be called from any thread.
     */
    void onInput(BiConsumer<InputBatch.Batch, Consumer<Long>> handler) {
        inputHandler = Objects.requireNonNull(handler, "handler");
    }

    /**
     * Any thread: sends {@code INPUT_ACK(highestApplied)} (u64, big-endian) to the viewer; sealed on the loop, which
     * owns the peer. Dropped after {@link #close()}, before the viewer's first packet, or once the loop has stopped.
     */
    void sendInputAck(long highestApplied) {
        try {
            loop.execute(() -> {
                if (closed || viewer == null) {
                    return;
                }
                byte[] payload = ByteBuffer.allocate(Long.BYTES).putLong(highestApplied).array();
                endpoint.send(this, peer.seal(UdpPacket.Type.INPUT_ACK, payload), viewer);
            });
        } catch (RejectedExecutionException e) {
            LOG.log(Level.DEBUG, "Event loop stopped; dropping an input ack");
        }
    }

    /**
     * Event loop: sends an ack-eliciting datagram ({@code TILE} or probe of the image channel) sealed by
     * {@link #peer()} to the viewer's current address. Dropped after {@link #close()}, before the viewer's first
     * packet, or when this link is no longer attached to the endpoint.
     */
    void sendToViewer(byte[] wire) {
        if (closed || viewer == null) {
            return;
        }
        lastElicitingSentNanos = System.nanoTime();
        endpoint.send(this, wire, viewer);
    }

    /** Event loop: the viewer's current address, empty until its first authenticated packet. */
    Optional<InetSocketAddress> viewerAddress() {
        return Optional.ofNullable(viewer);
    }

    /** Event loop: round-trip time of the latest answered agent probe. */
    OptionalLong lastRttNanos() {
        return lastRttNanos < 0 ? OptionalLong.empty() : OptionalLong.of(lastRttNanos);
    }

    /**
     * Event loop: verifies one inbound datagram (signature, viewer direction, replay window); see
     * {@link UdpPeer#open}. Called by the endpoint before {@link #received}.
     */
    Optional<UdpPacket> open(ByteBuffer datagram) {
        return peer.open(datagram);
    }

    /**
     * Event loop, tests: whether a probe timer, the decision tick or the supervisor's tick is still scheduled (not
     * cancelled). After {@link #close()} always {@code false}.
     */
    boolean timersActive() {
        return live(decisionTick) || live(probeTimer) || live(superviseTick);
    }

    /** Event loop, tests: whether the probe timer is scheduled. */
    boolean probing() {
        return live(probeTimer);
    }

    private static boolean live(ScheduledFuture<?> f) {
        return f != null && !f.isDone();
    }

    /** Starts the startup timeout. Idempotent; a no-op after {@link #close()}. */
    void start() {
        if (!loop.inEventLoop()) {
            loop.submit(this::start).syncUninterruptibly();
            return;
        }
        if (started || closed) {
            return;
        }
        started = true;
        startup = new UdpStartup(nanoTime, startupTimeout);
        long tick = DECISION_TICK.toNanos();
        decisionTick = loop.scheduleAtFixedRate(this::checkDecision, tick, tick, TimeUnit.NANOSECONDS);
    }

    /** Cancels all timers; nothing fires afterwards. Idempotent, any thread. */
    void close() {
        if (!loop.inEventLoop()) {
            if (loop.isShuttingDown()) {
                return; // the loop's scheduled tasks die with it
            }
            loop.submit(this::close).syncUninterruptibly();
            return;
        }
        if (closed) {
            return;
        }
        closed = true;
        if (image != null) {
            image.close();
        }
        cancel(decisionTick); // kept (cancelled) rather than nulled, so timersActive() checks the real futures
        cancel(probeTimer);
        cancel(superviseTick);
    }

    /**
     * Event loop, called by the endpoint for a packet that already passed the MAC and the replay window.
     * Ignored before {@link #start()} and after {@link #close()}.
     */
    void received(UdpPacket p, InetSocketAddress sender) {
        if (!started || closed) {
            return;
        }
        if (p.number() > highestReceived) {
            highestReceived = p.number();
            boolean first = viewer == null;
            viewer = sender;
            if (first) {
                startProbing();
            }
        }
        switch (p.type()) {
            case PROBE -> {
                peer.answer(p).ifPresent(reply -> endpoint.send(this, reply, sender));
                if (supervisor != null && p.payload().length >= UdpPeer.FULL_PROBE_LENGTH) {
                    supervisor.onViewerFullProbe(System.nanoTime()); // the viewer -> agent leg carries full datagrams
                }
            }
            // Empty unless it echoes one of our probes: anything else proves nothing about the agent -> viewer leg.
            case PROBE_REPLY -> {
                peer.rttOf(p, System.nanoTime()).ifPresent(this::roundTrip);
                if (image != null) {
                    image.onPacket(p);
                }
            }
            case ACK -> {
                if (image != null) {
                    image.onPacket(p); // otherwise (TCP picture) the viewer's ACKs of our probes are of no use
                }
            }
            case INPUT -> input(p);
            default -> {
            }
        }
    }

    private void input(UdpPacket p) {
        Optional<InputBatch.Batch> batch = InputBatch.decode(p.payload());
        if (batch.isEmpty()) {
            malformedInputs++;
            LOG.log(Level.DEBUG, "Ignoring malformed INPUT packet {0} ({1} so far)", p.number(), malformedInputs);
            return;
        }
        if (inputHandler != null) {
            inputHandler.accept(batch.get(), this::sendInputAck);
        }
    }

    private void roundTrip(long rttNanos) {
        lastRttNanos = rttNanos;
        if (supervisor != null) {
            supervisor.onRoundTrip(System.nanoTime());
        }
        startup.roundTripSucceeded();
        checkDecision();
    }

    private void startProbing() {
        sendProbe();
        if (supervisor == null) { // a supervisor's tick paces the probes itself
            scheduleProbes(decided ? UdpPeer.PROBE_SLOW : UdpPeer.PROBE_FAST);
        }
    }

    private void scheduleProbes(Duration interval) {
        cancel(probeTimer);
        long nanos = interval.toNanos();
        probeTimer = loop.scheduleAtFixedRate(this::sendProbe, nanos, nanos, TimeUnit.NANOSECONDS);
    }

    private void sendProbe() {
        if (closed || viewer == null) {
            return;
        }
        try {
            long now = System.nanoTime();
            boolean full = supervisor != null && supervisor.probesFullSize();
            endpoint.send(this, full ? peer.probe(now, UdpPeer.FULL_PROBE_LENGTH) : peer.probe(now), viewer);
            lastElicitingSentNanos = now;
            if (supervisor != null) {
                supervisor.onProbeSent(now);
            }
        } catch (RuntimeException e) { // a throw would silently cancel the periodic task
            LOG.log(Level.WARNING, "Sending a UDP probe failed", e);
        }
    }

    /** Event loop, every {@link #DECISION_TICK} once supervised: probes after silence, then ticks the supervisor. */
    private void superviseTick() {
        if (closed) {
            return;
        }
        try {
            long now = System.nanoTime();
            if (viewer != null && !udpGone && now - lastElicitingSentNanos >= supervisor.probeIntervalNanos()) {
                sendProbe();
                now = System.nanoTime();
            }
            boolean tilesInFlight = image != null && image.tilesInFlight();
            boolean blackhole = image != null && image.fullSizeBlackhole(now, supervisor.stallNanos());
            Optional<TransportSupervisor.Switch> decided =
                    supervisor.tick(now, tilesInFlight, tcpFrameOutstanding.getAsBoolean(), blackhole);
            decided.ifPresent(onSwitch);
            tickFailures = 0;
        } catch (RuntimeException e) { // a throw would silently cancel the periodic task
            LOG.log(++tickFailures == 1 ? Level.WARNING : Level.DEBUG, "Supervising the UDP transport failed", e);
        }
    }

    private void checkDecision() {
        if (decided || closed || startup == null) {
            return;
        }
        try {
            Optional<TransportState.Mode> outcome = startup.outcome();
            if (outcome.isEmpty()) {
                return;
            }
            decided = true;
            cancel(decisionTick);
            decisionTick = null;
            if (probeTimer != null) {
                scheduleProbes(UdpPeer.PROBE_SLOW);
            }
            onDecided.accept(outcome.get());
        } catch (RuntimeException e) { // a throw would silently cancel the periodic task
            LOG.log(Level.WARNING, "UDP startup decision failed", e);
        }
    }

    private static void cancel(ScheduledFuture<?> f) {
        if (f != null) {
            f.cancel(false);
        }
    }
}
