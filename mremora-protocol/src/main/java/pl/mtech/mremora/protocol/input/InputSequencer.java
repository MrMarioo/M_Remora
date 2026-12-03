package pl.mtech.mremora.protocol.input;

import java.util.ArrayList;
import java.util.List;
import pl.mtech.mremora.protocol.Message;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.MouseMove;
import pl.mtech.mremora.protocol.MouseWheel;

/**
 * Agent-side: applies numbered input events once, in number order (gaps allowed), skipping anything already applied.
 * A batch whose {@code prev} (the viewer's pending event before it) is not applied yet is ignored as a whole: an
 * earlier packet of the same send is missing, and applying this one would skip past it for good.
 * Turns each event into v2 messages for the input dispatcher; the wheel is a running total, scrolled by the
 * difference to the last applied total. Single owner thread, no Netty.
 */
public final class InputSequencer {

    private long highestApplied;
    private long wheelApplied;

    /** {@link #accept(long, List)} for a batch that starts at the oldest pending event ({@code prev} 0). */
    public List<Message> accept(List<NumberedInput> batch) {
        return accept(0, batch);
    }

    /**
     * Messages to dispatch for the not-yet-applied events of {@code batch}; none when {@code prev} is above
     * {@link #highestApplied()} (the batch is ignored entirely).
     */
    public List<Message> accept(long prev, List<NumberedInput> batch) {
        List<Message> out = new ArrayList<>();
        if (prev > highestApplied) {
            return out;
        }
        for (NumberedInput n : batch) {
            if (n.number() <= highestApplied) {
                continue;
            }
            highestApplied = n.number();
            switch (n.event()) {
                case InputEvent.Move m -> out.add(new MouseMove(m.x(), m.y()));
                case InputEvent.Button b -> {
                    out.add(new MouseMove(b.x(), b.y()));
                    out.add(new MouseButton(b.button(), b.pressed()));
                }
                case InputEvent.Wheel w -> {
                    out.add(new MouseMove(w.x(), w.y()));
                    long diff = w.totalNotches() - wheelApplied;
                    wheelApplied = w.totalNotches();
                    if (diff != 0) {
                        out.add(new MouseWheel((int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, diff))));
                    }
                }
            }
        }
        return out;
    }

    /** Highest event number applied so far (0 at start). */
    public long highestApplied() {
        return highestApplied;
    }
}
