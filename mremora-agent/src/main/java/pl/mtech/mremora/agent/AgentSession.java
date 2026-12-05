package pl.mtech.mremora.agent;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import pl.mtech.mremora.protocol.Bye;
import pl.mtech.mremora.protocol.FrameAck;
import pl.mtech.mremora.protocol.FrameUpdate;
import pl.mtech.mremora.protocol.InputAck;
import pl.mtech.mremora.protocol.InputEvents;
import pl.mtech.mremora.protocol.Message;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.MouseMove;
import pl.mtech.mremora.protocol.MouseWheel;
import pl.mtech.mremora.protocol.StreamConfig;
import pl.mtech.mremora.protocol.TileUpdate;
import pl.mtech.mremora.protocol.TransportState;
import pl.mtech.mremora.protocol.input.InputSequencer;
import pl.mtech.mremora.protocol.input.NumberedInput;

/**
 * The live remote session on one authenticated channel: streams frames, feeds mouse input to a dedicated thread
 * and ends exactly once, whatever the reason.
 *
 * <p>Protocol v1 streams whole JPEG frames through a one-frame slot. Protocol v2 streams changed tiles, with at
 * most one frame waiting for the viewer's {@code FrameAck} ({@link AckGate}); {@code StreamConfig} resizes the
 * stream from the next frame on. Protocol v3 starts only after the UDP probe phase: over TCP like v2
 * ({@link #announceAndStart}), or over UDP ({@link #announceAndStartUdp}), where a {@link UdpCaptureLoop} hands each
 * capture to a {@link UdpImageChannel} and the UDP sender's gate replaces the {@code FrameAck}. A live v3 session
 * changes its picture's transport through {@link #switchTransport} (decided by the {@link TransportSupervisor}).
 *
 * <p>Input: v1/v2 take {@code MouseMove}/{@code MouseButton}/{@code MouseWheel}. v3 takes only numbered batches -
 * {@code InputEvents} over TCP and {@code INPUT} packets over UDP, both through {@link #acceptInput} into one
 * {@link InputSequencer}, so an event repeated on both channels is applied once; each batch is acknowledged on the
 * channel it arrived on. Legacy mouse messages in a v3 session are a protocol error.
 *
 * <p>Threads: a capture thread fills the slot (v1) or hands each frame's parts over (v2, v3); the channel's event
 * loop writes frames and owns all mutable state; a single input thread owns the v3 sequencer, injects mouse events
 * and, last, releases held buttons; in v2 and v3 a prefetch thread ({@link PrefetchingCapturer}) grabs the next
 * screen image while the capture thread encodes the previous one; in v3 a single transport thread stops the capture
 * thread of a switch (it may wait for it, the event loop never does).
 */
final class AgentSession extends ChannelInboundHandlerAdapter {

    /** Log-only reason: the connection failed or closed, so no {@code Bye} can be sent. */
    private static final String CONNECTION_LOST = "connection lost";
    /** Log-only reason: the viewer said {@code Bye}, which is not answered. */
    private static final String CLOSED_BY_VIEWER = "closed by viewer";

    /** How long a switch waits for the capture thread to stop before the session fails. */
    static final Duration CAPTURE_STOP_TIMEOUT = Duration.ofSeconds(2);

    /** The oldest screen image the prefetch hands out, counted from the end of its grab. */
    static final Duration PREFETCH_MAX_AGE = Duration.ofMillis(50);

    /** How long a final {@code Bye} may take to flush before the channel is closed anyway. */
    private static final Duration BYE_FLUSH_TIMEOUT = Duration.ofSeconds(2);

    private static final Logger LOG = System.getLogger(AgentSession.class.getName());

