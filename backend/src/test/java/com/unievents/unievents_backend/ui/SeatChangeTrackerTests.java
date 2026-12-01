package com.unievents.unievents_backend.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SeatChangeTrackerTests {
    private final ObjectMapper json = new ObjectMapper();
    private final SeatChangeTracker tracker = new SeatChangeTracker();

    @Test
    void firstSnapshotIsOnlyABaseline() {
        assertTrue(tracker.snapshot(seats(1, 2)).isEmpty());
    }

    @Test
    void reportsEachNewlyTakenSeatOnce() {
        tracker.snapshot(seats());
        assertEquals(List.of("A1", "A3"), tracker.snapshot(seats(1, 3)));
        assertTrue(tracker.snapshot(seats(1, 3)).isEmpty());
        assertEquals(List.of("A2"), tracker.snapshot(seats(1, 2, 3)));
    }

    @Test
    void seatBecomingAvailableIsNotReportedButALaterBookingIs() {
        tracker.snapshot(seats(1));
        assertTrue(tracker.snapshot(seats()).isEmpty());
        assertEquals(List.of("A1"), tracker.snapshot(seats(1)));
    }

    @Test
    void ownBookingIsSilentWhetherTheSnapshotComesBeforeOrAfterTheResponse() {
        tracker.snapshot(seats());
        tracker.bookingStarted(1);
        tracker.bookingSucceeded(1);
        assertTrue(tracker.snapshot(seats(1)).isEmpty());

        tracker.bookingStarted(2);
        assertTrue(tracker.snapshot(seats(1, 2)).isEmpty());
        tracker.bookingSucceeded(2);
        assertTrue(tracker.snapshot(seats(1, 2)).isEmpty());
    }

    @Test
    void lostRaceIsReportedOnceWhenTheRejectionArrives() {
        tracker.snapshot(seats());
        tracker.bookingStarted(1);
        assertTrue(tracker.snapshot(seats(1)).isEmpty());
        assertEquals(List.of("A1"), tracker.bookingRejected(1));
        assertTrue(tracker.snapshot(seats(1)).isEmpty());
    }

    @Test
    void rejectionBeforeTheSnapshotLeavesTheReportToTheSnapshot() {
        tracker.snapshot(seats());
        tracker.bookingStarted(1);
        assertTrue(tracker.bookingRejected(1).isEmpty());
        assertEquals(List.of("A1"), tracker.snapshot(seats(1)));
    }

    @Test
    void doubleClickDoesNotBlameAnotherUser() {
        tracker.snapshot(seats());
        tracker.bookingStarted(1);
        tracker.bookingStarted(1);
        tracker.snapshot(seats(1));
        tracker.bookingSucceeded(1);
        assertTrue(tracker.bookingRejected(1).isEmpty());
    }

    @Test
    void unknownOutcomeStaysSilent() {
        tracker.snapshot(seats());
        tracker.bookingStarted(1);
        tracker.bookingUnknown(1);
        assertTrue(tracker.snapshot(seats(1)).isEmpty());
    }

    @Test
    void resetStartsANewBaselineAndDropsHeldChanges() {
        tracker.snapshot(seats());
        tracker.bookingStarted(1);
        tracker.snapshot(seats(1));
        tracker.reset();
        assertTrue(tracker.bookingRejected(1).isEmpty());
        assertTrue(tracker.snapshot(seats(1, 2)).isEmpty());
        assertEquals(List.of("A3"), tracker.snapshot(seats(1, 2, 3)));
    }

    @Test
    void messageIsReadableAndBounded() {
        assertEquals("Seat A1 was just booked by another user.", SeatChangeTracker.message(Set.of("A1")));
        assertEquals("Seats A1, A2 were just booked by other users.", SeatChangeTracker.message(List.of("A1", "A2")));
        assertEquals("Seats A1, A2, A3, A4 and 2 more were just booked by other users.",
            SeatChangeTracker.message(List.of("A1", "A2", "A3", "A4", "A5", "A6")));
    }

    private JsonNode seats(Integer... booked) {
        var items = json.createArrayNode();
        for (int id = 1; id <= 3; id++) items.addObject().put("seatId", id).put("seatNumber", "A" + id)
            .put("status", List.of(booked).contains(id) ? "BOOKED" : "AVAILABLE");
        return items;
    }
}
