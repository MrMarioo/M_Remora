package pl.mtech.mremora.agent;

import java.util.Objects;
import java.util.Optional;
import pl.mtech.mremora.protocol.StreamConfig;

/**
 * Decides, for the whole v3 session, whether the picture goes over UDP or TCP: falls back to TCP when UDP stops
 * making progress and returns when full-size probes prove the path again. A pure state machine: no I/O, no
 * threads; time only from the {@code now} parameters ({@link System#nanoTime()}), compared overflow-safe.
 * Not thread-safe (the agent's event loop).
 *
 * <p><b>Progress in {@link State#UDP}</b> resets the stall clock; {@link SupervisorTimings#stall()} without it means
 * {@link State#TCP_FALLBACK}. "TILEs in flight" is the flag of the latest {@link #tick}: {@code TILE} packets only –
 * probes never count as in flight here, so a probe's own flight cannot hide its reply.
 * <ul>
 *   <li>an ACK that reports a newly <i>done</i> rectangle ({@link #onRectDone}: the viewer applied it; a dropped one
 *       never counts);</li>
 *   <li>an ACK that newly acknowledged at least one {@code TILE} packet, but only while no {@code TILE} was declared
 *       lost since the last done rectangle (a done one at the same instant wins). On a path that drops only large
 *       datagrams the short last fragment of each rectangle still gets through: its acks alone must not hide that
 *       the viewer never completes a rectangle. A slow viewer on a clean path (acks, no losses, rects refused) never
 *       falls;</li>
 *   <li><i>idle progress</i> while no TILE is in flight: an ACK of a probe only, or a round trip of an agent probe.
 *       A probe of the viewer is never progress (it proves only the viewer → agent direction);</li>
 *   <li>TILEs appearing in flight after a tick without any: the clock starts at that tick.</li>
 * </ul>
 * While a {@code TILE} loss is <i>pending</i> (declared after the last done rectangle; a done one at the same instant
 * – the same ACK – wins, in either call order), the restart does not apply and idle progress counts
 * only once no TILE has been in flight for a full {@link SupervisorTimings#udpProbe()} interval; that idle progress
 * also clears the loss. So a path that drops only full datagrams (lost TILEs are re-sent at once, in flight again)
 * cannot live on small probes, while a loss superseded by a newer version (not re-sent) on a still screen recovers
 * on probes. A loss at the same instant as idle progress takes that progress back (order-independent for one ACK).
 * An I/O failure ({@link #onUdpFailure}) falls back at once.
 *
 * <p><b>Full-size black hole</b>: progress elsewhere (small rectangles completing, probes after a quiet spell) must
 * not hide a path that never carries a full-size datagram. The tick gets the UDP sender's verdict
 * ({@code UdpImageSender.fullSizeBlackhole}: full-size {@code TILE}s leaving, at least 16 of them lost since the last
 * acknowledged one, and that ack a stall old); in {@link State#UDP} a yes falls back whatever else makes progress.
 *
 * <p><b>Return from {@code TCP_*}</b>: a <i>round</i> is a reply to the agent's (full-size) probe; it succeeds when the
 * viewer's last full probe (in this TCP period) arrived at most 1.5 × {@link SupervisorTimings#tcpProbe()} before
 * the reply – a window, not "since the previous round", so both sides' equal probe periods with jitter in phase do
 * not break the streak. Otherwise it resets the count, as does an agent probe sent while the previous one is
 * unanswered. After {@link SupervisorTimings#returnRounds()} successful rounds
 * in a row, once the return interval since the last switch has elapsed and no TCP frame waits for its
 * {@code FrameAck}, the supervisor switches to {@link State#UDP}.
 *
 * <p><b>Back-off</b>: the return interval starts at {@link SupervisorTimings#minReturn()}; a fall within
 * {@link SupervisorTimings#unstable()} of a return doubles it (at most {@link SupervisorTimings#maxReturn()}),
 * any other fall resets it. Falling back is never delayed.
 *
 * <p><b>A UDP period that never worked</b>: a fall before any rectangle of the period was done (applied by the
 * viewer) goes back to the TCP state before the return ({@link State#TCP_START} keeps full resolution), or - for the
 * initial period of the session - to {@link State#TCP_START} - UDP was not shown to work, so it does not degrade the picture. The back-off applies as to any fall
 * (flap protection is independent of the resolution rule).
 */
public final class TransportSupervisor {

    /** Stream limit while in {@link State#TCP_FALLBACK}: the network is in trouble, so less data. */
    static final StreamConfig FALLBACK_CAP = new StreamConfig(1280, 720);

