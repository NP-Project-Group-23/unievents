# Step 6: authenticated UDP seat-change hints (Java NIO)

Owner: Member 04. UDP tells a desktop client *that* seats changed. TCP `GET_SEATS`
always decides *what* is available. The wire format is defined in
[PROTOCOL.md](PROTOCOL.md) and did not change with the move to NIO.

## Workflow

```text
JavaFX client                                  Server
  open event: bind DatagramChannel (port P)
  GET_SEATS ------------------ TCP ----------> snapshot
  SUBSCRIBE_EVENT(event, P) -- TCP ----------> register, return subscriptionId
  GET_SEATS ------------------ TCP ----------> snapshot (closes the gap before subscribing)
                                               another client's booking commits
  Selector wakes  <----------- UDP ----------- SEAT_CHANGED hint (max 1,200 bytes)
  GET_SEATS ------------------ TCP ----------> authoritative snapshot
  update grid, show banner
  every 30 s: SUBSCRIBE_EVENT (renew)          TTL 60 s
  every 15 s: GET_SEATS (reconcile)
  leave event: UNSUBSCRIBE_EVENT, close channel and selector
```

### Desktop and web clients differ

| | JavaFX desktop | Next.js web |
| --- | --- | --- |
| Transport | TCP requests plus UDP hints | HTTP to the TCP gateway |
| Seat updates | Pushed by UDP, then confirmed with `GET_SEATS` | Polls `GET_SEATS` every 5 seconds |
| Fallback | 15-second reconciliation | Not needed; polling is the mechanism |
| Change banner | Yes | No |

Browsers have no general UDP sockets. A WebSocket bridge is not part of this work.

## Java NIO

**Client, `UdpSeatChangeListener`:** a non-blocking `DatagramChannel` registered with a
`Selector` for `OP_READ`. One daemon thread waits in `select()`.

- *Drain:* one readiness event can represent many datagrams, so the thread calls
  `receive()` until it returns `null`.
- *ByteBuffer:* one buffer is reused with `clear()` / `flip()`. It holds 1,201 bytes:
  NIO silently truncates a datagram that does not fit, so a full buffer identifies one
  over the 1,200-byte limit.
- *Shutdown:* closing a registered channel does not free its port until it is
  deregistered. `close()` therefore closes the selector too, which also wakes the thread.
- *Failed startup:* a channel or selector opened before the failure is closed.

**Server, `UdpSubscriptionManager`:** sends `ByteBuffer`s through one `DatagramChannel`.
It stays in blocking mode deliberately. Only the dedicated notification worker uses it,
and in non-blocking mode a full send buffer drops the datagram (`send()` returns 0).

TCP keeps its thread-per-connection design, which belongs to other members.

## Reliability

| Problem | Mechanism |
| --- | --- |
| Lost datagram | 15-second reconciliation; sequence gaps are detected |
| Duplicate or reordered datagram | Per-event sequence numbers; old ones are ignored |
| Server restart | New `streamId`; in-memory sessions also end, so the user signs in again |
| Subscription expired | The renewal response is adopted even when it carries a new ID, followed by `GET_SEATS` |
| Late response after switching events | Ignored; an obsolete subscription is released |
| TCP reconnect | `SESSION_CHECK`, then renewal and `GET_SEATS` |
| Slow database | The event lookup runs outside the subscription lock |
| Logout during registration | The session is rechecked under the lock |
| Exception in a timer | Contained, so later ticks still run |

Datagrams carry no user ID, email or token. The server sends only to the address of the
authenticated TCP peer, and only the owning session can unsubscribe.

### Refresh coalescing

At most one `GET_SEATS` is in flight per open event. Hints, timer ticks, page changes and
reconnects that occur meanwhile are merged into **one** follow-up. The follow-up is
required because the snapshot in flight may predate the change. Responses for a previous
event or page are dropped.

### Change banner

`SeatChangeTracker` compares successive `GET_SEATS` snapshots instead of trusting hints,
so a lost or duplicated datagram cannot hide or repeat a notification. The first snapshot
after opening an event or page is only a baseline. The client's own bookings are not
announced. Changes within six seconds are merged into one banner, and every UI update
runs on the JavaFX Application Thread.

## Limitations

- The banner covers the seat page being viewed (up to 100 seats).
- A hung `GET_SEATS` delays the next refresh until its 10-second TCP timeout.
- If a subscribe is still in flight when the window closes, its server subscription can
  remain until the TTL.
- The TCP client stops reconnecting after five attempts (TCP owner's scope).

## Testing

All tests use in-memory H2, mocks and loopback sockets. None uses Neon. From `backend`:

```powershell
$env:SPRING_DATASOURCE_HIKARI_MAX_LIFETIME='0'
.\mvnw.cmd test "-Dtest=Udp*Tests,Desktop*Tests,SeatChangeTrackerTests"
.\mvnw.cmd test
Remove-Item Env:SPRING_DATASOURCE_HIKARI_MAX_LIFETIME
```

| Test class | Covers |
| --- | --- |
| `UdpSeatChangeListenerTests` | Filtering, gaps, duplicates, stream changes |
| `UdpSeatChangeListenerNioTests` | Non-blocking mode, draining, size limit, cleanup |
| `UdpSubscriptionManagerTests` | Locking, slow queries, races |
| `UdpSubscriptionIntegrationTests` | Protocol, ownership, TTL and re-issue over real sockets |
| `DesktopDataControllerTests` | Renewal, reconnect and cleanup lifecycle |
| `DesktopSeatNoticeTests` | FX-queue generation guard, own-booking suppression and baseline behaviour |
| `DesktopSeatRefreshTests` | Refresh coalescing |
| `SeatChangeTrackerTests` | Which changes are announced |
| `UdpSeatNotificationEndToEndTests` | Commit, UDP, TCP and JavaFX banner together |

### Manual run on private H2

```powershell
$env:SPRING_PROFILES_ACTIVE='local'
$env:SPRING_DATASOURCE_URL='jdbc:h2:mem:manual;MODE=PostgreSQL;DB_CLOSE_DELAY=-1'
$env:SPRING_DATASOURCE_HIKARI_MAX_LIFETIME='0'
.\mvnw.cmd spring-boot:run
```

`MAX_LIFETIME=0` is a temporary override. H2 2.4.240 binds `CHECK (... IN ...)` to the
connection that created it, so inserts fail once the pool retires that connection
(22 to 30 minutes after a first run). Do not compile in `backend` meanwhile: DevTools may
restart the server and erase the in-memory data.

Start each desktop client from `backend` in its own terminal:

```powershell
.\mvnw.cmd -q dependency:build-classpath "-Dmdep.outputFile=target\cp.txt" "-Dmdep.includeScope=runtime"
$cp = (Get-Content target\cp.txt -Raw).Trim()
$fx = (($cp -split ';') | Where-Object { $_ -match 'javafx-.*-win\.jar$' }) -join ';'
java --module-path "$fx" --add-modules javafx.controls -cp "target\classes;$cp" com.unievents.unievents_backend.ui.UniEventsDesktopApplication
```

Between machines, set `TCP_BIND_ADDRESS` on the server, `TCP_HOST` on each client, and
allow inbound UDP to Java in the client's firewall.
