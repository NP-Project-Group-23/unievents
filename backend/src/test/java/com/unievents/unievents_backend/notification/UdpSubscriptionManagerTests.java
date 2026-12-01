package com.unievents.unievents_backend.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.unievents.unievents_backend.booking.BookingCommitted;
import com.unievents.unievents_backend.domain.model.Role;
import com.unievents.unievents_backend.domain.model.User;
import com.unievents.unievents_backend.domain.service.SessionManager;
import com.unievents.unievents_backend.event.EventRepository;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Locking and race tests with a mocked repository; no database is involved. */
@Timeout(30)
class UdpSubscriptionManagerTests {
    private static final long FAST_EVENT = 1;
    private static final long SLOW_EVENT = 2;
    private final InetAddress loopback = InetAddress.getLoopbackAddress();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final CountDownLatch queryStarted = new CountDownLatch(1);
    private final CountDownLatch releaseQuery = new CountDownLatch(1);
    private UdpSubscriptionManager manager;

    @AfterEach
    void cleanup() {
        releaseQuery.countDown();
        pool.shutdownNow();
        if (manager != null) manager.close();
    }

    @Test
    void slowDatabaseQueryDoesNotBlockUnrelatedOperationsOrUdpDelivery() throws Exception {
        var sessions = new SessionManager();
        String slow = session(sessions, 1);
        String other = session(sessions, 2);
        String leaving = session(sessions, 3);
        manager = new UdpSubscriptionManager(slowRepository(), sessions, 60);
        Future<SubscriptionResult> blocked = pool.submit(() -> manager.subscribe(slow, 1L, SLOW_EVENT, loopback, 5001));
        assertTrue(queryStarted.await(5, SECONDS));

        try (var udp = new DatagramSocket(0, loopback)) {
            udp.setSoTimeout(3_000);
            String live = promptly(() -> manager.subscribe(other, 2L, FAST_EVENT, loopback, udp.getLocalPort()))
                .subscriptionId();
            String unwanted = promptly(() -> manager.subscribe(other, 2L, FAST_EVENT, loopback, 5002)).subscriptionId();
            promptly(() -> manager.subscribe(leaving, 3L, FAST_EVENT, loopback, 5003));
            assertTrue(promptly(() -> manager.unsubscribe(other, unwanted)));
            promptly(() -> { manager.removeSession(leaving); return null; });
            assertEquals(1, promptly(() -> manager.activeCount()));

            manager.bookingCommitted(new BookingCommitted(1L, FAST_EVENT, 9L, Instant.now()));
            var packet = new DatagramPacket(new byte[1_201], 1_201);
            udp.receive(packet);
            assertEquals(live, new ObjectMapper().readTree(packet.getData(), 0, packet.getLength())
                .path("subscriptionId").asText());
        }

        assertFalse(blocked.isDone(), "the slow query must still have been running throughout");
        releaseQuery.countDown();
        assertNotNull(blocked.get(5, SECONDS).subscriptionId());
        assertEquals(2, manager.activeCount());
    }

    @Test
    void logoutDuringSlowQueryPreventsRegistration() throws Exception {
        var sessions = new SessionManager();
        String token = session(sessions, 1);
        manager = new UdpSubscriptionManager(slowRepository(), sessions, 60);
        Future<SubscriptionResult> blocked = pool.submit(() -> manager.subscribe(token, 1L, SLOW_EVENT, loopback, 5001));
        assertTrue(queryStarted.await(5, SECONDS));

        assertTrue(sessions.invalidateSession(token)); // same order as LogoutHandler
        promptly(() -> { manager.removeSession(token); return null; });
        releaseQuery.countDown();

        var failure = assertThrows(ExecutionException.class, () -> blocked.get(5, SECONDS));
        assertEquals("UNAUTHENTICATED", assertInstanceOf(SubscriptionException.class, failure.getCause()).code());
        assertTrue(byId().isEmpty());
        assertTrue(idByEndpoint().isEmpty());
    }

    @Test
    void subscriptionLifetimeStartsAfterTheSlowQuery() throws Exception {
        var sessions = new SessionManager();
        String token = session(sessions, 1);
        manager = new UdpSubscriptionManager(slowRepository(), sessions, 60);
        Future<SubscriptionResult> blocked = pool.submit(() -> manager.subscribe(token, 1L, SLOW_EVENT, loopback, 5001));
        assertTrue(queryStarted.await(5, SECONDS));
        Thread.sleep(50);
        Instant released = Instant.now();
        releaseQuery.countDown();
        assertFalse(blocked.get(5, SECONDS).expiresAt().isBefore(released.plusSeconds(60)));
    }

    @Test
    void missingEventIsRejectedWithoutRegistering() throws Exception {
        manager = new UdpSubscriptionManager(mock(EventRepository.class), new SessionManager(), 60);
        var failure = assertThrows(SubscriptionException.class,
            () -> manager.subscribe("any", 1L, 99L, loopback, 5001));
        assertEquals("EVENT_NOT_FOUND", failure.code());
        assertTrue(byId().isEmpty());
    }

