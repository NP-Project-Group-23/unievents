package com.unievents.unievents_backend.ui;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds seats taken by someone else by comparing successive authoritative GET_SEATS snapshots, so lost,
 * duplicated or reordered UDP hints cannot cause missing or repeated notifications.
 * Confined to the JavaFX Application Thread.
 */
final class SeatChangeTracker {
    private static final int MAX_NAMED_SEATS = 4;
    private final Map<Long, Boolean> available = new HashMap<>();
    private final Map<Long, Integer> pendingBookings = new HashMap<>();
    private final Set<Long> ownSeats = new HashSet<>();
    private final Map<Long, String> held = new HashMap<>();
    private boolean hasBaseline;

    /** Forgets the snapshot; the next one is only a baseline. Call when the event or seat page changes. */
    void reset() {
        available.clear();
        held.clear();
        hasBaseline = false;
    }

    /** Returns the labels of seats that another client took since the previous snapshot. */
    List<String> snapshot(JsonNode seats) {
        var taken = new ArrayList<String>();
        for (JsonNode seat : seats) {
            long id = seat.path("seatId").asLong();
            String label = seat.path("seatNumber").asText();
            boolean free = "AVAILABLE".equals(seat.path("status").asText());
            boolean wasFree = Boolean.TRUE.equals(available.put(id, free));
            if (!hasBaseline || free || !wasFree || ownSeats.contains(id)) continue;
            // Our own request for this seat is undecided: wait for its outcome before blaming someone else.
            if (pendingBookings.containsKey(id)) held.put(id, label);
            else taken.add(label);
        }
        hasBaseline = true;
        return taken;
    }

    void bookingStarted(long seatId) { pendingBookings.merge(seatId, 1, Integer::sum); }

    void bookingSucceeded(long seatId) {
        ownSeats.add(seatId);
        settle(seatId);
    }

    /** The outcome is unknown (for example a timeout), so this client may own the seat: stay silent about it. */
    void bookingUnknown(long seatId) { bookingSucceeded(seatId); }

    /** Returns the seat's label when its change was held back and proved to be another client's booking. */
    List<String> bookingRejected(long seatId) {
        String label = held.get(seatId);
        settle(seatId);
        boolean other = label != null && !ownSeats.contains(seatId) && !pendingBookings.containsKey(seatId);
        return other ? List.of(label) : List.of();
    }

    private void settle(long seatId) {
        pendingBookings.computeIfPresent(seatId, (id, count) -> count > 1 ? count - 1 : null);
        if (!pendingBookings.containsKey(seatId)) held.remove(seatId);
    }

    static String message(Collection<String> labels) {
        var names = List.copyOf(labels);
        if (names.size() == 1) return "Seat " + names.getFirst() + " was just booked by another user.";
        String shown = String.join(", ", names.subList(0, Math.min(MAX_NAMED_SEATS, names.size())));
        int more = names.size() - MAX_NAMED_SEATS;
        return "Seats " + shown + (more > 0 ? " and " + more + " more" : "") + " were just booked by other users.";
    }
}
