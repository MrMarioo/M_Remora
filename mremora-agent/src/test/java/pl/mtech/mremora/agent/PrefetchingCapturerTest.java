package pl.mtech.mremora.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import pl.mtech.mremora.protocol.ScreenInfo;

class PrefetchingCapturerTest {

    /** Generous upper bound for anything that should happen "now"; only reached when a test fails. */
    private static final Duration WAIT = Duration.ofSeconds(5);

    private final Semaphore permits = new Semaphore(0);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicLong clock = new AtomicLong();
    private final AtomicReference<IntFunction<Throwable>> failOn = new AtomicReference<>(n -> null);
    private final AtomicInteger grabs = new AtomicInteger();
    private final AtomicBoolean breakClockOnPrefetchThread = new AtomicBoolean();
    private final AtomicLong grabAdvance = new AtomicLong();
    private final ScreenInfo info = new ScreenInfo(1, 1, 100);
    private final ScreenCapturer fake = new ScreenCapturer() {
        @Override
        public ScreenInfo info() {
            return info;
        }

        @Override
        public BufferedImage capture() {
            permits.acquireUninterruptibly();
            int n = calls.incrementAndGet();
            clock.addAndGet(grabAdvance.get());
            Throwable t = failOn.get().apply(n);
            if (t instanceof RuntimeException e) {
                throw e;
            }
            if (t instanceof Error e) {
                throw e;
            }
            var image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
            image.setRGB(0, 0, n);
            return image;
        }
    };
    private final IllegalStateException clockBoom = new IllegalStateException("clock broke");
    private PrefetchingCapturer capturer;

    @AfterEach
    void tearDown() {
        if (capturer != null) {
            capturer.close();
        }
        permits.release(100);
    }

    private PrefetchingCapturer create(LongConsumer onGrab) {
        capturer = new PrefetchingCapturer(fake, Duration.ofMillis(50), () -> {
            if (breakClockOnPrefetchThread.get()
                    && Thread.currentThread().getName().equals(PrefetchingCapturer.THREAD_NAME)) {
                throw clockBoom;
            }
            return clock.get();
        }, onGrab);
        return capturer;
    }

    private PrefetchingCapturer create() {
        return create(ns -> grabs.incrementAndGet());
    }

