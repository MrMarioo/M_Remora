package pl.mtech.mremora.viewer;

import java.util.Objects;
import java.util.function.Consumer;
import pl.mtech.mremora.protocol.Message;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.MouseMove;
import pl.mtech.mremora.protocol.MouseWheel;

/**
 * Mouse input of protocol v1/v2: one message per event, as before v3. A press or release is preceded by a
 * {@link MouseMove} (the agent presses at the current OS cursor, which its local user may have moved), except a
 * {@link #releaseInPlace release in place}; the wheel sends a plain {@link MouseWheel} without a position.
 */
final class LegacyInput implements InputSink {

    private final Consumer<Message> out;

    LegacyInput(Consumer<Message> out) {
        this.out = Objects.requireNonNull(out, "out");
    }

    @Override
    public void move(int x, int y) {
        out.accept(new MouseMove(x, y));
    }

    @Override
    public void button(MouseButton.Button button, boolean pressed, int x, int y) {
        out.accept(new MouseMove(x, y));
        out.accept(new MouseButton(button, pressed));
    }

    @Override
    public void wheel(int notches, int x, int y) {
        out.accept(new MouseWheel(notches));
    }

    @Override
    public void releaseInPlace(MouseButton.Button button, int x, int y) {
        out.accept(new MouseButton(button, false));
    }
}
