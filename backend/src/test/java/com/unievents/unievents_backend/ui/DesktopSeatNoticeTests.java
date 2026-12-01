package com.unievents.unievents_backend.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.unievents.unievents_backend.domain.model.Role;
import com.unievents.unievents_backend.network.client.TcpClient;
import com.unievents.unievents_backend.network.protocol.ErrorCode;
import com.unievents.unievents_backend.network.protocol.RequestEnvelope;
import com.unievents.unievents_backend.network.protocol.ResponseEnvelope;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javafx.scene.control.Button;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Dashboard notices with hand-completed responses, for interleavings that real sockets rarely produce. */
@Timeout(30)
class DesktopSeatNoticeTests {
    private final ObjectMapper json = new ObjectMapper();
    private final TcpClient tcp = mock(TcpClient.class);
    private final List<CompletableFuture<ResponseEnvelope>> seatResponses = new CopyOnWriteArrayList<>();
    private final CompletableFuture<ResponseEnvelope> booking = new CompletableFuture<>();
    private DesktopDashboardView view;

    @BeforeEach
    void setup() throws Exception {
        when(tcp.sendAsync(any())).thenAnswer(call -> {
            RequestEnvelope request = call.getArgument(0);
            var data = json.createObjectNode().put("page", 0).put("totalPages", 1);
            switch (request.type()) {
                case "GET_SEATS" -> {
                    seatResponses.add(new CompletableFuture<>());
                    return seatResponses.getLast();
                }
                case "BOOK_SEAT" -> { return booking; }
                case "LIST_EVENTS" -> {
                    for (int id = 1; id <= 2; id++) data.withArray("items").addObject().put("eventId", id).put("title", "E" + id);
                }
                // No subscription ID: the tests alone decide when a refresh happens.
                default -> data.putArray("items");
            }
            return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), data));
        });
        var holder = new SessionHolder();
        holder.setSession("desktop-token", 4L, "Desktop User", "desktop@test", Role.STUDENT);
        view = fx(() -> new DesktopDashboardView(tcp, holder, json));
        fx(() -> null); // let the queued event list arrive
        run(() -> view.getEventList().getSelectionModel().select(0));
        complete("A1", "AVAILABLE");
        assertEquals("A1", seat());
        assertFalse(noticeVisible());
    }

    @AfterEach
    void cleanup() throws Exception { run(view::close); }

    @Test
    void updateWaitingInTheFxQueueIsDroppedAfterSwitchingEvents() throws Exception {
        refresh();
        var late = seatResponses.getLast();
        run(() -> {
            // The FX thread is busy here, so the update of event 1 is queued behind the event switch.
            var network = new Thread(() -> late.complete(snapshot("A1-late", "BOOKED")));
            network.start();
            try { network.join(5_000); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            view.getEventList().getSelectionModel().select(1);
        });
        fx(() -> null);
        assertNotEquals("A1-late", seat());
        assertFalse(noticeVisible());
        complete("B1", "AVAILABLE");
        assertEquals("B1", seat());
    }

    @Test
    void ownSeatAppearingBookedBeforeTheResponseIsNotAnnounced() throws Exception {
        run(() -> view.submitBooking(1, 1));
        refresh();
        complete("A1", "BOOKED");
        assertFalse(noticeVisible());
        booking.complete(ResponseEnvelope.success("b", json.createObjectNode().put("bookingReference", "REF")));
        fx(() -> null);
        assertFalse(noticeVisible());
    }

    @Test
    void lostRaceIsAnnouncedWhenTheRejectionArrives() throws Exception {
        run(() -> view.submitBooking(1, 1));
        refresh();
        complete("A1", "BOOKED");
        assertFalse(noticeVisible());
        booking.complete(ResponseEnvelope.error("b", ErrorCode.SEAT_ALREADY_BOOKED, "Seat is already booked."));
        fx(() -> null);
        assertTrue(noticeVisible());
        assertEquals("Seat A1 was just booked by another user.", fx(() -> view.getSeatNotice().getText()));
    }

    @Test
    void bookingWithUnknownOutcomeIsNotBlamedOnAnotherUser() throws Exception {
        run(() -> view.submitBooking(1, 1));
        refresh();
        complete("A1", "BOOKED");
        booking.completeExceptionally(new java.util.concurrent.TimeoutException("no answer"));
        fx(() -> null);
        refresh();
        complete("A1", "BOOKED");
        assertFalse(noticeVisible());
    }

    @Test
    void failedRefreshKeepsTheBaselineSoTheChangeIsAnnouncedLater() throws Exception {
        refresh();
        seatResponses.getLast().completeExceptionally(new java.io.IOException("connection lost"));
        fx(() -> null);
        assertEquals("A1", seat());
        refresh();
        complete("A1", "BOOKED");
        assertTrue(noticeVisible());
    }

    @Test
    void closedDashboardIgnoresUpdatesAlreadyInTheFxQueue() throws Exception {
        refresh();
        var late = seatResponses.getLast();
        run(() -> {
            var network = new Thread(() -> late.complete(snapshot("A1", "BOOKED")));
            network.start();
            try { network.join(5_000); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            view.close();
        });
        fx(() -> null);
        assertFalse(noticeVisible());
    }

    /** A hint for the open event, delivered through the controller as the UDP listener would. */
    private void refresh() throws Exception {
        int before = seatResponses.size();
        var data = (DesktopDataController) org.springframework.test.util.ReflectionTestUtils.getField(view, "data");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(data, "refreshWatchedSeats");
        assertEquals(before + 1, seatResponses.size());
    }

    private void complete(String label, String status) throws Exception {
        seatResponses.getLast().complete(snapshot(label, status));
        fx(() -> null);
    }

    private ResponseEnvelope snapshot(String label, String status) {
        var data = json.createObjectNode().put("page", 0).put("totalPages", 1);
        data.putArray("items").addObject().put("seatId", 1).put("seatNumber", label).put("status", status);
        return ResponseEnvelope.success("seats", data);
    }

    private String seat() throws Exception {
        return fx(() -> ((Button) view.getSeatGrid().getChildren().getFirst()).getText());
    }

    private boolean noticeVisible() throws Exception { return fx(() -> view.getSeatNotice().isVisible()); }

    private static void run(Runnable action) throws Exception { fx(() -> { action.run(); return null; }); }

    private static <T> T fx(Supplier<T> value) throws Exception {
        var result = new AtomicReference<T>();
        var failure = new AtomicReference<RuntimeException>();
        JavaFxTestHelper.runAndWait(() -> {
            try { result.set(value.get()); } catch (RuntimeException ex) { failure.set(ex); }
        });
        if (failure.get() != null) throw failure.get();
        return result.get();
    }
}
