package pl.mtech.mremora.viewer;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Static helpers of {@link SessionView}; the JavaFX toolkit is never started. */
class SessionViewTest {

    @Test
    void sameSizeNewEpochKeepsImage() {
        // A new epoch (e.g. a fall to TCP at a size already <= 1280x720) keeps the shown image until the full
        // frame overwrites it: no black flash.
        assertThat(SessionView.keepsImage(true, 1280, 720, 1280, 720)).isTrue();
    }

    @Test
    void otherSizeOrNoImageNeedsANewBuffer() {
        assertThat(SessionView.keepsImage(true, 1920, 1080, 1280, 720)).isFalse();
        assertThat(SessionView.keepsImage(true, 1280, 720, 1280, 800)).isFalse();
        assertThat(SessionView.keepsImage(false, 0, 0, 1280, 720)).isFalse();
    }
}
