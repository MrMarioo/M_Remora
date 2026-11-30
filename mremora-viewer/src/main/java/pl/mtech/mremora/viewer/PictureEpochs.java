package pl.mtech.mremora.viewer;

import java.util.Objects;
import pl.mtech.mremora.protocol.TransportState;

/**
 * The one owner of the picture epoch on the viewer (protocol v3), across TCP and UDP. The current epoch is the highest
 * one seen from either channel: in a {@code TransportState} (TCP) or in a UDP rectangle. A {@code TileUpdate} has no
 * epoch of its own; it belongs to the epoch of the last {@code TransportState} received over TCP ({@link #tcpEpoch()},
 * 0 before the first, so v2 and the start of v3 accept every TCP frame) and is stale once that is below the current
 * epoch. A UDP rectangle of an epoch below the current one is stale too ({@link UdpTileDecoder#raiseEpoch}).
 *
 * <p>Threads: {@link #onTransportState} and {@link #onUdpEpoch} are called on the connection's event loop (the UDP link
 * shares it), the queries there (tagging TCP frames) and on the UI thread (checking a decoded TCP frame); every method
 * is synchronized, so any thread may call any of them.
 */
final class PictureEpochs {

    private int tcpEpoch;
    private int current;

    /** Connection loop: a {@code TransportState} arrived; its epoch is now the one of the following TCP tiles. */
    synchronized void onTransportState(TransportState state) {
        Objects.requireNonNull(state, "state");
        tcpEpoch = state.epoch();
        current = Math.max(current, state.epoch());
    }

    /** Connection loop: a UDP rectangle of {@code epoch} arrived (it may overtake its {@code TransportState}). */
    synchronized void onUdpEpoch(int epoch) {
        current = Math.max(current, epoch);
    }

    /** Whether a {@code TileUpdate} arriving now is current: the last {@code TransportState}'s epoch ≥ current. */
    synchronized boolean acceptsTcpTiles() {
        return isCurrent(tcpEpoch);
    }

    /** Whether a picture of {@code epoch} (e.g. a TCP frame tagged with {@link #tcpEpoch()} on arrival) is current. */
    synchronized boolean isCurrent(int epoch) {
        return epoch >= current;
    }

    /** The epoch of the last {@code TransportState} (0 before the first): the epoch of TCP tiles arriving now. */
    synchronized int tcpEpoch() {
        return tcpEpoch;
    }

    /** The highest epoch seen on either channel (0 before any). */
    synchronized int current() {
        return current;
    }
}
