package pl.mtech.mremora.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class SupervisorTimingsTest {

    private static final Duration ONE = Duration.ofSeconds(1);

    @Test
    void defaultsAreThePlanValues() {
        assertThat(SupervisorTimings.DEFAULT).isEqualTo(new SupervisorTimings(Duration.ofMillis(1500),
                Duration.ofMillis(200), Duration.ofSeconds(2), 3, Duration.ofSeconds(10), Duration.ofSeconds(120),
                Duration.ofSeconds(30)));
    }

    @Test
    void rejectsNonPositiveValues() {
        assertThatThrownBy(() -> new SupervisorTimings(Duration.ZERO, ONE, ONE, 3, ONE, ONE, ONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SupervisorTimings(ONE, ONE, Duration.ofMillis(-1), 3, ONE, ONE, ONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SupervisorTimings(ONE, ONE, ONE, 0, ONE, ONE, ONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SupervisorTimings(ONE, ONE, ONE, 3, ONE, ONE, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void rejectsMaxReturnBelowMinReturn() {
        assertThatThrownBy(() -> new SupervisorTimings(ONE, ONE, ONE, 3, Duration.ofSeconds(2), ONE, ONE))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
