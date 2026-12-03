package pl.mtech.mremora.viewer;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import pl.mtech.mremora.protocol.netty.ImpairmentSwitch;
import pl.mtech.mremora.protocol.netty.LinkImpairment;
import pl.mtech.mremora.protocol.FrameUpdate;
import pl.mtech.mremora.protocol.ScreenInfo;
import pl.mtech.mremora.protocol.StreamConfig;
import pl.mtech.mremora.protocol.TileUpdate;
import pl.mtech.mremora.protocol.TransportState;
import pl.mtech.mremora.protocol.udp.CompleteRect;

/**
 * One viewer session without UI: an {@link AgentConnection} whose frames are decoded by a {@link FrameDecoder}
 * (protocol v1) or a {@link TileDecoder} (v2, and v3 with {@code TransportState(TCP)}) and whose mouse input comes
 * from an {@link InputTranslator}. On v2 a tile frame the decoder cannot read ends the session with
 * {@code Bye("protocol error")}.
 *
 * <p>On v3 with {@code TransportState(UDP)} the picture comes as UDP rectangles, decoded by a {@link UdpTileDecoder}
 * and acknowledged over UDP (never with {@code FrameAck}); a rectangle that cannot be decoded, or a batch the UI cannot
 * take yet, is reported dropped (the agent resends its tiles) and the session goes on, while a stream larger than the
 * agent's screen or a throwing {@link Listener#onUdpTiles} ends it with {@code Bye("protocol error")}. The paths
 * are chosen by what arrives, not by the {@code TransportState}: UDP rectangles are applied whenever they come,
 * also before the {@code TransportState} that announces them.
 *
 * <p>Epochs (v3): one {@link PictureEpochs} owns the picture epoch across both channels. A TCP frame is tagged on
 * arrival with the epoch of the last {@code TransportState}; if that is below the current epoch when the frame is
 * ready for the UI, it is not shown but still acknowledged with {@code FrameAck} (the agent's capture gate waits for
 * it). Every {@code TransportState} also {@link UdpTileDecoder#raiseEpoch raises} the UDP decoder's epoch, so late UDP
 * rectangles from before a fall to TCP are dropped.
 *
 * <p>Mouse input: the {@link InputTranslator} feeds {@link AgentConnection#input()} (numbered events on v3, over the
 * channel of the latest {@code TransportState}). {@link #transportLabel()} tells the user which transport carries
 * the session.
 *
 * <p>All {@link Listener} calls go through the {@code ui} executor; the UI uses {@link #input()} only on its own thread
 * and never waits for the network.
 */
final class ViewerSession {

    private static final String DISCONNECT_THREAD = "mremora-disconnect";
    private static final String PROTOCOL_ERROR = AgentConnection.PROTOCOL_ERROR;
    private static final Logger LOG = System.getLogger(ViewerSession.class.getName());

    /** Events of the session, called through the {@code ui} executor given to {@link #open}. */
    interface Listener {

        /** A decoded frame is ready to be shown (protocol v1). */
        void onFrame(DecodedFrame frame);

        /**
         * A decoded tile frame is ready to be applied to the stream image (protocol v2). The session acks it to the
         * agent once this returns, so the next frame only comes after it; if this throws, the session ends with
         * {@code Bye("protocol error")} instead.
         */
        void onTiles(DecodedTiles tiles);

        /**
         * A decoded batch of changed rectangles of the UDP picture (protocol v3, {@link UdpTileDecoder}) is ready to
         * be applied to the stream image. Returns whether it was applied: {@code false} (e.g. the view does not exist
         * yet) reports its rectangles dropped, so the agent sends their tiles again; if this throws, the session
         * ends with {@code Bye("protocol error")}. By default it is applied like a tile frame.
         */
        default boolean onUdpTiles(DecodedTiles tiles) {
            onTiles(tiles);
            return true;
        }

        /**
         * The session ended; called exactly once. No {@link #onFrame} or {@link #onTiles} follows it only when
         * {@code ui} is a single-threaded FIFO executor such as {@code Platform::runLater}.
         */
        void onClosed(String reason);
    }

    /** Overlay text after a fall from UDP to TCP with a reduced picture (decision of 2026-11-28). */
    static final String FALLBACK_LABEL = "Problemy z siecią – połączenie przez TCP (obniżona jakość)";
    /** Overlay text after a fall from UDP to TCP at the resolution the viewer asked for. */
    static final String FALLBACK_FULL_LABEL = "Problemy z siecią – połączenie przez TCP";

    private final AgentConnection connection;
    private final InputTranslator input;
    private final TransportLabel transportLabel;
    private final UdpTileDecoder udpTiles;
    private CompletableFuture<Void> disconnected;
    /** UI thread only: the last {@link StreamConfig} sent, {@code null} before the first. */
    private StreamConfig lastStreamConfig;