    private static int colorOf(BufferedImage image) {
        return image.getRGB(0, 0) & 0xFFFFFF;
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static boolean prefetchThreadAlive() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.getName().equals(PrefetchingCapturer.THREAD_NAME) && t.isAlive());
    }

    @Test
    void firstCaptureWaitsForAFreshImageThenPrefetches() throws InterruptedException {
        create();
        permits.release();

        assertThat(colorOf(capturer.capture())).isEqualTo(1);

        permits.release();
        await(() -> grabs.get() == 2);
    }

    @Test
    void onGrabFailureDoesNotStopCapturing() throws InterruptedException {
        var first = new AtomicBoolean(true);
        create(ns -> {
            grabs.incrementAndGet();
            if (first.getAndSet(false)) {
                throw new IllegalStateException("callback boom");
            }
        });
        permits.release(2);

        assertThat(colorOf(capturer.capture())).isEqualTo(1);
        await(() -> grabs.get() == 2);
        assertThat(colorOf(capturer.capture())).isEqualTo(2);
    }

    @Test
    void deadThreadReleasesTheCaller() {
        create();
        breakClockOnPrefetchThread.set(true);
        permits.release();

        assertThatThrownBy(capturer::capture).isInstanceOf(IllegalStateException.class).hasCause(clockBoom);
        assertThatThrownBy(capturer::capture).isInstanceOf(IllegalStateException.class).hasCause(clockBoom);
    }

    @Test
    void secondCaptureReturnsThePrefetchedImage() throws InterruptedException {
        create();
        permits.release();
        capturer.capture();
        clock.addAndGet(Duration.ofMillis(30).toNanos());
        permits.release();
        await(() -> grabs.get() == 2);

        assertThat(colorOf(capturer.capture())).isEqualTo(2);
    }

    @Test
    void neverMoreThanOneAhead() throws InterruptedException {
        create();
        permits.release();
        capturer.capture();
        permits.release(5);
        Thread.sleep(200);

        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void staleImageIsReplaced() throws InterruptedException {
        create();
        permits.release(2);
        capturer.capture();
        await(() -> grabs.get() == 2);
        clock.addAndGet(Duration.ofMillis(51).toNanos());
        permits.release();

        assertThat(colorOf(capturer.capture())).isEqualTo(3);
    }

    @Test
    void slowCallerGetsNoPrefetch() throws InterruptedException {
        create();
        permits.release(2);
        assertThat(colorOf(capturer.capture())).isEqualTo(1);
        await(() -> grabs.get() == 2);
        clock.addAndGet(Duration.ofMillis(80).toNanos());
        permits.release();

        assertThat(colorOf(capturer.capture())).isEqualTo(3);

        permits.release(5);
        Thread.sleep(200);
        assertThat(calls.get()).isEqualTo(3);
    }

    /**
     * A caller that waited for an on-demand grab must still count as fast: the interval is measured from the
     * previous return, so the grab time spent inside capture() does not switch prefetching off.
     */
    @Test
    void prefetchReengagesAfterAnOnDemandGrab() throws InterruptedException {
        grabAdvance.set(Duration.ofMillis(26).toNanos());
        create();
        permits.release();
        assertThat(colorOf(capturer.capture())).isEqualTo(1);

        // the prefetch grab 2 is blocked on its permit, so the next call has to wait for it (on demand)
        clock.addAndGet(Duration.ofMillis(30).toNanos());
        var second = new AtomicReference<BufferedImage>();
        Thread caller = Thread.ofPlatform().start(() -> second.set(capturer.capture()));
        await(() -> caller.getState() == Thread.State.WAITING);
        permits.release();
        caller.join(WAIT.toMillis());
        assertThat(colorOf(second.get())).isEqualTo(2);

        // 30 ms between return and the next call is inside the old band; prefetch must have been started
        permits.release();
        await(() -> calls.get() == 3);
        clock.addAndGet(Duration.ofMillis(30).toNanos());

        assertThat(colorOf(capturer.capture())).isEqualTo(3);
    }

    @Test
    void failureReachesTheCallerAndTheNextCaptureWorks() throws InterruptedException {
        var boom = new IllegalStateException("boom");
        failOn.set(n -> n == 2 ? boom : null);
        create();
        permits.release(2);
        capturer.capture();
        await(() -> calls.get() == 2);

        assertThatThrownBy(capturer::capture).isSameAs(boom);

        permits.release();
        assertThat(colorOf(capturer.capture())).isEqualTo(3);
    }

    @Test
    void errorReachesTheCaller() {
        var oom = new OutOfMemoryError("boom");
        failOn.set(n -> n == 1 ? oom : null);
        create();
        permits.release();

        assertThatThrownBy(capturer::capture).isSameAs(oom);
    }

    @Test
    void interruptedCallerKeepsTheFlag() throws InterruptedException {
        create();
        var thrown = new AtomicReference<Throwable>();
        var flag = new AtomicReference<Boolean>();
        Thread caller = Thread.ofPlatform().start(() -> {
            try {
                capturer.capture();
            } catch (Throwable t) {
                thrown.set(t);
                flag.set(Thread.currentThread().isInterrupted());
            }
        });
        await(() -> caller.getState() == Thread.State.WAITING);
        caller.interrupt();
        caller.join(WAIT.toMillis());

        assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
        assertThat(flag.get()).isTrue();

        permits.release();
        var result = new AtomicReference<BufferedImage>();
        Thread other = Thread.ofPlatform().start(() -> result.set(capturer.capture()));
        other.join(WAIT.toMillis());
        assertThat(result.get()).isNotNull();
        assertThat(colorOf(result.get())).isEqualTo(1);
    }

    @Test
    void closeStopsTheThread() throws InterruptedException {
        create();
        permits.release();
        capturer.capture();
        assertThat(prefetchThreadAlive()).isTrue();

        capturer.close();
        permits.release(); // the fake grab ignores interrupts; let the running prefetch finish

        await(() -> !prefetchThreadAlive());
        assertThatThrownBy(capturer::capture).isInstanceOf(IllegalStateException.class);
        capturer.close();
    }

    @Test
    void grabTimeIsReported() {
        var reported = new AtomicLong(-1);
        grabAdvance.set(Duration.ofMillis(26).toNanos());
        create(reported::set);
        permits.release();

        capturer.capture();

        assertThat(reported.get()).isEqualTo(26_000_000L);
    }

    @Test
    void infoDelegates() {
        create();

        assertThat(capturer.info()).isEqualTo(fake.info());
    }
}