    /** Where the picture goes. */
    public enum State {
        /** Over UDP. */
        UDP,
        /** Over TCP after UDP failed mid-session; reduced resolution ({@link #FALLBACK_CAP}). */
        TCP_FALLBACK,
        /** Over TCP because UDP did not work from the start (no rect done, nor in any return since); full resolution. */
        TCP_START
    }

    /**
     * A decided switch: the supervisor is already in {@code to}.
     *
     * @param nowNanos when it was decided ({@link System#nanoTime()})
     */
    public record Switch(State to, long nowNanos) {
        public Switch {
            Objects.requireNonNull(to, "to");
        }
    }

    private final long stallNanos;
    private final long udpProbeNanos;
    private final long tcpProbeNanos;
    private final int returnRounds;
    private final long minReturnNanos;
    private final long maxReturnNanos;
    private final long unstableNanos;
    /** A round counts only if the viewer's last full probe is at most this old (1.5 × tcpProbe). */
    private final long viewerProbeWindowNanos;

    private State state;
    private long lastSwitchNanos;
    private long returnIntervalNanos;
    /** Whether returns are allowed at all; false after {@link #udpGone()}. */
    private boolean udpAvailable = true;
    /** A fall decided outside {@link #tick} (I/O failure), handed out by the next tick. */
    private Switch pendingSwitch;

    // UDP progress
    private long lastProgressNanos;
    /** Idle progress granted at {@link #idleProgressNanos}; {@link #beforeIdleProgressNanos} undoes it. */
    private boolean idleProgressGranted;
    private long idleProgressNanos;
    private long beforeIdleProgressNanos;
    private boolean tileLossSeen;
    private long lastTileLossNanos;
    private boolean doneSeen;
    private long lastDoneNanos;
    /** Any TILE loss since the session began; unlike {@link #tileLossSeen} never cleared by idle progress. */
    private boolean anyTileLossSeen;
    private long lastAnyTileLossNanos;
    private boolean tilesInFlightAtLastTick;
    /** The tick that first saw no TILE in flight (valid while {@link #tilesInFlightAtLastTick} is false). */
    private long quietSinceNanos;
    /** Whether this UDP period began with a return (the initial UDP never doubles the back-off). */
    private boolean udpByReturn;
    /** Whether a rectangle was done in the current UDP period. */
    private boolean doneThisPeriod;

    // TCP rounds
    private int rounds;
    private boolean probeOutstanding;
    private boolean viewerProbeSeen;
    private long lastViewerProbeNanos;

    /** The TCP side of the last return, restored by {@link #returnAborted}. */
    private record BeforeReturn(State state, long lastSwitchNanos, int rounds, boolean udpByReturn) {}

    private BeforeReturn beforeReturn;

    /**
     * @param initial  {@link State#UDP} or {@link State#TCP_START}, per the session's {@code UdpStartup} outcome
     * @param nowNanos the start; the first stall window and return interval count from here
     */
    TransportSupervisor(State initial, SupervisorTimings timings, long nowNanos) {
        this.state = Objects.requireNonNull(initial, "initial");
        Objects.requireNonNull(timings, "timings");
        if (initial == State.TCP_FALLBACK) {
            throw new IllegalArgumentException("A session starts in UDP or TCP_START, not " + initial);
        }
        this.stallNanos = timings.stall().toNanos();
        this.udpProbeNanos = timings.udpProbe().toNanos();
        this.tcpProbeNanos = timings.tcpProbe().toNanos();
        this.returnRounds = timings.returnRounds();
        this.minReturnNanos = timings.minReturn().toNanos();
        this.maxReturnNanos = timings.maxReturn().toNanos();
        this.unstableNanos = timings.unstable().toNanos();
        this.viewerProbeWindowNanos = tcpProbeNanos + tcpProbeNanos / 2;
        this.returnIntervalNanos = minReturnNanos;
        this.lastSwitchNanos = nowNanos;
        this.lastProgressNanos = nowNanos;
        this.quietSinceNanos = nowNanos;
    }

    /** UDP I/O failed: in {@link State#UDP} a fall at once (the next {@link #tick} returns its {@link Switch}). */
    void onUdpFailure(long now) {
        if (state == State.UDP) {
            pendingSwitch = fall(now);
        } else {
            rounds = 0;
        }
    }

    /**
     * The agent's UDP socket is gone for good: no return to UDP for the rest of the session. Does not fall back by
     * itself; the caller also reports {@link #onUdpFailure}.
     */
    void udpGone() {
        udpAvailable = false;
    }

