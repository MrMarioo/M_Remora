package pl.mtech.mremora.agent;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import pl.mtech.mremora.protocol.RectPixels;
import pl.mtech.mremora.protocol.StreamConfig;
import pl.mtech.mremora.protocol.TileUpdate;
import pl.mtech.mremora.protocol.TileUpdate.Encoding;
import pl.mtech.mremora.protocol.TileUpdate.Rect;
import pl.mtech.mremora.protocol.udp.TileDelivery;
import pl.mtech.mremora.protocol.udp.TileFragment;
import pl.mtech.mremora.protocol.udp.UdpImageSender;

/**
 * Produces tile frames: captures, scales, diffs against the viewer's reference image and encodes the changed
 * rectangles. {@link #next()} (v2, TCP) splits them into parts of at most {@link #MAX_PART_BYTES};
 * {@link #nextForUdp} (v3 over UDP) returns them as one {@link UdpFrame} of smaller rectangles, together with the
 * tiles the UDP sender forced. Both share one reference image and one sequence.
 *
 * <p>Epoch: starts at 0 and grows by one where an existing reference is dropped because the stream size changed, and
 * at every {@link #startNewEpoch()} (a transport switch), which drops the reference itself; the size change that a
 * new {@link #capStream cap} causes at the next capture is then part of that one bump. The first frame and a
 * {@code StreamConfig} that yields the same size keep it. Exhausting the u16 epoch is not wrapped: the sender and
 * {@code TransportState} reject the value, which ends the session.
 *
 * <p>The stream size is the screen fitted into the viewer's {@link #configure StreamConfig} merged with the agent's
 * {@link #capStream cap}: the smaller limit on each axis, 0 meaning no limit on that side.
 *
 * <p>{@link #next()} and {@link #nextForUdp} must be called from one thread; {@link #configure}, {@link #capStream},
 * {@link #epoch()} and {@link #startNewEpoch()} may be called from any (encoding and {@code startNewEpoch} hold the
 * encoder's lock, so a new epoch never splits a capture).
 */
final class TileFrameEncoder {

    private static final Logger LOG = System.getLogger(TileFrameEncoder.class.getName());

    static final int MAX_PART_BYTES = 256 * 1024;
    private static final int PART_HEADER_BYTES = 17;
    private static final int RECT_HEADER_BYTES = 13;

    /**
     * One capture for the UDP sender.
     *
     * @param epoch      the encoder's epoch of this capture (see the class description)
     * @param captureSeq the frame sequence, growing with every non-empty frame
     * @param rects      tile-aligned rectangles; empty when nothing changed and nothing was forced
     */
    record UdpFrame(int epoch, int streamWidth, int streamHeight, long captureSeq,
                    List<UdpImageSender.OutgoingRect> rects) {
        UdpFrame {
            rects = List.copyOf(rects);
        }
    }

    private record Encoded(long sequence, int width, int height, List<RectPlanner.PlannedRect> planned,
                           List<byte[]> data) {}

    private final ScreenCapturer capturer;
    private final CaptureTimings timings;
    private final FrameScaler scaler = new FrameScaler();
    private final JpegFrameEncoder jpeg = new JpegFrameEncoder(JpegFrameEncoder.DEFAULT_QUALITY);
    private volatile StreamConfig config = StreamConfig.FULL_RESOLUTION;
    private volatile StreamConfig cap = StreamConfig.FULL_RESOLUTION;
    private int[] reference;
    private StreamSize referenceSize;
    private long sequence;
    private volatile int epoch;
    /** The size of the latest capture, {@code null} before the first ({@link #capReduces}). */
    private volatile StreamSize captureSize;

    TileFrameEncoder(ScreenCapturer capturer) {
        this(capturer, new CaptureTimings(line -> LOG.log(Level.INFO, line)));
    }

    /** With the caller's {@code timings}, e.g. one that a prefetching capturer also reports its grabs to. */
    TileFrameEncoder(ScreenCapturer capturer, CaptureTimings timings) {
        this.capturer = capturer;
        this.timings = Objects.requireNonNull(timings, "timings");
    }

    /** The capture loops report here how long they waited for a capture to be admitted. */
    CaptureTimings timings() {
        return timings;
    }

