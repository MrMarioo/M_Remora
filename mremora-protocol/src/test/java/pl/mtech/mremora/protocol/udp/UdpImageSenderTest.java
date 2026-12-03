package pl.mtech.mremora.protocol.udp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import pl.mtech.mremora.protocol.udp.UdpImageSender.OutgoingRect;
import pl.mtech.mremora.protocol.udp.UdpPacket.Direction;
import pl.mtech.mremora.protocol.udp.UdpPacket.Type;

class UdpImageSenderTest {

    private static final int SESSION = 0x5E55_1011;
    private static final long MS = 1_000_000L;
    /** Start close to the wrap of {@code long} so every time comparison must be overflow-safe. */
    private static final long T0 = Long.MAX_VALUE - 1_000 * MS;

    private final byte[] key = key();
    private final UdpPeer agentPeer = new UdpPeer(Direction.AGENT, SESSION, key);
    private final UdpPeer viewerPeer = new UdpPeer(Direction.VIEWER, SESSION, key);

    private static byte[] key() {
        byte[] k = new byte[32];
        Arrays.fill(k, (byte) 7);
        return k;
    }

    private static OutgoingRect rect(int x, int y, int w, int h, int bytes) {
        return new OutgoingRect(x, y, w, h, TileFragment.LOSSLESS, new byte[bytes]);
    }

    private List<UdpPacket> openAll(List<byte[]> datagrams) {
        List<UdpPacket> out = new ArrayList<>();
        for (byte[] d : datagrams) {
            out.add(viewerPeer.open(ByteBuffer.wrap(d)).orElseThrow());
        }
        return out;
    }

    @Test
    void senderSealsAtSendTime() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        sender.newEpoch(0, 1920, 1080);
        sender.submit(0, 1, List.of(rect(0, 0, 256, 64, 200_000)), T0);

        List<UdpPacket> first = openAll(sender.poll(T0));
        assertThat(first).isNotEmpty().allMatch(p -> p.type() == Type.TILE);
        assertThat(sender.queuedPackets()).isPositive(); // the pacer holds the rest

        // No ACK at all: the PTO (300 ms before any RTT sample) fires while fragments are still queued.
        long pto = T0 + 300 * MS;
        List<UdpPacket> second = openAll(sender.poll(pto));
        assertThat(second).anyMatch(p -> p.type() == Type.PROBE);
        assertThat(second).anyMatch(p -> p.type() == Type.TILE);

