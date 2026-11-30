package pl.mtech.mremora.protocol.input;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import pl.mtech.mremora.protocol.MouseButton;

/**
 * Wire format of a batch of numbered input events (big-endian), the same in a UDP {@code INPUT} packet and in the TCP
 * {@code InputEvents} message:
 * <pre>
 * u64 prev | u8 count | count x (u64 number | u8 kind | body)
 *   kind 1 MOVE:   u16 x | u16 y
 *   kind 2 BUTTON: u8 button (1 LEFT, 2 MIDDLE, 3 RIGHT) | u8 pressed (0/1) | u16 x | u16 y
 *   kind 3 WHEEL:  i64 totalNotches | u16 x | u16 y
 * </pre>
 * Numbers are strictly increasing (gaps allowed). {@code prev} is the number of the viewer's pending event just before
 * this batch's first one, 0 when the batch starts at the oldest pending event: the agent applies a batch only once it
 * has applied {@code prev}, so a later packet of one send that overtakes (or outlives) an earlier one is not applied
 * past it (final review C-1). An event evicted from the outbox is not pending, so {@code prev} skips it. Stateless;
 * no Netty.
 */
public final class InputBatch {

    /** Most events in one batch ({@code count} is a u8). */
    public static final int MAX_EVENTS = 255;
    /** Bytes before the first event: {@code u64 prev | u8 count}. */
    public static final int HEADER_BYTES = 9;

    /**
     * A decoded batch.
     *
     * @param prev the pending event just before {@code events} (0: none), always below the first event's number
     */
    public record Batch(long prev, List<NumberedInput> events) {
        public Batch {
            events = List.copyOf(events);
        }
    }

    private static final int KIND_MOVE = 1;
    private static final int KIND_BUTTON = 2;
    private static final int KIND_WHEEL = 3;

    private InputBatch() {
    }

    /** Encoded size of one event, including its number and kind. */
    public static int encodedSize(NumberedInput input) {
        return 8 + 1 + switch (input.event()) {
            case InputEvent.Move m -> 4;
            case InputEvent.Button b -> 6;
            case InputEvent.Wheel w -> 12;
        };
    }

    /**
     * Encodes events from the oldest, as many as fit in {@code maxBytes} (and in {@link #MAX_EVENTS}).
     *
     * @param prev the pending event just before the first of {@code events}, 0 when they start at the oldest
     * @throws IllegalArgumentException for an empty list, numbers that do not strictly increase, a {@code prev} that is
     *         negative or not below the first number, or when even the first event does not fit
     */
    public static byte[] encode(long prev, List<NumberedInput> events, int maxBytes) {
        if (events.isEmpty()) {
            throw new IllegalArgumentException("no events to encode");
        }
        if (prev < 0 || prev >= events.getFirst().number()) {
            throw new IllegalArgumentException("prev %d must be in [0, %d)".formatted(prev, events.getFirst().number()));
        }
        int size = HEADER_BYTES;
        int count = 0;
        long previous = 0;
        for (NumberedInput in : events) {
            if (in.number() <= previous) {
                throw new IllegalArgumentException("numbers must strictly increase: %d after %d".formatted(in.number(), previous));
            }
            int next = size + encodedSize(in);
            if (count == MAX_EVENTS || next > maxBytes) {
                break;
            }
            size = next;
            count++;
            previous = in.number();
        }
        if (count == 0) {
            throw new IllegalArgumentException("first event does not fit in " + maxBytes + " bytes");
        }
        ByteBuffer out = ByteBuffer.allocate(size).putLong(prev).put((byte) count);
        for (int i = 0; i < count; i++) {
            NumberedInput in = events.get(i);
            out.putLong(in.number());
            switch (in.event()) {
                case InputEvent.Move(int x, int y) -> out.put((byte) KIND_MOVE).putShort((short) x).putShort((short) y);
                case InputEvent.Button(MouseButton.Button button, boolean pressed, int x, int y) ->
                        out.put((byte) KIND_BUTTON).put(buttonCode(button)).put((byte) (pressed ? 1 : 0))
                                .putShort((short) x).putShort((short) y);
                case InputEvent.Wheel(long total, int x, int y) ->
                        out.put((byte) KIND_WHEEL).putLong(total).putShort((short) x).putShort((short) y);
            }
        }
        return out.array();
    }

    /**
     * Decodes a batch. Empty when the payload is invalid: {@code count = 0}, non-increasing or zero numbers, a
     * {@code prev} not below the first number (or at least 2^63), unknown kind/button, {@code pressed} not 0/1,
     * truncated, or with trailing bytes.
     */
    public static Optional<Batch> decode(byte[] payload) {
        ByteBuffer p = ByteBuffer.wrap(payload);
        try {
            long prev = p.getLong();
            if (prev < 0) {
                return Optional.empty();
            }
            int count = p.get() & 0xFF;
            if (count == 0) {
                return Optional.empty();
            }
            List<NumberedInput> events = new ArrayList<>(count);
            long previous = prev;
            for (int i = 0; i < count; i++) {
                long number = p.getLong();
                if (number < 1 || number <= previous) { // also catches numbers >= 2^63 (negative as signed)
                    return Optional.empty();
                }
                previous = number;
                InputEvent event = switch (p.get() & 0xFF) {
                    case KIND_MOVE -> new InputEvent.Move(u16(p), u16(p));
                    case KIND_BUTTON -> {
                        MouseButton.Button button = button(p.get() & 0xFF);
                        int pressed = p.get() & 0xFF;
                        if (button == null || pressed > 1) {
                            yield null;
                        }
                        yield new InputEvent.Button(button, pressed == 1, u16(p), u16(p));
                    }
                    case KIND_WHEEL -> new InputEvent.Wheel(p.getLong(), u16(p), u16(p));
                    default -> null;
                };
                if (event == null) {
                    return Optional.empty();
                }
                events.add(new NumberedInput(number, event));
            }
            return p.hasRemaining() ? Optional.empty() : Optional.of(new Batch(prev, events));
        } catch (BufferUnderflowException e) {
            return Optional.empty();
        }
    }

    private static int u16(ByteBuffer p) {
        return p.getShort() & 0xFFFF;
    }

    private static byte buttonCode(MouseButton.Button button) {
        return switch (button) {
            case LEFT -> 1;
            case MIDDLE -> 2;
            case RIGHT -> 3;
        };
    }

    private static MouseButton.Button button(int code) {
        return switch (code) {
            case 1 -> MouseButton.Button.LEFT;
            case 2 -> MouseButton.Button.MIDDLE;
            case 3 -> MouseButton.Button.RIGHT;
            default -> null;
        };
    }
}
