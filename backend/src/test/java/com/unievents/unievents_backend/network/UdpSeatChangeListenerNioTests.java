package com.unievents.unievents_backend.network;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.unievents.unievents_backend.network.client.SeatRefreshSignal;
import com.unievents.unievents_backend.network.client.UdpSeatChangeListener;
import com.unievents.unievents_backend.notification.UdpSubscriptionManager;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.channels.DatagramChannel;
import java.nio.channels.Selector;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Selector/DatagramChannel behaviour of the listener, using real loopback datagrams. */
@Timeout(30)
class UdpSeatChangeListenerNioTests {
    private final ObjectMapper json = new ObjectMapper();
    private final LinkedBlockingQueue<SeatRefreshSignal> signals = new LinkedBlockingQueue<>();

    @Test
    void channelIsNonBlocking() throws Exception {
        var opened = new ArrayList<DatagramChannel>();
        try (var channels = mockStatic(DatagramChannel.class, CALLS_REAL_METHODS)) {
            channels.when(DatagramChannel::open).thenAnswer(call -> {
                var channel = (DatagramChannel) call.callRealMethod();
                opened.add(channel);
                return channel;
            });
            try (var listener = new UdpSeatChangeListener(0, signals::add)) {
                assertFalse(opened.getFirst().isBlocking());
                assertTrue(opened.getFirst().isRegistered());
            }
        }
        assertFalse(opened.getFirst().isOpen());
    }

    @Test
    void drainsEveryDatagramQueuedBeforeTheSelectorRuns() throws Exception {
        try (var listener = new UdpSeatChangeListener(0, signals::add); var sender = new DatagramSocket()) {
            listener.setSubscriptionId("mine");
            for (int i = 1; i <= 50; i++) send(sender, listener.getLocalPort(), message(i));
            listener.start();
            for (int i = 1; i <= 50; i++) {
                var signal = signals.poll(2, TimeUnit.SECONDS);
                assertNotNull(signal, "datagram " + i);
                assertEquals(i, signal.notification().sequence());
                assertFalse(signal.sequenceGap());
            }
        }
    }