    @Test
    void concurrentRegistrationsForOneEndpointShareOneSubscription() throws Exception {
        var sessions = new SessionManager();
        String token = session(sessions, 1);
        int threads = 8;
        // Every caller leaves the database query together, so all of them race into registration.
        var afterQuery = new CyclicBarrier(threads);
        EventRepository repository = mock(EventRepository.class);
        when(repository.existsById(any())).thenAnswer(call -> { afterQuery.await(5, SECONDS); return true; });
        manager = new UdpSubscriptionManager(repository, sessions, 60);
        for (int round = 0; round < 50; round++) {
            int port = 6_000 + round;
            Set<String> ids = ConcurrentHashMap.newKeySet();
            var calls = new java.util.ArrayList<Future<Boolean>>();
            for (int i = 0; i < threads; i++)
                calls.add(pool.submit(() -> ids.add(manager.subscribe(token, 1L, FAST_EVENT, loopback, port).subscriptionId())));
            for (var call : calls) call.get(5, SECONDS);
            assertEquals(1, ids.size());
            assertEquals(round + 1, byId().size());
            assertEquals(round + 1, idByEndpoint().size());
        }
    }

    @Test
    void registrationWaitsForAnInProgressPruneOfTheSameEndpoint() throws Exception {
        var pruneEntered = new CountDownLatch(1);
        var finishPrune = new CountDownLatch(1);
        var sessions = new SessionManager() {
            @Override public boolean isActive(String token) {
                if (!Thread.currentThread().getName().equals("test-pruner")) return true;
                pruneEntered.countDown();
                try { finishPrune.await(10, SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                return false;
            }
        };
        manager = new UdpSubscriptionManager(slowRepository(), sessions, 60);
        String first = manager.subscribe("token", 1L, FAST_EVENT, loopback, 5001).subscriptionId();
        var pruner = new Thread(() -> manager.activeCount(), "test-pruner");
        pruner.start();
        try {
            assertTrue(pruneEntered.await(5, SECONDS));
            Future<SubscriptionResult> renewal = pool.submit(
                () -> manager.subscribe("token", 1L, FAST_EVENT, loopback, 5001));
            assertThrows(TimeoutException.class, () -> renewal.get(300, MILLISECONDS),
                "registration must not interleave with prune");
            finishPrune.countDown();
            String second = renewal.get(5, SECONDS).subscriptionId();
            assertNotEquals(first, second);
            assertEquals(Set.of(second), byId().keySet());
            assertEquals(Set.of(second), Set.copyOf(idByEndpoint().values()));
        } finally {
            finishPrune.countDown();
            pruner.join(5_000);
        }
    }

    @Test
    void registrationAndPruningStressNeverLeavesDuplicateSubscriptions() throws Exception {
        var sessions = new SessionManager() {
            @Override public boolean isActive(String token) {
                return !Thread.currentThread().getName().equals("test-pruner");
            }
        };
        EventRepository repository = mock(EventRepository.class, withSettings().stubOnly());
        when(repository.existsById(any())).thenReturn(true);
        manager = new UdpSubscriptionManager(repository, sessions, 60);
        var stop = new AtomicBoolean();
        var pruner = new Thread(() -> { while (!stop.get()) manager.activeCount(); }, "test-pruner");
        pruner.start();
        try {
            for (int i = 0; i < 50_000; i++) {
                manager.subscribe("token", 1L, FAST_EVENT, loopback, 5001);
                assertTrue(byId().keySet().toArray().length <= 1, "two live subscriptions for one endpoint");
            }
        } finally {
            stop.set(true);
            pruner.join(5_000);
        }
        assertEquals(byId().keySet(), Set.copyOf(idByEndpoint().values()));
    }

    private EventRepository slowRepository() {
        EventRepository repository = mock(EventRepository.class);
        when(repository.existsById(any())).thenAnswer(call -> {
            if (Long.valueOf(SLOW_EVENT).equals(call.getArgument(0))) {
                queryStarted.countDown();
                releaseQuery.await(20, SECONDS);
            }
            return true;
        });
        return repository;
    }

    private <T> T promptly(Callable<T> operation) throws Exception {
        return pool.submit(operation).get(2, SECONDS);
    }

    private static String session(SessionManager sessions, long userId) {
        return sessions.createSession(new User(userId, "User", "user" + userId + "@udp.test", "hash",
            Role.STUDENT, Instant.now())).token();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> byId() {
        return (Map<String, Object>) ReflectionTestUtils.getField(manager, "byId");
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> idByEndpoint() {
        return (Map<String, String>) ReflectionTestUtils.getField(manager, "idByEndpoint");
    }
}