    private ViewerSession(AgentConnection connection, TransportLabel transportLabel, UdpTileDecoder udpTiles) {
        this.connection = connection;
        this.input = new InputTranslator(connection.input());
        this.transportLabel = transportLabel;
        this.udpTiles = udpTiles;
    }

    /**
     * Connects to an agent, proposing {@link AgentConnection#defaultProtocolVersion()}; see
     * {@link AgentConnection#connect} for the handshake.
     *
     * @param ui runs the listener calls, normally {@code Platform::runLater}
     * @return completes with the established session, or fails with the same exception as
     *     {@link AgentConnection#connect} (then the listener is never called)
     */
    static CompletableFuture<ViewerSession> open(String host, int port, String pairingCode, Executor ui,
                                                 Listener listener) {
        return open(host, port, pairingCode, AgentConnection.defaultProtocolVersion(), ui, listener);
    }

    /** Like {@link #open(String, int, String, Executor, Listener)}, proposing {@code protocolVersion}. */
    static CompletableFuture<ViewerSession> open(String host, int port, String pairingCode, int protocolVersion,
                                                 Executor ui, Listener listener) {
        return open(host, port, pairingCode, protocolVersion, ui, listener, null);
    }

    /**
     * Like {@link #open(String, int, String, int, Executor, Listener)}; a non-null {@code udpSwitch} lets a test
     * block and restore the v3 UDP channel at runtime (the developer property still sets the static impairment).
     */
    static CompletableFuture<ViewerSession> open(String host, int port, String pairingCode, int protocolVersion,
                                                 Executor ui, Listener listener, ImpairmentSwitch udpSwitch) {
        Objects.requireNonNull(ui, "ui");
        Objects.requireNonNull(listener, "listener");
        // Completed on the connection's thread before any frame is read; the tile sink and the corrupt callback
        // run later, so thenAccept on it acts at once and never waits.
        CompletableFuture<AgentConnection> established = new CompletableFuture<>();
        TransportLabel transportLabel = new TransportLabel();
        FrameDecoder frames = new FrameDecoder(ui, listener::onFrame);
        PictureEpochs epochs = new PictureEpochs();
        // TCP frame sequence -> epoch of the last TransportState when its first part arrived (connection loop);
        // removed when the frame is ready for the UI.
        Map<Long, Integer> tcpFrameEpochs = new ConcurrentHashMap<>();
        // Tile parts are offered only after the handshake, but the established future may be completed a moment
        // later (on the caller's thread), so the decoder waits for it instead of reading an unknown screen.
        TileDecoder tiles = new TileDecoder(() -> awaitScreen(established), ui,
                decoded -> {
                    Integer frameEpoch = tcpFrameEpochs.remove(decoded.sequence());
                    if (frameEpoch != null && !epochs.isCurrent(frameEpoch)) {
                        // A newer picture (UDP, or a later fall) owns the image: skip it, but free the agent's gate.
                        LOG.log(Level.DEBUG, "Skipping TCP frame {0} of the old epoch {1}", decoded.sequence(),
                                frameEpoch);
                        established.thenAccept(c -> c.sendFrameAck(decoded.sequence()));
                        return;
                    }
                    try {
                        listener.onTiles(decoded);
                    } catch (Throwable e) {
                        // The frame is a delta: a view that failed to apply it stays damaged, like a corrupt rect.
                        LOG.log(Level.ERROR, "Applying tile frame " + decoded.sequence() + " failed", e);
                        established.thenAccept(c -> c.abort(PROTOCOL_ERROR));
                        return;
                    }
                    established.thenAccept(c -> c.sendFrameAck(decoded.sequence()));
                },
                reason -> established.thenAccept(c -> c.abort(reason)));
        UdpTileDecoder udpTiles = new UdpTileDecoder(() -> awaitScreen(established), ui, listener::onUdpTiles,
                new UdpTileDecoder.Outcomes() {
                    @Override
                    public void applied(long rectId) {
                        established.thenAccept(c -> c.udpRectApplied(rectId));
                    }

                    @Override
                    public void dropped(long rectId) {
                        established.thenAccept(c -> c.udpRectDropped(rectId));
                    }
                },
                reason -> established.thenAccept(c -> c.abort(reason)));
        AgentConnection.Listener connectionListener = new AgentConnection.Listener() {
            @Override
            public void onFrame(FrameUpdate frame) {
                frames.offer(frame);
            }

            @Override
            public void onTiles(TileUpdate part) {
                tcpFrameEpochs.putIfAbsent(part.sequence(), epochs.tcpEpoch());
                tiles.offer(part);
            }

            @Override
            public void onUdpRect(CompleteRect rect) {
                epochs.onUdpEpoch(rect.epoch());
                udpTiles.offer(rect);
            }

            @Override
            public void onTransportState(TransportState state) {
                LOG.log(Level.INFO, "Picture transport: {0}", state);
                epochs.onTransportState(state);
                udpTiles.raiseEpoch(state.epoch());
                transportLabel.onTransportState(state);
            }

            @Override
            public void onClosed(String reason) {
                // Closed before onClosed is queued: no frame delivery runs after it on a FIFO executor.
                frames.close();
                tiles.close();
                udpTiles.close();
                ui.execute(() -> listener.onClosed(reason));
            }
        };
        CompletableFuture<AgentConnection> connecting;
        try {
            connecting = AgentConnection.connect(host, port, pairingCode, protocolVersion, connectionListener,
                    LinkImpairment.fromSystemProperty(), udpSwitch);
        } catch (RuntimeException e) {
            frames.close();
            tiles.close();
            udpTiles.close();
            throw e;
        }
        CompletableFuture<ViewerSession> result = new CompletableFuture<>();
        connecting.whenComplete((connection, error) -> {
            if (error != null) {
                frames.close();
                tiles.close();
                udpTiles.close();
                result.completeExceptionally(error);
                return;
            }
            established.complete(connection);
            if (!result.complete(new ViewerSession(connection, transportLabel, udpTiles))) {
                // The caller gave up waiting (e.g. cancelled): nobody owns this session. The listener still gets
                // onClosed("closed by viewer"); the UI never cancels, so this is accepted.
                connection.close();
            }
        });
        return result;
    }

