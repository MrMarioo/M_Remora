package pl.mtech.mremora.protocol.netty;

/**
 * Runtime switches of an {@link ImpairedDatagramHandler}: block a direction entirely, or drop only datagrams above
 * a size, so tests can kill and restore UDP (or only full-size datagrams) in the middle of a session. Thread-safe:
 * the handler reads it on the event loop while tests write it from their own thread. Directions are seen from the
 * handler's socket: inbound = received, outbound = sent.
 */
public final class ImpairmentSwitch {

    private volatile boolean blockInbound;
    private volatile boolean blockOutbound;
    private volatile int dropInboundAbove;
    private volatile int dropOutboundAbove;

    /** Drops every inbound datagram while {@code true}. */
    public void blockInbound(boolean block) {
        this.blockInbound = block;
    }

    /** Drops every outbound datagram while {@code true}. */
    public void blockOutbound(boolean block) {
        this.blockOutbound = block;
    }

    public boolean inboundBlocked() {
        return blockInbound;
    }

    public boolean outboundBlocked() {
        return blockOutbound;
    }

    /** Drops inbound datagrams whose size is greater than {@code bytes}; {@code 0} = off. */
    public void dropInboundAbove(int bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("bytes must be >= 0, was " + bytes);
        }
        this.dropInboundAbove = bytes;
    }

    /** Drops outbound datagrams whose size is greater than {@code bytes}; {@code 0} = off. */
    public void dropOutboundAbove(int bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("bytes must be >= 0, was " + bytes);
        }
        this.dropOutboundAbove = bytes;
    }

    public int inboundDropAbove() {
        return dropInboundAbove;
    }

    public int outboundDropAbove() {
        return dropOutboundAbove;
    }

    boolean dropsInbound(int size) {
        int above = dropInboundAbove;
        return blockInbound || (above > 0 && size > above);
    }

    boolean dropsOutbound(int size) {
        int above = dropOutboundAbove;
        return blockOutbound || (above > 0 && size > above);
    }
}
