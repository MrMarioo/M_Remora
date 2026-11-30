package pl.mtech.mremora.viewer;

import java.util.EnumSet;
import java.util.Objects;
import pl.mtech.mremora.protocol.MouseButton;

/**
 * Translates mouse events of the viewer window into input for the agent, given to an {@link InputSink}
 * ({@link LegacyInput} on protocol v1/v2, {@link ViewerInput} on v3).
 *
 * <p>View coordinates are mapped through the current {@link Viewport} to agent screen pixels. While a button is held,
 * positions outside the image are clamped to its edge so that drags and releases are never lost. Plain moves skip a
 * point equal to the last one sent; a press or release carries its position ({@link InputSink#button}), so the agent
 * acts there and not at the OS cursor, which its local user may have moved since. A release without a fresh position
 * (focus loss, no image) is a {@link InputSink#releaseInPlace release in place} at the last position sent. The wheel
 * carries the pointer position too. Single-threaded (JavaFX application thread); not thread-safe.
 */
final class InputTranslator {

    private static final double DEFAULT_NOTCH_PIXELS = 40;
    /** Position of a release in place, or of a wheel without a view point, before any position was sent. */
    private static final ImagePoint ORIGIN = new ImagePoint(0, 0);

    private final InputSink out;
    private final EnumSet<MouseButton.Button> held =
            EnumSet.noneOf(MouseButton.Button.class);
    private Viewport viewport;
    private ImagePoint lastSent;
    private double wheelResidual;

    InputTranslator(InputSink out) {
        this.out = Objects.requireNonNull(out, "out");
    }

    /** Sets the current viewport; {@code null} or an empty one makes all events except {@link #releaseAll()} ignored. */
    void setViewport(Viewport viewport) {
        this.viewport = viewport;
    }

    void moved(double vx, double vy) {
        if (!active()) {
            return;
        }
        if (held.isEmpty()) {
            viewport.toImage(vx, vy).ifPresent(this::sendMove);
        } else {
            sendMove(viewport.toImageClamped(vx, vy));
        }
    }

    void pressed(MouseButton.Button button, double vx, double vy) {
        if (!active() || held.contains(button)) {
            return;
        }
        viewport.toImage(vx, vy).ifPresent(point -> {
            lastSent = point;
            held.add(button);
            out.button(button, true, point.x(), point.y());
        });
    }

    void released(MouseButton.Button button, double vx, double vy) {
        if (!held.contains(button)) {
            return;
        }
        held.remove(button);
        if (active()) {
            ImagePoint point = viewport.toImageClamped(vx, vy);
            lastSent = point;
            out.button(button, false, point.x(), point.y());
        } else {
            releaseInPlace(button);
        }
    }

    /**
     * Like {@link #scrolled(double, double, double, double)} at the last pointer position sent ({@code 0, 0} before
     * any).
     */
    void scrolled(double deltaY, double multiplierY) {
        scrolled(deltaY, multiplierY, Double.NaN, Double.NaN);
    }

    /**
     * Accumulates scroll deltas; JavaFX positive deltaY means up, the protocol's positive notches mean down. The wheel
     * acts at the view point ({@code vx}, {@code vy}) when it is on the image, otherwise at the last pointer position
     * sent, or at the nearest image edge before any (on v3 the agent moves its cursor there first).
     */
    void scrolled(double deltaY, double multiplierY, double vx, double vy) {
        if (!active() || !Double.isFinite(deltaY)) {
            return;
        }
        wheelResidual += -deltaY / (multiplierY > 0 ? multiplierY : DEFAULT_NOTCH_PIXELS);
        int whole = (int) wheelResidual;
        if (whole != 0) {
            wheelResidual -= whole;
            ImagePoint at;
            if (Double.isFinite(vx) && Double.isFinite(vy)) {
                at = viewport.toImage(vx, vy)
                        .orElseGet(() -> lastSent != null ? lastSent : viewport.toImageClamped(vx, vy));
            } else {
                at = lastSent != null ? lastSent : ORIGIN;
            }
            out.wheel(whole, at.x(), at.y());
        }
    }

    /** Releases every held button (in LEFT, MIDDLE, RIGHT order) and clears the state, e.g. on focus loss. */
    void releaseAll() {
        for (var button : held) {
            releaseInPlace(button);
        }
        held.clear();
    }

    private void releaseInPlace(MouseButton.Button button) {
        ImagePoint at = lastSent != null ? lastSent : ORIGIN;
        out.releaseInPlace(button, at.x(), at.y());
    }

    private boolean active() {
        return viewport != null && !viewport.isEmpty();
    }

    private void sendMove(ImagePoint point) {
        if (!point.equals(lastSent)) {
            lastSent = point;
            out.move(point.x(), point.y());
        }
    }
}
