package com.unievents.unievents_backend.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.unievents.unievents_backend.domain.model.Role;
import com.unievents.unievents_backend.domain.model.User;
import com.unievents.unievents_backend.domain.service.SessionManager;
import com.unievents.unievents_backend.network.client.TcpClient;
import com.unievents.unievents_backend.network.protocol.RequestEnvelope;
import com.unievents.unievents_backend.network.protocol.ResponseEnvelope;
import com.unievents.unievents_backend.network.server.TcpServer;
import com.unievents.unievents_backend.notification.UdpSubscriptionManager;
import com.unievents.unievents_backend.seat.Seat;
import com.unievents.unievents_backend.seat.SeatRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.scene.control.Button;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Booking commit, server DatagramChannel, client Selector, TCP GET_SEATS and the JavaFX banner over real sockets
 * and in-memory H2. Controllers poll once per hour here, so a prompt update proves that UDP delivered it.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:udp-end-to-end;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "spring.flyway.enabled=true", "spring.sql.init.mode=never", "spring.jpa.hibernate.ddl-auto=validate",
    "UDP_SUBSCRIPTION_TTL_SECONDS=60"
})
@Timeout(60)
class UdpSeatNotificationEndToEndTests {
    private static final long EVENT = 40;
    private static final long OTHER_EVENT = 41;
    @Autowired TcpServer server;
    @Autowired SessionManager sessions;
    @Autowired SeatRepository seatRepository;
    @Autowired JdbcTemplate db;
    @Autowired UdpSubscriptionManager subscriptions;
    private final ObjectMapper json = new ObjectMapper();
    private final List<AutoCloseable> resources = new ArrayList<>();
    private final List<Seat> seats = new ArrayList<>();
    private Seat otherSeat;
    private String watcher;
    private String booker;

    @BeforeEach
    void setup() {
        sessions.clear();
        for (String table : List.of("bookings", "seats", "events", "app_users")) db.update("DELETE FROM " + table);
        watcher = user("watcher");
        booker = user("booker");
        Long owner = db.queryForObject("SELECT id FROM app_users WHERE email='watcher@e2e.test'", Long.class);
        for (long id : new long[] {EVENT, OTHER_EVENT}) db.update(
            "INSERT INTO events(id,title,description,venue,starts_at,capacity,created_by) OVERRIDING SYSTEM VALUE "
            + "VALUES (?,?,'','Hall',?,4,?)", id, "Event " + id, OffsetDateTime.now().plusDays(1), owner);
        for (int i = 1; i <= 4; i++) seats.add(seatRepository.saveAndFlush(new Seat(EVENT, "A" + i)));
        otherSeat = seatRepository.saveAndFlush(new Seat(OTHER_EVENT, "Z1"));
    }

    @AfterEach
    void cleanup() throws Exception {
        for (var resource : resources.reversed()) resource.close();
    }

    @Test
    void bookingByAnotherClientRefreshesTheWatcherThroughUdp() throws Exception {
        var updates = new CopyOnWriteArrayList<ResponseEnvelope>();
        watch(controller(watcher), updates);
        var bookingClient = tcp();
        for (Seat seat : seats) {
            assertEquals("AVAILABLE", status(updates, seat));
            book(bookingClient, seat);
            await(() -> "BOOKED".equals(status(updates, seat)));
        }
    }

    @Test
    void bookingForAnotherEventDoesNotRefreshTheWatcher() throws Exception {
        var updates = new CopyOnWriteArrayList<ResponseEnvelope>();
        watch(controller(watcher), updates);
        Thread.sleep(200);
        int before = updates.size();
        book(tcp(), otherSeat);
        Thread.sleep(400);
        assertEquals(before, updates.size());
    }

    @Test
    void realReconnectKeepsTheSubscriptionAndUdpDelivery() throws Exception {
        var updates = new CopyOnWriteArrayList<ResponseEnvelope>();
        var proxy = new Proxy(server.getPort());
        resources.add(proxy);
        var tcp = new TcpClient("127.0.0.1", proxy.port(), Duration.ofSeconds(5), true);
        tcp.connect();
        resources.add(tcp);
        var controller = controller(tcp, watcher);
        watch(controller, updates);
        String id = controller.activeSubscriptionId();
        proxy.dropConnections();
        await(() -> !tcp.isConnected());
        book(tcp(), seats.get(0)); // hint arrives while TCP is down: recovery must come from the reconnect refresh
        await(tcp::isConnected);
        await(() -> "BOOKED".equals(status(updates, seats.get(0))));
        assertEquals(id, controller.activeSubscriptionId());
        book(tcp(), seats.get(1));
        await(() -> "BOOKED".equals(status(updates, seats.get(1))));
    }

