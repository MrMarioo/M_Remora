package pl.mtech.mremora.agent;

import java.awt.image.BufferedImage;
import java.time.Duration;
import java.util.Objects;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import pl.mtech.mremora.protocol.ScreenInfo;

/**
 * {@link ScreenCapturer} wrapper that grabs the next image on its own thread while the caller is still
 * busy with the previous one.
 *
 * <p>At most one image is kept ahead. An image is only handed out if it was finished at most
 * {@code maxAge} ago; older ones are dropped and grabbed again on demand. A prefetch is started after
 * an image is taken only when the caller is fast, that is when at most {@code maxAge} passed between the
 * previous {@link #capture()} call handing out its image and the current call. (Measured from the return, so the
 * time a caller waited for an on-demand grab does not count as caller slowness.) All state lives under a single monitor.
 */
final class PrefetchingCapturer implements ScreenCapturer, AutoCloseable {

    /** Name of the prefetch thread. */
    static final String THREAD_NAME = "mremora-capture-prefetch";

    private static final System.Logger LOG = System.getLogger(PrefetchingCapturer.class.getName());

    private final ScreenCapturer delegate;
    private final long maxAgeNanos;
    private final LongSupplier nanoClock;
    private final LongConsumer onGrab;

    private final Object lock = new Object();
    private Thread thread;
    private boolean closed;
    private boolean dead;
    private boolean requested;
    private boolean grabbing;
    private BufferedImage slot;
    private long slotFinishedAt;
    private Throwable failure;
    private boolean hasLastReturn;
    private long lastReturnAt;
    private Throwable deathCause;

    /**
     * Creates the wrapper; the prefetch thread starts lazily on the first {@link #capture()}.
     *
     * @param delegate real screen source
     * @param maxAge   maximum age of an image handed out, counted from the end of its grab
     * @param nanoClock monotonic clock in nanoseconds
     * @param onGrab   receives the duration of each {@code delegate.capture()} in ns, on the prefetch thread
     */
    PrefetchingCapturer(ScreenCapturer delegate, Duration maxAge, LongSupplier nanoClock, LongConsumer onGrab) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.maxAgeNanos = Objects.requireNonNull(maxAge, "maxAge").toNanos();
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.onGrab = Objects.requireNonNull(onGrab, "onGrab");
    }

    @Override
    public ScreenInfo info() {
        return delegate.info();
    }

    /**
     * Returns an image finished at most {@code maxAge} ago, waiting for a grab if needed.
     *
     * @throws IllegalStateException if closed, or if the waiting thread is interrupted (its flag is kept)
     */
    @Override
    public BufferedImage capture() {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("closed");
            }
            if (dead) {
                throw died();
            }
            startThreadIfNeeded();
            long now = nanoClock.getAsLong();
            boolean prefetchAfter = !hasLastReturn || now - lastReturnAt <= maxAgeNanos;
            while (true) {
                if (closed) {
                    throw new IllegalStateException("closed");
                }
                if (dead) {
                    throw died();
                }
                if (failure != null) {
                    Throwable f = failure;
                    failure = null;
                    throw rethrow(f);
                }
                if (slot != null) {
                    if (nanoClock.getAsLong() - slotFinishedAt <= maxAgeNanos) {
                        BufferedImage image = slot;
                        slot = null;
                        if (prefetchAfter) {
                            request();
                        }
                        hasLastReturn = true;
                        lastReturnAt = nanoClock.getAsLong();
                        return image;
                    }
                    slot = null;
                }
                if (!grabbing) {
                    request();
                }
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while waiting for a screen image", e);
                }
            }
        }
    }

    /** Stops the prefetch thread (interrupting it, without waiting for a running grab). Idempotent. */
    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            slot = null;
            if (thread != null) {
                thread.interrupt();
            }
            lock.notifyAll();
        }
    }

    /** Must hold the lock. */
    private IllegalStateException died() {
        return new IllegalStateException("prefetch thread died", deathCause);
    }

    private static RuntimeException rethrow(Throwable f) {
        if (f instanceof RuntimeException e) {
            throw e;
        }
        if (f instanceof Error e) {
            throw e;
        }
        return new IllegalStateException("screen capture failed", f);
    }

    /** Must hold the lock. Asks for one grab unless one is pending, running or already stored. */
    private void request() {
        if (!requested && !grabbing && slot == null) {
            requested = true;
            lock.notifyAll();
        }
    }

    /** Must hold the lock. */
    private void startThreadIfNeeded() {
        if (thread == null) {
            thread = Thread.ofPlatform().name(THREAD_NAME).daemon().priority(Thread.NORM_PRIORITY).unstarted(this::run);
            thread.start();
        }
    }

    /** Thread body; if it ever ends while not closed, waiting callers are released with an exception. */
    private void run() {
        Throwable cause = null;
        try {
            loop();
        } catch (Throwable t) {
            cause = t;
            throw t;
        } finally {
            synchronized (lock) {
                if (!closed) {
                    dead = true;
                    deathCause = cause;
                }
                grabbing = false;
                lock.notifyAll();
            }
        }
    }

    private void loop() {
        while (true) {
            synchronized (lock) {
                while (!closed && !requested) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        if (closed) {
                            return;
                        }
                    }
                }
                if (closed) {
                    return;
                }
                requested = false;
                grabbing = true;
            }
            BufferedImage image = null;
            Throwable error = null;
            long start = nanoClock.getAsLong();
            try {
                image = delegate.capture();
            } catch (Throwable t) {
                error = t;
            }
            long end = nanoClock.getAsLong();
            if (error == null) {
                try {
                    onGrab.accept(end - start);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "grab time callback failed", e);
                }
            }
            synchronized (lock) {
                grabbing = false;
                if (!closed) {
                    if (error != null) {
                        failure = error;
                    } else {
                        slot = image;
                        slotFinishedAt = end;
                    }
                }
                lock.notifyAll();
            }
        }
    }
}