    /** A {@code TILE} packet was declared lost. */
    void onTileLost(long now) {
        if (state != State.UDP) {
            return;
        }
        if (idleProgressGranted && idleProgressNanos == now) {
            lastProgressNanos = beforeIdleProgressNanos;
        }
        idleProgressGranted = false;
        tileLossSeen = true;
        lastTileLossNanos = now;
        anyTileLossSeen = true;
        lastAnyTileLossNanos = now;
    }

    /**
     * An ACK newly acknowledged packets.
     *
     * @param tileAcked at least one {@code TILE} among them; {@code false}: only a probe
     */
    void onAckProgress(long now, boolean tileAcked) {
        if (state != State.UDP) {
            return;
        }
        if (tileAcked) {
            if (!lossSinceDone()) {
                progress(now);
            }
        } else {
            idleProgress(now);
        }
    }

    /**
     * An ACK reported a rectangle newly done (the viewer applied it; a dropped one is not done). Always progress in
     * {@link State#UDP}, and it clears every {@code TILE} loss declared up to {@code now}. Report it after the ACK's
     * {@link #onAckProgress} and before its losses.
     */
    void onRectDone(long now) {
        if (state != State.UDP) {
            return;
        }
        progress(now);
        doneSeen = true;
        lastDoneNanos = now;
        doneThisPeriod = true;
    }

    /** The agent sent a probe (in {@code TCP_*} a full-size one). */
    void onProbeSent(long now) {
        if (state == State.UDP) {
            return;
        }
        if (probeOutstanding) {
            rounds = 0;
        }
        probeOutstanding = true;
    }

    /** A reply to the agent's own probe arrived. */
    void onRoundTrip(long now) {
        if (state == State.UDP) {
            idleProgress(now);
            return;
        }
        if (!probeOutstanding) {
            return;
        }
        probeOutstanding = false;
        boolean viewerRecent = viewerProbeSeen && now - lastViewerProbeNanos <= viewerProbeWindowNanos;
        rounds = viewerRecent ? rounds + 1 : 0;
    }

    /** A full-size probe of the viewer arrived (in {@link State#UDP} meaningless: it is no progress). */
    void onViewerFullProbe(long now) {
        if (state != State.UDP) {
            viewerProbeSeen = true;
            lastViewerProbeNanos = now;
        }
    }

    /**
     * The last return could not be carried out (a TCP frame still waited for its ack): back to the exact TCP state
     * before it, keeping the rounds, so the next {@link #tick} retries. Not a return for the back-off. Ignored
     * unless the supervisor is in a UDP period that began with a return.
     */
    void returnAborted(long now) {
        if (state != State.UDP || beforeReturn == null) {
            return;
        }
        state = beforeReturn.state();
        lastSwitchNanos = beforeReturn.lastSwitchNanos();
        udpByReturn = beforeReturn.udpByReturn();
        clearRoundState();
        rounds = beforeReturn.rounds();
        beforeReturn = null;
    }

    /**
     * Applies the rules at {@code now}; events at the same instant are reported before the tick.
     *
     * @param tilesInFlight        whether the UDP sender has {@code TILE} packets in flight (probes excluded)
     * @param tcpFrameOutstanding  whether a TCP frame waits for its {@code FrameAck} (blocks a return)
     * @return the switch decided now (or a pending fall from {@link #onUdpFailure}); {@link #state()} already changed
     */
    Optional<Switch> tick(long now, boolean tilesInFlight, boolean tcpFrameOutstanding) {
        return tick(now, tilesInFlight, tcpFrameOutstanding, false);
    }

    /**
     * Like {@link #tick(long, boolean, boolean)}, with the UDP sender's full-size black-hole verdict.
     *
     * @param fullSizeBlackhole {@code UdpImageSender.fullSizeBlackhole(now, stall)}; in {@link State#UDP} a yes falls
     *                          back whatever else makes progress
     */
    Optional<Switch> tick(long now, boolean tilesInFlight, boolean tcpFrameOutstanding, boolean fullSizeBlackhole) {
        if (pendingSwitch != null) {
            Switch s = pendingSwitch;
            pendingSwitch = null;
            return Optional.of(s);
        }
        if (state == State.UDP) {
            if (tilesInFlight && !tilesInFlightAtLastTick && !tileLossPending()) {
                progress(now);
            }
            if (!tilesInFlight && tilesInFlightAtLastTick) {
                quietSinceNanos = now;
            }
            tilesInFlightAtLastTick = tilesInFlight;
            if (fullSizeBlackhole) {
                return Optional.of(fall(now)); // full-size datagrams never arrive, whatever else progresses
            }
            if (now - lastProgressNanos >= stallNanos) {
                return Optional.of(fall(now));
            }
            return Optional.empty();
        }
        if (udpAvailable && rounds >= returnRounds && now - lastSwitchNanos >= returnIntervalNanos
                && !tcpFrameOutstanding) {
            return Optional.of(returnToUdp(now));
        }
        return Optional.empty();
    }

