package pl.mtech.mremora.viewer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pl.mtech.mremora.protocol.Message;
import pl.mtech.mremora.protocol.MouseButton;
import pl.mtech.mremora.protocol.MouseMove;
import pl.mtech.mremora.protocol.MouseWheel;

class InputTranslatorTest {

    private final List<Message> out = new ArrayList<>();
    private InputTranslator translator;

    @BeforeEach
    void setUp() {
        translator = new InputTranslator(new LegacyInput(out::add));
        translator.setViewport(Viewport.fit(32, 16, 64, 32));
    }

    private void pillarbox() {
        translator.setViewport(Viewport.fit(32, 16, 100, 32));
    }

    @Test
    void moveInsideImageSendsAgentPixels() {
        translator.moved(20, 10);
        assertThat(out).containsExactly(new MouseMove(10, 5));
    }

    @Test
    void repeatedPointIsNotResent() {
        translator.moved(20, 10);
        translator.moved(21, 11);
        assertThat(out).containsExactly(new MouseMove(10, 5));
    }

    @Test
    void moveOutsideImageWithoutButtonIsIgnored() {
        pillarbox();
        translator.moved(5, 10);
        assertThat(out).isEmpty();
    }

    @Test
    void clickSendsMoveThenPress() {
        translator.pressed(MouseButton.Button.LEFT, 20, 10);
        assertThat(out).containsExactly(new MouseMove(10, 5), new MouseButton(MouseButton.Button.LEFT, true));
    }

    @Test
    void pressAtUnchangedPointStillSendsMove() {
        translator.moved(20, 10);
        translator.pressed(MouseButton.Button.LEFT, 20, 10);
        assertThat(out).containsExactly(
                new MouseMove(10, 5), new MouseMove(10, 5), new MouseButton(MouseButton.Button.LEFT, true));
    }

    @Test
    void releaseAtUnchangedPointStillSendsMove() {
        translator.pressed(MouseButton.Button.LEFT, 20, 10);
        translator.released(MouseButton.Button.LEFT, 20, 10);
        assertThat(out).containsExactly(
                new MouseMove(10, 5),
                new MouseButton(MouseButton.Button.LEFT, true),
                new MouseMove(10, 5),
                new MouseButton(MouseButton.Button.LEFT, false));
    }

    @Test
    void pressOutsideImageIsIgnored() {
        pillarbox();
        translator.pressed(MouseButton.Button.LEFT, 5, 10);
        translator.released(MouseButton.Button.LEFT, 5, 10);
        assertThat(out).isEmpty();
    }

    @Test
    void dragOutsideIsClampedAndReleaseArrives() {
        translator.pressed(MouseButton.Button.LEFT, 20, 10);
        translator.moved(500, -50);
        translator.released(MouseButton.Button.LEFT, 500, -50);
        assertThat(out).containsExactly(
                new MouseMove(10, 5),
                new MouseButton(MouseButton.Button.LEFT, true),
                new MouseMove(31, 0),
                new MouseMove(31, 0),
                new MouseButton(MouseButton.Button.LEFT, false));
    }

    @Test
    void doublePressIsSentOnce() {
        translator.pressed(MouseButton.Button.LEFT, 20, 10);
        translator.pressed(MouseButton.Button.LEFT, 20, 10);
        assertThat(out).containsExactly(new MouseMove(10, 5), new MouseButton(MouseButton.Button.LEFT, true));
    }

    @Test
    void releaseAllReleasesHeldButtonsOnce() {
        translator.pressed(MouseButton.Button.RIGHT, 20, 10);
        translator.pressed(MouseButton.Button.LEFT, 20, 10);
        translator.releaseAll();
        assertThat(out).endsWith(
                new MouseButton(MouseButton.Button.LEFT, false), new MouseButton(MouseButton.Button.RIGHT, false));
        int size = out.size();
        translator.releaseAll();
        assertThat(out).hasSize(size);
    }

    @Test
    void wheelUpIsNegative() {
        translator.scrolled(40, 40);
        assertThat(out).containsExactly(new MouseWheel(-1));
        out.clear();
        translator.scrolled(-80, 40);
        assertThat(out).containsExactly(new MouseWheel(2));
    }

    @Test
    void touchpadDeltasAccumulate() {
        for (int i = 0; i < 3; i++) {
            translator.scrolled(-10, 40);
            assertThat(out).isEmpty();
        }
        translator.scrolled(-10, 40);
        assertThat(out).containsExactly(new MouseWheel(1));
    }

    @Test
    void zeroMultiplierFallsBackTo40() {
        translator.scrolled(-40, 0);
        assertThat(out).containsExactly(new MouseWheel(1));
    }

