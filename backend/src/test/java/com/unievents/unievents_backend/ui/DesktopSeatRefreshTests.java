package com.unievents.unievents_backend.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.unievents.unievents_backend.domain.model.Role;
import com.unievents.unievents_backend.network.client.ConnectionListener;
import com.unievents.unievents_backend.network.client.ConnectionState;
import com.unievents.unievents_backend.network.client.SeatRefreshSignal;
import com.unievents.unievents_backend.network.client.TcpClient;
import com.unievents.unievents_backend.network.client.UdpSeatChangeListener;
import com.unievents.unievents_backend.network.protocol.RequestEnvelope;
import com.unievents.unievents_backend.network.protocol.ResponseEnvelope;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Refresh coalescing. GET_SEATS responses are completed by hand, so every interleaving is deterministic. */
@Timeout(30)
class DesktopSeatRefreshTests {
    private final ObjectMapper json = new ObjectMapper();
    private final TcpClient tcp = mock(TcpClient.class);
    private final List<RequestEnvelope> seatRequests = new CopyOnWriteArrayList<>();
    private final List<CompletableFuture<ResponseEnvelope>> seatResponses = new CopyOnWriteArrayList<>();
    private final List<ResponseEnvelope> rendered = new CopyOnWriteArrayList<>();
    private final List<Consumer<SeatRefreshSignal>> hints = new CopyOnWriteArrayList<>();
    private final AtomicReference<RuntimeException> throwOnGetSeats = new AtomicReference<>();
    private final ArgumentCaptor<ConnectionListener> connection = ArgumentCaptor.forClass(ConnectionListener.class);
    private MockedConstruction<UdpSeatChangeListener> listeners;
    private DesktopDataController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        when(tcp.sendAsync(any())).thenAnswer(call -> {
            RequestEnvelope request = call.getArgument(0);
            var data = json.createObjectNode();
            if (request.type().equals("GET_SEATS")) {
                RuntimeException failure = throwOnGetSeats.getAndSet(null);
                if (failure != null) throw failure;
                var response = new CompletableFuture<ResponseEnvelope>();
                seatResponses.add(response);
                seatRequests.add(request);
                return response;
            }
            if (request.type().equals("SUBSCRIBE_EVENT")) data.put("subscriptionId", "sub-" + request.payload().path("eventId"));
            return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), data));
        });
        listeners = mockConstruction(UdpSeatChangeListener.class, (listener, context) -> {
            when(listener.getLocalPort()).thenReturn(50_000 + hints.size());
            hints.add((Consumer<SeatRefreshSignal>) context.arguments().get(1));
        });
        controller = new DesktopDataController(tcp, session(), json, Duration.ofHours(1), Duration.ofHours(1));
        verify(tcp).addConnectionListener(connection.capture());
    }

    @AfterEach
    void cleanup() {
        controller.close();
        listeners.close();
    }

    @Test
    void manyHintsDuringOneRefreshCauseExactlyOneFollowUp() {
        watchIdle(1);
        hint();
        assertEquals(1, inFlight());
        int before = seatRequests.size();
        for (int i = 0; i < 100; i++) hint();
        assertEquals(before, seatRequests.size(), "no overlapping GET_SEATS");
        complete("stale snapshot");
        assertEquals(before + 1, seatRequests.size(), "the hints must not be lost");
        complete("fresh snapshot");
        assertEquals(before + 1, seatRequests.size(), "one follow-up is enough");
        assertEquals("fresh snapshot", last());
    }

    @Test
    void hintDuringTheFollowUpIsAlsoServed() {
        watchIdle(1);
        int before = seatRequests.size();
        hint(); hint();
        complete("one");
        hint();
        complete("two");
        complete("three");
        assertEquals(before + 3, seatRequests.size());
        assertEquals("three", last());
        assertEquals(0, inFlight());
    }

    @Test
    void subscriptionConfirmedDuringTheInitialLoadQueuesOneFollowUp() {
        controller.watchSeats(1, 0, 100, rendered::add); // SUBSCRIBE completes while GET_SEATS is still pending
        assertEquals(1, seatRequests.size());
        complete("initial");
        assertEquals(2, seatRequests.size(), "changes between the snapshot and the subscription must be caught");
        complete("after subscription");
        assertEquals(2, seatRequests.size());
    }

    @Test
    void failedRefreshReleasesTheSlotAndServesTheQueuedHint() {
        watchIdle(1);
        int before = seatRequests.size();
        hint(); hint();
        seatResponses.getLast().completeExceptionally(new IOException("connection lost"));
        assertNull(rendered.getLast());
        assertEquals(before + 2, seatRequests.size());
        complete("recovered");
        assertEquals("recovered", last());
        hint();
        assertEquals(before + 3, seatRequests.size());
    }

    @Test
    void synchronousFailureReleasesTheSlot() {
        watchIdle(1);
        throwOnGetSeats.set(new RejectedExecutionException("transport closed"));
        assertThrows(RejectedExecutionException.class, this::hint);
        hint();
        assertEquals(1, inFlight());
    }

    @Test
    void synchronousFailureOfTheFollowUpReleasesTheSlot() {
        watchIdle(1);
        hint(); hint();
        throwOnGetSeats.set(new RejectedExecutionException("transport closed"));
        complete("first");
        assertEquals("first", last());
        hint();
        assertEquals(1, inFlight());
        complete("second");
        assertEquals("second", last());
    }

    @Test
    void throwingConsumerReleasesTheSlot() {
        var fail = new AtomicBoolean(true);
        controller.watchSeats(1, 0, 100, response -> {
            if (fail.getAndSet(false)) throw new IllegalStateException("render failure");
            rendered.add(response);
        });
        complete("initial");
        complete("follow-up");
        assertEquals("follow-up", last());
        assertEquals(0, inFlight());
    }

    @Test
    void pageChangeDuringARefreshDropsTheOldPageAndLoadsTheNewOne() {
        watchIdle(1);
        hint();
        int updates = rendered.size();
        controller.changeSeatPage(1);
        complete("page 0");
        assertEquals(updates, rendered.size(), "the old page must not be rendered");
        assertEquals(1, seatRequests.getLast().payload().path("page").asInt());
        complete("page 1");
        assertEquals("page 1", last());
    }

    @Test
    void switchingEventsDropsTheOldResponseAndItsQueuedFollowUp() {
        watchIdle(1);
        hint(); hint();
        var oldResponse = seatResponses.getLast();
        controller.watchSeats(2, 0, 100, rendered::add);
        int requests = seatRequests.size();
        int updates = rendered.size();
        assertEquals(2, seatRequests.getLast().payload().path("eventId").asLong(),
            "the old in-flight refresh must not delay the new event");
        oldResponse.complete(snapshot("event 1"));
        assertEquals(updates, rendered.size());
        assertEquals(requests, seatRequests.size());
        complete("event 2");
        assertEquals("event 2", last());
    }

    @Test
    void stoppingDuringARefreshSendsNothingMore() {
        watchIdle(1);
        hint(); hint();
        int requests = seatRequests.size();
        int updates = rendered.size();
        controller.stopWatching();
        complete("late");
        hint();
        assertEquals(requests, seatRequests.size());
        assertEquals(updates, rendered.size());
    }

    @Test
    void reconnectDuringARefreshStillRefreshesAfterwards() {
        watchIdle(1);
        hint();
        int before = seatRequests.size();
        connection.getValue().onConnectionStateChanged(ConnectionState.RECONNECTING, ConnectionState.CONNECTED);
        assertEquals(before, seatRequests.size());
        complete("before reconnect");
        assertEquals(before + 1, seatRequests.size());
        complete("after reconnect");
        assertEquals("after reconnect", last());
    }

    @Test
    void periodicReconciliationStillRunsAndNeverOverlaps() throws Exception {
        controller.close();
        controller = new DesktopDataController(tcp, session(), json, Duration.ofHours(1), Duration.ofMillis(20));
        controller.watchSeats(1, 0, 100, rendered::add);
        Thread.sleep(200);
        assertEquals(1, seatRequests.size(), "ticks during an active refresh must not overlap it");
        for (int i = 0; i < 4; i++) {
            int expected = i + 1;
            await(() -> seatRequests.size() >= expected);
            complete("tick " + i);
        }
        await(() -> seatRequests.size() >= 5);
    }

    @Test
    void concurrentHintsNeverOverlapAndTheFinalStateIsAlwaysFetched() throws Exception {
        var active = new AtomicInteger();
        var maximum = new AtomicInteger();
        var version = new AtomicInteger();
        var seen = new AtomicInteger();
        try (var server = Executors.newFixedThreadPool(4); var clients = Executors.newFixedThreadPool(8)) {
            doAnswer(call -> {
                RequestEnvelope request = call.getArgument(0);
                if (!request.type().equals("GET_SEATS")) return CompletableFuture.completedFuture(
                    ResponseEnvelope.success("r", json.createObjectNode().put("subscriptionId", "s")));
                maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
                return CompletableFuture.supplyAsync(() -> {
                    var data = json.createObjectNode().put("version", version.get());
                    Thread.yield();
                    active.decrementAndGet();
                    return ResponseEnvelope.success("r", data);
                }, server);
            }).when(tcp).sendAsync(any());
            controller.watchSeats(1, 0, 100, response -> seen.set(response.data().path("version").asInt()));
            for (int i = 0; i < 2_000; i++) clients.execute(() -> { version.incrementAndGet(); hint(); });
            await(() -> version.get() == 2_000 && seen.get() == 2_000);
        }
        assertEquals(1, maximum.get());
    }

    private void watchIdle(long eventId) {
        controller.watchSeats(eventId, 0, 100, rendered::add);
        complete("initial");
        complete("after subscription");
        assertEquals(0, inFlight());
    }

    private void hint() { hints.getLast().accept(null); }
    private void complete(String label) { seatResponses.getLast().complete(snapshot(label)); }
    private long inFlight() { return seatResponses.stream().filter(response -> !response.isDone()).count(); }
    private String last() { return rendered.getLast().data().path("label").asText(); }

    private ResponseEnvelope snapshot(String label) {
        return ResponseEnvelope.success("seats", json.createObjectNode().put("label", label));
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean());
    }

    private static SessionHolder session() {
        var holder = new SessionHolder();
        holder.setSession("desktop-token", 4L, "Desktop User", "desktop@test", Role.STUDENT);
        return holder;
    }
}
