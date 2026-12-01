# Member 5: Phase 3 JavaFX Network Monitoring Screen & Event Stream (Task F07)

## Summary

Adds the minimal **Network Monitor** view to the JavaFX desktop application (`DesktopDashboardView`) and includes genuine operational events from `ServerEventLogBuffer` in the TCP `GET_METRICS` response (`MetricsProtocolHandler`).

---

## Implemented Changes

1. **TCP `GET_METRICS` Event Stream (`MetricsProtocolHandler`)**
   - Injects `ServerEventLogBuffer` via `@Autowired` constructor (retaining the single-argument `MetricsProtocolHandler(ServerMetricsService)` constructor for unit tests).
   - Retains all 15 `ServerMetricsSnapshot` fields in `ResponseEnvelope.data()` and appends `recentEvents` (up to 25 genuine operational events recorded by `ClientConnectionManager` and `ClientExecutionManager`).

2. **Desktop Client API (`DesktopDataController.getMetrics()`)**
   - Dispatches authenticated `GET_METRICS` requests through the shared `TcpClient`.

3. **JavaFX Network Monitor Tab (`DesktopDashboardView`)**
   - Displayed exclusively for `Role.ADMIN` sessions (`STUDENT` sessions retain 2 tabs: `Events & Seats` and `My Bookings`).
   - Renders genuine server metrics without fabricated defaults (cards initialize to `—` until a `GET_METRICS` response arrives):
     - **Active Workers:** `activeWorkers / maxPoolSize` (`corePoolSize`, `currentPoolSize`, `peakActiveWorkers`)
     - **Bounded Queue:** `queuedTasks / totalCapacity` (`queueRemainingCapacity`)
     - **Active Connections:** live TCP connection count
     - **Task Throughput:** completed, submitted, and rejected task counts
     - **Execution Latency:** average and max execution duration (ms)
     - **Overload Backpressure:** `Healthy` or `OVERLOAD (N)` when `totalRejectedTasks > 0`
   - Displays the five required Network Programming concept badges (`01 TCP Sockets`, `02 Multithreading`, `03 Synchronization`, `04 UDP Sockets`, `05 ExecutorService`).
   - Displays the live operational events list populated from `recentEvents`.
   - Includes a manual **Refresh metrics** button and a 3-second **Auto-refresh (3s)** `Timeline` active only while the Network Monitor tab is selected, stopped cleanly in `close()`.
   - Displays server/authorization errors cleanly in an inline error banner without fabricating metrics.

---

## Verification Evidence

Verified on `2026-12-01` from `backend`:

```powershell
.\mvnw.cmd test "-Dtest=DesktopDataControllerTests,MetricsProtocolHandlerTests,MetricsAccessIntegrationTests,TcpLifecycleTests,AuthUiComponentsTest"
```

- **Result:** `BUILD SUCCESS` — **43 tests run, 0 failures, 0 errors, 0 skipped**:
  - `MetricsProtocolHandlerTests`: 3 tests (snapshot fields, `recentEvents` array, non-admin rejection)
  - `MetricsAccessIntegrationTests`: 2 tests (TCP `GET_METRICS` admin-only enforcement + `recentEvents` array, HTTP metrics route authorization)
  - `TcpLifecycleTests`: 3 tests (concurrent idle/active sockets, overload saturation `SERVER_OVERLOAD`, idle timeout)
  - `AuthUiComponentsTest`: 8 tests (login/register/connection indicator UI)
  - `DesktopDataControllerTests`: 27 tests (including admin 4-tab vs student 2-tab role gating, `getMetrics()` request dispatch, live snapshot + `recentEvents` rendering, overload badge rendering, and error handling without fabricating metrics)
