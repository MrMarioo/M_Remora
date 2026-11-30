package pl.mtech.mremora.protocol.input;

import java.util.Objects;

/** An input event with its sequence number ({@code >= 1}, assigned by the viewer). */
public record NumberedInput(long number, InputEvent event) {
    public NumberedInput {
        Objects.requireNonNull(event, "event");
        if (number < 1) {
            throw new IllegalArgumentException("number must be >= 1: " + number);
        }
    }
}
