package pl.mtech.mremora.agent;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Viewer tests only: reaches the agent's package-private test hooks from the viewer module (same package name on the
 * test classpath; there is no module-info, so the split package is fine). Keeps those hooks out of the agent's public
 * API.
 */
public final class AgentTestHooks {

    private AgentTestHooks() {
    }

    /**
     * Before {@link AgentServer#start()}: every UDP picture of the server fails its polls while {@code failing} is
     * true, so the next pump gives up after {@link UdpImageChannel#MAX_CONSECUTIVE_FAILURES} tries: an I/O failure of
     * UDP (a fall back to TCP at once, the socket stays open).
     */
    public static void failUdpPictureWhile(AgentServer server, BooleanSupplier failing) {
        Objects.requireNonNull(failing, "failing");
        server.udpImageFaults(new UdpImageChannel.Faults() {
            @Override
            public void beforePoll() {
                if (failing.getAsBoolean()) {
                    throw new IllegalStateException("test fault: UDP picture poll");
                }
            }
        });
    }

    /**
     * Whether the agent knows that the viewer applied a rectangle in the current UDP period. Until then a fall goes to
     * {@code TCP_START}, not {@code TCP_FALLBACK}. Any thread but the event loop.
     */
    public static boolean udpWorked(AgentServer server) {
        return server.eventLoop().submit(server::udpWorkedOnLoop).syncUninterruptibly().getNow();
    }

    /** The server's UDP socket, captured now (the server forgets it once it died). */
    public static UdpSocket udpSocket(AgentServer server) {
        UdpEndpoint endpoint = Objects.requireNonNull(server.udpEndpoint(), "the server runs without UDP");
        return new UdpSocket(endpoint);
    }

    /** One UDP endpoint of the agent. */
    public static final class UdpSocket {

        private final UdpEndpoint endpoint;

        private UdpSocket(UdpEndpoint endpoint) {
            this.endpoint = endpoint;
        }

        /** Closes the socket as a fatal read error would (not through the server's close). */
        public void closeUnexpectedly() {
            endpoint.closeSocketUnexpectedly();
        }

        /** Datagrams the attached links tried to send so far, counted before the impairment. */
        public long datagramsSent() {
            return endpoint.datagramsSent();
        }
    }
}
