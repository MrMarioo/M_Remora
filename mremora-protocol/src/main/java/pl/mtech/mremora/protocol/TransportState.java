package pl.mtech.mremora.protocol;

import java.util.Objects;

/**
 * Agent to viewer (protocol v3): which transport carries the picture from now on.
 * {@code epoch} (0..65535) numbers the decisions so a late message can be told from a current one.
 *
 * <p>The flags describe a TCP period (both {@code false} in {@link Mode#UDP}):
 * <ul>
 *   <li>{@code udpFailed}: this TCP period follows a UDP failure in this session (a fall back from UDP, also one
 *       that keeps full resolution); {@code false} when UDP was never used (TCP from the start);</li>
 *   <li>{@code reduced}: the agent's own limit actually makes the picture smaller than the viewer's
 *       {@link StreamConfig} alone would. Decided when announced; a later {@code StreamConfig} of the viewer is not
 *       re-announced.</li>
 * </ul>
 * Wire: {@code u8 mode | u16 epoch | u8 flags} (bit 0 {@code udpFailed}, bit 1 {@code reduced}, other bits 0).
 */
public record TransportState(Mode mode, int epoch, boolean udpFailed, boolean reduced) implements Message {

    public enum Mode { TCP, UDP }

    public TransportState {
        Objects.requireNonNull(mode, "mode");
        if (epoch < 0 || epoch > 0xFFFF) {
            throw new IllegalArgumentException("Epoch out of u16 range: " + epoch);
        }
        if (mode == Mode.UDP && (udpFailed || reduced)) {
            throw new IllegalArgumentException("UDP carries no flags");
        }
    }

    /** Without flags: UDP, or TCP from the start of the session. */
    public TransportState(Mode mode, int epoch) {
        this(mode, epoch, false, false);
    }
}
