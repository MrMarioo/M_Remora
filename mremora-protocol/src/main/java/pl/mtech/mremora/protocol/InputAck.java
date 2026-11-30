package pl.mtech.mremora.protocol;

/** Agent to viewer (protocol v3): the highest input event number applied so far. */
public record InputAck(long highestApplied) implements Message {
    public InputAck {
        if (highestApplied < 0) {
            throw new IllegalArgumentException("highestApplied must be >= 0: " + highestApplied);
        }
    }
}
