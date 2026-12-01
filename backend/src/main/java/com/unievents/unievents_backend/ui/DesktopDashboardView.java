package com.unievents.unievents_backend.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.unievents.unievents_backend.domain.model.Role;
import com.unievents.unievents_backend.network.client.TcpClient;
import com.unievents.unievents_backend.network.protocol.ResponseEnvelope;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.util.Duration;

/** Role-aware desktop shell for events, seats, bookings and administrator event management. */
public final class DesktopDashboardView extends BorderPane implements AutoCloseable {
    private final DesktopDataController data;
    private final SessionHolder.ClientSession session;
    private final ObjectMapper json;
    private final ListView<JsonNode> eventList = new ListView<>();
    private final FlowPane seatGrid = new FlowPane(8, 8);
    private final ListView<JsonNode> bookingList = new ListView<>();
    private final Label status = new Label();
    private final ProgressIndicator busyIndicator = new ProgressIndicator();
    private final AtomicInteger busyOperations = new AtomicInteger();
    private final Label seatPageLabel = new Label("Page 1");
    private final Label eventPageLabel = new Label("Page 1");
    private final Label bookingPageLabel = new Label("Page 1");
    private int eventPage;
    private int eventTotalPages;
    private int bookingPage;
    private int bookingTotalPages;
    private int seatPage;
    private int seatTotalPages;
    private JsonNode selectedEvent;
    private final Label seatNotice = new Label();
    private final PauseTransition seatNoticeTimer = new PauseTransition(Duration.seconds(6));
    private final Set<String> noticedSeats = new LinkedHashSet<>();
    private final SeatChangeTracker seatChanges = new SeatChangeTracker();
    private JsonNode renderedSeats;
    private int watchGeneration;
    private Runnable onLoggedOut;

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss")
        .withZone(ZoneId.systemDefault());
    private final Label monitorStateBadge = new Label("OFFLINE");
    private final Label monitorUpdatedLabel = new Label("Awaiting live snapshot");
    private final Label monitorErrorLabel = new Label();
    private final Label workersValueLabel = new Label("—");
    private final Label workersDetailLabel = new Label("Core: — · Pool: — · Peak: —");
    private final Label queueValueLabel = new Label("—");
    private final Label queueDetailLabel = new Label("Remaining capacity: —");
    private final Label connectionsValueLabel = new Label("—");
    private final Label connectionsDetailLabel = new Label("Active TCP socket handlers");
    private final Label tasksValueLabel = new Label("—");
    private final Label tasksDetailLabel = new Label("Submitted: — · Rejected: —");
    private final Label latencyValueLabel = new Label("—");
    private final Label latencyDetailLabel = new Label("Max: — ms");
    private final Label backpressureValueLabel = new Label("—");
    private final Label backpressureDetailLabel = new Label("ServerRejectedExecutionHandler");
    private final ListView<String> monitorEventsList = new ListView<>();
    private final CheckBox monitorAutoRefresh = new CheckBox("Auto-refresh (3s)");
    private final Timeline monitorTimer = new Timeline(new KeyFrame(Duration.seconds(3), event -> refreshMetrics()));
    private Tab monitorTab;

    public DesktopDashboardView(TcpClient tcp, SessionHolder holder, ObjectMapper mapper) {
        this.session = holder.getSession();
        this.json = mapper != null ? mapper : new ObjectMapper();
        this.data = new DesktopDataController(tcp, holder, this.json);
        this.data.setOnSessionInvalidated(() -> FxThreadUtils.runOnFxThread(() -> {
            showStatus("Your session expired. Please sign in again.", true);
            if (onLoggedOut != null) onLoggedOut.run();
        }));
        this.data.setOnReconnected(() -> FxThreadUtils.runOnFxThread(() -> {
            showStatus("Connection restored. Data refreshed.", false);
            refreshEvents();
            refreshBookings();
        }));
        setStyle("-fx-background-color: #f8fafc;");
        setTop(header());
        setCenter(tabs());
        setBottom(status);
        BorderPane.setMargin(status, new Insets(8, 20, 12, 20));
        refreshEvents();
        refreshBookings();
    }

