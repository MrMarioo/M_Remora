package pl.mtech.mremora.protocol.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import pl.mtech.mremora.protocol.MouseButton;

class InputBatchTest {

    @Test
    void inputBatchRoundTripsAllKinds() {
        List<NumberedInput> events = List.of(
                new NumberedInput(1, new InputEvent.Move(0, 65_535)),
                new NumberedInput(3, new InputEvent.Button(MouseButton.Button.LEFT, true, 10, 20)),
                new NumberedInput(4, new InputEvent.Button(MouseButton.Button.MIDDLE, false, 11, 21)),
                new NumberedInput(9, new InputEvent.Button(MouseButton.Button.RIGHT, true, 12, 22)),
                new NumberedInput(Long.MAX_VALUE, new InputEvent.Wheel(5, 30, 40)));

        byte[] wire = InputBatch.encode(0, events, 1169);

        assertThat(InputBatch.decode(wire)).contains(new InputBatch.Batch(0, events));
    }

    /** Final review C-1: the batch names the pending event just before its first one ({@code prev}). */
    @Test
    void prevRoundTripsAndMustPrecedeTheFirstEvent() {
        List<NumberedInput> events = List.of(new NumberedInput(90, new InputEvent.Move(1, 2)));

        byte[] wire = InputBatch.encode(89, events, 1169);

        assertThat(wire).hasSize(InputBatch.HEADER_BYTES + 13);
        assertThat(InputBatch.decode(wire)).contains(new InputBatch.Batch(89, events));
        assertThatThrownBy(() -> InputBatch.encode(90, events, 1169)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InputBatch.encode(-1, events, 1169)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void wheelCarriesNegativeTotal() {
        List<NumberedInput> events = List.of(new NumberedInput(2, new InputEvent.Wheel(Long.MIN_VALUE, 1, 2)),
                new NumberedInput(3, new InputEvent.Wheel(-7, 1, 2)));

        assertThat(InputBatch.decode(InputBatch.encode(0, events, 1169)).map(InputBatch.Batch::events))
                .contains(events);
    }

    @Test
    void encodeStopsAtMaxBytesFromOldest() {
        List<NumberedInput> events = new ArrayList<>();
        for (int i = 1; i <= 200; i++) {
            events.add(new NumberedInput(i, new InputEvent.Move(i, i)));
        }

        byte[] wire = InputBatch.encode(0, events, 1169);

        // 9 B header (u64 prev, u8 count) + 89 moves of 13 B = 1166 B fits in 1169; a 90th (1179) does not.
        assertThat(wire).hasSize(9 + 89 * 13);
        assertThat(InputBatch.decode(wire).map(InputBatch.Batch::events)).contains(events.subList(0, 89));
    }

    @Test
    void encodeRejectsEmptyOversizedFirstAndNonIncreasing() {
        var move = new NumberedInput(1, new InputEvent.Move(0, 0));
        assertThatThrownBy(() -> InputBatch.encode(0, List.of(), 1169)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InputBatch.encode(0, List.of(move), 21)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InputBatch.encode(0, List.of(move, move), 1169))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(InputBatch.encode(0, List.of(move), 22)).hasSize(22);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalid")
    void decodeRejects(String name, byte[] payload) {
        assertThat(InputBatch.decode(payload)).isEmpty();
    }

    static Stream<Arguments> invalid() {
        byte[] ok = move(1);
        byte[] prev0 = number(0);
        return Stream.of(
                Arguments.of("count 0", concat(prev0, new byte[] {0})),
                Arguments.of("empty", new byte[0]),
                Arguments.of("no count", prev0),
                Arguments.of("descending numbers", concat(prev0, new byte[] {2}, moveBody(5), moveBody(4))),
                Arguments.of("equal numbers", concat(prev0, new byte[] {2}, moveBody(5), moveBody(5))),
                Arguments.of("number 0", concat(prev0, new byte[] {1}, moveBody(0))),
                Arguments.of("prev not before the first", concat(number(5), new byte[] {1}, moveBody(5))),
                Arguments.of("prev >= 2^63", concat(number(-1), new byte[] {1}, moveBody(5))),
                Arguments.of("kind 9", concat(prev0, new byte[] {1}, number(1), new byte[] {9, 0, 0, 0, 0})),
                Arguments.of("button 4", concat(prev0, new byte[] {1}, number(1), new byte[] {2, 4, 1, 0, 0, 0, 0})),
                Arguments.of("button 0", concat(prev0, new byte[] {1}, number(1), new byte[] {2, 0, 1, 0, 0, 0, 0})),
                Arguments.of("pressed 2", concat(prev0, new byte[] {1}, number(1), new byte[] {2, 1, 2, 0, 0, 0, 0})),
                Arguments.of("truncated", java.util.Arrays.copyOf(ok, ok.length - 1)),
                Arguments.of("extra byte", concat(ok, new byte[] {0})),
                Arguments.of("count larger than data", concat(prev0, new byte[] {2}, moveBody(1))));
    }

    private static byte[] move(long number) {
        return concat(number(0), new byte[] {1}, moveBody(number));
    }

    private static byte[] moveBody(long number) {
        return concat(number(number), new byte[] {1, 0, 1, 0, 2});
    }

    private static byte[] number(long n) {
        return java.nio.ByteBuffer.allocate(8).putLong(n).array();
    }

    private static byte[] concat(byte[]... parts) {
        var out = new java.io.ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