    @Test
    void acceptsExactlyTheLimitAndRejectsLargerDatagrams() throws Exception {
        try (var listener = new UdpSeatChangeListener(0, signals::add); var sender = new DatagramSocket()) {
            listener.setSubscriptionId("mine");
            listener.start();
            int limit = UdpSubscriptionManager.MAX_DATAGRAM_BYTES;
            send(sender, listener.getLocalPort(), padded(1, limit + 1));
            send(sender, listener.getLocalPort(), padded(2, 5_000));
            send(sender, listener.getLocalPort(), padded(3, limit));
            assertEquals(3, signals.poll(2, TimeUnit.SECONDS).notification().sequence());
            assertNull(signals.poll(150, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    void malformedAndEmptyDatagramsAndCallbackFailuresDoNotStopTheLoop() throws Exception {
        try (var listener = new UdpSeatChangeListener(0, signal -> {
                 signals.add(signal);
                 if (signal.notification().sequence() == 1) throw new IllegalStateException("callback failure");
             }); var sender = new DatagramSocket()) {
            listener.setSubscriptionId("mine");
            listener.start();
            send(sender, listener.getLocalPort(), new byte[0]);
            send(sender, listener.getLocalPort(), "not json".getBytes(StandardCharsets.UTF_8));
            send(sender, listener.getLocalPort(), message(1));
            send(sender, listener.getLocalPort(), message(2));
            assertEquals(1, signals.poll(2, TimeUnit.SECONDS).notification().sequence());
            assertEquals(2, signals.poll(2, TimeUnit.SECONDS).notification().sequence());
        }
    }

    @Test
    void shorterDatagramIsNotContaminatedByThePreviousOne() throws Exception {
        try (var listener = new UdpSeatChangeListener(0, signals::add); var sender = new DatagramSocket()) {
            listener.setSubscriptionId("mine");
            listener.start();
            send(sender, listener.getLocalPort(), padded(1, 1_100));
            send(sender, listener.getLocalPort(), message(2));
            assertEquals(1, signals.poll(2, TimeUnit.SECONDS).notification().sequence());
            assertEquals(2, signals.poll(2, TimeUnit.SECONDS).notification().sequence());
        }
    }

    @Test
    void closeFreesThePortImmediatelyAndEndsTheThread() throws Exception {
        for (int i = 0; i < 20; i++) {
            var listener = new UdpSeatChangeListener(0, signals::add);
            int port = listener.getLocalPort();
            listener.start();
            Thread loop = loopThread(port);
            assertNotNull(loop);
            listener.close();
            listener.close();
            try (var rebound = new DatagramSocket(port)) { assertTrue(rebound.isBound()); }
            loop.join(2_000);
            assertFalse(loop.isAlive());
        }
    }

    @Test
    void closeWithoutStartFreesThePortAndPreventsStart() throws Exception {
        var listener = new UdpSeatChangeListener(0, signals::add);
        int port = listener.getLocalPort();
        listener.close();
        try (var rebound = new DatagramSocket(port)) { assertTrue(rebound.isBound()); }
        listener.start();
        assertNull(loopThread(port));
    }

    @Test
    void closeFromTheCallbackDoesNotDeadlock() throws Exception {
        var reference = new AtomicReference<UdpSeatChangeListener>();
        var closed = new CountDownLatch(1);
        var listener = new UdpSeatChangeListener(0, signal -> { reference.get().close(); closed.countDown(); });
        reference.set(listener);
        listener.setSubscriptionId("mine");
        listener.start();
        try (var sender = new DatagramSocket()) { send(sender, listener.getLocalPort(), message(1)); }
        assertTrue(closed.await(3, TimeUnit.SECONDS));
        try (var rebound = new DatagramSocket(listener.getLocalPort())) { assertTrue(rebound.isBound()); }
    }

    @Test
    void failedConstructionLeavesNothingOpen() throws Exception {
        for (boolean selectorFails : new boolean[] {false, true}) {
            var opened = new ArrayList<DatagramChannel>();
            try (var occupied = new DatagramSocket(0);
                 var channels = mockStatic(DatagramChannel.class, CALLS_REAL_METHODS);
                 var selectors = mockStatic(Selector.class, CALLS_REAL_METHODS)) {
                channels.when(DatagramChannel::open).thenAnswer(call -> {
                    var channel = (DatagramChannel) call.callRealMethod();
                    opened.add(channel);
                    return channel;
                });
                if (selectorFails) selectors.when(Selector::open).thenThrow(new IOException("no selector"));
                int port = selectorFails ? 0 : occupied.getLocalPort();
                assertThrows(IOException.class, () -> new UdpSeatChangeListener(port, signals::add));
            }
            assertEquals(1, opened.size());
            assertFalse(opened.getFirst().isOpen());
        }
    }

    private static Thread loopThread(int port) {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(thread -> thread.getName().equals("udp-seat-change-listener-" + port)).findFirst().orElse(null);
    }

    private byte[] message(long sequence) throws Exception {
        return json.writeValueAsBytes(json.createObjectNode().put("type", "SEAT_CHANGED")
            .put("subscriptionId", "mine").put("streamId", "stream").put("eventId", 5).put("seatId", 7)
            .put("seatStatus", "BOOKED").put("sequence", sequence).put("timestamp", Instant.now().toString()));
    }

    /** Valid JSON padded with trailing spaces, so only the size limit can reject it. */
    private byte[] padded(long sequence, int size) throws Exception {
        byte[] content = message(sequence);
        byte[] result = Arrays.copyOf(content, size);
        Arrays.fill(result, content.length, size, (byte) ' ');
        return result;
    }

    private static void send(DatagramSocket sender, int port, byte[] bytes) throws Exception {
        sender.send(new DatagramPacket(bytes, bytes.length, InetAddress.getLoopbackAddress(), port));
    }
}
