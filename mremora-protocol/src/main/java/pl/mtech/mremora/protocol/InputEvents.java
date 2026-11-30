package pl.mtech.mremora.protocol;

import java.util.List;
import pl.mtech.mremora.protocol.input.InputBatch;
import pl.mtech.mremora.protocol.input.NumberedInput;

/**
 * Viewer to agent (protocol v3): a batch of numbered input events over TCP; same content as a UDP {@code INPUT}
 * packet. Numbers strictly increase; the encoded batch is at most {@value #MAX_BYTES} bytes.
 *
 * @param prev the viewer's pending event just before the first of {@code events}, 0 when none (see
 *             {@link InputBatch}): the agent applies the batch only once it has applied {@code prev}
 */
public record InputEvents(long prev, List<NumberedInput> events) implements Message {

    /** Largest encoded batch (one UDP packet's payload). */
    public static final int MAX_BYTES = 1169;

    /** A batch starting at the oldest pending event ({@code prev} 0). */
    public InputEvents(List<NumberedInput> events) {
        this(0, events);
    }

    public InputEvents {
        events = List.copyOf(events);
        if (events.isEmpty() || events.size() > InputBatch.MAX_EVENTS) {
            throw new IllegalArgumentException("events must be 1.." + InputBatch.MAX_EVENTS + ", was " + events.size());
        }
        if (prev < 0 || prev >= events.getFirst().number()) {
            throw new IllegalArgumentException("prev must be in [0, first number)");
        }
        long previous = 0;
        int size = InputBatch.HEADER_BYTES;
        for (NumberedInput in : events) {
            if (in.number() <= previous) {
                throw new IllegalArgumentException("numbers must strictly increase");
            }
            previous = in.number();
            size += InputBatch.encodedSize(in);
        }
        if (size > MAX_BYTES) {
            throw new IllegalArgumentException("encoded batch of %d bytes exceeds %d".formatted(size, MAX_BYTES));
        }
    }
}