    @Test
    void recoversAfterTheServerForgetsTheSubscription() throws Exception {
        var updates = new CopyOnWriteArrayList<ResponseEnvelope>();
        var controller = controller(watcher);
        watch(controller, updates);
        String first = controller.activeSubscriptionId();
        subscriptions.removeSession(watcher);
        book(tcp(), seats.get(0)); // nobody is subscribed, so no hint is sent
        controller.renewSubscription().get(5, TimeUnit.SECONDS);
        assertNotEquals(first, controller.activeSubscriptionId());
        await(() -> "BOOKED".equals(status(updates, seats.get(0))));
        book(tcp(), seats.get(1));
        await(() -> "BOOKED".equals(status(updates, seats.get(1))));
        controller.close();
        await(() -> subscriptions.activeCount() == 0);
    }

    @Test
    void dashboardShowsOneNoticeForAnotherClientAndNoneForItsOwnBooking() throws Exception {
        var viewer = dashboard(watcher, true);
        var buyer = dashboard(booker, false);
        JavaFxTestHelper.runAndWait(() -> buyer.submitBooking(EVENT, seats.get(1).getId()));

        await(() -> fx(() -> viewer.getSeatNotice().isVisible()));
        assertEquals("Seat A2 was just booked by another user.", fx(() -> viewer.getSeatNotice().getText()));
        assertTrue(fx(() -> ((Button) viewer.getSeatGrid().getChildren().get(1)).isDisabled()));
        assertEquals(4, fx(() -> viewer.getSeatGrid().getChildren().size()));

        await(() -> fx(() -> ((Button) buyer.getSeatGrid().getChildren().get(1)).isDisabled()));
        assertFalse(fx(() -> buyer.getSeatNotice().isVisible()), "no notice for the client's own booking");

        book(tcp(), seats.get(2));
        await(() -> fx(() -> viewer.getSeatNotice().getText())
            .equals("Seats A2, A3 were just booked by other users."));
    }

    @Test
    void dashboardNoticeIsUpdatedOnlyOnTheFxThread() throws Exception {
        var viewer = dashboard(watcher, false);
        var threads = new CopyOnWriteArrayList<Boolean>();
        JavaFxTestHelper.runAndWait(() -> viewer.getSeatNotice().textProperty()
            .addListener((observable, before, after) -> threads.add(Platform.isFxApplicationThread())));
        book(tcp(), seats.get(0));
        await(() -> !threads.isEmpty());
        assertFalse(threads.contains(false));
        assertEquals(1, threads.size(), "one change produces one banner update");
    }

    @Test
    void switchingEventsClearsTheNoticeAndShowsOnlyTheNewEvent() throws Exception {
        var viewer = dashboard(watcher, false);
        book(tcp(), seats.get(0));
        await(() -> fx(() -> viewer.getSeatNotice().isVisible()));
        select(viewer, OTHER_EVENT);
        assertFalse(fx(() -> viewer.getSeatNotice().isVisible()));
        await(() -> fx(() -> viewer.getSeatGrid().getChildren().size() == 1));
        book(tcp(), seats.get(1));
        Thread.sleep(300);
        assertFalse(fx(() -> viewer.getSeatNotice().isVisible()));
        assertEquals(1, fx(() -> viewer.getSeatGrid().getChildren().size()));
    }

    @Test
    void unchangedRefreshKeepsTheExistingSeatButtons() throws Exception {
        var viewer = dashboard(watcher, false);
        Object before = fx(() -> viewer.getSeatGrid().getChildren().getFirst());
        subscriptions.bookingCommitted(new com.unievents.unievents_backend.booking.BookingCommitted(
            1L, EVENT, seats.get(0).getId(), Instant.now())); // a hint without any real change
        Thread.sleep(300);
        assertSame(before, fx(() -> viewer.getSeatGrid().getChildren().getFirst()));
        assertFalse(fx(() -> viewer.getSeatNotice().isVisible()), "only authoritative changes are announced");
    }

    @Test
    void noticeHidesByItself() throws Exception {
        var viewer = dashboard(watcher, false);
        book(tcp(), seats.get(0));
        await(() -> fx(() -> viewer.getSeatNotice().isVisible()));
        await(() -> fx(() -> !viewer.getSeatNotice().isVisible() && !viewer.getSeatNotice().isManaged()), 10);
    }

    private DesktopDashboardView dashboard(String token, boolean first) throws Exception {
        var tcp = tcp();
        var reference = new AtomicReference<DesktopDashboardView>();
        JavaFxTestHelper.runAndWait(() -> reference.set(new DesktopDashboardView(tcp, holder(token), json)));
        var view = reference.get();
        assertNotNull(view);
        resources.add(() -> JavaFxTestHelper.runAndWait(view::close));
        int before = subscriptions.activeCount();
        select(view, EVENT);
        await(() -> subscriptions.activeCount() == before + 1);
        await(() -> fx(() -> view.getSeatGrid().getChildren().size() == 4));
        Thread.sleep(300); // let the post-subscription refresh settle
        assertFalse(fx(() -> view.getSeatNotice().isVisible()), "opening an event must not announce anything");
        return view;
    }

