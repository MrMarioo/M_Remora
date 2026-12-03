package pl.mtech.mremora.agent;

import java.time.Duration;
import java.util.Objects;

/**
 * The times of {@link TransportSupervisor}; injectable so tests of the live switch can run at a reduced scale.
 *
 * @param stall        UDP without progress this long → fall back to TCP
 * @param udpProbe     agent probe interval while in UDP (small probes)
 * @param tcpProbe     agent probe interval while in TCP (full-size probes, the return test)
 * @param returnRounds consecutive successful full rounds needed to return to UDP
 * @param minReturn    shortest time from the last switch to a return; the back-off starts here
 * @param maxReturn    the back-off never grows above this
 * @param unstable     a fall within this time from a return doubles the back-off; UDP held this long resets it
 */
public record SupervisorTimings(Duration stall, Duration udpProbe, Duration tcpProbe, int returnRounds,
                         Duration minReturn, Duration maxReturn, Duration unstable) {

    /** The production values. */
    public static final SupervisorTimings DEFAULT = new SupervisorTimings(Duration.ofMillis(1500), Duration.ofMillis(200),
            Duration.ofSeconds(2), 3, Duration.ofSeconds(10), Duration.ofSeconds(120), Duration.ofSeconds(30));

    /** @throws IllegalArgumentException for a non-positive time, {@code returnRounds < 1} or {@code maxReturn < minReturn} */
    public SupervisorTimings {
        positive(stall, "stall");
        positive(udpProbe, "udpProbe");
        positive(tcpProbe, "tcpProbe");
        positive(minReturn, "minReturn");
        positive(maxReturn, "maxReturn");
        positive(unstable, "unstable");
        if (returnRounds < 1) {
            throw new IllegalArgumentException("returnRounds must be at least 1: " + returnRounds);
        }
        if (maxReturn.compareTo(minReturn) < 0) {
            throw new IllegalArgumentException("maxReturn %s below minReturn %s".formatted(maxReturn, minReturn));
        }
    }

    private static void positive(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException(name + " must be positive: " + d);
        }
    }
}