    /** {@link SupervisorTimings#stall()} in nanoseconds (the sender's black-hole rule uses the same window). */
    long stallNanos() {
        return stallNanos;
    }

    State state() {
        return state;
    }

    /** Tests: whether a rectangle was done in the current UDP period, i.e. UDP has worked (see {@link #fall}). */
    boolean doneThisPeriod() {
        return doneThisPeriod;
    }

    /** The agent's stream limit: {@link #FALLBACK_CAP} in {@link State#TCP_FALLBACK}, otherwise none. */
    StreamConfig cap() {
        return state == State.TCP_FALLBACK ? FALLBACK_CAP : StreamConfig.FULL_RESOLUTION;
    }

    /** How often the agent probes: {@link SupervisorTimings#udpProbe()} in UDP, {@link SupervisorTimings#tcpProbe()} in
     * TCP. */
    long probeIntervalNanos() {
        return state == State.UDP ? udpProbeNanos : tcpProbeNanos;
    }

    /** Whether the agent's probes are full-size (in {@code TCP_*}: the return test). */
    boolean probesFullSize() {
        return state != State.UDP;
    }

    private void progress(long now) {
        lastProgressNanos = now;
        idleProgressGranted = false;
    }

    /** A probe ack or an agent probe round trip: progress only while no TILE is in flight (see the class). */
    private void idleProgress(long now) {
        if (tilesInFlightAtLastTick) {
            return;
        }
        if (tileLossPending()) {
            if (now - quietSinceNanos < udpProbeNanos) {
                return;
            }
            tileLossSeen = false;
        }
        // A second idle progress at the same instant (probe ack + round trip) keeps the first one's undo point.
        long before = idleProgressGranted && idleProgressNanos == now ? beforeIdleProgressNanos : lastProgressNanos;
        progress(now);
        idleProgressGranted = true;
        idleProgressNanos = now;
        beforeIdleProgressNanos = before;
    }

    /** A {@code TILE} was declared lost after the last {@code TILE} ack (one at the same instant wins). */
    private boolean tileLossPending() {
        return tileLossSeen && !(doneSeen && lastDoneNanos - lastTileLossNanos >= 0);
    }

    /** A {@code TILE} was declared lost after the last done rectangle (one at the same instant wins); idle progress
     * does not clear it. */
    private boolean lossSinceDone() {
        return anyTileLossSeen && !(doneSeen && lastDoneNanos - lastAnyTileLossNanos >= 0);
    }

    private Switch fall(long now) {
        boolean unstableReturn = udpByReturn && now - lastSwitchNanos < unstableNanos;
        returnIntervalNanos = unstableReturn ? Math.min(returnIntervalNanos * 2, maxReturnNanos) : minReturnNanos;
        // UDP never worked in this period (no rect done): no reason to degrade the picture. After a return: back to the
        // TCP state before it; the initial period (UDP never worked at all): TCP_START, full resolution like v2.
        State to;
        if (doneThisPeriod) {
            to = State.TCP_FALLBACK;
        } else if (udpByReturn && beforeReturn != null) {
            to = beforeReturn.state();
        } else {
            to = udpByReturn ? State.TCP_FALLBACK : State.TCP_START;
        }
        beforeReturn = null;
        return switchTo(to, now);
    }

    private Switch returnToUdp(long now) {
        beforeReturn = new BeforeReturn(state, lastSwitchNanos, rounds, udpByReturn);
        udpByReturn = true;
        doneThisPeriod = false;
        lastProgressNanos = now;
        idleProgressGranted = false;
        tileLossSeen = false;
        anyTileLossSeen = false;
        tilesInFlightAtLastTick = false;
        quietSinceNanos = now;
        return switchTo(State.UDP, now);
    }

    private Switch switchTo(State to, long now) {
        state = to;
        lastSwitchNanos = now;
        clearRoundState();
        return new Switch(to, now);
    }

    private void clearRoundState() {
        rounds = 0;
        probeOutstanding = false;
        viewerProbeSeen = false;
    }
}