    private void select(DesktopDashboardView view, long eventId) throws Exception {
        await(() -> fx(() -> view.getEventList().getItems().size() == 2));
        JavaFxTestHelper.runAndWait(() -> view.getEventList().getItems().stream()
            .filter(item -> item.path("eventId").asLong() == eventId).findFirst()
            .ifPresent(item -> view.getEventList().getSelectionModel().select(item)));
    }

    private void watch(DesktopDataController controller, List<ResponseEnvelope> updates) throws Exception {
        controller.watchSeats(EVENT, 0, 100, response -> { if (response != null) updates.add(response); })
            .get(5, TimeUnit.SECONDS);
        await(() -> controller.activeSubscriptionId() != null);
        await(() -> updates.size() >= 2); // initial load and post-subscription refresh
    }

    private DesktopDataController controller(String token) throws Exception { return controller(tcp(), token); }

    private DesktopDataController controller(TcpClient tcp, String token) {
        var controller = new DesktopDataController(tcp, holder(token), json, Duration.ofHours(1), Duration.ofHours(1));
        resources.add(controller);
        return controller;
    }

    private TcpClient tcp() throws Exception {
        var tcp = new TcpClient("127.0.0.1", server.getPort(), Duration.ofSeconds(5), false);
        tcp.connect();
        resources.add(tcp);
        return tcp;
    }

    private void book(TcpClient tcp, Seat seat) throws Exception {
        var response = tcp.sendSync(RequestEnvelope.of("BOOK_SEAT", booker,
            json.createObjectNode().put("eventId", seat.getEventId()).put("seatId", seat.getId())));
        assertTrue(response.isSuccess(), response.errorMessage());
    }

    private static String status(List<ResponseEnvelope> updates, Seat seat) {
        for (var item : updates.getLast().data().path("items"))
            if (item.path("seatId").asLong() == seat.getId()) return item.path("status").asText();
        return null;
    }

    private String user(String name) {
        db.update("INSERT INTO app_users(name,email,password_hash,role) VALUES (?,?,'hash','STUDENT')",
            name, name + "@e2e.test");
        Long id = db.queryForObject("SELECT id FROM app_users WHERE email=?", Long.class, name + "@e2e.test");
        return sessions.createSession(new User(id, name, name + "@e2e.test", "hash", Role.STUDENT, Instant.now())).token();
    }

    private static SessionHolder holder(String token) {
        var holder = new SessionHolder();
        holder.setSession(token, 1L, "Desktop User", "desktop@e2e.test", Role.STUDENT);
        return holder;
    }

    /** Evaluates on the FX thread and returns the value, so that assertions fail on the test thread. */
    private static <T> T fx(Callable<T> value) throws Exception {
        var result = new AtomicReference<T>();
        var failure = new AtomicReference<Exception>();
        JavaFxTestHelper.runAndWait(() -> {
            try { result.set(value.call()); } catch (Exception ex) { failure.set(ex); }
        });
        if (failure.get() != null) throw failure.get();
        return result.get();
    }

    private static void await(Callable<Boolean> condition) throws Exception { await(condition, 5); }

    private static void await(Callable<Boolean> condition, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (condition.call()) return;
            Thread.sleep(20);
        }
        fail("condition not met within " + seconds + " seconds");
    }

    /** Minimal TCP relay whose connections can be cut without touching the shared server. */
    private static final class Proxy implements AutoCloseable {
        private final java.net.ServerSocket listener = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        private final List<java.net.Socket> sockets = new CopyOnWriteArrayList<>();

        Proxy(int target) throws Exception {
            daemon(() -> {
                while (true) {
                    var inbound = listener.accept();
                    var outbound = new java.net.Socket("127.0.0.1", target);
                    sockets.add(inbound);
                    sockets.add(outbound);
                    daemon(() -> inbound.getInputStream().transferTo(outbound.getOutputStream()));
                    daemon(() -> outbound.getInputStream().transferTo(inbound.getOutputStream()));
                }
            });
        }

        int port() { return listener.getLocalPort(); }

        void dropConnections() throws Exception {
            for (var socket : sockets) socket.close();
            sockets.clear();
        }

        @Override public void close() throws Exception {
            listener.close();
            dropConnections();
        }

        private interface Task { void run() throws Exception; }

        private static void daemon(Task task) {
            var thread = new Thread(() -> { try { task.run(); } catch (Exception closed) { /* connection cut */ } });
            thread.setDaemon(true);
            thread.start();
        }
    }
}
