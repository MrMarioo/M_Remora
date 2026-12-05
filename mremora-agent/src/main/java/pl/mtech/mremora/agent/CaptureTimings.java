package pl.mtech.mremora.agent;

import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Where the time of the capture loop goes: every {@link #PERIOD_NANOS} one line with the capture, grab and sent rates
 * and the average time per capture of each stage. "capture" is the time the loop waited for a ready image (with
 * {@code PrefetchingCapturer}, in v2/v3 sessions; the full grab when the encoder is built without it). "grab" is the
 * raw screen grab time ({@code Robot}), reported from the prefetch thread, averaged per grab and not part of the
 * sum; "grabs/s" shows how many grabs ran, including prefetched ones that were discarded. The stages add up to the whole period: "other" is what none of them covers (e.g. a
 * transport switch, during which no loop runs). A period in which nothing was sent (a still screen) is not reported.
 * Thread-safe.
 */
final class CaptureTimings {

    static final long PERIOD_NANOS = 5_000_000_000L;

    private final Consumer<String> report;
    private boolean started;
    private long periodStart;
    private int captures;
    private int sent;
    private long captureNanos;
    private int grabs;
    private long grabNanos;
    private long scaleNanos;
    private long encodeNanos;
    private long waitNanos;
    private long sleepNanos;

    CaptureTimings(Consumer<String> report) {
        this.report = Objects.requireNonNull(report, "report");
    }

    /** Starts the first period; later calls do nothing. */
    synchronized void start(long nowNanos) {
        if (!started) {
            started = true;
            periodStart = nowNanos;
        }
    }

    /**
     * One raw screen grab (the {@code Robot} call) took this long; reported by the prefetch thread. Unlike
     * {@code capture} (the wait for a ready image) it is not a part of the period's sum.
     */
    synchronized void grabbed(long nanos) {
        grabs++;
        grabNanos += nanos;
    }

    /** The capture loop waited this long until the network and the viewer admitted a capture. */
    synchronized void waited(long nanos) {
        waitNanos += nanos;
    }

    /** The capture loop slept this long to keep to the maximum frame rate. */
    synchronized void slept(long nanos) {
        sleepNanos += nanos;
    }

    /**
     * One capture is finished.
     *
     * @param capture time the loop waited for a ready image (the whole grab without prefetching); not the raw grab
     *                time, which is reported through {@link #grabbed(long)}
     * @param encode  compare, plan and encode time
     * @param changed whether the capture produced something to send
     * @param udp     whether the picture currently goes over UDP
     */
    synchronized void captured(long capture, long scale, long encode, boolean changed, boolean udp, StreamSize screen,
                               StreamSize stream, long nowNanos) {
        captures++;
        captureNanos += capture;
        scaleNanos += scale;
        encodeNanos += encode;
        if (changed) {
            sent++;
        }
        long elapsed = nowNanos - periodStart;
        if (elapsed < PERIOD_NANOS) {
            return;
        }
        if (sent > 0) {
            double seconds = elapsed / 1e9;
            long other = elapsed - captureNanos - scaleNanos - encodeNanos - waitNanos - sleepNanos;
            report.accept(String.format(Locale.ROOT, "Picture over %s %dx%d as %dx%d: %.1f captures/s, %.1f grabs/s, %.1f sent/s; "
                            + "average ms: capture %.1f, grab %.1f, scale %.1f, encode %.1f, wait %.1f, sleep %.1f, other %.1f",
                    udp ? "UDP" : "TCP", screen.width(), screen.height(), stream.width(), stream.height(),
                    captures / seconds, grabs / seconds, sent / seconds, ms(captureNanos), grabMs(), ms(scaleNanos), ms(encodeNanos),
                    ms(waitNanos), ms(sleepNanos), ms(other)));
        }
        periodStart = nowNanos;
        captures = 0;
        sent = 0;
        captureNanos = 0;
        grabs = 0;
        grabNanos = 0;
        scaleNanos = 0;
        encodeNanos = 0;
        waitNanos = 0;
        sleepNanos = 0;
    }

    /** Average raw grab time of the period; 0 when nothing was grabbed. */
    private double grabMs() {
        return grabs == 0 ? 0.0 : grabNanos / 1e6 / grabs;
    }

    /** Average per capture of the period. */
    private double ms(long nanos) {
        return nanos / 1e6 / captures;
    }
}