    @Test
    void emptyViewportIgnoresEverything() {
        translator.setViewport(Viewport.fit(32, 16, 0, 0));
        translator.moved(20, 10);
        translator.pressed(MouseButton.Button.LEFT, 20, 10);
        assertThat(out).isEmpty();
    }

    @Test
    void releaseWithEmptyViewportStillSendsButtonUp() {
        translator.pressed(MouseButton.Button.LEFT, 20, 10);
        translator.setViewport(Viewport.fit(32, 16, 0, 0));
        translator.released(MouseButton.Button.LEFT, 20, 10);
        assertThat(out).containsExactly(
                new MouseMove(10, 5),
                new MouseButton(MouseButton.Button.LEFT, true),
                new MouseButton(MouseButton.Button.LEFT, false));
    }

    @Test
    void residualCarriesOver() {
        translator.scrolled(-60, 40);
        assertThat(out).containsExactly(new MouseWheel(1));
        translator.scrolled(-20, 40);
        assertThat(out).containsExactly(new MouseWheel(1), new MouseWheel(1));
    }

    @Test
    void nonFiniteWheelIgnored() {
        translator.scrolled(Double.NaN, 40);
        translator.scrolled(Double.POSITIVE_INFINITY, 40);
        translator.scrolled(-40, 40);
        assertThat(out).containsExactly(new MouseWheel(1));
    }

    // v3: what the translator tells its InputSink (positions for buttons and the wheel).

    /** Records the sink calls as text. */
    private static final class RecordingSink implements InputSink {
        final List<String> calls = new ArrayList<>();

        @Override
        public void move(int x, int y) {
            calls.add("move " + x + "," + y);
        }

        @Override
        public void button(MouseButton.Button button, boolean pressed, int x, int y) {
            calls.add((pressed ? "press " : "release ") + button + " " + x + "," + y);
        }

        @Override
        public void wheel(int notches, int x, int y) {
            calls.add("wheel " + notches + " " + x + "," + y);
        }
    }

    @Test
    void sinkGetsButtonPositions() {
        RecordingSink sink = new RecordingSink();
        InputTranslator t = new InputTranslator(sink);
        t.setViewport(Viewport.fit(32, 16, 64, 32));

        t.pressed(MouseButton.Button.LEFT, 20, 10);
        t.moved(500, -50);
        t.released(MouseButton.Button.LEFT, 500, -50);

        assertThat(sink.calls).containsExactly("press LEFT 10,5", "move 31,0", "release LEFT 31,0");
    }

    @Test
    void releaseInPlaceUsesTheLastPosition() {
        RecordingSink sink = new RecordingSink();
        InputTranslator t = new InputTranslator(sink);
        t.setViewport(Viewport.fit(32, 16, 64, 32));
        t.pressed(MouseButton.Button.RIGHT, 20, 10);
        t.moved(30, 12);

        t.releaseAll();

        assertThat(sink.calls).containsExactly("press RIGHT 10,5", "move 15,6", "release RIGHT 15,6");
    }

    @Test
    void wheelAtThePointerPosition() {
        RecordingSink sink = new RecordingSink();
        InputTranslator t = new InputTranslator(sink);
        t.setViewport(Viewport.fit(32, 16, 64, 32));

        t.scrolled(-40, 40, 20, 10);

        assertThat(sink.calls).containsExactly("wheel 1 10,5");
    }

    @Test
    void wheelOutsideTheImageUsesTheLastPointerPosition() {
        RecordingSink sink = new RecordingSink();
        InputTranslator t = new InputTranslator(sink);
        t.setViewport(Viewport.fit(32, 16, 100, 32)); // pillarbox: x < 18 is outside
        t.moved(30, 10);

        t.scrolled(-40, 40, 5, 10);

        assertThat(sink.calls).containsExactly("move 6,5", "wheel 1 6,5");
    }

    @Test
    void legacyWheelWithPositionIsStillAPlainMouseWheel() {
        translator.scrolled(-40, 40, 20, 10);
        assertThat(out).containsExactly(new MouseWheel(1));
    }

    @Test
    void wheelOffTheImageBeforeAnyMoveUsesTheNearestEdge() {
        RecordingSink sink = new RecordingSink();
        InputTranslator t = new InputTranslator(sink);
        t.setViewport(Viewport.fit(32, 16, 100, 32)); // pillarbox: image at x 18..81

        t.scrolled(-40, 40, 95, 10);

        assertThat(sink.calls).containsExactly("wheel 1 31,5");
    }
}
