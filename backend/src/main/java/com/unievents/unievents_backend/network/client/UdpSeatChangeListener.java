package com.unievents.unievents_backend.network.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.unievents.unievents_backend.notification.UdpSubscriptionManager;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bounded UDP hint listener on a non-blocking {@link DatagramChannel}. One thread waits in
 * {@link Selector#select()} and drains every queued datagram when the channel becomes readable.
 * Callers must issue GET_SEATS for every delivered signal.
 */
public final class UdpSeatChangeListener implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(UdpSeatChangeListener.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DatagramChannel channel;
    private final Selector selector;
    private final int localPort;
    // One byte larger than the limit: a datagram that fills the buffer was too large (NIO truncates silently).
    private final ByteBuffer buffer = ByteBuffer.allocate(UdpSubscriptionManager.MAX_DATAGRAM_BYTES + 1);
    private final Consumer<SeatRefreshSignal> callback;
    private final AtomicReference<String> subscriptionId = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final ConcurrentHashMap<Long, StreamPosition> positions = new ConcurrentHashMap<>();

    public UdpSeatChangeListener(int port, Consumer<SeatRefreshSignal> callback) throws IOException {
        this.callback = Objects.requireNonNull(callback, "callback must not be null");
        DatagramChannel openedChannel = null;
        Selector openedSelector = null;
        try {
            openedChannel = DatagramChannel.open();
            openedChannel.configureBlocking(false);
            openedChannel.bind(new InetSocketAddress(port));
            openedSelector = Selector.open();
            openedChannel.register(openedSelector, SelectionKey.OP_READ);
            this.localPort = ((InetSocketAddress) openedChannel.getLocalAddress()).getPort();
        } catch (IOException | RuntimeException ex) {
            closeQuietly(openedChannel);
            closeQuietly(openedSelector);
            throw ex;
        }
        this.channel = openedChannel;
        this.selector = openedSelector;
    }

    public int getLocalPort() { return localPort; }

    public void setSubscriptionId(String value) {
        subscriptionId.set(value == null || value.isBlank() ? null : value.strip());
        positions.clear();
    }

    public synchronized void start() {
        if (!channel.isOpen() || !running.compareAndSet(false, true)) return;
        Thread thread = new Thread(this::selectLoop, "udp-seat-change-listener-" + localPort);
        thread.setDaemon(true);
        thread.start();
    }

    private void selectLoop() {
        try {
            while (running.get()) {
                selector.select();
                var keys = selector.selectedKeys().iterator();
                while (keys.hasNext()) {
                    SelectionKey key = keys.next();
                    keys.remove();
                    if (key.isValid() && key.isReadable()) drain();
                }
            }
        } catch (ClosedSelectorException | ClosedChannelException ex) {
            log.debug("UDP listener on port {} stopped", localPort);
        } catch (IOException | RuntimeException ex) {
            if (running.get()) log.warn("UDP listener on port {} failed: {}", localPort, ex.getMessage());
        } finally {
            close();
        }
    }

    /** Reads until receive() returns null: one readiness event can stand for many queued datagrams. */
    private void drain() throws ClosedChannelException {
        while (running.get()) {
            buffer.clear();
            try {
                if (channel.receive(buffer) == null) return;
            } catch (ClosedChannelException ex) {
                throw ex;
            } catch (IOException ex) {
                log.debug("UDP receive failed: {}", ex.getMessage());
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20)); // a persistent error must not spin
                return;
            }
            buffer.flip();
            if (buffer.remaining() > UdpSubscriptionManager.MAX_DATAGRAM_BYTES) continue;
            try {
                handle(buffer);
            } catch (Exception ex) {
                log.debug("Ignored invalid UDP seat notification: {}", ex.getMessage());
            }
        }
    }

    private void handle(ByteBuffer packet) throws IOException {
        var node = JSON.readTree(packet.array(), packet.arrayOffset() + packet.position(), packet.remaining());
        if (!node.isObject() || !"SEAT_CHANGED".equals(node.path("type").asText())) return;
        String expected = subscriptionId.get();
        String actual = node.path("subscriptionId").asText();
        if (expected == null || !expected.equals(actual)) return;
        String stream = requiredText(node.path("streamId").asText(), "streamId");
        long eventId = positive(node.path("eventId").asLong(), "eventId");
        long seatId = positive(node.path("seatId").asLong(), "seatId");
        long sequence = positive(node.path("sequence").asLong(), "sequence");
        if (!"BOOKED".equals(node.path("seatStatus").asText())) return;
        Instant timestamp = Instant.parse(node.path("timestamp").asText());
        var notification = new SeatChangeNotification(actual, stream, eventId, seatId, "BOOKED", sequence, timestamp);
        StreamPosition previous = positions.get(eventId);
        boolean streamChanged = previous != null && !previous.streamId().equals(stream);
        boolean gap = previous != null && !streamChanged && sequence != previous.sequence() + 1;
        if (previous != null && !streamChanged && sequence <= previous.sequence()) return;
        positions.put(eventId, new StreamPosition(stream, sequence));
        callback.accept(new SeatRefreshSignal(notification, streamChanged, gap));
    }

    private static long positive(long value, String name) {
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }

    private static String requiredText(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value;
    }

    /**
     * Safe from any thread, including the callback. The selector must be closed as well: a registered channel
     * keeps its port until it is deregistered, and closing the selector both wakes the loop and deregisters it.
     */
    @Override
    public synchronized void close() {
        running.set(false);
        closeQuietly(channel);
        closeQuietly(selector);
    }

    private static void closeQuietly(Closeable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (IOException ex) {
            log.debug("UDP listener cleanup failed: {}", ex.getMessage());
        }
    }

    private record StreamPosition(String streamId, long sequence) {}
}
