package com.unievents.unievents_backend.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.unievents.unievents_backend.network.client.TcpClient;
import com.unievents.unievents_backend.network.client.UdpSeatChangeListener;
import com.unievents.unievents_backend.network.client.ConnectionListener;
import com.unievents.unievents_backend.network.client.ConnectionState;
import com.unievents.unievents_backend.network.protocol.RequestEnvelope;
import com.unievents.unievents_backend.network.protocol.ResponseEnvelope;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Network orchestration for the desktop views; all mutations still go through TCP. */
public final class DesktopDataController implements AutoCloseable {
    private final TcpClient tcp;
    private final SessionHolder sessions;
    private final ObjectMapper json;
    private final Duration renewalInterval;
    private final Duration reconciliationInterval;
    private final ConnectionListener connectionListener = this::connectionChanged;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "desktop-seat-reconciliation");
        thread.setDaemon(true);
        return thread;
    });
    private ScheduledFuture<?> renewal;
    private ScheduledFuture<?> reconciliation;
    private volatile Watch watch;
    private volatile Long watchedEventId;
    private volatile int watchedPage;
    private volatile int watchedSize;
    private volatile Consumer<ResponseEnvelope> seatConsumer;
    private volatile Runnable onSessionInvalidated;
    private volatile Runnable onReconnected;

    public DesktopDataController(TcpClient tcp, SessionHolder sessions, ObjectMapper json) {
        this(tcp, sessions, json, Duration.ofSeconds(30), Duration.ofSeconds(15));
    }

    DesktopDataController(TcpClient tcp, SessionHolder sessions, ObjectMapper json,
            Duration renewalInterval, Duration reconciliationInterval) {
        this.tcp = Objects.requireNonNull(tcp);
        this.sessions = Objects.requireNonNull(sessions);
        this.json = json != null ? json : new ObjectMapper();
        this.renewalInterval = positive(renewalInterval, "renewalInterval");
        this.reconciliationInterval = positive(reconciliationInterval, "reconciliationInterval");
        tcp.addConnectionListener(connectionListener);
    }

    public CompletableFuture<ResponseEnvelope> listEvents(int page, int size) {
        return send("LIST_EVENTS", page(page, size));
    }

    public CompletableFuture<ResponseEnvelope> getSeats(long eventId, int page, int size) {
        return send("GET_SEATS", page(page, size).put("eventId", eventId));
    }

    public CompletableFuture<ResponseEnvelope> book(long eventId, long seatId) {
        return send("BOOK_SEAT", json.createObjectNode().put("eventId", eventId).put("seatId", seatId));
    }

    public CompletableFuture<ResponseEnvelope> myBookings(int page, int size) {
        return send("MY_BOOKINGS", page(page, size));
    }

    public CompletableFuture<ResponseEnvelope> createEvent(String title, String description, String venue,
            String startsAt, int capacity) {
        return send("CREATE_EVENT", json.createObjectNode().put("title", title).put("description", description)
            .put("venue", venue).put("startsAt", startsAt).put("capacity", capacity));
    }

    public CompletableFuture<ResponseEnvelope> updateEvent(long eventId, String title, String description,
            String venue, String startsAt) {
        return send("UPDATE_EVENT", json.createObjectNode().put("eventId", eventId).put("title", title)
            .put("description", description).put("venue", venue).put("startsAt", startsAt));
    }

    public CompletableFuture<ResponseEnvelope> deleteEvent(long eventId) {
        return send("DELETE_EVENT", json.createObjectNode().put("eventId", eventId));
    }

    public CompletableFuture<ResponseEnvelope> getMetrics() {
        return send("GET_METRICS", json.createObjectNode());
    }

    public synchronized CompletableFuture<ResponseEnvelope> watchSeats(long eventId, int page, int size,
            Consumer<ResponseEnvelope> consumer) {
        Objects.requireNonNull(consumer, "consumer must not be null");
        stopWatching();
        UdpSeatChangeListener listener;
        try {
            listener = new UdpSeatChangeListener(0, ignored -> refreshWatchedSeats());
        } catch (IOException ex) {
            return CompletableFuture.failedFuture(ex);
        }
        try {
            watchedEventId = eventId;
            watchedPage = page;
            watchedSize = size;
            seatConsumer = consumer;
            watch = new Watch(eventId, listener);
            listener.start();
            CompletableFuture<ResponseEnvelope> initial = refreshWatchedSeats();
            renewSubscriptionSafely();
            renewal = scheduler.scheduleAtFixedRate(this::renewSubscriptionSafely, renewalInterval.toMillis(),
                renewalInterval.toMillis(), TimeUnit.MILLISECONDS);
            reconciliation = scheduler.scheduleAtFixedRate(this::refreshWatchedSeatsSafely,
                reconciliationInterval.toMillis(), reconciliationInterval.toMillis(), TimeUnit.MILLISECONDS);
            return initial;
        } catch (RuntimeException ex) {
            // Roll back a half-started watch so its UDP socket, timers and subscription do not leak.
            listener.close();
            stopWatching();
            return CompletableFuture.failedFuture(ex);
        }
    }

    public synchronized void changeSeatPage(int page) {
        if (page < 0 || watchedEventId == null) return;
        watchedPage = page;
        refreshWatchedSeats();
    }

    /**
     * Sends SUBSCRIBE_EVENT for the current watch. The same request is used for the first subscription,
     * periodic renewal and post-reconnect recovery; whichever subscription ID the server returns is adopted,
     * because the server issues a new ID whenever the previous one expired or was pruned.
     */
    CompletableFuture<ResponseEnvelope> renewSubscription() {
        Watch target;
        long requestNumber;
        synchronized (this) {
            target = watch;
            if (target == null) return CompletableFuture.completedFuture(null);
            requestNumber = ++target.lastRequested;
        }
        ObjectNode payload = json.createObjectNode().put("eventId", target.eventId)
            .put("udpPort", target.udpPort);
        return send("SUBSCRIBE_EVENT", payload).thenApply(response -> {
            applySubscription(target, requestNumber, response);
            return response;
        });
    }

    private void renewSubscriptionSafely() {
        try {
            renewSubscription().exceptionally(ignored -> null);
        } catch (RuntimeException ignored) {
            // A throwing scheduled task would silently cancel all future renewals; retry on the next tick.
        }
    }

    private void applySubscription(Watch target, long requestNumber, ResponseEnvelope response) {
        if (response == null || !response.isSuccess() || response.data() == null) return;
        String issued = response.data().path("subscriptionId").asText("").strip();
        if (issued.isEmpty()) return;
        String release = null;
        boolean changed = false;
        synchronized (this) {
            if (target != watch) {
                // The user switched events or closed the view while this request was in flight:
                // the server-side subscription now targets a closed UDP port, so release it. The exception is
                // a current watch that reuses the same event and port: the server keeps one ID per endpoint,
                // so this ID may be the live one, even if that watch's own response has not arrived yet.
                if (watch == null || !(issued.equals(watch.subscriptionId) || target.sameEndpoint(watch)))
                    release = issued;
            } else if (requestNumber > target.lastApplied) {
                target.lastApplied = requestNumber;
                if (!issued.equals(target.subscriptionId)) {
                    release = target.subscriptionId;
                    target.subscriptionId = issued;
                    target.listener.setSubscriptionId(issued);
                    changed = true;
                }
            }
        }
        unsubscribe(release);
        // UDP hints may have been missed while no valid subscription was registered: reconcile over TCP.
        if (changed) refreshWatchedSeats();
    }

    private void unsubscribe(String id) {
        if (id == null || !sessions.isAuthenticated()) return;
        try {
            send("UNSUBSCRIBE_EVENT", json.createObjectNode().put("subscriptionId", id)).exceptionally(ignored -> null);
        } catch (RuntimeException ignored) {
            // Best effort: a transport failure must not abort local cleanup; the server TTL is the backstop.
        }
    }

    /** Subscription ID currently used to accept UDP hints, or {@code null} when none is registered. */
    synchronized String activeSubscriptionId() {
        return watch != null ? watch.subscriptionId : null;
    }

    /**
     * Coalesces refreshes: at most one GET_SEATS is in flight per watch. A request made meanwhile (UDP hint,
     * timer, page change, reconnect) is remembered and served by exactly one follow-up, because the snapshot
     * already in flight may predate the change that caused it.
     */
    private CompletableFuture<ResponseEnvelope> refreshWatchedSeats() {
        Watch target;
        synchronized (this) {
            target = watch;
            if (target == null) return CompletableFuture.completedFuture(null);
            if (target.refreshing) {
                if (target.followUp == null) target.followUp = new CompletableFuture<>();
                return target.followUp;
            }
            target.refreshing = true;
        }
        return startRefresh(target, new CompletableFuture<>());
    }

    private CompletableFuture<ResponseEnvelope> startRefresh(Watch target, CompletableFuture<ResponseEnvelope> result) {
        int page;
        int size;
        Consumer<ResponseEnvelope> consumer;
        synchronized (this) {
            page = watchedPage;
            size = watchedSize;
            consumer = seatConsumer;
        }
        CompletableFuture<ResponseEnvelope> request;
        try {
            request = getSeats(target.eventId, page, size);
        } catch (RuntimeException ex) {
            finishRefresh(target);
            throw ex;
        }
        request.whenComplete((response, error) -> {
            try {
                // Drop snapshots of a previous event or page; a page change has already queued its own refresh.
                if (target == watch && page == watchedPage) consumer.accept(error == null ? response : null);
            } finally {
                finishRefresh(target);
                result.complete(error == null ? response : null);
            }
        });
        return result;
    }

    private void finishRefresh(Watch target) {
        CompletableFuture<ResponseEnvelope> next;
        boolean current;
        synchronized (this) {
            next = target.followUp;
            target.followUp = null;
            current = target == watch;
            target.refreshing = next != null && current;
        }
        if (next == null) return;
        if (!current) {
            next.complete(null);
            return;
        }
        try {
            startRefresh(target, next);
        } catch (RuntimeException ex) {
            next.completeExceptionally(ex);
        }
    }

    private void refreshWatchedSeatsSafely() {
        try {
            refreshWatchedSeats();
        } catch (RuntimeException ignored) {
            // A throwing scheduled task would silently cancel all future reconciliation; retry on the next tick.
        }
    }

    public synchronized void stopWatching() {
        if (renewal != null) renewal.cancel(false);
        if (reconciliation != null) reconciliation.cancel(false);
        renewal = null;
        reconciliation = null;
        Watch old = watch;
        watch = null;
        watchedEventId = null;
        seatConsumer = null;
        if (old == null) return;
        old.listener.close();
        String oldId = old.subscriptionId;
        old.subscriptionId = null;
        unsubscribe(oldId);
    }

    /** State of one watched event; replaced on every switch so late async responses can be recognised. */
    private static final class Watch {
        final long eventId;
        final UdpSeatChangeListener listener;
        final int udpPort;      // captured while open: a closed socket no longer reports its port
        String subscriptionId;  // guarded by the controller monitor
        long lastRequested;     // guarded by the controller monitor
        long lastApplied;       // guarded by the controller monitor
        boolean refreshing;     // guarded by the controller monitor
        CompletableFuture<ResponseEnvelope> followUp; // guarded by the controller monitor

        Watch(long eventId, UdpSeatChangeListener listener) {
            this.eventId = eventId;
            this.listener = listener;
            this.udpPort = listener.getLocalPort();
        }

        boolean sameEndpoint(Watch other) {
            return eventId == other.eventId && udpPort == other.udpPort;
        }
    }

    public CompletableFuture<ResponseEnvelope> logout() {
        return send("LOGOUT", json.createObjectNode());
    }

    public void setOnSessionInvalidated(Runnable callback) { onSessionInvalidated = callback; }
    public void setOnReconnected(Runnable callback) { onReconnected = callback; }

    private void connectionChanged(ConnectionState oldState, ConnectionState newState) {
        if (newState != ConnectionState.CONNECTED || oldState == ConnectionState.CONNECTING || !sessions.isAuthenticated()) return;
        send("SESSION_CHECK", json.createObjectNode()).thenAccept(response -> {
            if (response == null || !response.isSuccess()) {
                sessions.clear();
                stopWatching();
                Runnable callback = onSessionInvalidated;
                if (callback != null) callback.run();
                return;
            }
            renewSubscriptionSafely();
            refreshWatchedSeats();
            Runnable callback = onReconnected;
            if (callback != null) callback.run();
        }).exceptionally(ignored -> null);
    }

    private CompletableFuture<ResponseEnvelope> send(String operation, JsonNode payload) {
        String token = sessions.getToken();
        if (token == null) return CompletableFuture.failedFuture(new IllegalStateException("No active session"));
        return tcp.sendAsync(RequestEnvelope.of(operation, token, payload));
    }

    private ObjectNode page(int page, int size) {
        return json.createObjectNode().put("page", page).put("size", size);
    }

    private static Duration positive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }

    @Override
    public synchronized void close() {
        tcp.removeConnectionListener(connectionListener);
        stopWatching();
        scheduler.shutdownNow();
    }
}