    private final Channel channel;
    private final Runnable onEnded;
    private final Runnable onEnd;
    /** Run on the event loop for each {@code InputEvents} batch accepted over TCP (v3); counters of the server. */
    private final Runnable onTcpInputBatch;
    private final BlockingQueue<FrameUpdate> slot = new ArrayBlockingQueue<>(1);
    /** v2 and v3 (tile stream), otherwise {@code null}. */
    private final AckGate gate;
    /** v2 and v3 (tile stream), otherwise {@code null}. */
    private final TileFrameEncoder tileEncoder;
    /** v2 and v3 (tile stream), otherwise {@code null}: grabs the next screen image while the previous is encoded. */
    private final PrefetchingCapturer prefetch;
    private final Duration captureInterval;
    /**
     * Written on the event loop only (replaced by {@link #announceAndStartUdp} before it starts and by each transport
     * switch); volatile for the transport thread, which stops the current one.
     */
    private volatile Thread captureThread;
    /** The picture over UDP (v3 decided UDP), otherwise {@code null}. Event loop. */
    private UdpImageChannel udpImage;
    /** The agent's stream limit of the current picture ({@link TileFrameEncoder#capStream}). Event loop. */
    private StreamConfig streamCap = StreamConfig.FULL_RESOLUTION;
    private final InputDispatcher dispatcher;
    /** v3 only, otherwise {@code null}. Input thread. */
    private final InputSequencer sequencer;
    private final ExecutorService inputExecutor =
            Executors.newSingleThreadExecutor(r -> Thread.ofPlatform().name("mremora-input").unstarted(r));
    /** v3 only, otherwise {@code null}: stops the capture loop of a transport switch. Shut down at the end. */
    private final ExecutorService transportExecutor;

    /** Set by {@link #end} before the final release is queued: input still queued is dropped, not injected. */
    private volatile boolean inputClosed;

    // Event-loop state.
    private boolean frameInFlight;
    private boolean ended;
    private boolean started;

    /**
     * @param protocolVersion the negotiated version, {@code 1..3}
     * @param onEnd           run on the event loop the moment the session ends, before buttons are released
     *                        (e.g. to stop the session's UDP link at once); at most once
     * @param onEnded         run on the event loop once the session has ended and held buttons were released
     * @param onTcpInputBatch run on the event loop for every {@code InputEvents} batch the live v3 session accepts
     *                        over TCP (diagnostics and tests)
     */
    AgentSession(Channel channel, ScreenCapturer capturer, InputInjector injector, int maxFps, int protocolVersion,
            Runnable onEnd, Runnable onEnded, Runnable onTcpInputBatch) {
        this.channel = Objects.requireNonNull(channel, "channel");
        this.onEnd = Objects.requireNonNull(onEnd, "onEnd");
        this.onEnded = Objects.requireNonNull(onEnded, "onEnded");
        this.onTcpInputBatch = Objects.requireNonNull(onTcpInputBatch, "onTcpInputBatch");
        this.dispatcher = new InputDispatcher(injector);
        this.sequencer = protocolVersion >= 3 ? new InputSequencer() : null;
        this.transportExecutor = protocolVersion >= 3 ? Executors.newSingleThreadExecutor(
                r -> Thread.ofPlatform().name("mremora-transport").daemon(true).unstarted(r)) : null;
        Duration interval = Duration.ofMillis(1000 / maxFps);
        this.captureInterval = interval;
        Runnable loop = switch (protocolVersion) {
            case 1 -> {
                this.gate = null;
                this.tileEncoder = null;
                this.prefetch = null;
                var producer = new FrameProducer(capturer, new JpegFrameEncoder(JpegFrameEncoder.DEFAULT_QUALITY));
                yield new CaptureLoop(producer::next, slot, this::frameReady, this::captureFailed, interval);
            }
            case 2, 3 -> {
                this.gate = new AckGate();
                var timings = new CaptureTimings(line -> LOG.log(Level.INFO, line));
                this.prefetch = new PrefetchingCapturer(capturer, PREFETCH_MAX_AGE, System::nanoTime, timings::grabbed);
                this.tileEncoder = new TileFrameEncoder(prefetch, timings);
                yield new TileCaptureLoop(tileEncoder::next, gate, this::tilesReady, this::captureFailed, interval,
                        tileEncoder.timings());
            }
            default -> throw new IllegalArgumentException("Unsupported protocol version " + protocolVersion);
        };
        this.captureThread = captureThread(loop);
    }

    private static Thread captureThread(Runnable loop) {
        return Thread.ofPlatform().name("mremora-capture").daemon(true).unstarted(loop);
    }

    Channel channel() {
        return channel;
    }

    /** Event loop: starts capturing. Call after the handler is in the pipeline. A no-op once ended or started. */
    void start() {
        if (ended || started) {
            return;
        }
        started = true;
        captureThread.start();
    }

