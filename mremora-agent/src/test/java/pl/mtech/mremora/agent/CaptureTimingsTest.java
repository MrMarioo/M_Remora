package pl.mtech.mremora.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CaptureTimingsTest {

    private static final long MS = 1_000_000L;
    private static final StreamSize SCREEN = new StreamSize(2560, 1440);
    private static final StreamSize STREAM = new StreamSize(1626, 915);

    private final List<String> lines = new ArrayList<>();
    private final CaptureTimings timings = new CaptureTimings(lines::add);

    /** One capture every 100 ms over {@code (0, 5 s]}: 10/s, every other one sent. */
    private void fiveSeconds(long startNanos, boolean changing) {
        for (int i = 1; i <= 50; i++) {
            timings.grabbed(20 * MS);
            timings.waited(4 * MS);
            timings.slept(6 * MS);
            timings.captured(20 * MS, 10 * MS, 30 * MS, changing && i % 2 == 0, true, SCREEN, STREAM,
                    startNanos + i * 100 * MS);
        }
    }

    @Test
    void reportsRatesAndAveragesOncePerPeriod() {
        timings.start(0);
        fiveSeconds(0, true);

        assertThat(lines).containsExactly("Picture over UDP 2560x1440 as 1626x915: 10.0 captures/s, 10.0 grabs/s, 5.0 sent/s; average ms: "
                + "capture 20.0, grab 20.0, scale 10.0, encode 30.0, wait 4.0, sleep 6.0, other 30.0");
    }

    @Test
    void periodWithoutChangesIsSilentAndDoesNotLeakIntoTheNext() {
        timings.start(0);
        fiveSeconds(0, false);
        assertThat(lines).isEmpty();

        fiveSeconds(5_000 * MS, true);

        assertThat(lines).singleElement().asString().contains("10.0 captures/s, 10.0 grabs/s, 5.0 sent/s");
    }

    @Test
    void grabIsZeroWhenNothingWasGrabbedInThePeriod() {
        timings.start(0);
        for (int i = 1; i <= 50; i++) {
            timings.captured(20 * MS, 10 * MS, 30 * MS, true, true, SCREEN, STREAM, i * 100 * MS);
        }

        assertThat(lines).singleElement().asString().contains("10.0 captures/s, 0.0 grabs/s, 10.0 sent/s",
                "capture 20.0, grab 0.0, scale 10.0,");
    }
}