    /** Decoder thread: the agent's screen once the connection is established; an interrupt (close) throws. */
    private static ScreenInfo awaitScreen(CompletableFuture<AgentConnection> established) {
        try {
            return established.get().screenInfo();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Closed while waiting for the handshake", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Connection failed", e);
        }
    }

    /** Geometry of the agent's screen, in physical pixels. */
    ScreenInfo screenInfo() {
        return connection.screenInfo();
    }

    /** The protocol version negotiated with the agent. */
    int protocolVersion() {
        return connection.protocolVersion();
    }

    /**
     * The area showing the remote screen is now {@code width x height} (layout units) on a display with
     * {@code outputScale} physical pixels per unit: asks the agent for the matching stream size when it differs
     * from the one asked for last. UI thread only; debouncing is the caller's job. Nothing is sent on v1.
     */
    void viewChanged(double width, double height, double outputScale) {
        StreamConfig config = StreamConfigs.forView(connection.screenInfo(), width, height, outputScale);
        if (config == null || config.equals(lastStreamConfig)) {
            return;
        }
        lastStreamConfig = config;
        connection.sendStreamConfig(config);
    }

    /**
     * The transport of the session for the overlay, as the latest {@code TransportState} announces it: {@code "UDP"},
     * {@code "TCP"} (no UDP failure, e.g. TCP from the start), {@link #FALLBACK_LABEL} (TCP after a UDP failure with
     * the agent's cap reducing the picture) or {@link #FALLBACK_FULL_LABEL} (TCP after a UDP failure at the asked-for
     * resolution). {@code reduced} is the agent's value when it announced the period; a later {@code StreamConfig}
     * does not change the text. Empty before the first {@code TransportState} and always on v1/v2, which have no
     * choice of transport. Any thread.
     */
    String transportLabel() {
        return transportLabel.text();
    }

    /**
     * UDP rectangles dropped so far because their epoch was older than the picture's (e.g. late datagrams from before
     * a fall to TCP). Testy. Any thread.
     */
    long staleEpochRectsDropped() {
        return udpTiles.staleEpochDrops();
    }

    /** Tests: the session's UDP channel; {@code null} before the agent's {@code UdpSetup} and on v1/v2. */
    ViewerUdpLink udpLink() {
        return connection.udpLink();
    }

    /** Mouse input for the agent; UI thread only. Input after the session ended is dropped. */
    InputTranslator input() {
        return input;
    }

    /**
     * Releases held buttons (on the calling thread, which must be the UI thread), then closes the connection on a
     * virtual thread. Returns at once; idempotent.
     *
     * @return completes once the connection and its thread are closed; the same future on every call
     */
    synchronized CompletableFuture<Void> disconnect() {
        if (disconnected == null) {
            input.releaseAll();
            CompletableFuture<Void> done = new CompletableFuture<>();
            Thread.ofVirtual().name(DISCONNECT_THREAD).start(() -> {
                try {
                    connection.close();
                    done.complete(null);
                } catch (Throwable t) {
                    done.completeExceptionally(t);
                }
            });
            disconnected = done;
        }
        return disconnected;
    }

    /** The transport shown to the user; written on the connection's thread, read by the UI. */
    private static final class TransportLabel {

        private volatile String text = "";

        void onTransportState(TransportState state) {
            text = label(state);
        }

        private static String label(TransportState state) {
            if (state.mode() == TransportState.Mode.UDP) {
                return "UDP";
            }
            if (!state.udpFailed()) {
                return "TCP";
            }
            return state.reduced() ? FALLBACK_LABEL : FALLBACK_FULL_LABEL;
        }

        String text() {
            return text;
        }
    }
}