    private HBox header() {
        Label brand = new Label("UniEvents");
        brand.setStyle("-fx-font-size: 22px; -fx-font-weight: bold; -fx-text-fill: #1e3a8a;");
        Label identity = new Label((session != null ? session.name() : "") + "  •  "
            + (session != null ? session.role() : Role.STUDENT));
        Button logout = new Button("Log out");
        logout.setOnAction(event -> {
            data.stopWatching();
            data.logout().whenComplete((response, error) -> FxThreadUtils.runOnFxThread(() -> {
                if (onLoggedOut != null) onLoggedOut.run();
            }));
        });
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        busyIndicator.setPrefSize(22, 22);
        busyIndicator.setVisible(false);
        busyIndicator.setManaged(false);
        HBox box = new HBox(12, brand, spacer, busyIndicator, identity, logout);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(14, 20, 14, 20));
        box.setStyle("-fx-background-color: white; -fx-border-color: transparent transparent #e2e8f0 transparent;");
        return box;
    }

    private TabPane tabs() {
        var pane = new TabPane();
        pane.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        pane.getTabs().add(new Tab("Events & Seats", eventAndSeats()));
        pane.getTabs().add(new Tab("My Bookings", bookingsPane()));
        if (session != null && session.role() == Role.ADMIN) {
            pane.getTabs().add(new Tab("Admin", adminPane()));
            monitorTab = new Tab("Network Monitor", monitoringPane());
            pane.getTabs().add(monitorTab);
            pane.getSelectionModel().selectedItemProperty().addListener((obs, oldTab, selectedTab) -> {
                if (selectedTab == monitorTab) {
                    refreshMetrics();
                    syncMonitorTimer();
                } else {
                    monitorTimer.stop();
                }
            });
        }
        return pane;
    }

    private SplitPane eventAndSeats() {
        eventList.setPlaceholder(new Label("No upcoming events found."));
        eventList.setCellFactory(ignored -> jsonCell(node -> node.path("title").asText() + "\n"
            + node.path("venue").asText() + " • " + node.path("startsAt").asText()));
        eventList.getSelectionModel().selectedItemProperty().addListener((obs, old, selected) -> {
            if (selected != null) selectEvent(selected);
        });
        Button refresh = new Button("Refresh events");
        refresh.setOnAction(event -> refreshEvents());
        Button eventPrevious = new Button("Previous");
        Button eventNext = new Button("Next");
        eventPrevious.setOnAction(event -> changeEventPage(eventPage - 1));
        eventNext.setOnAction(event -> changeEventPage(eventPage + 1));
        HBox eventPaging = new HBox(10, eventPrevious, eventPageLabel, eventNext);
        eventPaging.setAlignment(Pos.CENTER);
        VBox left = new VBox(8, refresh, eventList, eventPaging);
        left.setPadding(new Insets(16));
        VBox.setVgrow(eventList, Priority.ALWAYS);

        seatGrid.setPadding(new Insets(8));
        seatGrid.getChildren().add(new Label("Select an event to view its seats."));
        ScrollPane scroll = new ScrollPane(seatGrid);
        scroll.setFitToWidth(true);
        Button previous = new Button("Previous");
        Button next = new Button("Next");
        previous.setOnAction(event -> changeSeatPage(seatPage - 1));
        next.setOnAction(event -> changeSeatPage(seatPage + 1));
        HBox paging = new HBox(10, previous, seatPageLabel, next);
        paging.setAlignment(Pos.CENTER);
        seatNotice.setWrapText(true);
        seatNotice.setMaxWidth(Double.MAX_VALUE);
        seatNotice.setStyle("-fx-background-color:#dbeafe;-fx-text-fill:#1e3a8a;-fx-padding:8 12;-fx-background-radius:6;");
        seatNoticeTimer.setOnFinished(event -> hideSeatNotice());
        hideSeatNotice();
        VBox right = new VBox(8, new Label("Select an available seat to book"), seatNotice, scroll, paging);
        right.setPadding(new Insets(16));
        VBox.setVgrow(scroll, Priority.ALWAYS);
        var split = new SplitPane(left, right);
        split.setDividerPositions(0.35);
        return split;
    }

    private VBox bookingsPane() {
        bookingList.setPlaceholder(new Label("You have no bookings yet."));
        bookingList.setCellFactory(ignored -> jsonCell(node -> node.path("bookingReference").asText()
            + "  • Event " + node.path("eventId").asText() + " • Seat " + node.path("seatId").asText()
            + "\n" + node.path("createdAt").asText()));
        Button refresh = new Button("Refresh history");
        refresh.setOnAction(event -> refreshBookings());
        Button previous = new Button("Previous");
        Button next = new Button("Next");
        previous.setOnAction(event -> changeBookingPage(bookingPage - 1));
        next.setOnAction(event -> changeBookingPage(bookingPage + 1));
        HBox paging = new HBox(10, previous, bookingPageLabel, next);
        paging.setAlignment(Pos.CENTER);
        VBox box = new VBox(10, refresh, bookingList, paging);
        box.setPadding(new Insets(16));
        VBox.setVgrow(bookingList, Priority.ALWAYS);
        return box;
    }

    private VBox adminPane() {
        TextField title = field("Title");
        TextField venue = field("Venue");
        DatePicker startDate = new DatePicker(LocalDate.now().plusDays(1));
        TextField startTime = field("Start time (HH:mm)");
        startTime.setText("18:00");
        TextField capacity = field("Capacity (create only)");
        TextArea description = new TextArea();
        description.setPromptText("Description");
        description.setPrefRowCount(3);
        Button load = new Button("Load selected event");
        load.setOnAction(event -> {
            JsonNode selected = eventList.getSelectionModel().getSelectedItem();
            if (selected == null) return;
            title.setText(selected.path("title").asText());
            venue.setText(selected.path("venue").asText());
            try {
                OffsetDateTime startsAt = OffsetDateTime.parse(selected.path("startsAt").asText());
                startDate.setValue(startsAt.toLocalDate());
                startTime.setText(startsAt.toLocalTime().withSecond(0).withNano(0).toString());
            } catch (DateTimeParseException ignored) {
                showStatus("The selected event has an invalid start time.", true);
            }
            capacity.setText(selected.path("capacity").asText());
            description.setText(selected.path("description").asText());
        });
        Button create = new Button("Create event");
        create.setOnAction(event -> runAdmin(data.createEvent(title.getText(), description.getText(), venue.getText(),
            startValue(startDate, startTime), parseInt(capacity.getText())), "Event created."));
        Button update = new Button("Update selected");
        update.setOnAction(event -> {
            JsonNode selected = eventList.getSelectionModel().getSelectedItem();
            if (selected != null) runAdmin(data.updateEvent(selected.path("eventId").asLong(), title.getText(),
                description.getText(), venue.getText(), startValue(startDate, startTime)), "Event updated.");
        });
        Button delete = new Button("Delete selected");
        delete.setOnAction(event -> {
            JsonNode selected = eventList.getSelectionModel().getSelectedItem();
            if (selected != null && confirm("Delete event",
                "Delete “" + selected.path("title").asText() + "” and its seats?")) {
                runAdmin(data.deleteEvent(selected.path("eventId").asLong()), "Event deleted.");
            }
        });
        HBox actions = new HBox(8, load, create, update, delete);
        HBox schedule = new HBox(8, startDate, startTime);
        HBox.setHgrow(startTime, Priority.ALWAYS);
        VBox box = new VBox(10, new Label("Event administration"), title, description, venue, schedule, capacity, actions);
        box.setPadding(new Insets(18));
        return box;
    }

    private VBox monitoringPane() {
        Label heading = new Label("Server & ExecutorService Monitor");
        heading.setStyle("-fx-font-size: 16px; -fx-font-weight: bold; -fx-text-fill: #0f172a;");
        monitorStateBadge.setStyle("-fx-background-color: #e2e8f0; -fx-text-fill: #334155; -fx-padding: 3 10; -fx-background-radius: 12; -fx-font-size: 11px; -fx-font-weight: bold;");
        monitorUpdatedLabel.setStyle("-fx-text-fill: #64748b; -fx-font-size: 12px;");

        Button refresh = new Button("Refresh metrics");
        refresh.setOnAction(event -> refreshMetrics());
        monitorAutoRefresh.setSelected(true);
        monitorAutoRefresh.setOnAction(event -> syncMonitorTimer());
        monitorTimer.setCycleCount(Animation.INDEFINITE);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox toolbar = new HBox(10, heading, monitorStateBadge, spacer, monitorUpdatedLabel, monitorAutoRefresh, refresh);
        toolbar.setAlignment(Pos.CENTER_LEFT);

        monitorErrorLabel.setWrapText(true);
        monitorErrorLabel.setMaxWidth(Double.MAX_VALUE);
        monitorErrorLabel.setStyle("-fx-background-color: #fee2e2; -fx-text-fill: #991b1b; -fx-padding: 8 12; -fx-background-radius: 6;");
        monitorErrorLabel.setVisible(false);
        monitorErrorLabel.setManaged(false);

        GridPane grid = new GridPane();
        grid.setHgap(12);
        grid.setVgap(12);
        for (int i = 0; i < 3; i++) {
            ColumnConstraints col = new ColumnConstraints();
            col.setPercentWidth(33.33);
            grid.getColumnConstraints().add(col);
        }
        grid.add(metricCard("Active Workers", workersValueLabel, workersDetailLabel), 0, 0);
        grid.add(metricCard("Bounded Queue", queueValueLabel, queueDetailLabel), 1, 0);
        grid.add(metricCard("Active Connections", connectionsValueLabel, connectionsDetailLabel), 2, 0);
        grid.add(metricCard("Task Throughput", tasksValueLabel, tasksDetailLabel), 0, 1);
        grid.add(metricCard("Execution Latency", latencyValueLabel, latencyDetailLabel), 1, 1);
        grid.add(metricCard("Overload Backpressure", backpressureValueLabel, backpressureDetailLabel), 2, 1);

        FlowPane concepts = new FlowPane(8, 8,
            conceptChip("01 TCP Sockets"),
            conceptChip("02 Multithreading"),
            conceptChip("03 Synchronization"),
            conceptChip("04 UDP Sockets"),
            conceptChip("05 ExecutorService")
        );

        Label eventsHeading = new Label("Live Operational Events (GET_METRICS)");
        eventsHeading.setStyle("-fx-font-weight: bold; -fx-text-fill: #1e293b;");
        monitorEventsList.setPlaceholder(new Label("No server events recorded yet."));

        VBox box = new VBox(12, toolbar, monitorErrorLabel, grid, concepts, eventsHeading, monitorEventsList);
        box.setPadding(new Insets(18));
        VBox.setVgrow(monitorEventsList, Priority.ALWAYS);
        return box;
    }

    private static VBox metricCard(String title, Label value, Label detail) {
        Label titleLabel = new Label(title);
        titleLabel.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: #475569;");
        value.setStyle("-fx-font-size: 18px; -fx-font-weight: bold; -fx-text-fill: #0f172a;");
        detail.setStyle("-fx-font-size: 11px; -fx-text-fill: #64748b;");
        detail.setWrapText(true);
        VBox card = new VBox(4, titleLabel, value, detail);
        card.setPadding(new Insets(12));
        card.setStyle("-fx-background-color: white; -fx-border-color: #e2e8f0; -fx-border-radius: 8; -fx-background-radius: 8;");
        return card;
    }

    private static Label conceptChip(String text) {
        Label chip = new Label(text);
        chip.setStyle("-fx-background-color: #eff6ff; -fx-text-fill: #1e40af; -fx-border-color: #bfdbfe; -fx-border-radius: 12; -fx-background-radius: 12; -fx-padding: 4 10; -fx-font-size: 11px; -fx-font-weight: bold;");
        return chip;
    }

    public CompletableFuture<ResponseEnvelope> refreshMetrics() {
        return data.getMetrics().thenApply(response -> {
            FxThreadUtils.runOnFxThread(() -> applyMetrics(response));
            return response;
        }).exceptionally(ex -> {
            FxThreadUtils.runOnFxThread(() -> showMonitorError("Unable to load server metrics."));
            return null;
        });
    }

    private void applyMetrics(ResponseEnvelope response) {
        if (response == null || !response.isSuccess() || response.data() == null || response.data().isMissingNode()) {
            String message = response != null && response.errorMessage() != null && !response.errorMessage().isBlank()
                ? response.errorMessage() : "Unable to load server metrics.";
            showMonitorError(message);
            return;
        }
        JsonNode d = response.data();
        if (!d.hasNonNull("state") && !d.hasNonNull("activeWorkers")) {
            showMonitorError("Metrics payload missing server snapshot fields.");
            return;
        }
        monitorErrorLabel.setVisible(false);
        monitorErrorLabel.setManaged(false);

        String state = d.path("state").asText("UNKNOWN");
        monitorStateBadge.setText(state);
        if ("RUNNING".equals(state)) {
            monitorStateBadge.setStyle("-fx-background-color: #dcfce7; -fx-text-fill: #166534; -fx-padding: 3 10; -fx-background-radius: 12; -fx-font-size: 11px; -fx-font-weight: bold;");
        } else if ("SHUTTING_DOWN".equals(state)) {
            monitorStateBadge.setStyle("-fx-background-color: #fef3c7; -fx-text-fill: #92400e; -fx-padding: 3 10; -fx-background-radius: 12; -fx-font-size: 11px; -fx-font-weight: bold;");
        } else {
            monitorStateBadge.setStyle("-fx-background-color: #fee2e2; -fx-text-fill: #991b1b; -fx-padding: 3 10; -fx-background-radius: 12; -fx-font-size: 11px; -fx-font-weight: bold;");
        }

        int activeWorkers = d.path("activeWorkers").asInt(0);
        int maxPoolSize = d.path("maxPoolSize").asInt(0);
        int corePoolSize = d.path("corePoolSize").asInt(0);
        int currentPoolSize = d.path("currentPoolSize").asInt(0);
        int peakActive = d.path("peakActiveWorkers").asInt(0);
        workersValueLabel.setText(activeWorkers + " / " + maxPoolSize);
        workersDetailLabel.setText("Core: " + corePoolSize + " · Pool: " + currentPoolSize + " · Peak: " + peakActive);

        int queued = d.path("queuedTasks").asInt(0);
        int remaining = d.path("queueRemainingCapacity").asInt(0);
        queueValueLabel.setText(queued + " / " + (queued + remaining));
        queueDetailLabel.setText("Remaining capacity: " + remaining);

        connectionsValueLabel.setText(String.valueOf(d.path("activeConnections").asLong(0)));

        long submitted = d.path("totalSubmittedTasks").asLong(0);
        long completed = d.path("totalCompletedTasks").asLong(0);
        long rejected = d.path("totalRejectedTasks").asLong(0);
        tasksValueLabel.setText(completed + " completed");
        tasksDetailLabel.setText("Submitted: " + submitted + " · Rejected: " + rejected);

        latencyValueLabel.setText(d.path("averageExecutionTimeMs").asDouble(0.0) + " ms avg");
        latencyDetailLabel.setText("Max: " + d.path("maxExecutionTimeMs").asLong(0) + " ms");

        if (rejected > 0) {
            backpressureValueLabel.setText("OVERLOAD (" + rejected + ")");
            backpressureValueLabel.setStyle("-fx-font-size: 18px; -fx-font-weight: bold; -fx-text-fill: #b91c1c;");
            backpressureDetailLabel.setText("Backpressure triggered SERVER_OVERLOAD");
        } else {
            backpressureValueLabel.setText("Healthy");
            backpressureValueLabel.setStyle("-fx-font-size: 18px; -fx-font-weight: bold; -fx-text-fill: #166534;");
            backpressureDetailLabel.setText("0 tasks rejected");
        }

        monitorUpdatedLabel.setText("Updated " + formatTimestamp(d.path("timestamp").asText("")));

        monitorEventsList.getItems().clear();
        for (JsonNode evt : d.path("recentEvents")) {
            String time = formatTimestamp(evt.path("timestamp").asText(""));
            String type = evt.path("eventType").asText("EVENT");
            String msg = evt.path("message").asText("");
            String details = evt.path("details").asText("");
            String line = "[" + time + "] " + type + " — " + msg + (details.isBlank() ? "" : " (" + details + ")");
            monitorEventsList.getItems().add(line);
        }
    }

    private void showMonitorError(String message) {
        monitorErrorLabel.setText(message);
        monitorErrorLabel.setVisible(true);
        monitorErrorLabel.setManaged(true);
    }

    private void syncMonitorTimer() {
        if (monitorTab != null && monitorTab.isSelected() && monitorAutoRefresh.isSelected()) {
            monitorTimer.play();
        } else {
            monitorTimer.stop();
        }
    }

    private static String formatTimestamp(String raw) {
        if (raw == null || raw.isBlank()) return "—";
        try {
            return TIME_FORMAT.format(Instant.parse(raw));
        } catch (Exception ignored) {
            return raw;
        }
    }

    private void selectEvent(JsonNode event) {
        selectedEvent = event;
        seatPage = 0;
        resetSeatTracking();
        int generation = ++watchGeneration;
        busy(data.watchSeats(event.path("eventId").asLong(), seatPage, 100, response -> renderSeats(generation, response)))
            .exceptionally(ex -> { showStatus("Unable to start live seat updates.", true); return null; });
    }

    private void changeEventPage(int page) {
        if (page < 0 || page >= Math.max(1, eventTotalPages)) return;
        eventPage = page;
        refreshEvents();
    }

    private void changeBookingPage(int page) {
        if (page < 0 || page >= Math.max(1, bookingTotalPages)) return;
        bookingPage = page;
        refreshBookings();
    }

    private void changeSeatPage(int page) {
        if (page < 0 || page >= Math.max(1, seatTotalPages)) return;
        seatPage = page;
        resetSeatTracking();
        data.changeSeatPage(page);
    }

    private void renderSeats(int generation, ResponseEnvelope response) {
        FxThreadUtils.runOnFxThread(() -> {
            // Checked here because the user may have switched events while this update waited in the FX queue.
            if (generation != watchGeneration) return;
            if (response == null || !response.isSuccess()) {
                showStatus(response != null ? response.errorMessage() : "Seat refresh failed.", true);
                return;
            }
            if (response.data().path("page").asInt() != seatPage) return;
            notifySeatsTaken(seatChanges.snapshot(response.data().path("items")));
            if (response.data().equals(renderedSeats)) return; // unchanged: keep the existing buttons and focus
            renderedSeats = response.data();
            seatGrid.getChildren().clear();
            seatTotalPages = response.data().path("totalPages").asInt();
            seatPageLabel.setText("Page " + (response.data().path("page").asInt() + 1) + " of " + Math.max(1, seatTotalPages));
            for (JsonNode seat : response.data().path("items")) {
                Button button = new Button(seat.path("seatNumber").asText());
                boolean available = "AVAILABLE".equals(seat.path("status").asText());
                button.setDisable(!available);
                button.setStyle(available ? "-fx-background-color:#dcfce7;-fx-text-fill:#166534;"
                    : "-fx-background-color:#fee2e2;-fx-text-fill:#991b1b;");
                if (available) button.setOnAction(event -> bookSeat(seat.path("seatId").asLong()));
                seatGrid.getChildren().add(button);
            }
        });
    }

    private void bookSeat(long seatId) {
        if (selectedEvent == null) return;
        if (!confirm("Confirm booking", "Book this seat for “" + selectedEvent.path("title").asText() + "”?")) return;
        submitBooking(selectedEvent.path("eventId").asLong(), seatId);
    }

    void submitBooking(long eventId, long seatId) {
        seatChanges.bookingStarted(seatId);
        busy(data.book(eventId, seatId)).thenAccept(response ->
            FxThreadUtils.runOnFxThread(() -> {
                if (response != null && response.isSuccess()) {
                    seatChanges.bookingSucceeded(seatId);
                    showStatus("Booking confirmed: " + response.data().path("bookingReference").asText(), false);
                    refreshBookings();
                    data.changeSeatPage(seatPage);
                } else {
                    notifySeatsTaken(seatChanges.bookingRejected(seatId));
                    showStatus(response != null ? response.errorMessage() : "Booking failed.", true);
                }
            })).exceptionally(ex -> {
                FxThreadUtils.runOnFxThread(() -> seatChanges.bookingUnknown(seatId));
                showStatus("Booking request failed.", true);
                return null;
            });
    }

    private void resetSeatTracking() {
        seatChanges.reset();
        renderedSeats = null;
        hideSeatNotice();
    }

    /** Changes arriving while the banner is visible are merged into it instead of stacking up. */
    private void notifySeatsTaken(Collection<String> labels) {
        if (labels.isEmpty() || !noticedSeats.addAll(labels)) return;
        seatNotice.setText(SeatChangeTracker.message(noticedSeats));
        seatNotice.setVisible(true);
        seatNotice.setManaged(true);
        seatNoticeTimer.playFromStart();
    }

    private void hideSeatNotice() {
        seatNoticeTimer.stop();
        noticedSeats.clear();
        seatNotice.setText("");
        seatNotice.setVisible(false);
        seatNotice.setManaged(false);
    }

    private void refreshEvents() {
        busy(data.listEvents(eventPage, 20)).thenAccept(response -> FxThreadUtils.runOnFxThread(() -> {
            eventList.getItems().clear();
            if (response != null && response.isSuccess()) {
                response.data().path("items").forEach(eventList.getItems()::add);
                eventTotalPages = response.data().path("totalPages").asInt();
                eventPageLabel.setText("Page " + (response.data().path("page").asInt() + 1)
                    + " of " + Math.max(1, eventTotalPages));
            }
            else showStatus(response != null ? response.errorMessage() : "Unable to load events.", true);
        })).exceptionally(ex -> { showStatus("Unable to load events.", true); return null; });
    }

    private void refreshBookings() {
        busy(data.myBookings(bookingPage, 50)).thenAccept(response -> FxThreadUtils.runOnFxThread(() -> {
            bookingList.getItems().clear();
            if (response != null && response.isSuccess()) {
                response.data().path("items").forEach(bookingList.getItems()::add);
                bookingTotalPages = response.data().path("totalPages").asInt();
                bookingPageLabel.setText("Page " + (response.data().path("page").asInt() + 1)
                    + " of " + Math.max(1, bookingTotalPages));
            }
            else showStatus(response != null ? response.errorMessage() : "Unable to load bookings.", true);
        })).exceptionally(ex -> { showStatus("Unable to load bookings.", true); return null; });
    }

    private void runAdmin(CompletableFuture<ResponseEnvelope> future, String success) {
        busy(future).thenAccept(response -> FxThreadUtils.runOnFxThread(() -> {
            if (response != null && response.isSuccess()) { showStatus(success, false); refreshEvents(); }
            else showStatus(response != null ? response.errorMessage() : "Operation failed.", true);
        })).exceptionally(ex -> { showStatus("Operation failed.", true); return null; });
    }

    private void showStatus(String text, boolean error) {
        FxThreadUtils.runOnFxThread(() -> {
            status.setText(text == null ? "" : text);
            status.setStyle(error ? "-fx-text-fill:#b91c1c;" : "-fx-text-fill:#166534;");
        });
    }

    private static String startValue(DatePicker date, TextField time) {
        try {
            LocalDate day = date.getValue();
            LocalTime clock = LocalTime.parse(time.getText().strip());
            return LocalDateTime.of(day, clock).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString();
        } catch (Exception ex) {
            return "";
        }
    }

    private static boolean confirm(String title, String message) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, message, ButtonType.CANCEL, ButtonType.OK);
        alert.setTitle(title);
        alert.setHeaderText(null);
        Optional<ButtonType> result = alert.showAndWait();
        return result.isPresent() && result.get() == ButtonType.OK;
    }

    private <T> CompletableFuture<T> busy(CompletableFuture<T> future) {
        setBusy(true);
        return future.whenComplete((value, error) -> setBusy(false));
    }

    private void setBusy(boolean value) {
        if (value) busyOperations.incrementAndGet();
        else busyOperations.updateAndGet(count -> Math.max(0, count - 1));
        FxThreadUtils.runOnFxThread(() -> {
            boolean visible = busyOperations.get() > 0;
            busyIndicator.setVisible(visible);
            busyIndicator.setManaged(visible);
        });
    }

    private static TextField field(String prompt) { TextField field = new TextField(); field.setPromptText(prompt); return field; }
    private static int parseInt(String value) { try { return Integer.parseInt(value.strip()); } catch (Exception ex) { return 0; } }
    private static ListCell<JsonNode> jsonCell(ConsumerCell formatter) {
        return new ListCell<>() {
            @Override protected void updateItem(JsonNode item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : formatter.text(item));
            }
        };
    }
    @FunctionalInterface private interface ConsumerCell { String text(JsonNode node); }

    public void setOnLoggedOut(Runnable value) { onLoggedOut = value; }
    public ListView<JsonNode> getEventList() { return eventList; }
    public FlowPane getSeatGrid() { return seatGrid; }
    public ListView<JsonNode> getBookingList() { return bookingList; }
    public Label getStatusLabel() { return status; }
    Label getSeatNotice() { return seatNotice; }
    Label getMonitorStateBadge() { return monitorStateBadge; }
    Label getMonitorErrorLabel() { return monitorErrorLabel; }
    Label getWorkersValueLabel() { return workersValueLabel; }
    Label getQueueValueLabel() { return queueValueLabel; }
    Label getConnectionsValueLabel() { return connectionsValueLabel; }
    Label getTasksValueLabel() { return tasksValueLabel; }
    Label getBackpressureValueLabel() { return backpressureValueLabel; }
    ListView<String> getMonitorEventsList() { return monitorEventsList; }
    Tab getMonitorTab() { return monitorTab; }
    @Override public void close() {
        watchGeneration++;
        seatNoticeTimer.stop();
        monitorTimer.stop();
        data.close();
    }
}