        List<UdpPacket> all = new ArrayList<>(first);
        all.addAll(second);
        for (int i = 1; i < all.size(); i++) {
            assertThat(all.get(i).number()).isGreaterThan(all.get(i - 1).number()); // numbering = send order
        }
        long probe = second.stream().filter(p -> p.type() == Type.PROBE).findFirst().orElseThrow().number();
        assertThat(all).anyMatch(p -> p.type() == Type.TILE && p.number() < probe);
        assertThat(all).anyMatch(p -> p.type() == Type.TILE && p.number() > probe);
    }

    @Test
    void senderIgnoresStaleEpochSubmit() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        sender.newEpoch(1, 640, 480);
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 500)), T0);

        assertThat(sender.poll(T0)).isEmpty();
        assertThat(sender.outstandingBytes()).isZero();
        assertThat(sender.epoch()).isEqualTo(1);
    }

    @Test
    void newEpochDiscardsQueuedFragmentsOfTheOldOne() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        sender.newEpoch(0, 1920, 1080);
        sender.submit(0, 1, List.of(rect(0, 0, 256, 64, 200_000)), T0);
        sender.poll(T0);
        assertThat(sender.queuedPackets()).isPositive();

        sender.newEpoch(1, 800, 600);
        assertThat(sender.queuedPackets()).isZero();
        assertThat(sender.outstandingBytes()).isZero();
        assertThat(sender.admitsCapture()).isTrue();
    }

    @Test
    void admitsCaptureWhenIdleEvenIfLarge() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        UdpImageReceiver receiver = new UdpImageReceiver(viewerPeer);
        sender.newEpoch(0, 1920, 1080);
        assertThat(sender.admitsCapture()).isTrue();

        // A first frame of 600 KB, far above the 64 KiB budget: admitted because nothing is outstanding.
        List<OutgoingRect> frame = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            frame.add(rect(i * 64, 0, 64, 64, 30_000));
        }
        sender.submit(0, 1, frame, T0);
        assertThat(sender.outstandingBytes()).isEqualTo(600_000);
        assertThat(sender.admitsCapture()).isFalse();

        // Loop the two sides back to back (1 ms per step) until every rect is confirmed.
        long now = T0;
        boolean sawBlockedWithAcks = false;
        for (int step = 0; step < 10_000 && sender.outstandingBytes() > 0; step++) {
            for (byte[] d : sender.poll(now)) {
                UdpPacket p = viewerPeer.open(ByteBuffer.wrap(d)).orElseThrow();
                Optional<CompleteRect> done = receiver.onPacket(p, now);
                done.ifPresent(r -> receiver.applied(r.rectId()));
            }
            for (byte[] d : receiver.poll(now)) {
                sender.onPacket(agentPeer.open(ByteBuffer.wrap(d)).orElseThrow(), now);
                if (sender.outstandingBytes() > 64 * 1024 && sender.outstandingBytes() < 600_000) {
                    sawBlockedWithAcks |= !sender.admitsCapture();
                }
            }
            now += MS;
        }
        assertThat(sawBlockedWithAcks).as("still gated after the first confirmations").isTrue();
        assertThat(sender.outstandingBytes()).isZero();
        assertThat(sender.admitsCapture()).isTrue();
        assertThat(sender.takeForced().tiles().isEmpty()).isTrue();
    }

    @Test
    void idleSinglePacketRectDoesNotGrowRate() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        UdpImageReceiver receiver = new UdpImageReceiver(viewerPeer);
        sender.newEpoch(0, 640, 480);
        long rate = sender.rateBitsPerSecond();

        long now = T0;
        for (int i = 1; i <= 20; i++) {
            sender.submit(0, i, List.of(rect(0, 0, 64, 64, 500)), now);
            for (int step = 0; step < 50; step++) {
                for (byte[] d : sender.poll(now)) {
                    UdpPacket p = viewerPeer.open(ByteBuffer.wrap(d)).orElseThrow();
                    receiver.onPacket(p, now).ifPresent(r -> receiver.applied(r.rectId()));
                }
                for (byte[] d : receiver.poll(now)) {
                    sender.onPacket(agentPeer.open(ByteBuffer.wrap(d)).orElseThrow(), now);
                }
                now += MS;
            }
        }
        assertThat(sender.outstandingBytes()).isZero();
        assertThat(sender.smoothedRttNanos()).isPresent();
        assertThat(sender.rateBitsPerSecond()).isEqualTo(rate); // the pacer was never the limit
    }

    /** Delivers every datagram of the sender to the receiver; returns the opened packets. */
    private List<UdpPacket> deliver(UdpImageSender sender, UdpImageReceiver receiver, long now, List<CompleteRect> got) {
        List<UdpPacket> out = new ArrayList<>();
        for (byte[] d : sender.poll(now)) {
            UdpPacket p = viewerPeer.open(ByteBuffer.wrap(d)).orElseThrow();
            out.add(p);
            receiver.onPacket(p, now).ifPresent(got::add);
        }
        return out;
    }

    private void ackBack(UdpImageSender sender, UdpImageReceiver receiver, long now) {
        for (byte[] d : receiver.poll(now)) {
            sender.onPacket(agentPeer.open(ByteBuffer.wrap(d)).orElseThrow(), now);
        }
    }

    @Test
    void gateAdmitsAtMostTwoUnresolvedCaptures() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        UdpImageReceiver receiver = new UdpImageReceiver(viewerPeer);
        sender.newEpoch(0, 640, 480);
        List<CompleteRect> got = new ArrayList<>();
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 500)), T0);
        assertThat(sender.admitsCapture()).isTrue();
        sender.submit(0, 2, List.of(rect(64, 0, 64, 64, 500)), T0);
        deliver(sender, receiver, T0, got);
        ackBack(sender, receiver, T0 + 25 * MS);
        assertThat(sender.networkBytes()).isZero(); // the network side is open...
        assertThat(sender.admitsCapture()).isFalse(); // ...but the viewer has not applied either capture

        receiver.applied(got.getFirst().rectId());
        receiver.nextDeadlineNanos(T0 + 30 * MS);
        ackBack(sender, receiver, T0 + 55 * MS);
        assertThat(sender.admitsCapture()).isTrue();
    }

    @Test
    void resolveProbeElicitsAckWhileTheViewerApplies() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        UdpImageReceiver receiver = new UdpImageReceiver(viewerPeer);
        sender.newEpoch(0, 640, 480);
        List<CompleteRect> got = new ArrayList<>();
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 500)), T0);
        deliver(sender, receiver, T0, got);
        ackBack(sender, receiver, T0 + 25 * MS); // packet acknowledged, rect not applied yet
        long next = T0 + UdpImageSender.RESOLVE_PROBE_MIN_NANOS; // 200 ms after the last send (PTO is shorter here)
        assertThat(sender.nextDeadlineNanos(next - 5 * MS)).isEqualTo(next);

        // the viewer applies it, but the ACK reporting that is lost
        receiver.applied(got.getFirst().rectId());
        receiver.nextDeadlineNanos(T0 + 30 * MS);
        assertThat(receiver.poll(T0 + 55 * MS)).hasSize(1); // dropped on the way
        assertThat(sender.admitsCapture()).isTrue(); // one unresolved capture still admits
        assertThat(sender.outstandingBytes()).isPositive();

        assertThat(sender.poll(next - MS)).isEmpty();
        List<UdpPacket> probe = deliver(sender, receiver, next, got);
        assertThat(probe).extracting(UdpPacket::type).containsExactly(Type.PROBE);
        ackBack(sender, receiver, next + 25 * MS); // the probe's ACK repeats the finished rect
        assertThat(sender.outstandingBytes()).isZero();
        assertThat(sender.confirmTimeouts()).isZero();
    }

    @Test
    void timedOutRectLeavesTheLiveSetWhileOthersAreOutstanding() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        UdpImageReceiver receiver = new UdpImageReceiver(viewerPeer);
        sender.newEpoch(0, 640, 480);
        List<CompleteRect> got = new ArrayList<>();
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 500)), T0);
        deliver(sender, receiver, T0, got);
        ackBack(sender, receiver, T0 + 25 * MS); // acked, never applied
        long t = T0 + 1_900 * MS;
        sender.submit(0, 2, List.of(rect(64, 0, 64, 64, 500)), t);
        assertThat(sender.poll(t)).isNotEmpty(); // sent, lost in the network: stays outstanding
        assertThat(sender.trackedLiveRects()).isEqualTo(2);

        sender.poll(T0 + 25 * MS + TileDelivery.CONFIRM_TIMEOUT_NANOS);
        assertThat(sender.confirmTimeouts()).isEqualTo(1);
        assertThat(sender.outstandingBytes()).isPositive();
        assertThat(sender.trackedLiveRects()).isEqualTo(1).isEqualTo(sender.deliveryLiveRects());
    }

    @Test
    void liveSetStaysBoundedUnderContinuousChangesWithTimeouts() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        UdpImageReceiver receiver = new UdpImageReceiver(viewerPeer);
        sender.newEpoch(0, 640, 480);
        long now = T0;
        long capture = 0;
        int tile = 0;
        int maxLive = 0;
        boolean timeoutWhileOutstanding = false;
        for (int step = 0; step < 60_000; step++) { // 60 s in 1 ms steps; the viewer never applies anything
            if (step % 33 == 0 && sender.admitsCapture()) {
                tile = (tile + 1) % 70;
                sender.submit(0, ++capture, List.of(rect((tile % 10) * 64, (tile / 10) * 64, 64, 64, 500)), now);
            }
            long timeoutsBefore = sender.confirmTimeouts();
            List<byte[]> out = sender.poll(now);
            if (sender.confirmTimeouts() > timeoutsBefore && sender.outstandingBytes() > 0) {
                timeoutWhileOutstanding = true;
            }
            for (byte[] d : out) {
                UdpPacket p = viewerPeer.open(ByteBuffer.wrap(d)).orElseThrow();
                if (p.type() == Type.TILE && p.number() % 3 == 0) {
                    continue; // lost on the way
                }
                receiver.onPacket(p, now);
            }
            ackBack(sender, receiver, now);
            assertThat(sender.trackedLiveRects()).isEqualTo(sender.deliveryLiveRects());
            maxLive = Math.max(maxLive, sender.trackedLiveRects());
            now += MS;
        }
        assertThat(sender.confirmTimeouts()).isPositive();
        assertThat(timeoutWhileOutstanding).isTrue();
        assertThat(maxLive).isLessThanOrEqualTo(UdpImageSender.MAX_UNRESOLVED_CAPTURES);
    }

    @Test
    void invalidRectIsRejectedBeforeRegistering() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        sender.newEpoch(0, 640, 480);
        assertThatThrownBy(
                        () -> sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 0)), T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> sender.submit(0, 1, List.of(rect(600, 0, 64, 64, 10)), T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> sender.submit(0, -1, List.of(rect(0, 0, 64, 64, 10)), T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sender.newEpoch(1, 70_000, 480))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(sender.outstandingBytes()).isZero();
    }

    @Test
    void captureSeqMustGrowAcrossTheSession() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        sender.newEpoch(0, 640, 480);
        assertThat(sender.submit(0, 5, List.of(rect(0, 0, 64, 64, 10)), T0)).isTrue();

        // A same-seq resend would be skipped by the viewer's tile versions and leave the tile stale.
        assertThatThrownBy(() -> sender.submit(0, 5, List.of(rect(64, 0, 64, 64, 10)), T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sender.submit(0, 4, List.of(rect(64, 0, 64, 64, 10)), T0))
                .isInstanceOf(IllegalArgumentException.class);
        sender.newEpoch(1, 320, 240); // a new epoch does not restart the sequence
        assertThatThrownBy(() -> sender.submit(1, 5, List.of(rect(0, 0, 64, 64, 10)), T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(sender.rectsSubmitted()).isEqualTo(1);
        assertThat(sender.submit(1, 6, List.of(rect(0, 0, 64, 64, 10)), T0)).isTrue();
    }

    @Test
    void staleEpochSubmitIsReportedAsIgnored() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        assertThat(sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 10)), T0)).isFalse(); // no epoch yet
        sender.newEpoch(1, 640, 480);

        assertThat(sender.submit(0, 2, List.of(rect(0, 0, 64, 64, 10)), T0)).isFalse();
        assertThat(sender.submit(1, 3, List.of(rect(0, 0, 64, 64, 10)), T0)).isTrue();
    }

    @Test
    void countersForTheStats() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        sender.newEpoch(0, 640, 480);
        sender.submit(0, 1, List.of(rect(0, 0, 256, 64, 3000), rect(0, 64, 64, 64, 10)), T0);

        List<byte[]> sent = sender.poll(T0);

        assertThat(sender.rectsSubmitted()).isEqualTo(2);
        assertThat(sender.fragmentsQueued()).isEqualTo(4); // 3000 B -> 3 fragments, 10 B -> 1
        assertThat(sender.maxFragmentsPerRect()).isEqualTo(3);
        assertThat(sender.tilePacketsSent()).isEqualTo(sent.size()).isEqualTo(4);
        assertThat(sender.lostPackets()).isZero();
        assertThat(sender.tilesForced()).isZero();
    }

    /** An ACK of the viewer for exactly {@code numbers} (ascending, contiguous runs merged), opened by the agent. */
    private UdpPacket ackOf(long... numbers) {
        List<RangeSet.Range> ranges = new ArrayList<>();
        long from = numbers[numbers.length - 1];
        long to = from;
        for (int i = numbers.length - 2; i >= 0; i--) {
            if (numbers[i] == from - 1) {
                from = numbers[i];
            } else {
                ranges.add(new RangeSet.Range(from, to));
                from = numbers[i];
                to = from;
            }
        }
        ranges.add(new RangeSet.Range(from, to));
        byte[] wire = viewerPeer.seal(Type.ACK, new AckFrame(0, ranges, List.of(), List.of()).encode());
        return agentPeer.open(ByteBuffer.wrap(wire)).orElseThrow();
    }

    /** Records the progress events of a sender as {@code "ack <ms> <tile>"} / {@code "lost <ms>"} (ms after T0). */
    private static final class Events implements UdpImageSender.ProgressListener {
        final List<String> log = new ArrayList<>();

        @Override
        public void ackProgress(long nowNanos, boolean tileAcked) {
            log.add("ack " + (nowNanos - T0) / MS + " " + tileAcked);
        }

        @Override
        public void tileLost(long nowNanos) {
            log.add("lost " + (nowNanos - T0) / MS);
        }

        @Override
        public void rectDone(long nowNanos) {
            log.add("done " + (nowNanos - T0) / MS);
        }
    }

    private static List<Long> numbers(List<UdpPacket> packets, Type type) {
        return packets.stream().filter(p -> p.type() == type).map(UdpPacket::number).toList();
    }

    @Test
    void tilesInFlightCountsOnlyTiles() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        sender.newEpoch(0, 640, 480);
        assertThat(sender.tilesInFlight()).isZero();
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 10), rect(64, 0, 64, 64, 10), rect(128, 0, 64, 64, 10),
                rect(192, 0, 64, 64, 10)), T0);
        List<Long> tiles = numbers(openAll(sender.poll(T0)), Type.TILE);
        assertThat(tiles).hasSize(4);
        assertThat(sender.tilesInFlight()).isEqualTo(4);

        List<UdpPacket> pto = openAll(sender.poll(T0 + 300 * MS)); // no ACK: the PTO probe goes out
        assertThat(numbers(pto, Type.PROBE)).hasSize(1);
        assertThat(sender.tilesInFlight()).as("a probe in flight is no TILE").isEqualTo(4);

        sender.onPacket(ackOf(tiles.stream().mapToLong(Long::longValue).toArray()), T0 + 320 * MS);
        assertThat(sender.tilesInFlight()).isZero(); // the probe is still in flight, but it does not count
    }

    @Test
    void progressListenerGetsEachAckOutcomeAtItsInstant() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        Events events = new Events();
        sender.progressListener(events);
        sender.newEpoch(0, 640, 480);
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 10), rect(64, 0, 64, 64, 10), rect(128, 0, 64, 64, 10),
                rect(192, 0, 64, 64, 10), rect(256, 0, 64, 64, 10)), T0);
        List<Long> tiles = numbers(openAll(sender.poll(T0)), Type.TILE);
        assertThat(tiles).hasSize(5);

        // Only the last one: the two at least three below it are lost - all of one ACK at its one instant.
        sender.onPacket(ackOf(tiles.get(4)), T0 + 20 * MS);
        assertThat(events.log).containsExactly("ack 20 true", "lost 20", "lost 20");
        assertThat(sender.tilesInFlight()).isEqualTo(2);

        sender.onPacket(ackOf(tiles.get(2), tiles.get(3)), T0 + 30 * MS);
        sender.onPacket(ackOf(tiles.get(2), tiles.get(3)), T0 + 31 * MS); // nothing new: no event
        assertThat(events.log).containsExactly("ack 20 true", "lost 20", "lost 20", "ack 30 true");
        assertThat(sender.tilesInFlight()).isZero();

        // Unresolved rects, nothing in flight: a resolve probe; its ACK is progress without a TILE.
        List<Long> probes = numbers(openAll(sender.poll(T0 + 1_000 * MS)), Type.PROBE);
        assertThat(probes).hasSize(1);
        sender.onPacket(ackOf(probes.getFirst()), T0 + 1_010 * MS);
        assertThat(events.log).last().isEqualTo("ack 1010 false");

        // A lost probe is not a lost TILE.
        long probe = numbers(openAll(sender.poll(T0 + 2_000 * MS)), Type.PROBE).getFirst();
        sender.submit(0, 2, List.of(rect(0, 64, 64, 64, 10), rect(64, 64, 64, 64, 10), rect(128, 64, 64, 64, 10),
                rect(192, 64, 64, 64, 10)), T0 + 2_000 * MS);
        List<Long> more = numbers(openAll(sender.poll(T0 + 2_000 * MS)), Type.TILE);
        assertThat(more).hasSize(4).allMatch(n -> n > probe);
        events.log.clear();
        sender.onPacket(ackOf(more.get(3)), T0 + 2_020 * MS); // the probe and the first new TILE are lost
        assertThat(events.log).containsExactly("ack 2020 true", "lost 2020");
    }

    @Test
    void timeThresholdLossOfATileIsReportedAtThePoll() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        Events events = new Events();
        sender.progressListener(events);
        sender.newEpoch(0, 640, 480);
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 10), rect(64, 0, 64, 64, 10)), T0);
        List<Long> tiles = numbers(openAll(sender.poll(T0)), Type.TILE);

        sender.onPacket(ackOf(tiles.get(1)), T0 + 20 * MS); // the first is not three below: lost by time later
        assertThat(events.log).containsExactly("ack 20 true");

        sender.poll(T0 + 100 * MS);
        assertThat(events.log).containsExactly("ack 20 true", "lost 100");
        assertThat(sender.tilesInFlight()).isZero();
    }

    @Test
    void firstRectIdContinuesTheSessionNumbering() {
        UdpImageSender first = new UdpImageSender(agentPeer, T0);
        assertThat(first.nextRectId()).isEqualTo(1);
        first.newEpoch(0, 640, 480);
        first.submit(0, 1, List.of(rect(0, 0, 64, 64, 10), rect(64, 0, 64, 64, 10)), T0);
        assertThat(first.nextRectId()).isEqualTo(3);

        UdpImageSender next = new UdpImageSender(agentPeer, first.nextRectId(), T0); // a new UDP period
        next.newEpoch(2, 640, 480);
        next.submit(2, 5, List.of(rect(0, 0, 64, 64, 10), rect(64, 0, 64, 64, 10)), T0);

        List<Long> rectIds = openAll(next.poll(T0)).stream()
                .map(p -> TileFragment.decode(p.payload()).orElseThrow().rectId()).toList();
        assertThat(rectIds).containsExactly(3L, 4L);
        assertThat(next.nextRectId()).isEqualTo(5);
        assertThatThrownBy(() -> new UdpImageSender(agentPeer, 0, T0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UdpImageSender(agentPeer, 1, T0, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    /** An ACK for {@code numbers} that also reports {@code done} finished and {@code dropped} discarded. */
    private UdpPacket ackOf(List<RangeSet.Range> done, List<Long> dropped, long... numbers) {
        AckFrame plain = AckFrame.decode(ackOf(numbers).payload()).orElseThrow();
        byte[] wire = viewerPeer.seal(Type.ACK, new AckFrame(0, plain.packets(), done, dropped).encode());
        return agentPeer.open(ByteBuffer.wrap(wire)).orElseThrow();
    }

    @Test
    void doneRectsAreReportedAtTheAcksInstantAndDroppedOnesAreNot() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        Events events = new Events();
        sender.progressListener(events);
        sender.newEpoch(0, 640, 480);
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 10), rect(64, 0, 64, 64, 10), rect(128, 0, 64, 64, 10),
                rect(192, 0, 64, 64, 10), rect(256, 0, 64, 64, 10)), T0);
        List<Long> tiles = numbers(openAll(sender.poll(T0)), Type.TILE);

        // rect 5 done, its packet acked; the two packets three below are lost in the same ACK
        sender.onPacket(ackOf(List.of(new RangeSet.Range(5, 5)), List.of(), tiles.get(4)), T0 + 20 * MS);
        assertThat(events.log).containsExactly("ack 20 true", "done 20", "lost 20", "lost 20");

        events.log.clear();
        // rect 3 dropped (not done), the other two packets acked in the same ACK
        sender.onPacket(ackOf(List.of(), List.of(3L), tiles.get(2), tiles.get(3)), T0 + 25 * MS);
        // rect 5 reported again: not newly done
        sender.onPacket(ackOf(List.of(new RangeSet.Range(5, 5)), List.of(), tiles.get(4)), T0 + 40 * MS);
        assertThat(events.log).containsExactly("ack 25 true");
    }

    @Test
    void unhealedAgeRunsFromTheReplacementsSendUntilADoneRectCarriesIt() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        sender.newEpoch(0, 640, 480);
        assertThat(sender.oldestUnhealedLossNanos()).isEmpty();
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 10), rect(64, 0, 64, 64, 10), rect(128, 0, 64, 64, 10),
                rect(192, 0, 64, 64, 10), rect(256, 0, 64, 64, 10)), T0);
        List<Long> tiles = numbers(openAll(sender.poll(T0)), Type.TILE);

        sender.onPacket(ackOf(List.of(new RangeSet.Range(3, 5)), List.of(), tiles.get(2), tiles.get(3), tiles.get(4)),
                T0 + 20 * MS); // rects 1 and 2 (tiles 0 and 1) lost
        assertThat(sender.oldestUnhealedLossNanos()).as("no replacement sent yet").isEmpty();

        // The re-send of tile 0 leaves the pacer at 30 ms: its age counts from there. Then it is done.
        assertThat(sender.takeForced().tiles().cardinality()).isEqualTo(2);
        sender.submit(0, 2, List.of(rect(0, 0, 64, 64, 10)), T0 + 30 * MS);
        long n = numbers(openAll(sender.poll(T0 + 30 * MS)), Type.TILE).getFirst();
        assertThat(sender.oldestUnhealedLossNanos()).hasValue(T0 + 30 * MS);
        sender.onPacket(ackOf(List.of(new RangeSet.Range(6, 6)), List.of(), n), T0 + 50 * MS);
        assertThat(sender.oldestUnhealedLossNanos()).as("tile 1's replacement not sent yet").isEmpty();

        sender.submit(0, 3, List.of(rect(64, 0, 64, 64, 10)), T0 + 60 * MS);
        long m = numbers(openAll(sender.poll(T0 + 60 * MS)), Type.TILE).getFirst();
        assertThat(sender.oldestUnhealedLossNanos()).hasValue(T0 + 60 * MS);
        sender.onPacket(ackOf(List.of(new RangeSet.Range(7, 7)), List.of(), m), T0 + 70 * MS);
        assertThat(sender.oldestUnhealedLossNanos()).isEmpty();
    }

    @Test
    void droppedRectIsNoUnhealedLossAndAnEpochStartsClean() {
        UdpImageSender sender = new UdpImageSender(agentPeer, T0);
        sender.newEpoch(0, 640, 480);
        sender.submit(0, 1, List.of(rect(0, 0, 64, 64, 10)), T0);
        long n = numbers(openAll(sender.poll(T0)), Type.TILE).getFirst();
        sender.onPacket(ackOf(List.of(), List.of(1L), n), T0 + 20 * MS); // a refusing viewer: not a network loss
        assertThat(sender.oldestUnhealedLossNanos()).isEmpty();

        sender.submit(0, 2, List.of(rect(0, 0, 64, 64, 10), rect(64, 0, 64, 64, 10), rect(128, 0, 64, 64, 10),
                rect(192, 0, 64, 64, 10)), T0 + 30 * MS);
        List<Long> tiles = numbers(openAll(sender.poll(T0 + 30 * MS)), Type.TILE);
        sender.onPacket(ackOf(tiles.get(3)), T0 + 50 * MS); // the first is lost
        sender.submit(0, 3, List.of(rect(0, 0, 64, 64, 10)), T0 + 60 * MS); // its replacement goes out
        sender.poll(T0 + 60 * MS);
        assertThat(sender.oldestUnhealedLossNanos()).hasValue(T0 + 60 * MS);

        sender.newEpoch(1, 320, 240); // a full frame of the new size follows
        assertThat(sender.oldestUnhealedLossNanos()).isEmpty();
    }

    // --- Full-size black hole ---

    private static final long STALL = 1_500 * MS;

    /** Submits one rect of {@code fragments} full fragments plus a small tail and sends it; returns the TILEs. */
    private List<UdpPacket> sendRect(UdpImageSender sender, long seq, int x, int fragments, long now) {
        sender.submit(0, seq, List.of(rect(x, 0, 64, 64, fragments * TileFragment.MAX_DATA + 10)), now);
        List<UdpPacket> out = new ArrayList<>();
        for (long d = 0; d < 2_000 * MS; d += MS) { // relative: T0 is close to the overflow of long
            out.addAll(openAll(sender.poll(now + d)));
            if (sender.queuedPackets() == 0) {
                break;
            }
        }
        return out.stream().filter(p -> p.type() == Type.TILE).toList();
    }

    private static long[] numbersOf(List<UdpPacket> packets) {
        return packets.stream().mapToLong(UdpPacket::number).toArray();
    }

    @Test
    void largeOnlyDropIsAFullSizeBlackholeAfterAStall() {
        UdpImageSender sender = new UdpImageSender(agentPeer, 1, T0, STALL);
        sender.newEpoch(0, 640, 480);
        long t = T0;
        boolean seen = false;
        long firstYes = 0;
        for (int i = 0; i < 40 && !seen; i++, t += 100 * MS) {
            List<UdpPacket> tiles = sendRect(sender, i + 1, (i % 10) * 64, 4, t);
            UdpPacket tail = tiles.getLast(); // only the small tail gets through
            assertThat(tail.payload().length + UdpPacketCodec.HEADER + UdpPacketCodec.MAC_LENGTH)
                    .isLessThan(UdpImageSender.FULL_SIZE_BYTES);
            sender.onPacket(ackOf(tail.number()), t + 20 * MS); // the full ones below it are declared lost
            if (sender.fullSizeBlackhole(t + 20 * MS, STALL)) {
                seen = true;
                firstYes = t + 20 * MS - T0;
            }
        }
        System.out.printf(java.util.Locale.ROOT, "UdpImageSenderTest [large-only drop]: verdict at %d ms%n",
                firstYes / MS);
        assertThat(seen).isTrue();
        assertThat(firstYes).as("not before a stall").isGreaterThanOrEqualTo(STALL);
    }

    @Test
    void fullSizeAcksKeepTheRuleQuietEvenWithManyLosses() {
        UdpImageSender sender = new UdpImageSender(agentPeer, 1, T0, STALL);
        sender.newEpoch(0, 640, 480);
        long t = T0;
        for (int i = 0; i < 60; i++, t += 100 * MS) {
            List<UdpPacket> tiles = sendRect(sender, i + 1, (i % 10) * 64, 4, t);
            // a burst drops 3 of the 4 full fragments, one full-size gets through every time
            sender.onPacket(ackOf(tiles.get(3).number(), tiles.get(4).number()), t + 20 * MS);
            assertThat(sender.fullSizeBlackhole(t + 20 * MS, STALL)).as("%d", i).isFalse();
        }
    }

    @Test
    void burstOfLossesWithinAStallDoesNotTrip() {
        UdpImageSender sender = new UdpImageSender(agentPeer, 1, T0, STALL);
        sender.newEpoch(0, 640, 480);
        List<UdpPacket> big = sendRect(sender, 1, 0, 30, T0); // 30 full fragments ...
        sender.onPacket(ackOf(big.getLast().number()), T0 + 20 * MS); // ... all but the tail lost in one burst
        assertThat(sender.fullSizeBlackhole(T0 + 20 * MS, STALL)).as("count reached, but not a stall old").isFalse();
        List<UdpPacket> next = sendRect(sender, 2, 64, 2, T0 + 300 * MS);
        sender.onPacket(ackOf(numbersOf(next)), T0 + 320 * MS); // the path carries full size again
        assertThat(sender.fullSizeBlackhole(T0 + 2_000 * MS, STALL)).isFalse();
    }

    /**
     * Review risk (4) of Task 10: a black hole whose re-sends come after quiet spells (and small probes in between get
     * through) still trips, once full-size datagrams are leaving and the last full-size ack is a stall old.
     */
    @Test
    void quietBlackHoleWithProbeRoundTripsFallsBack() {
        UdpImageSender sender = new UdpImageSender(agentPeer, 1, T0, STALL);
        sender.newEpoch(0, 640, 480);
        long t = T0;
        long firstYes = -1;
        for (int i = 0; i < 40 && firstYes < 0; i++, t += 400 * MS) {
            List<UdpPacket> tiles = sendRect(sender, i + 1, (i % 10) * 64, 4, t);
            sender.onPacket(ackOf(tiles.getLast().number()), t + 50 * MS); // only the tail; the rest is lost
            // 300 ms of quiet; nothing full-size in flight
            if (sender.fullSizeBlackhole(t + 350 * MS, STALL)) {
                firstYes = t + 350 * MS - T0;
            }
        }
        System.out.printf(java.util.Locale.ROOT, "UdpImageSenderTest [quiet black hole]: verdict at %d ms%n",
                firstYes / MS);
        assertThat(firstYes).as("trips").isGreaterThanOrEqualTo(STALL);
    }

    @Test
    void lostTailOnAStillScreenCannotTrip() {
        UdpImageSender sender = new UdpImageSender(agentPeer, 1, T0, STALL);
        sender.newEpoch(0, 640, 480);
        List<UdpPacket> tiles = sendRect(sender, 1, 0, 20, T0);
        sender.onPacket(ackOf(tiles.getLast().number()), T0 + 20 * MS); // 20 full-size lost at once
        // Nothing is sent afterwards: not armed, however long the wait.
        assertThat(sender.fullSizeBlackhole(T0 + 10_000 * MS, STALL)).isFalse();
    }

    /**
     * Final review I-1: a still screen for long (the last full-size ack is long ago), then a short dropout eats the
     * first burst of a change. Counted from the first loss, not from the old ack, that is no black hole: the path carries
     * full size again 400 ms later.
     */
    @Test
    void idleThenShortDropoutDoesNotFall() {
        UdpImageSender sender = new UdpImageSender(agentPeer, 1, T0, STALL);
        sender.newEpoch(0, 640, 480);
        long first = 10_000 * MS; // ten seconds of still screen
        List<UdpPacket> burst = sendRect(sender, 1, 0, 20, T0 + first);
        sender.onPacket(ackOf(burst.getLast().number()), T0 + first + 300 * MS); // 20 full-size lost, only the tail
        assertThat(sender.fullSizeBlackhole(T0 + first + 300 * MS, STALL)).as("right after the dropout").isFalse();

        List<UdpPacket> again = sendRect(sender, 2, 64, 2, T0 + first + 400 * MS);
        sender.onPacket(ackOf(numbersOf(again)), T0 + first + 450 * MS); // full size gets through again
        for (long t = 450; t <= 5_000; t += 50) {
            assertThat(sender.fullSizeBlackhole(T0 + first + t * MS, STALL)).as("%d ms", t).isFalse();
        }
    }

    /**
     * Final re-review minor: full-size losses that no full-size ack cleared, then a still spell longer than a stall
     * (nothing full-size leaves the pacer), then a short dropout eats the next burst. The old losses must not carry
     * their first-loss time across the still spell: that is no black hole.
     */
    @Test
    void lossesThenIdleThenShortDropoutDoesNotFall() {
        UdpImageSender sender = new UdpImageSender(agentPeer, 1, T0, STALL);
        sender.newEpoch(0, 640, 480);
        List<UdpPacket> before = sendRect(sender, 1, 0, 10, T0);
        sender.onPacket(ackOf(before.getLast().number()), T0 + 20 * MS); // 10 full-size lost, no full-size ack
        long burst = 5_000 * MS; // a still spell: nothing full-size leaves for > stall
        List<UdpPacket> dropout = sendRect(sender, 2, 64, 20, T0 + burst);
        sender.onPacket(ackOf(dropout.getLast().number()), T0 + burst + 300 * MS); // a 300 ms dropout: 20 more lost
        assertThat(sender.fullSizeBlackhole(T0 + burst + 300 * MS, STALL)).as("right after the dropout").isFalse();
    }

    /** The reset after a still spell does not hide a real black hole that starts after it. */
    @Test
    void blackholeAfterIdleWithOldLossesStillTrips() {
        UdpImageSender sender = new UdpImageSender(agentPeer, 1, T0, STALL);
        sender.newEpoch(0, 640, 480);
        List<UdpPacket> before = sendRect(sender, 1, 0, 10, T0);
        sender.onPacket(ackOf(before.getLast().number()), T0 + 20 * MS); // leftover full-size losses
        long start = 5_000 * MS;
        long t = T0 + start;
        long firstYes = -1;
        long firstLoss = start + 20 * MS;
        for (int i = 0; i < 40 && firstYes < 0; i++, t += 100 * MS) {
            List<UdpPacket> tiles = sendRect(sender, i + 2, (i % 10) * 64, 4, t);
            sender.onPacket(ackOf(tiles.getLast().number()), t + 20 * MS); // only the small tail gets through
            if (sender.fullSizeBlackhole(t + 20 * MS, STALL)) {
                firstYes = t + 20 * MS - T0;
            }
        }
        assertThat(firstYes).as("trips").isGreaterThanOrEqualTo(firstLoss + STALL);
    }
}
