package pl.mtech.mremora.protocol.input;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import pl.mtech.mremora.protocol.Message;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.MouseMove;
import pl.mtech.mremora.protocol.MouseWheel;

class InputSequencerTest {

    private static NumberedInput mv(long n) {
        return new NumberedInput(n, new InputEvent.Move((int) n, (int) n));
    }

    private static NumberedInput btn(long n, boolean pressed) {
        return new NumberedInput(n, new InputEvent.Button(MouseButton.Button.LEFT, pressed, 7, 8));
    }

    private static NumberedInput wh(long n, long total) {
        return new NumberedInput(n, new InputEvent.Wheel(total, 4, 5));
    }

    @Test
    void appliesInNumberOrderSkippingGaps() {
        InputSequencer s = new InputSequencer();
        assertThat(s.highestApplied()).isZero();
        List<Message> out = s.accept(List.of(mv(3), mv(5), mv(9)));
        assertThat(out).containsExactly(new MouseMove(3, 3), new MouseMove(5, 5), new MouseMove(9, 9));
        assertThat(s.highestApplied()).isEqualTo(9L);
    }

    @Test
    void sequencerSkipsAppliedAcrossChannels() {
        InputSequencer s = new InputSequencer();
        List<NumberedInput> batch = List.of(mv(1), mv(2));
        assertThat(s.accept(batch)).hasSize(2);
        assertThat(s.accept(batch)).isEmpty();
        InputSequencer t = new InputSequencer();
        t.accept(List.of(mv(1), mv(2), mv(3), mv(4), mv(5), mv(6), mv(7)));
        assertThat(t.accept(List.of(mv(1), mv(2), mv(3), mv(4), mv(5)))).isEmpty();
        assertThat(t.highestApplied()).isEqualTo(7L);
    }

    @Test
    void buttonMovesFirst() {
        InputSequencer s = new InputSequencer();
        assertThat(s.accept(List.of(btn(1, true))))
                .containsExactly(new MouseMove(7, 8), new MouseButton(MouseButton.Button.LEFT, true));
    }

    @Test
    void wheelAppliesDifference() {
        InputSequencer s = new InputSequencer();
        assertThat(s.accept(List.of(wh(1, 3))))
                .containsExactly(new MouseMove(4, 5), new MouseWheel(3));
        assertThat(s.accept(List.of(wh(2, 3)))).containsExactly(new MouseMove(4, 5));
        assertThat(s.accept(List.of(wh(3, 1))))
                .containsExactly(new MouseMove(4, 5), new MouseWheel(-2));
    }

    @Test
    void wheelDifferenceClampedToInt() {
        InputSequencer s = new InputSequencer();
        assertThat(s.accept(List.of(wh(1, 10_000_000_000L))))
                .containsExactly(new MouseMove(4, 5), new MouseWheel(Integer.MAX_VALUE));
    }

    @Test
    void pressThenReleaseOnceEach() {
        InputSequencer s = new InputSequencer();
        List<Message> all = new java.util.ArrayList<>();
        all.addAll(s.accept(List.of(btn(1, true))));
        all.addAll(s.accept(List.of(btn(1, true), btn(2, false))));
        all.addAll(s.accept(List.of(btn(1, true), btn(2, false))));
        assertThat(all.stream().filter(m -> m instanceof MouseButton b && b.pressed())).hasSize(1);
        assertThat(all.stream().filter(m -> m instanceof MouseButton b && !b.pressed())).hasSize(1);
    }

    /**
     * Final review C-1: the second packet of a send (prev = the last event of the first) arrives without the first:
     * it is ignored entirely, so the first one's events (here the press of a drag) are applied when it comes again.
     */
    @Test
    void secondPacketWithoutFirstIsNotApplied() {
        InputSequencer s = new InputSequencer();

        assertThat(s.accept(3, List.of(mv(4), btn(5, false)))).isEmpty(); // P2, whose prev 3 was never applied
        assertThat(s.highestApplied()).isZero();

        assertThat(s.accept(0, List.of(mv(1), btn(2, true), mv(3)))).hasSize(4); // P1 (resent)
        assertThat(s.accept(3, List.of(mv(4), btn(5, false)))).hasSize(3);       // P2 (resent)
        assertThat(s.highestApplied()).isEqualTo(5L);
    }

    /** An evicted event is not pending: prev skips it, so a deliberate gap still applies. */
    @Test
    void evictionGapStillApplies() {
        InputSequencer s = new InputSequencer();
        assertThat(s.accept(0, List.of(mv(1), mv(2)))).hasSize(2);

        // 3..6 were evicted from the outbox: the next pending batch starts at 7 with prev 2.
        assertThat(s.accept(2, List.of(mv(7), mv(8)))).hasSize(2);
        assertThat(s.highestApplied()).isEqualTo(8L);
    }

    /** A repeat whose prev is already applied is still accepted (and skipped event by event). */
    @Test
    void repeatWithAppliedPrevIsSkippedEventByEvent() {
        InputSequencer s = new InputSequencer();
        s.accept(0, List.of(mv(1), mv(2), mv(3)));
        assertThat(s.accept(1, List.of(mv(2), mv(3), mv(4)))).containsExactly(new MouseMove(4, 4));
    }
}
