package com.unievents.unievents_backend.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.unievents.unievents_backend.domain.model.Role;
import com.unievents.unievents_backend.network.client.TcpClient;
import com.unievents.unievents_backend.network.client.UdpSeatChangeListener;
import com.unievents.unievents_backend.network.protocol.RequestEnvelope;
import com.unievents.unievents_backend.network.protocol.ResponseEnvelope;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.time.Duration;
import javafx.scene.control.TabPane;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DesktopDataControllerTests {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void buildsAuthenticatedStudentAndAdminRequests() {
        TcpClient tcp = mock(TcpClient.class);
        List<RequestEnvelope> requests = new CopyOnWriteArrayList<>();
        when(tcp.sendAsync(any())).thenAnswer(invocation -> {
            RequestEnvelope request = invocation.getArgument(0);
            requests.add(request);
            return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), json.createObjectNode()));
        });
        SessionHolder holder = session(Role.ADMIN);
        try (var controller = new DesktopDataController(tcp, holder, json)) {
            controller.listEvents(2, 20).join();
            controller.getSeats(9, 1, 50).join();
            controller.book(9, 12).join();
            controller.myBookings(0, 10).join();
            controller.createEvent("Title", "Description", "Hall", "2030-01-01T10:00:00Z", 40).join();
            controller.updateEvent(9, "Updated", "", "New hall", "2030-01-02T10:00:00Z").join();
            controller.deleteEvent(9).join();
            controller.getMetrics().join();
        }
        assertEquals(List.of("LIST_EVENTS", "GET_SEATS", "BOOK_SEAT", "MY_BOOKINGS",
            "CREATE_EVENT", "UPDATE_EVENT", "DELETE_EVENT", "GET_METRICS"), requests.stream().map(RequestEnvelope::type).toList());
        assertTrue(requests.stream().allMatch(request -> "desktop-token".equals(request.token())));
        assertEquals(2, requests.get(0).payload().path("page").asInt());
        assertEquals(12, requests.get(2).payload().path("seatId").asLong());
        assertEquals(40, requests.get(4).payload().path("capacity").asInt());
        assertFalse(requests.get(5).payload().has("capacity"));
    }

    @Test
    void watchingRegistersUdpRefreshesSeatsAndUnsubscribesOnClose() {
        TcpClient tcp = mock(TcpClient.class);
        List<RequestEnvelope> requests = new CopyOnWriteArrayList<>();
        when(tcp.sendAsync(any())).thenAnswer(invocation -> {
            RequestEnvelope request = invocation.getArgument(0);
            requests.add(request);
            var data = json.createObjectNode();
            if (request.type().equals("SUBSCRIBE_EVENT")) data.put("subscriptionId", "sub-1");
            return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), data));
        });
        var responses = new CopyOnWriteArrayList<ResponseEnvelope>();
        var controller = new DesktopDataController(tcp, session(Role.STUDENT), json);
        controller.watchSeats(7, 0, 100, responses::add).join();
        controller.changeSeatPage(1);
        controller.stopWatching();
        controller.close();

        assertTrue(requests.stream().anyMatch(request -> request.type().equals("SUBSCRIBE_EVENT")
            && request.payload().path("eventId").asLong() == 7
            && request.payload().path("udpPort").asInt() > 0));
        assertTrue(requests.stream().anyMatch(request -> request.type().equals("GET_SEATS")
            && request.payload().path("page").asInt() == 1));
        assertTrue(requests.stream().anyMatch(request -> request.type().equals("UNSUBSCRIBE_EVENT")
            && request.payload().path("subscriptionId").asText().equals("sub-1")));
        assertFalse(responses.isEmpty());
    }

    @Test
    void refusesRequestsWithoutClientSession() {
        TcpClient tcp = mock(TcpClient.class);
        try (var controller = new DesktopDataController(tcp, new SessionHolder(), json)) {
            assertThrows(Exception.class, () -> controller.listEvents(0, 20).join());
        }
        verify(tcp, never()).sendAsync(any());
    }

    @Test
    void reconnectValidatesSessionBeforeRefreshingDesktop() {
        TcpClient tcp = mock(TcpClient.class);
        var listener = org.mockito.ArgumentCaptor.forClass(
            com.unievents.unievents_backend.network.client.ConnectionListener.class);
        List<RequestEnvelope> requests = new CopyOnWriteArrayList<>();
        when(tcp.sendAsync(any())).thenAnswer(invocation -> {
            RequestEnvelope request = invocation.getArgument(0);
            requests.add(request);
            return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), json.createObjectNode()));
        });
        var recovered = new java.util.concurrent.atomic.AtomicBoolean();
        try (var controller = new DesktopDataController(tcp, session(Role.STUDENT), json)) {
            controller.setOnReconnected(() -> recovered.set(true));
            verify(tcp).addConnectionListener(listener.capture());
            listener.getValue().onConnectionStateChanged(
                com.unievents.unievents_backend.network.client.ConnectionState.RECONNECTING,
                com.unievents.unievents_backend.network.client.ConnectionState.CONNECTED);
        }
        assertTrue(recovered.get());
        assertEquals("SESSION_CHECK", requests.getFirst().type());
    }

    @Test
    void periodicTcpReconciliationRecoversWhenNoUdpPacketArrives() throws Exception {
        TcpClient tcp = mock(TcpClient.class);
        List<RequestEnvelope> requests = new CopyOnWriteArrayList<>();
        when(tcp.sendAsync(any())).thenAnswer(invocation -> {
            RequestEnvelope request = invocation.getArgument(0);
            requests.add(request);
            var data = json.createObjectNode();
            if (request.type().equals("SUBSCRIBE_EVENT")) data.put("subscriptionId", "loss-test");
            return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), data));
        });
        try (var controller = new DesktopDataController(tcp, session(Role.STUDENT), json,
                Duration.ofSeconds(5), Duration.ofMillis(40))) {
            controller.watchSeats(8, 0, 20, ignored -> {}).join();
            Thread.sleep(130);
        }
        assertTrue(requests.stream().filter(request -> request.type().equals("GET_SEATS")).count() >= 3,
            "TCP polling must recover even when no UDP hint is delivered");
    }

    @Test
    void successfulLoginMountsRoleAwareDashboard() throws Exception {
        TcpClient tcp = mock(TcpClient.class);
        when(tcp.getState()).thenReturn(com.unievents.unievents_backend.network.client.ConnectionState.CONNECTED);
        when(tcp.sendAsync(any())).thenAnswer(invocation -> {
            RequestEnvelope request = invocation.getArgument(0);
            var data = json.createObjectNode();
            data.putArray("items");
            data.put("page", 0).put("size", 100).put("totalElements", 0).put("totalPages", 0);
            return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), data));
        });
        JavaFxTestHelper.runAndWait(() -> {
            var coordinator = new AuthUiCoordinator(tcp, json);
            var login = json.createObjectNode().put("userId", 5).put("name", "Admin")
                .put("email", "admin@test").put("role", "ADMIN");
            coordinator.getLoginView().getOnLoginSuccess().accept("desktop-token", login);
            assertEquals(AuthUiCoordinator.ViewType.DASHBOARD, coordinator.getCurrentViewType());
            assertSame(coordinator.getDashboardView(), coordinator.getCurrentView());
            TabPane adminTabs = (TabPane) coordinator.getDashboardView().getCenter();
            assertEquals(4, adminTabs.getTabs().size());
            assertEquals("Network Monitor", adminTabs.getTabs().get(3).getText());
            coordinator.getDashboardView().close();

            var studentCoordinator = new AuthUiCoordinator(tcp, json);
            var studentLogin = json.createObjectNode().put("userId", 6).put("name", "Student")
                .put("email", "student@test").put("role", "STUDENT");
            studentCoordinator.getLoginView().getOnLoginSuccess().accept("student-token", studentLogin);
            TabPane studentTabs = (TabPane) studentCoordinator.getDashboardView().getCenter();
            assertEquals(2, studentTabs.getTabs().size());
            assertNull(studentCoordinator.getDashboardView().getMonitorTab());
            studentCoordinator.getDashboardView().close();
        });
    }

    @Test
    void networkMonitorPopulatesGenuineMetricsAndEventsOnSelection() throws Exception {
        TcpClient tcp = mock(TcpClient.class);
        when(tcp.getState()).thenReturn(com.unievents.unievents_backend.network.client.ConnectionState.CONNECTED);
        when(tcp.sendAsync(any())).thenAnswer(invocation -> {
            RequestEnvelope request = invocation.getArgument(0);
            var data = json.createObjectNode();
            if ("GET_METRICS".equals(request.type())) {
                data.put("timestamp", "2026-12-01T08:00:00Z")
                    .put("activeWorkers", 4)
                    .put("currentPoolSize", 10)
                    .put("corePoolSize", 10)
                    .put("maxPoolSize", 20)
                    .put("queuedTasks", 3)
                    .put("queueRemainingCapacity", 47)
                    .put("totalSubmittedTasks", 25)
                    .put("totalCompletedTasks", 21)
                    .put("totalRejectedTasks", 1)
                    .put("activeConnections", 6)
                    .put("peakActiveWorkers", 8)
                    .put("averageExecutionTimeMs", 14.5)
                    .put("maxExecutionTimeMs", 42)
                    .put("state", "RUNNING");
                var events = data.putArray("recentEvents");
                events.addObject()
                    .put("timestamp", "2026-12-01T08:00:00Z")
                    .put("eventType", "OVERLOAD_REJECTED")
                    .put("message", "Rejected client: conn-9")
                    .put("details", "SERVER_OVERLOAD");
            } else {
                data.putArray("items");
                data.put("page", 0).put("size", 100).put("totalElements", 0).put("totalPages", 0);
            }
            return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), data));
        });

        var dashboardRef = new java.util.concurrent.atomic.AtomicReference<DesktopDashboardView>();
        JavaFxTestHelper.runAndWait(() -> {
            var dashboard = new DesktopDashboardView(tcp, session(Role.ADMIN), json);
            dashboardRef.set(dashboard);
            assertEquals("—", dashboard.getWorkersValueLabel().getText());
            TabPane tabs = (TabPane) dashboard.getCenter();
            tabs.getSelectionModel().select(dashboard.getMonitorTab());
        });
        dashboardRef.get().refreshMetrics().join();
        JavaFxTestHelper.runAndWait(() -> {
            var dashboard = dashboardRef.get();
            assertEquals("RUNNING", dashboard.getMonitorStateBadge().getText());
            assertEquals("4 / 20", dashboard.getWorkersValueLabel().getText());
            assertEquals("3 / 50", dashboard.getQueueValueLabel().getText());
            assertEquals("6", dashboard.getConnectionsValueLabel().getText());
            assertEquals("21 completed", dashboard.getTasksValueLabel().getText());
            assertEquals("OVERLOAD (1)", dashboard.getBackpressureValueLabel().getText());
            assertEquals(1, dashboard.getMonitorEventsList().getItems().size());
            assertTrue(dashboard.getMonitorEventsList().getItems().getFirst().contains("OVERLOAD_REJECTED"));
            assertFalse(dashboard.getMonitorErrorLabel().isVisible());
            dashboard.close();
        });
    }

    @Test
    void networkMonitorDisplaysErrorWithoutFabricatingMetricsOnFailure() throws Exception {
        TcpClient tcp = mock(TcpClient.class);
        when(tcp.getState()).thenReturn(com.unievents.unievents_backend.network.client.ConnectionState.CONNECTED);
        when(tcp.sendAsync(any())).thenAnswer(invocation -> {
            RequestEnvelope request = invocation.getArgument(0);
            if ("GET_METRICS".equals(request.type())) {
                return CompletableFuture.completedFuture(ResponseEnvelope.error(
                    request.requestId(),
                    com.unievents.unievents_backend.network.protocol.ErrorCode.FORBIDDEN,
                    "Administrator privilege required."));
            }
            var data = json.createObjectNode();
            data.putArray("items");
            data.put("page", 0).put("size", 100).put("totalElements", 0).put("totalPages", 0);
            return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), data));
        });

        var dashboardRef = new java.util.concurrent.atomic.AtomicReference<DesktopDashboardView>();
        JavaFxTestHelper.runAndWait(() -> dashboardRef.set(new DesktopDashboardView(tcp, session(Role.ADMIN), json)));
        dashboardRef.get().refreshMetrics().join();
        JavaFxTestHelper.runAndWait(() -> {
            var dashboard = dashboardRef.get();
            assertTrue(dashboard.getMonitorErrorLabel().isVisible());
            assertEquals("Administrator privilege required.", dashboard.getMonitorErrorLabel().getText());
            assertEquals("—", dashboard.getWorkersValueLabel().getText());
            assertEquals("OFFLINE", dashboard.getMonitorStateBadge().getText());
            dashboard.close();
        });
    }

    // ---- Subscription renewal / reconnect lifecycle -------------------------------------------------

    @Test
    void renewalAdoptsReissuedSubscriptionIdAndUsesItForUdpFilteringAndUnsubscribe() throws Exception {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-1");
        server.subscriptionIds.add("sub-2"); // server expired sub-1 and issued a fresh ID on renewal
        var controller = server.controller();
        controller.watchSeats(7, 0, 100, ignored -> {}).join();
        assertEquals("sub-1", controller.activeSubscriptionId());

        controller.renewSubscription().join();

        assertEquals("sub-2", controller.activeSubscriptionId());
        assertEquals(List.of("sub-1"), server.unsubscribedIds(), "replaced ID is released to avoid duplicates");
        long refreshesBefore = server.count("GET_SEATS");
        sendHint(server.udpPort(), "sub-1");
        Thread.sleep(150);
        assertEquals(refreshesBefore, server.count("GET_SEATS"), "hints for the stale ID must be ignored");
        sendHint(server.udpPort(), "sub-2");
        server.awaitCount("GET_SEATS", refreshesBefore + 1);

        controller.close();
        assertEquals(List.of("sub-1", "sub-2"), server.unsubscribedIds(), "close must release the current ID");
    }

    @Test
    void renewalReturningSameIdDoesNotUnsubscribeOrRefresh() {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-1");
        server.subscriptionIds.add("sub-1");
        try (var controller = server.controller()) {
            controller.watchSeats(7, 0, 100, ignored -> {}).join();
            long refreshes = server.count("GET_SEATS");
            controller.renewSubscription().join();
            assertEquals("sub-1", controller.activeSubscriptionId());
            assertTrue(server.unsubscribedIds().isEmpty());
            assertEquals(refreshes, server.count("GET_SEATS"));
        }
    }

    @Test
    void failedRenewalKeepsCurrentIdAndNextRenewalRecovers() {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-1");
        try (var controller = server.controller()) {
            controller.watchSeats(7, 0, 100, ignored -> {}).join();
            server.failNextSubscribe = true;
            assertThrows(Exception.class, () -> controller.renewSubscription().join());
            assertEquals("sub-1", controller.activeSubscriptionId());

            server.subscriptionIds.add("sub-2");
            controller.renewSubscription().join();
            assertEquals("sub-2", controller.activeSubscriptionId());
        }
    }

    @Test
    void scheduledRenewalAdoptsNewIdWithoutManualTrigger() throws Exception {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-1");
        server.subscriptionIds.add("sub-2");
        try (var controller = new DesktopDataController(server.tcp, session(Role.STUDENT), json,
                Duration.ofMillis(50), Duration.ofSeconds(30))) {
            controller.watchSeats(7, 0, 100, ignored -> {}).join();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
            while (!"sub-2".equals(controller.activeSubscriptionId()) && System.nanoTime() < deadline) Thread.sleep(20);
            assertEquals("sub-2", controller.activeSubscriptionId());
        }
    }

    @Test
    void reconnectResubscribesAndAdoptsNewIdThenRefreshesSeats() {
        var server = new FakeServer();
        server.subscriptionIds.add("before-outage");
        server.subscriptionIds.add("after-outage");
        try (var controller = server.controller()) {
            controller.watchSeats(7, 0, 100, ignored -> {}).join();
            long refreshes = server.count("GET_SEATS");
            server.reconnect();
            assertEquals("after-outage", controller.activeSubscriptionId());
            assertTrue(server.count("GET_SEATS") > refreshes);
            assertEquals(List.of("before-outage"), server.unsubscribedIds());
        }
    }

    @Test
    void lateSubscribeResponseAfterSwitchingEventsIsReleasedNotAdopted() {
        var server = new FakeServer();
        var pendingFirst = new CompletableFuture<ResponseEnvelope>();
        var staleSeats = new CompletableFuture<ResponseEnvelope>();
        server.pendingSubscribe.add(pendingFirst);
        server.pendingSeats.put(1L, staleSeats);
        server.subscriptionIds.add("sub-event-2");
        var firstViewUpdates = new CopyOnWriteArrayList<ResponseEnvelope>();
        try (var controller = server.controller()) {
            controller.watchSeats(1, 0, 100, firstViewUpdates::add);
            controller.watchSeats(2, 0, 100, ignored -> {}).join();
            assertEquals("sub-event-2", controller.activeSubscriptionId());

            pendingFirst.complete(server.subscribed("sub-event-1"));
            staleSeats.complete(ResponseEnvelope.success("late", json.createObjectNode()));

            assertEquals("sub-event-2", controller.activeSubscriptionId(), "late response must not overwrite");
            assertEquals(List.of("sub-event-1"), server.unsubscribedIds(), "orphaned server subscription is released");
            assertTrue(firstViewUpdates.isEmpty(), "stale GET_SEATS must not render into the new event's view");
        }
    }

    @Test
    void lateSubscribeResponseAfterCloseIsReleased() {
        var server = new FakeServer();
        var pending = new CompletableFuture<ResponseEnvelope>();
        server.pendingSubscribe.add(pending);
        var controller = server.controller();
        controller.watchSeats(3, 0, 100, ignored -> {});
        controller.close();
        assertTrue(server.unsubscribedIds().isEmpty(), "nothing to release before an ID is known");
        pending.complete(server.subscribed("sub-late"));
        assertNull(controller.activeSubscriptionId());
        assertEquals(List.of("sub-late"), server.unsubscribedIds());
    }

    @Test
    void outOfOrderRenewalResponsesNeverRevertToOlderId() {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-1");
        var older = new CompletableFuture<ResponseEnvelope>();
        var newer = new CompletableFuture<ResponseEnvelope>();
        try (var controller = server.controller()) {
            controller.watchSeats(7, 0, 100, ignored -> {}).join();
            server.pendingSubscribe.add(older);
            server.pendingSubscribe.add(newer);
            var olderResult = controller.renewSubscription();
            var newerResult = controller.renewSubscription();
            newer.complete(server.subscribed("sub-3"));
            older.complete(server.subscribed("sub-2"));
            olderResult.join();
            newerResult.join();
            assertEquals("sub-3", controller.activeSubscriptionId());
            assertEquals(List.of("sub-1"), server.unsubscribedIds());
        }
    }

    @Test
    void switchingEventsReleasesPreviousSubscriptionAndUsesFreshUdpPort() {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-a");
        server.subscriptionIds.add("sub-b");
        try (var controller = server.controller()) {
            controller.watchSeats(1, 0, 100, ignored -> {}).join();
            int firstPort = server.udpPort();
            controller.watchSeats(2, 0, 100, ignored -> {}).join();
            assertEquals("sub-b", controller.activeSubscriptionId());
            assertEquals(List.of("sub-a"), server.unsubscribedIds());
            assertNotEquals(firstPort, server.udpPort());
        }
    }

    @Test
    void invalidatedSessionStopsWatchingWithoutUnsubscribing() {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-1");
        var invalidated = new java.util.concurrent.atomic.AtomicBoolean();
        try (var controller = server.controller()) {
            controller.setOnSessionInvalidated(() -> invalidated.set(true));
            controller.watchSeats(7, 0, 100, ignored -> {}).join();
            server.sessionValid = false;
            server.reconnect();
            assertTrue(invalidated.get());
            assertNull(controller.activeSubscriptionId());
            assertTrue(server.unsubscribedIds().isEmpty(), "server already dropped the session's subscriptions");
            assertEquals(1, server.count("SUBSCRIBE_EVENT"), "no resubscribe with an invalid session");
        }
    }

    // ---- Phase 01 corrections ------------------------------------------------------------------------

    @Test
    void lateResponseCarryingTheActiveIdDoesNotReleaseIt() {
        var server = new FakeServer();
        var late = new CompletableFuture<ResponseEnvelope>();
        server.pendingSubscribe.add(late);
        server.subscriptionIds.add("live");
        try (var controller = server.controller()) {
            controller.watchSeats(1, 0, 100, ignored -> {});
            controller.watchSeats(2, 0, 100, ignored -> {}).join();
            late.complete(server.subscribed("live"));
            assertEquals("live", controller.activeSubscriptionId());
            assertTrue(server.unsubscribedIds().isEmpty());
        }
        assertEquals(List.of("live"), server.unsubscribedIds(), "normal cleanup still releases it");
    }

    @Test
    void lateResponseForReusedEndpointIsKeptEvenBeforeTheActiveIdIsKnown() {
        var server = new FakeServer();
        var late = new CompletableFuture<ResponseEnvelope>();
        var current = new CompletableFuture<ResponseEnvelope>();
        server.pendingSubscribe.add(late);
        server.pendingSubscribe.add(current);
        // Both watches report the same UDP port, as when the OS hands the closed port out again.
        try (var listeners = mockConstruction(UdpSeatChangeListener.class,
                (listener, context) -> when(listener.getLocalPort()).thenReturn(50_123));
             var controller = server.controller()) {
            controller.watchSeats(1, 0, 100, ignored -> {});
            controller.watchSeats(1, 0, 100, ignored -> {});
            late.complete(server.subscribed("shared"));
            assertTrue(server.unsubscribedIds().isEmpty(), "the server reuses this ID for the current watch");
            current.complete(server.subscribed("shared"));
            assertEquals("shared", controller.activeSubscriptionId());
            assertTrue(server.unsubscribedIds().isEmpty());
        }
    }

    @Test
    void lateResponseForSameEventOnAnotherPortIsStillReleased() {
        var server = new FakeServer();
        var late = new CompletableFuture<ResponseEnvelope>();
        server.pendingSubscribe.add(late);
        server.subscriptionIds.add("live");
        var ports = new java.util.concurrent.atomic.AtomicInteger(50_200);
        try (var listeners = mockConstruction(UdpSeatChangeListener.class, (listener, context) -> {
                int port = ports.getAndIncrement();
                when(listener.getLocalPort()).thenReturn(port);
             });
             var controller = server.controller()) {
            controller.watchSeats(1, 0, 100, ignored -> {});
            controller.watchSeats(1, 0, 100, ignored -> {}).join();
            late.complete(server.subscribed("obsolete"));
            assertEquals("live", controller.activeSubscriptionId());
            assertEquals(List.of("obsolete"), server.unsubscribedIds());
        }
    }

    @Test
    void nullConsumerIsRejectedBeforeAnySocketIsOpenedAndKeepsTheCurrentWatch() {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-1");
        try (var controller = server.controller()) {
            controller.watchSeats(7, 0, 100, ignored -> {}).join();
            try (var listeners = mockConstruction(UdpSeatChangeListener.class)) {
                assertThrows(NullPointerException.class, () -> controller.watchSeats(8, 0, 100, null));
                assertTrue(listeners.constructed().isEmpty());
            }
            assertEquals("sub-1", controller.activeSubscriptionId());
            assertTrue(server.unsubscribedIds().isEmpty());
        }
    }

    @Test
    void failureWhileStartingAWatchClosesItsListener() {
        for (String stage : List.of("port", "start", "initial refresh")) {
            var server = new FakeServer();
            if (stage.equals("initial refresh")) server.throwOnce.add("GET_SEATS");
            try (var listeners = mockConstruction(UdpSeatChangeListener.class, (listener, context) -> {
                    if (stage.equals("port")) when(listener.getLocalPort()).thenThrow(new IllegalStateException(stage));
                    if (stage.equals("start")) doThrow(new IllegalStateException(stage)).when(listener).start();
                 });
                 var controller = server.controller()) {
                assertTrue(controller.watchSeats(7, 0, 100, ignored -> {}).isCompletedExceptionally(), stage);
                verify(listeners.constructed().getFirst(), atLeastOnce()).close();
                assertNull(controller.activeSubscriptionId(), stage);
                assertNull(controller.renewSubscription().join(), "no watch may remain after " + stage);
                assertEquals(0, server.count("SUBSCRIBE_EVENT"), stage);
            }
        }
    }

    @Test
    void timerRejectionReleasesSocketAndSubscriptionEvenIfUnsubscribeThrows() throws Exception {
        for (boolean unsubscribeThrows : new boolean[] {false, true}) {
            var server = new FakeServer();
            server.subscriptionIds.add("sub-1");
            if (unsubscribeThrows) server.throwOnce.add("UNSUBSCRIBE_EVENT");
            var controller = server.controller();
            controller.close(); // scheduler is shut down, so scheduling the timers is rejected
            assertTrue(controller.watchSeats(7, 0, 100, ignored -> {}).isCompletedExceptionally());
            assertNull(controller.activeSubscriptionId());
            assertEquals(List.of("sub-1"), server.unsubscribedIds());
            try (var rebound = new java.net.DatagramSocket(server.udpPort())) {
                assertTrue(rebound.isBound(), "the UDP port must be free again");
            }
        }
    }

    @Test
    void reconciliationContinuesAfterSynchronousException() throws Exception {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-1");
        try (var controller = new DesktopDataController(server.tcp, session(Role.STUDENT), json,
                Duration.ofHours(1), Duration.ofMillis(40))) {
            controller.watchSeats(7, 0, 100, ignored -> {}).join();
            server.throwOnce.add("GET_SEATS");
            server.awaitCount("GET_SEATS", server.count("GET_SEATS") + 3);
            assertTrue(server.throwOnce.isEmpty(), "the exception must actually have been thrown");
        }
    }

    @Test
    void renewalContinuesAfterSynchronousException() throws Exception {
        var server = new FakeServer();
        server.subscriptionIds.add("sub-1");
        try (var controller = new DesktopDataController(server.tcp, session(Role.STUDENT), json,
                Duration.ofMillis(40), Duration.ofHours(1))) {
            controller.watchSeats(7, 0, 100, ignored -> {}).join();
            server.throwOnce.add("SUBSCRIBE_EVENT");
            server.awaitCount("SUBSCRIBE_EVENT", server.count("SUBSCRIBE_EVENT") + 3);
            assertTrue(server.throwOnce.isEmpty(), "the exception must actually have been thrown");
        }
    }

    @Test
    void changedSubscriptionIdTriggersOneTcpSeatRefreshEvenIfReleasingTheOldIdThrows() {
        for (boolean unsubscribeThrows : new boolean[] {false, true}) {
            var server = new FakeServer();
            server.subscriptionIds.add("sub-1");
            server.subscriptionIds.add("sub-2");
            var rendered = new CopyOnWriteArrayList<ResponseEnvelope>();
            try (var controller = server.controller()) {
                controller.watchSeats(7, 0, 100, rendered::add).join();
                long requests = server.count("GET_SEATS");
                int updates = rendered.size();
                if (unsubscribeThrows) server.throwOnce.add("UNSUBSCRIBE_EVENT");
                controller.renewSubscription().join();
                assertEquals("sub-2", controller.activeSubscriptionId());
                assertEquals(requests + 1, server.count("GET_SEATS"));
                assertEquals(updates + 1, rendered.size());
            }
        }
    }

    private static void sendHint(int port, String subscriptionId) throws Exception {
        var node = new ObjectMapper().createObjectNode().put("type", "SEAT_CHANGED")
            .put("subscriptionId", subscriptionId).put("streamId", "stream").put("eventId", 7).put("seatId", 3)
            .put("seatStatus", "BOOKED").put("sequence", 1).put("timestamp", java.time.Instant.now().toString());
        byte[] bytes = new ObjectMapper().writeValueAsBytes(node);
        try (var socket = new java.net.DatagramSocket()) {
            socket.send(new java.net.DatagramPacket(bytes, bytes.length, java.net.InetAddress.getLoopbackAddress(), port));
        }
    }

    /** Scriptable stand-in for the TCP server: records requests and answers SUBSCRIBE_EVENT from a queue. */
    private final class FakeServer {
        final TcpClient tcp = mock(TcpClient.class);
        final List<RequestEnvelope> requests = new CopyOnWriteArrayList<>();
        final java.util.Queue<String> subscriptionIds = new java.util.concurrent.ConcurrentLinkedQueue<>();
        final java.util.Queue<CompletableFuture<ResponseEnvelope>> pendingSubscribe =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
        final java.util.Map<Long, CompletableFuture<ResponseEnvelope>> pendingSeats =
            new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.Set<String> throwOnce = java.util.concurrent.ConcurrentHashMap.newKeySet();
        volatile String lastIssued;
        volatile boolean failNextSubscribe;
        volatile boolean sessionValid = true;
        final org.mockito.ArgumentCaptor<com.unievents.unievents_backend.network.client.ConnectionListener> listener =
            org.mockito.ArgumentCaptor.forClass(com.unievents.unievents_backend.network.client.ConnectionListener.class);

        FakeServer() {
            when(tcp.sendAsync(any())).thenAnswer(invocation -> {
                RequestEnvelope request = invocation.getArgument(0);
                requests.add(request);
                if (throwOnce.remove(request.type()))
                    throw new java.util.concurrent.RejectedExecutionException("synchronous transport failure");
                switch (request.type()) {
                    case "SUBSCRIBE_EVENT" -> {
                        if (failNextSubscribe) {
                            failNextSubscribe = false;
                            return CompletableFuture.failedFuture(new java.io.IOException("connection lost"));
                        }
                        var pending = pendingSubscribe.poll();
                        if (pending != null) return pending;
                        String next = subscriptionIds.poll();
                        if (next != null) lastIssued = next;
                        return CompletableFuture.completedFuture(subscribed(lastIssued));
                    }
                    case "GET_SEATS" -> {
                        var pending = pendingSeats.remove(request.payload().path("eventId").asLong());
                        if (pending != null) return pending;
                    }
                    case "SESSION_CHECK" -> {
                        if (!sessionValid) return CompletableFuture.completedFuture(
                            ResponseEnvelope.error(request.requestId(),
                                com.unievents.unievents_backend.network.protocol.ErrorCode.UNAUTHENTICATED, "expired"));
                    }
                    default -> { }
                }
                return CompletableFuture.completedFuture(ResponseEnvelope.success(request.requestId(), json.createObjectNode()));
            });
        }

        DesktopDataController controller() {
            var controller = new DesktopDataController(tcp, session(Role.STUDENT), json,
                Duration.ofHours(1), Duration.ofHours(1));
            verify(tcp).addConnectionListener(listener.capture());
            return controller;
        }

        ResponseEnvelope subscribed(String id) {
            return ResponseEnvelope.success("sub", json.createObjectNode().put("subscriptionId", id));
        }

        void reconnect() {
            listener.getValue().onConnectionStateChanged(
                com.unievents.unievents_backend.network.client.ConnectionState.RECONNECTING,
                com.unievents.unievents_backend.network.client.ConnectionState.CONNECTED);
        }

        int udpPort() {
            return requests.stream().filter(r -> r.type().equals("SUBSCRIBE_EVENT"))
                .reduce((first, second) -> second).orElseThrow().payload().path("udpPort").asInt();
        }

        long count(String type) {
            return requests.stream().filter(r -> r.type().equals(type)).count();
        }

        List<String> unsubscribedIds() {
            return requests.stream().filter(r -> r.type().equals("UNSUBSCRIBE_EVENT"))
                .map(r -> r.payload().path("subscriptionId").asText()).toList();
        }

        void awaitCount(String type, long expected) throws InterruptedException {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
            while (count(type) < expected && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(count(type) >= expected, "expected at least " + expected + " " + type + " requests");
        }
    }

    private static SessionHolder session(Role role) {
        var holder = new SessionHolder();
        holder.setSession("desktop-token", 4L, "Desktop User", "desktop@test", role);
        return holder;
    }
}