    /** Takes effect at the next {@link #next()}. */
    void configure(StreamConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    /**
     * The agent's own limit on the stream size (e.g. 1280x720 on the TCP fallback), merged with the viewer's
     * {@link #configure StreamConfig} by taking the smaller limit on each axis. Takes effect at the next capture; any
     * thread.
     */
    void capStream(StreamConfig cap) {
        this.cap = Objects.requireNonNull(cap, "cap");
    }

    /**
     * Starts a new epoch at once (a transport switch; the capture loop is stopped): epoch + 1 and the reference is
     * dropped, so the next capture is a full frame. A size change at that capture (a new {@link #capStream cap})
     * does not bump the epoch again. Any thread.
     *
     * @return the new epoch, greater than every epoch of a frame produced so far
     */
    synchronized int startNewEpoch() {
        epoch++;
        reference = null;
        return epoch;
    }

    /**
     * Whether {@code cap} actually makes the stream smaller than the viewer's {@link #configure StreamConfig} alone,
     * for the size of the latest capture (before the first: the screen's {@link ScreenCapturer#info()}). Any thread.
     */
    boolean capReduces(StreamConfig cap) {
        Objects.requireNonNull(cap, "cap");
        StreamSize screen = captureSize;
        if (screen == null) {
            screen = new StreamSize(capturer.info().width(), capturer.info().height());
        }
        StreamConfig viewer = config;
        return !StreamSize.fit(screen.width(), screen.height(), viewer)
                .equals(StreamSize.fit(screen.width(), screen.height(), merge(viewer, cap)));
    }

    /** The smaller limit of {@code a} and {@code b} on each axis; 0 means no limit on that side. */
    static StreamConfig merge(StreamConfig a, StreamConfig b) {
        return new StreamConfig(smallerLimit(a.maxWidth(), b.maxWidth()), smallerLimit(a.maxHeight(), b.maxHeight()));
    }

    private static int smallerLimit(int a, int b) {
        if (a == 0) {
            return b;
        }
        return b == 0 ? a : Math.min(a, b);
    }

    /** The current epoch (see the class description); any thread. */
    int epoch() {
        return epoch;
    }

    /** @return the parts of one frame, or an empty list when nothing changed */
    synchronized List<TileUpdate> next() {
        Encoded e = encodeNext(null, RectPlanner.MAX_MERGE_TILES);
        if (e == null) {
            return List.of();
        }
        var groups = new ArrayList<List<Rect>>();
        var current = new ArrayList<Rect>();
        int bytes = PART_HEADER_BYTES;
        for (int i = 0; i < e.planned().size(); i++) {
            var p = e.planned().get(i);
            Rect rect = new Rect(p.x(), p.y(), p.width(), p.height(), p.encoding(), e.data().get(i));
            int cost = RECT_HEADER_BYTES + rect.dataLength();
            if (!current.isEmpty() && bytes + cost > MAX_PART_BYTES) {
                groups.add(current);
                current = new ArrayList<>();
                bytes = PART_HEADER_BYTES;
            }
            current.add(rect);
            bytes += cost;
        }
        groups.add(current);

        var parts = new ArrayList<TileUpdate>(groups.size());
        for (int i = 0; i < groups.size(); i++) {
            parts.add(new TileUpdate(e.sequence(), e.width(), e.height(), i == groups.size() - 1, 0, groups.get(i)));
        }
        return parts;
    }

    /**
     * Like {@link #next()}, but for the UDP sender: the changed tiles in rectangles of at most
     * {@link RectPlanner#UDP_MAX_MERGE_TILES} tiles, plus {@code forced} (tiles whose last sent version was lost;
     * ignored when they belong to another epoch than this capture's) each in a rectangle of its own - also when it
     * changed as well.
     */
    UdpFrame nextForUdp(TileDelivery.Forced forced) {
        return nextForUdp(forced, RectPlanner.UDP_MAX_MERGE_TILES);
    }

    /** {@link #nextForUdp(TileDelivery.Forced)} with another merge width; for the benchmark that chose it. */
    synchronized UdpFrame nextForUdp(TileDelivery.Forced forced, int maxMergeTiles) {
        Objects.requireNonNull(forced, "forced");
        Encoded e = encodeNext(forced, maxMergeTiles);
        if (e == null) {
            StreamSize size = referenceSize;
            return new UdpFrame(epoch, size.width(), size.height(), sequence, List.of());
        }
        var rects = new ArrayList<UdpImageSender.OutgoingRect>(e.planned().size());
        for (int i = 0; i < e.planned().size(); i++) {
            var p = e.planned().get(i);
            rects.add(new UdpImageSender.OutgoingRect(p.x(), p.y(), p.width(), p.height(), udpEncoding(p.encoding()),
                    e.data().get(i)));
        }
        return new UdpFrame(epoch, e.width(), e.height(), e.sequence(), rects);
    }

    /** Captures and encodes the dirty (and forced) tiles; {@code null} when there is nothing to send. */
    private Encoded encodeNext(TileDelivery.Forced forced, int maxMergeTiles) {
        StreamConfig cfg = merge(config, cap);
        long begin = System.nanoTime();
        timings.start(begin);
        var capture = capturer.capture();
        long captured = System.nanoTime();
        if (captureSize == null || captureSize.width() != capture.getWidth()
                || captureSize.height() != capture.getHeight()) {
            captureSize = new StreamSize(capture.getWidth(), capture.getHeight());
        }
        StreamSize size = StreamSize.fit(capture.getWidth(), capture.getHeight(), cfg);
        if (!size.equals(referenceSize)) {
            if (reference != null) {
                epoch++; // the viewer's image of the old size is gone: a new epoch (startNewEpoch already bumped)
            }
            reference = null;
            referenceSize = size;
        }
        int w = size.width();
        int h = size.height();
        int[] pixels = scaler.toStreamPixels(capture, size);
        long scaled = System.nanoTime();
        BitSet dirty = DirtyTiles.find(pixels, reference, w, h);
        BitSet resent = new BitSet();
        if (forced != null && forced.epoch() == epoch) {
            resent = forced.tiles().get(0, DirtyTiles.cols(w) * DirtyTiles.rows(h));
            dirty.andNot(resent); // changed and forced: re-sent alone like the other forced tiles
        }
        if (dirty.isEmpty() && resent.isEmpty()) {
            long compared = System.nanoTime();
            timings.captured(captured - begin, scaled - captured, compared - scaled, false, forced != null,
                    captureSize, size, compared);
            return null;
        }
        // UDP: a forced tile goes out as a rect of its own, so a lost fragment costs a one-tile re-send next time,
        // not a re-send of up to maxMergeTiles that would itself rarely get through under loss.
        List<RectPlanner.PlannedRect> planned = new ArrayList<>(RectPlanner.plan(pixels, w, h, dirty, maxMergeTiles));
        if (!resent.isEmpty()) {
            planned.addAll(RectPlanner.plan(pixels, w, h, resent, 1));
        }
        var data = new ArrayList<byte[]>(planned.size());
        for (var p : planned) {
            data.add(encode(p, pixels, w));
        }

        // Only after every rectangle encoded: a thrown encode must not leave unsent tiles in the reference.
        if (reference == null) {
            reference = new int[w * h];
        }
        for (var p : planned) {
            for (int y = p.y(); y < p.y() + p.height(); y++) {
                System.arraycopy(pixels, y * w + p.x(), reference, y * w + p.x(), p.width());
            }
        }
        long encoded = System.nanoTime();
        timings.captured(captured - begin, scaled - captured, encoded - scaled, true, forced != null, captureSize, size,
                encoded);
        return new Encoded(sequence++, w, h, planned, data);
    }

    private static int udpEncoding(Encoding encoding) {
        return switch (encoding) {
            case SOLID -> TileFragment.SOLID;
            case LOSSLESS -> TileFragment.LOSSLESS;
            case JPEG -> TileFragment.JPEG;
            case COPY -> throw new IllegalStateException("COPY is not planned yet");
        };
    }

    private byte[] encode(RectPlanner.PlannedRect p, int[] pixels, int stride) {
        return switch (p.encoding()) {
            case SOLID -> RectPixels.encodeSolid(p.solidColor());
            case LOSSLESS -> RectPixels.encodeLossless(pixels, stride, p.x(), p.y(), p.width(), p.height());
            case JPEG -> jpeg.encodeRegion(pixels, stride, p.x(), p.y(), p.width(), p.height());
            case COPY -> throw new IllegalStateException("COPY is not planned yet");
        };
    }
}
