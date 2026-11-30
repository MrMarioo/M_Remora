package pl.mtech.mremora.viewer;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import pl.mtech.mremora.protocol.TransportState;
import pl.mtech.mremora.protocol.TransportState.Mode;

class PictureEpochsTest {

    private final PictureEpochs epochs = new PictureEpochs();

    @Test
    void beforeAnyTransportStateTcpTilesAreAccepted() {
        assertThat(epochs.current()).isZero();
        assertThat(epochs.tcpEpoch()).isZero();
        assertThat(epochs.acceptsTcpTiles()).isTrue();
    }

    @Test
    void tcpTilesOfOlderEpochDropped() {
        epochs.onTransportState(new TransportState(Mode.TCP, 1));
        assertThat(epochs.acceptsTcpTiles()).isTrue();

        epochs.onUdpEpoch(2); // the UDP picture moved on: TCP tiles of epoch 1 are stale

        assertThat(epochs.current()).isEqualTo(2);
        assertThat(epochs.acceptsTcpTiles()).isFalse();
        assertThat(epochs.isCurrent(1)).isFalse();

        epochs.onTransportState(new TransportState(Mode.TCP, 3)); // a fall: TCP is the newest again
        assertThat(epochs.current()).isEqualTo(3);
        assertThat(epochs.acceptsTcpTiles()).isTrue();
    }

    @Test
    void udpEpochAheadOfTransportStateWins() {
        epochs.onTransportState(new TransportState(Mode.TCP, 4));

        epochs.onUdpEpoch(5); // the first fragment of epoch 5 overtook TransportState(UDP, 5)

        assertThat(epochs.current()).isEqualTo(5);
        assertThat(epochs.isCurrent(5)).isTrue();
        assertThat(epochs.acceptsTcpTiles()).as("a late TileUpdate of epoch 4").isFalse();

        epochs.onTransportState(new TransportState(Mode.UDP, 5));
        assertThat(epochs.current()).isEqualTo(5);
        assertThat(epochs.tcpEpoch()).isEqualTo(5);
    }

    @Test
    void currentNeverGoesBack() {
        epochs.onTransportState(new TransportState(Mode.UDP, 5));

        epochs.onUdpEpoch(3); // a late fragment

        assertThat(epochs.current()).isEqualTo(5);
        assertThat(epochs.isCurrent(3)).isFalse();
    }
}
