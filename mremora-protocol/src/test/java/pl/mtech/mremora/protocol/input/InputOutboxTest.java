package pl.mtech.mremora.protocol.input;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import pl.mtech.mremora.protocol.MouseButton;

class InputOutboxTest {

    private static InputEvent.Move move(int i) {
        return new InputEvent.Move(i, i);
    }

    private static InputEvent.Button button(int i) {
        return new InputEvent.Button(MouseButton.Button.LEFT, i % 2 == 0, i, i);
    }

    @Test
    void numbersStartAtOneAndGrow() {
        InputOutbox o = new InputOutbox();
        assertThat(o.add(move(1), 0)).isEqualTo(InputOutbox.Added.OK);
        assertThat(o.add(move(2), 0)).isEqualTo(InputOutbox.Added.OK);
        assertThat(o.pending()).extracting(NumberedInput::number).containsExactly(1L, 2L);
    }

    @Test
    void ackRemovesUpToHighest() {
        InputOutbox o = new InputOutbox();
        for (int i = 0; i < 5; i++) {
            o.add(move(i), 0);
        }
        o.acked(3);
        assertThat(o.pending()).extracting(NumberedInput::number).containsExactly(4L, 5L);
        o.acked(2);
        o.acked(3);
        assertThat(o.pending()).extracting(NumberedInput::number).containsExactly(4L, 5L);
        o.acked(99);
        assertThat(o.pending()).isEmpty();
    }

    @Test
    void overflowEvictsOldestMoveKeepsNewest() {
        InputOutbox o = new InputOutbox();
        for (int i = 1; i <= InputOutbox.LIMIT; i++) {
            assertThat(o.add(move(i), 0)).isEqualTo(InputOutbox.Added.OK);
        }
        assertThat(o.add(move(200), 0)).isEqualTo(InputOutbox.Added.OK);
        List<NumberedInput> p = o.pending();
        assertThat(p).hasSize(InputOutbox.LIMIT);
        assertThat(p.getFirst().number()).isEqualTo(2L);
        assertThat(p.getLast().event()).isEqualTo(move(200));
        assertThat(p.getLast().number()).isEqualTo(129L);
    }

    @Test
    void overflowNeverEvictsButtons() {
        InputOutbox o = new InputOutbox();
        for (int i = 0; i < 64; i++) {
            o.add(button(i), 0);
        }
        for (int i = 0; i < 200; i++) {
            assertThat(o.add(move(i), 0)).isEqualTo(InputOutbox.Added.OK);
        }
        List<NumberedInput> p = o.pending();
        assertThat(p).hasSize(InputOutbox.LIMIT);
        assertThat(p.stream().filter(n -> n.event() instanceof InputEvent.Button)).hasSize(64);
        assertThat(p.getLast().event()).isEqualTo(move(199));
    }

    @Test
    void onlyButtonsOverflow() {
        InputOutbox o = new InputOutbox();
        for (int i = 0; i < InputOutbox.LIMIT; i++) {
            assertThat(o.add(button(i), 0)).isEqualTo(InputOutbox.Added.OK);
        }
        assertThat(o.add(button(1), 0)).isEqualTo(InputOutbox.Added.OVERFLOW);
        assertThat(o.pending()).hasSize(InputOutbox.LIMIT);
    }

    @Test
    void wheelEvictionKeepsNewestWheel() {
        InputOutbox o = new InputOutbox();
        o.add(o.wheel(1, 0, 0), 0);
        for (int i = 0; i < InputOutbox.LIMIT - 1; i++) {
            o.add(button(i), 0);
        }
        assertThat(o.totalWheelNotches()).isEqualTo(1);
        // ring full: 1 wheel + 127 buttons; the only wheel is the newest of its kind -> not evictable
        assertThat(o.add(button(1), 0)).isEqualTo(InputOutbox.Added.OVERFLOW);
        // a newer wheel makes the older one evictable
        assertThat(o.add(o.wheel(2, 0, 0), 0)).isEqualTo(InputOutbox.Added.OK);
        List<NumberedInput> p = o.pending();
        assertThat(p).hasSize(InputOutbox.LIMIT);
        assertThat(p.stream().filter(n -> n.event() instanceof InputEvent.Wheel)).hasSize(1);
        assertThat(((InputEvent.Wheel) p.getLast().event()).totalNotches()).isEqualTo(3L);
        assertThat(o.totalWheelNotches()).isEqualTo(3L);
    }

    @Test
    void resendDueAfterInterval() {
        InputOutbox o = new InputOutbox();
        assertThat(o.resendDue(1_000, 100)).isFalse();
        o.add(move(1), 0);
        o.sent(1_000);
        assertThat(o.resendDue(1_099, 100)).isFalse();
        assertThat(o.resendDue(1_100, 100)).isTrue();
        o.sent(1_100);
        assertThat(o.resendDue(1_150, 100)).isFalse();
        o.acked(1);
        assertThat(o.resendDue(9_000, 100)).isFalse();
    }
}