    /**
     * Event loop: sends {@code first} (v3: the {@code TransportState}), then starts capturing, so no frame can
     * overtake it. A no-op once the session has ended.
     */
    void announceAndStart(Message first) {
        if (ended) {
            return;
        }
        channel.writeAndFlush(first).addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                LOG.log(Level.DEBUG, "Writing {0} failed: {1}", first, String.valueOf(f.cause()));
                end(CONNECTION_LOST, false);
            }
        });
        start();
    }

    /**
     * Event loop, v3 only: the picture goes over UDP through {@code image}. Sends
     * {@code TransportState(UDP, epoch)} (the encoder's epoch, 0 before the first capture), then starts a
     * {@link UdpCaptureLoop}. A no-op (closing {@code image}) once the session has ended or capturing started.
     */
    void announceAndStartUdp(UdpImageChannel image) {
        Objects.requireNonNull(image, "image");
        if (ended || started || tileEncoder == null) {
            image.close();
            return;
        }
        udpImage = image;
        captureThread = captureThread(new UdpCaptureLoop(tileEncoder::nextForUdp, image, this::captureFailed,
                captureInterval, tileEncoder.timings()));
        announceAndStart(new TransportState(TransportState.Mode.UDP, tileEncoder.epoch()));
    }

    /** Event loop: whether a TCP frame waits for its {@code FrameAck} (blocks a return to UDP). */
    boolean tcpFrameOutstanding() {
        return gate != null && !gate.idle();
    }

    /** How a {@link #switchTransport} ended; reported on the event loop. */
    enum SwitchOutcome {
        /** The picture moved; {@code TransportState} was sent. */
        DONE,
        /** A return to UDP was cancelled: a TCP frame still waited for its {@code FrameAck}; the TCP loop goes on. */
        ABORTED,
        /** The picture already was in the target mode with the target cap (e.g. a fall behind an aborted return). */
        UNCHANGED,
        /** Nothing happened: the session ended or failed meanwhile. */
        FAILED
    }

    /** Builds the UDP picture of a return; called on the transport thread, hops to the link's loop itself. */
    interface UdpPicture {
        UdpImageChannel open() throws Exception;
    }

    /**
     * Event loop, v3: moves the picture to {@code to} with the agent's stream limit {@code cap}, decided by the
     * transport supervisor. Each switch runs whole on the transport thread, one after another:
     * <ol>
     *   <li>the current capture loop is stopped (interrupt, then at most {@link #CAPTURE_STOP_TIMEOUT}; longer ends
     *       the session with {@code AGENT_ERROR});</li>
     *   <li>to UDP: {@code gate.awaitIdle(}{@link #CAPTURE_STOP_TIMEOUT}{@code )}; a TCP frame still waiting for its
     *       {@code FrameAck} cancels the return ({@link SwitchOutcome#ABORTED}, the TCP loop runs again) - otherwise
     *       {@code udp} opens a new {@link UdpImageChannel};</li>
     *   <li>on the event loop: {@code capStream(cap)}, a new epoch {@code e}, {@code TransportState(mode, e, ...)}
     *       over TCP (to TCP: {@code udpFailed}, and {@code reduced} when the cap shrinks the picture below the
     *       viewer's {@code StreamConfig}), the old UDP channel closed, and a new {@link TileCaptureLoop} (behind the {@link AckGate}) or
     *       {@link UdpCaptureLoop} started.</li>
     * </ol>
     * A switch to the mode and cap the picture already has changes nothing ({@link SwitchOutcome#UNCHANGED}).
     *
     * @param udp  opens the new UDP picture; required for {@link TransportSupervisor.State#UDP}, ignored otherwise
     * @param done gets the outcome on the event loop (not at all once the loop has stopped)
     */
    void switchTransport(TransportSupervisor.State to, StreamConfig cap, UdpPicture udp,
                         Consumer<SwitchOutcome> done) {
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(cap, "cap");
        Objects.requireNonNull(done, "done");
        if (to == TransportSupervisor.State.UDP) {
            Objects.requireNonNull(udp, "udp");
        }
        if (ended || transportExecutor == null || tileEncoder == null) {
            done.accept(SwitchOutcome.FAILED);
            return;
        }
        try {
            transportExecutor.execute(
                    () -> report(done, runSwitch(to == TransportSupervisor.State.UDP, cap, udp, done)));
        } catch (RejectedExecutionException e) {
            LOG.log(Level.DEBUG, "Session ended; dropping a transport switch");
            done.accept(SwitchOutcome.FAILED);
        }
    }

    /** The picture as the event loop sees it at the start of a switch. */
    private record Picture(Thread thread, boolean udp, StreamConfig cap) {}

    /**
     * Transport thread: one whole switch; see {@link #switchTransport}.
     *
     * @return the outcome to report, {@code null} when {@code done} already got {@link SwitchOutcome#DONE}
     */
    private SwitchOutcome runSwitch(boolean toUdp, StreamConfig cap, UdpPicture udp, Consumer<SwitchOutcome> done) {
        try {
            Picture now = onLoopAndWait(() -> ended ? null : new Picture(captureThread, udpImage != null, streamCap));
            if (now == null) {
                return SwitchOutcome.FAILED;
            }
            if (now.udp() == toUdp && now.cap().equals(cap)) {
                return SwitchOutcome.UNCHANGED;
            }
            if (!stop(now.thread())) {
                return SwitchOutcome.FAILED;
            }
            UdpImageChannel image = null;
            if (toUdp) {
                if (!gate.awaitIdle(CAPTURE_STOP_TIMEOUT)) {
                    LOG.log(Level.DEBUG, "Return to UDP cancelled: a TCP frame still waits for its ack");
                    onLoopAndWait(() -> restartTcpLoop(now.thread()));
                    return SwitchOutcome.ABORTED;
                }
                image = udp.open();
            }
            UdpImageChannel opened = image;
            Boolean started = onLoopAndWait(() -> startPicture(now.thread(), cap, opened, done));
            if (!Boolean.TRUE.equals(started)) {
                if (opened != null) {
                    opened.close();
                }
                return SwitchOutcome.FAILED;
            }
            return null; // reported by startPicture, before the TransportState went out
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // the session ends (shutdownNow)
            return SwitchOutcome.FAILED;
        } catch (Exception e) {
            LOG.log(Level.ERROR, "Switching the picture's transport failed", e);
            onLoop(() -> end(AgentServer.AGENT_ERROR));
            return SwitchOutcome.FAILED;
        }
    }

    /** Transport thread: interrupts {@code old} and waits for it; ends the session if it does not stop in time. */
    private boolean stop(Thread old) throws InterruptedException {
        old.interrupt();
        old.join(CAPTURE_STOP_TIMEOUT.toMillis());
        if (old.isAlive()) {
            LOG.log(Level.ERROR, "The capture thread did not stop within {0} ms for a transport switch",
                    CAPTURE_STOP_TIMEOUT.toMillis());
            onLoop(() -> end(AgentServer.AGENT_ERROR));
            return false;
        }
        return true;
    }

    /** Event loop: after a cancelled return the TCP picture goes on as before (same epoch, same cap). */
    private Void restartTcpLoop(Thread stopped) {
        if (!ended && captureThread == stopped) {
            captureThread = captureThread(newTcpLoop());
            captureThread.start();
        }
        return null;
    }

    /**
     * Event loop: the capture thread {@code stopped} is gone; the picture continues over UDP through {@code image},
     * or over TCP when {@code image} is {@code null}.
     *
     * {@code done} gets {@link SwitchOutcome#DONE} before the {@code TransportState} is written, so whoever sees the
     * announcement also sees the switch recorded.
     *
     * @return whether it started (not when the session ended meanwhile or the epochs are exhausted)
     */
    private Boolean startPicture(Thread stopped, StreamConfig cap, UdpImageChannel image,
                                 Consumer<SwitchOutcome> done) {
        if (ended || captureThread != stopped) {
            return false;
        }
        TransportState announce;
        try {
            tileEncoder.capStream(cap);
            // A switch to TCP is always a fall from UDP (udpFailed). "reduced" is decided now: a later StreamConfig of
            // the viewer that would flip it is not re-announced (the label keeps this value).
            boolean tcp = image == null;
            announce = new TransportState(tcp ? TransportState.Mode.TCP : TransportState.Mode.UDP,
                    tileEncoder.startNewEpoch(), tcp, tcp && tileEncoder.capReduces(cap));
        } catch (RuntimeException e) { // the u16 epoch is exhausted
            LOG.log(Level.ERROR, "Starting a new picture epoch failed", e);
            end(AgentServer.AGENT_ERROR);
            return false;
        }
        streamCap = cap;
        if (udpImage != null) {
            udpImage.close(); // after the interrupt: the stopped UDP loop does not warn
        }
        udpImage = image;
        captureThread = captureThread(image == null ? newTcpLoop()
                : new UdpCaptureLoop(tileEncoder::nextForUdp, image, this::captureFailed, captureInterval,
                        tileEncoder.timings()));
        try {
            done.accept(SwitchOutcome.DONE);
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Transport switch callback failed", e);
        }
        channel.writeAndFlush(announce).addListener((ChannelFutureListener) f -> {
            if (!f.isSuccess()) {
                LOG.log(Level.DEBUG, "Writing {0} failed: {1}", announce, String.valueOf(f.cause()));
                end(CONNECTION_LOST, false);
            }
        });
        captureThread.start();
        return true;
    }

    private TileCaptureLoop newTcpLoop() {
        return new TileCaptureLoop(tileEncoder::next, gate, this::tilesReady, this::captureFailed, captureInterval,
                tileEncoder.timings());
    }

    /** Transport thread: runs {@code task} on the event loop and waits for its result. */
    private <T> T onLoopAndWait(Callable<T> task) throws InterruptedException {
        try {
            return channel.eventLoop().submit(task).get();
        } catch (RejectedExecutionException e) {
            return null; // the loop is gone, and with it the session
        } catch (ExecutionException e) {
            throw new IllegalStateException("Event loop step of a transport switch failed", e.getCause());
        }
    }

    /** Transport thread: hands {@code outcome} to {@code done} on the event loop; nothing for {@code null}. */
    private void report(Consumer<SwitchOutcome> done, SwitchOutcome outcome) {
        if (outcome == null) {
            return;
        }
        onLoop(() -> {
            try {
                done.accept(outcome);
            } catch (RuntimeException e) {
                LOG.log(Level.ERROR, "Transport switch callback failed", e);
            }
        });
    }

    /** Any thread: asks the event loop to end the session with {@code Bye(reason)}. */
    void requestEnd(String reason) {
        onLoop(() -> end(reason));
    }

    /** Event loop: ends the session with {@code Bye(reason)} if the channel is still open. At most once. */
    void end(String reason) {
        end(reason, true);
    }

    /**
     * Any thread: waits until held buttons were released and the input thread stopped.
     *
     * @return {@code false} if it did not stop within {@code timeout}
     */
    boolean awaitInputStopped(Duration timeout) {
        try {
            return inputExecutor.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (ended) {
            return;
        }
        switch (msg) {
            case MouseMove m when sequencer == null -> inputExecutor.execute(() -> dispatch(m));
            case MouseButton b when sequencer == null -> inputExecutor.execute(() -> dispatch(b));
            case MouseWheel w when sequencer == null -> inputExecutor.execute(() -> dispatch(w));
            case InputEvents in when sequencer != null -> {
                onTcpInputBatch.run();
                acceptInput(in.prev(), in.events(), highest -> channel.writeAndFlush(new InputAck(highest)));
            }
            case FrameAck ack when gate != null -> {
                if (!gate.acked(ack.sequence())) {
                    LOG.log(Level.DEBUG, "Ignoring unexpected ack of frame {0}", ack.sequence());
                }
            }
            case StreamConfig config when tileEncoder != null -> tileEncoder.configure(config);
            case Bye bye -> {
                LOG.log(Level.DEBUG, "Viewer said bye: {0}", bye.reason());
                end(CLOSED_BY_VIEWER, false);
            }
            default -> end(AgentServer.PROTOCOL_ERROR);
        }
    }

    /**
     * Any thread, v3 only: applies the not-yet-applied events of {@code batch} on the input thread - none when its
     * {@code prev} is not applied yet (an earlier packet of the viewer's send is missing) - then hands the highest
     * applied number to {@code ackOnArrivalChannel} (on the input thread), also when nothing was applied, so the
     * viewer re-sends what is missing and stops re-sending repeats. Dropped once the session has ended.
     */
    void acceptInput(long prev, List<NumberedInput> batch, Consumer<Long> ackOnArrivalChannel) {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(ackOnArrivalChannel, "ackOnArrivalChannel");
        if (sequencer == null) {
            throw new IllegalStateException("numbered input needs protocol v3");
        }
        if (inputClosed) {
            return;
        }
        try {
            inputExecutor.execute(() -> applyAndAck(prev, batch, ackOnArrivalChannel));
        } catch (RejectedExecutionException e) {
            LOG.log(Level.DEBUG, "Session ended; dropping an input batch");
        }
    }

    /** Input thread. */
    private void applyAndAck(long prev, List<NumberedInput> batch, Consumer<Long> ack) {
        if (inputClosed) {
            return;
        }
        for (Message m : sequencer.accept(prev, batch)) {
            dispatch(m);
        }
        if (inputClosed) {
            return;
        }
        try {
            ack.accept(sequencer.highestApplied());
        } catch (RuntimeException e) {
            LOG.log(Level.DEBUG, "Acknowledging input failed: {0}", e.toString());
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.log(Level.DEBUG, "Session error: {0}", cause.toString());
        if (cause instanceof IOException) {
            end(CONNECTION_LOST, false);
        } else {
            end(AgentServer.PROTOCOL_ERROR);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        end(CONNECTION_LOST, false);
        super.channelInactive(ctx);
    }

    /** Event loop: sends the next frame from the slot unless one is still being written. */
    private void pump() {
        if (ended || frameInFlight) {
            return;
        }
        FrameUpdate frame = slot.poll();
        if (frame == null) {
            return;
        }
        frameInFlight = true;
        channel.writeAndFlush(frame).addListener((ChannelFutureListener) f -> {
            frameInFlight = false;
            if (f.isSuccess()) {
                pump();
            } else {
                LOG.log(Level.DEBUG, "Writing a frame failed: {0}", String.valueOf(f.cause()));
                end(CONNECTION_LOST, false);
            }
        });
    }

    /** Event loop: writes the parts of one v2/v3 frame; the gate keeps the next one back until the ack. */
    private void writeTiles(List<TileUpdate> parts) {
        if (ended) {
            return;
        }
        for (int i = 0; i < parts.size(); i++) {
            var future = i == parts.size() - 1 ? channel.writeAndFlush(parts.get(i)) : channel.write(parts.get(i));
            future.addListener((ChannelFutureListener) f -> {
                if (!f.isSuccess()) {
                    LOG.log(Level.DEBUG, "Writing tiles failed: {0}", String.valueOf(f.cause()));
                    end(CONNECTION_LOST, false);
                }
            });
        }
    }

    /** Event loop: the single end path. */
    private void end(String reason, boolean sayBye) {
        if (ended) {
            return;
        }
        ended = true;
        LOG.log(Level.DEBUG, "Ending session: {0}", reason);
        // Interrupt first: the end hook closes the UDP link (and its image channel), and a UDP capture thread that
        // sees the channel closed without an interrupt warns that UDP died mid-session.
        captureThread.interrupt();
        if (prefetch != null) {
            prefetch.close(); // the capture thread may be parked on it; the prefetch thread is stopped too
        }
        if (transportExecutor != null) {
            transportExecutor.shutdownNow(); // never waited for: a switch in progress gives up
        }
        try {
            onEnd.run();
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Session end hook failed", e);
        }
        if (gate != null) {
            gate.close(); // a capture thread parked on the gate must not wait for an ack that never comes
        }
        if (udpImage != null) {
            udpImage.close(); // likewise for one parked on the UDP gate (the link's close closes it too)
        }
        slot.clear();
        inputClosed = true;
        inputExecutor.execute(this::releaseAndReport);
        inputExecutor.shutdown();
        if (sayBye && channel.isActive()) {
            channel.writeAndFlush(new Bye(reason)).addListener(ChannelFutureListener.CLOSE);
            // A viewer that stopped reading holds a frame in flight, so the Bye behind it may never flush.
            var forcedClose = channel.eventLoop().schedule(() -> {
                channel.close();
            }, BYE_FLUSH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            channel.closeFuture().addListener(f -> forcedClose.cancel(false));
        } else {
            channel.close();
        }
    }

    /** Input thread, last task: releases held buttons, then tells the server on the event loop. */
    private void releaseAndReport() {
        try {
            dispatcher.releaseAll();
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Releasing mouse buttons failed", e);
        } finally {
            onLoop(onEnded);
        }
    }

    /** Input thread: injects {@code m} unless the session has ended meanwhile. */
    private void dispatch(Message m) {
        if (inputClosed) {
            return;
        }
        try {
            dispatcher.dispatch(m);
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Injecting " + m + " failed", e);
        }
    }

    /** Capture thread. */
    private void frameReady() {
        onLoop(this::pump);
    }

    /** Capture thread: the gate is taken for these parts; the event loop writes them. */
    private void tilesReady(List<TileUpdate> parts) {
        onLoop(() -> writeTiles(parts));
    }

    /** Capture thread. */
    private void captureFailed(RuntimeException e) {
        LOG.log(Level.ERROR, "Capturing the screen failed", e);
        onLoop(() -> end(AgentServer.AGENT_ERROR));
    }

    /** Any thread: runs {@code task} on the channel's event loop; dropped when the loop has already stopped. */
    private void onLoop(Runnable task) {
        try {
            channel.eventLoop().execute(task);
        } catch (RejectedExecutionException e) {
            LOG.log(Level.DEBUG, "Event loop stopped; dropping session task");
        }
    }
}
