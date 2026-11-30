package pl.mtech.mremora.viewer;

import pl.mtech.mremora.protocol.MouseButton;

/**
 * Where {@link InputTranslator} puts the mouse input, in agent screen pixels: {@link LegacyInput} (protocol v1/v2,
 * one message per event) or {@link ViewerInput} (v3, numbered events). Called on the JavaFX application thread.
 */
interface InputSink {

    /** The pointer moved to ({@code x}, {@code y}). */
    void move(int x, int y);

    /**
     * {@code button} went down or up at ({@code x}, {@code y}); the sink places the pointer there (a separate move
     * on v1/v2, the event's own position on v3).
     */
    void button(MouseButton.Button button, boolean pressed, int x, int y);

    /** The wheel turned by {@code notches} (positive = down) with the pointer at ({@code x}, {@code y}). */
    void wheel(int notches, int x, int y);

    /**
     * {@code button} went up without a fresh pointer position (focus loss, no image); ({@code x}, {@code y}) is the
     * last position sent. By default the same as {@link #button button(button, false, x, y)}.
     */
    default void releaseInPlace(MouseButton.Button button, int x, int y) {
        button(button, false, x, y);
    }
}
