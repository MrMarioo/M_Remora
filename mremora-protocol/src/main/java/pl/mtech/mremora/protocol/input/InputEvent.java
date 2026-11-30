package pl.mtech.mremora.protocol.input;

import java.util.Objects;
import pl.mtech.mremora.protocol.MouseButton;

/**
 * One mouse input event with absolute stream coordinates. The wheel carries a running total of notches since the
 * start of the session, so a lost or repeated event cannot change the final scroll position.
 */
public sealed interface InputEvent {

    /** Pointer moved to ({@code x}, {@code y}). */
    record Move(int x, int y) implements InputEvent {
        public Move {
            u16(x, "x");
            u16(y, "y");
        }
    }

    /** A button went down or up at ({@code x}, {@code y}). */
    record Button(MouseButton.Button button, boolean pressed, int x, int y) implements InputEvent {
        public Button {
            Objects.requireNonNull(button, "button");
            u16(x, "x");
            u16(y, "y");
        }
    }

    /** Wheel position: total notches since the session began (negative = scrolled the other way). */
    record Wheel(long totalNotches, int x, int y) implements InputEvent {
        public Wheel {
            u16(x, "x");
            u16(y, "y");
        }
    }

    private static void u16(int value, String what) {
        if (value < 0 || value > 0xFFFF) {
            throw new IllegalArgumentException(what + " out of u16 range: " + value);
        }
    }
}
