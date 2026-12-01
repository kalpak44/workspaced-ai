# Agent hub

The one service workspace VMs talk to. Each VM's supervisor enrolls an Ed25519 public key here once, then signs every
request after it; the agent hub checks the signature and passes what the VM reports on to the VM manager. Like the
other services, the whole app is served under the `/api/v1` context path on port 8080, health at
`/api/v1/actuator/health` (with `/liveness` and `/readiness` probes). It has no Swagger UI. Every HTTP error body is an
RFC 9457 problem detail (`application/problem+json`).

Only `/api/v1/agent/*` is routed from the internet, at `https://agent.workspaced.online`. The `/api/v1/internal/*`
routes are for the VM manager and API inside the cluster, and the app answers `404` to any of them that carries
`X-Forwarded-For`, `X-Forwarded-Host` or `X-Real-Ip`: Traefik adds those to everything it forwards, and an in-cluster
caller never sends them, so a route widened by mistake still cannot reach them.

## Routes

From the VMs:

| Method | Path                       | Body                                            | Answers                                   |
|--------|----------------------------|-------------------------------------------------|-------------------------------------------|
| `POST` | `/api/v1/agent/enroll`     | `{"vmId": "…", "token": "…", "publicKey": "…"}` | `204`, `400`, `401`, or `409`             |
| `POST` | `/api/v1/agent/ready`      | none, signed                                    | `204`, `401`, `404`, or `502`             |
| `POST` | `/api/v1/agent/heartbeat`  | none, signed                                    | `200` and `{"status", "firewall"}`, `401`, `404`, or `502` |
| `POST` | `/api/v1/agent/harness`    | none, signed                                    | `200` and `{"image", "environment"}`, `401`, `404`, `502`, or `503` |
| `GET`  | `/api/v1/agent/connect`    | WebSocket upgrade, signed V2                    | `control.v1` negotiation, or `401` before the upgrade |
| `GET`  | `/api/v1/agent/tunnel`     | WebSocket upgrade, signed                       | a worker socket, or `401` before the upgrade |

From the VM manager:

| Method   | Path                              | Body               | Answers                                                    |
|----------|-----------------------------------|--------------------|------------------------------------------------------------|
| `POST`   | `/api/v1/internal/enrollments`    | `{"vmId": "…"}`    | `201` and `{"vmId", "token", "expiresAt"}`, or `409`        |
| `DELETE` | `/api/v1/internal/agents/{vmId}`  |                    | `204`, whether or not there was anything to forget         |

From the API:

| Method | Path                                      | Answers                                                         |
|--------|-------------------------------------------|-----------------------------------------------------------------|
| any    | `/api/v1/internal/vms/{vmId}/harness/**`  | the harness's HTTP/WebSocket answer over a negotiated stream or legacy worker; `502` transport failure, `503` unavailable/capacity, `504` stream timeout |

From either the API or VM manager (service account TokenReview, using `X-Agent-Hub-Token`):

| Method | Path | Body | Answers |
|---|---|---|---|
| `POST` | `/api/v1/internal/vms/{vmId}/messages` | `{"type":"firewall.result","payload":{"requestId":"<ULID>","text":"…"}}` | `202` sent, `404` disconnected, `409` capability absent; `400` invalid, `413` oversized, `502` transport/peer failure |

`firewall.result` and `state.desired` are accepted. Bodies have a 524,288-byte limit, strict UTF-8/JSON parsing, and the protocol's
payload checks (including at most 65,536 UTF-8 bytes of result text). The owning pod sends the command on the
VM's control connection with a new envelope id and `re:null`. `202` means the frame was sent; the supervisor's
later ack confirms its local write. The hub does not queue or retry backend commands. A caller retry retains
the business requestId. If another pod holds the connection, the hub uses `vm_connection.pod` and the configured
peer port, forwarding the caller token with `X-Agent-Hub-Forwarded:1`. A forwarded request is never forwarded
again. The owning pod checks the connection's negotiated features; announced capabilities alone grant nothing.
Peer connect/request timeouts use `workspaced.agent-hub.peers.timeout` (default 2 s).

`ready`, `heartbeat` and `harness` call the VM manager's `POST /vms/{id}/ready`,
`/heartbeat` or `GET /vms/{id}/harness`. A heartbeat answers the VM's status there (`READY`, `RESTARTING`,
`PROVISIONING`), which is how the supervisor learns to recreate its harness. A heartbeat body carrying the VM's
memory (`{"memory": {"totalBytes", "availableBytes"}}`) is passed on when the numbers are plausible; any other body is
dropped without failing the heartbeat. `harness` passes the VM manager's body
through unread and unlogged, since it holds the VM's secret values, with `Cache-Control: no-store`. The VM manager
answering `404` (the VM was deleted) answers `404`, `503` (no harness image or no Vault) answers `503`; anything else
it fails with, or not answering within 10 s, answers `502`.

Those three routes, every control handshake and control heartbeat, and every tunnel worker handshake also record the agent's last-seen time, at most once per
minute per VM in each hub instance (`workspaced.agent-hub.touch-interval`, default `PT1M`). Every signed HTTP call
still checks the signature and claims its nonce; control frames reuse the upgrade authentication. Only the
last-seen write is skipped within the interval. The first call after a hub restart writes.
Successful writes are remembered in memory, with expired entries removed on writes and a cap of 10,000 VMs;
evicting an entry at the cap can allow that VM's next write early. Each replica throttles independently. This
timestamp has no reader outside the agent entity; the VM manager's separate last-seen time still advances on
every heartbeat.

## Enrollment

The VM manager asks for a token before it creates a server and puts it in that server's user data. A token is
base64url without padding of 32 random bytes, usable for 30 minutes, and only its SHA-256 is stored, so a read of
the table cannot enroll anyone. Issuing again for the same VM replaces the earlier token; a VM already enrolled gets
`409`.

Enrolling sends the token with the raw 32-byte public key, base64 (standard, padded). A key that is not one answers
`400`; a VM already enrolled `409`; a token that is unknown, expired, already used or another VM's `401`, with one
message for all of them. The token is compared in constant time, and deleting it and storing the key commit in one
transaction, with the token row locked, so two enrolls racing on one token cannot both succeed. Deleting a VM revokes
its agent and any token still pending for it.

## Signed requests

Every request after enrollment carries `X-Agent-Vm` (the VM id), `X-Agent-Timestamp` (unix seconds),
and `X-Agent-Signature-V2`. The V2 header is `<NONCE>:<SIGNATURE>`: a fresh cryptographically random
nonce of at least 128 bits for each HTTP request or tunnel handshake, followed by the standard-base64
Ed25519 signature of:

```
<METHOD>\n<PATH>\n<TIMESTAMP>\n<lowercase hex SHA-256 of the raw body>\n<NONCE>
```

An absent body hashes as an empty byte string. Nonces contain 26–64 ASCII letters, digits, `_` or `-`.
The supervisor uses Go's `crypto/rand.Text()`. `<PATH>` is the escaped path as sent, `/api/v1` included
and the query string excluded, e.g. `/api/v1/agent/heartbeat`.

Missing or malformed headers, an unenrolled key, an invalid signature, a timestamp more than 60 s from
the hub clock in either direction, or an already consumed nonce answer `401`. After signature
verification, a PostgreSQL unique insert atomically consumes the VM/nonce pair across hub instances.
It commits independently before the requested action, even if that action fails. Each retry or
reconnect must be signed again with a fresh nonce; the supervisor already signs each attempt.
This does not make application actions exactly-once: a fresh retry can repeat an action whose response
was lost. Signature verification uses the JDK's Ed25519 implementation.

Consumed nonces expire at the signed timestamp plus the configured signature skew, covering the whole
acceptance window even for future-dated requests. A minute-based cleanup retains another minute of
margin. Hub clocks must remain synchronized; database failures fail authentication closed.

### Rollout

1. Deploy the API migration `V87__agent_request_nonces.sql`.
2. Publish and update supervisors on all running VMs. Updated supervisors send both the original
   `X-Agent-Signature` and the nonce-bearing `X-Agent-Signature-V2`, so they still work with old hubs.
3. Deploy the updated hub after those supervisors have updated. It requires V2 and never falls back
   to the replayable legacy signature. Old supervisors will receive `401` until updated.

The old hub remains replayable until step 3. Keeping both signatures in the updated supervisor supports
rolling back the hub without rolling back supervisors.

## Database

The hub shares the API's PostgreSQL database and owns no migrations. `V15__agent_hub.sql` creates
`enrollment_token` and `agent`; `V87__agent_request_nonces.sql` adds `agent_request_nonce` and its expiry
index. `V88__vm_connection.sql` adds the control ownership registry `vm_connection`; `V89__vm_event.sql` adds
the event inbox and indexes on `processed_at` and `(vm_id, received_at)`. Secret capability ownership belongs
exclusively to the VM manager in its own schema; the hub has no entity, repository or DDL for it. Ownership
deliberately survives agent revocation to prevent falling back to central writes. The existing `V10__shedlock.sql` table
coordinates the hub's daily retention job. Deploy the API first: Hibernate validates the mapped agent tables
at hub startup, including the registry and event tables. Tests use equivalent DDL in `src/test/resources/schema.sql`, which must match these migrations.

## Tunnel

A VM accepts no connection, so the API reaches its harness through sockets the VM opens. Each supervisor keeps four
idle, signed worker sockets on `/agent/tunnel` (at most 64 per VM, the rest refused with `1008`), and every one
carries a single exchange: the hub sends a JSON head, `{"type": "http", "method", "path", "headers"}` then body frames
and `{"type": "end"}`, and the supervisor answers `{"type": "response", "status", "headers"}`, the body frame by frame
as the harness writes it, and `{"type": "end"}`. A WebSocket on the same prefix — a terminal — sends
`{"type": "ws", "path", "headers"}`, waits for `{"type": "open", "protocol"}`, then relays every message as a binary
frame whose first byte is `0x01` (text) or `0x02` (binary). `{"type": "error", "status", "message"}` ends either kind.
The supervisor replaces a worker the moment it is taken, so no call waits for a handshake, and sets the harness's
password on each call itself, so the password never crosses the tunnel and the API's `Authorization` is dropped.
Workers live in each pod's memory. The two replicas discover each other through the
`workspaced-ai-agent-hub-peers` headless Service and forward calls to the pod holding an idle worker.

## Control connection

The wire contract and shared Java/Go test vectors are [agent-protocol.md](agent-protocol.md) and
[agent-protocol-vectors.json](agent-protocol-vectors.json). `/agent/connect` authenticates its empty-body GET
once using the existing V2 verifier and nonce claim. It disables compression and subprotocols; binary messages
carry the five-byte protocol header and a strict JSON envelope. The transport responds to supervisor pings.
`hello` must arrive within 10 seconds. Text, malformed framing, invalid envelopes and oversized messages get the
protocol's error or close code. Unknown message types get a correlated `unknown_type` error; metric types use a
fixed allowlist.

The endpoint remains available with `workspaced.features.control-v1=false` (the default), configured by
`WORKSPACED_FEATURES_CONTROL_V1`. `welcome.features` is the intersection of announced capabilities and enabled
backend support. This backend supports `control.v1`, `events.v1`, `tasks.v1`, `state.v1`, `streams.v1`
and `harness-events.v1`; other capabilities retain their legacy paths.
With the flag off, welcome lists no features and the socket closes, so the supervisor keeps signed POST
heartbeats. With the flag on and `control.v1` announced, welcome selects it and sets `heartbeatSeconds:30`.
Control heartbeats reuse the POST's VM manager forwarding and the same throttled last-seen writer, without
claiming another nonce. Until `state.v1` is negotiated, `heartbeat.result` returns the existing status and firewall
commands, correlated to the heartbeat id. No heartbeat envelope is persisted.

### Desired state

`workspaced.features.state-v1` defaults to false (`WORKSPACED_FEATURES_STATE_V1`). Enable it in both the hub and
VM manager, alongside the hub's control flag. The supervisor must announce `state.v1`; the hub checks the VM
manager's support before selecting it. Welcome is followed immediately by the current `state.desired` snapshot.
The VM manager's internal `/vms/{id}/state/observe` route handles hello and heartbeat revisions and returns a
snapshot when delivery or repair is due. Selected connections receive no `heartbeat.result` commands.

Backend pushes use the existing `/internal/vms/{vmId}/messages` route with
`{"type":"state.desired","payload":<desired-state document>}`. The owning pod requires negotiated `state.v1`
and validates the complete snapshot before sending it. A receipt ack confirms delivery only. The hub relays
`state.applied` revision/result to `/vms/{id}/state/applied` and acknowledges only after that call succeeds;
temporary VM manager failures return `unavailable`, allowing the supervisor to retry. Sanitized diagnostic detail
is validated but not stored or logged. Heartbeat repair and hello recover lost pushes without a central command queue.

`vm_connection` stores this pod's address (`POD_IP`, falling back to the configured peer self address, or `local`),
connection time, supervisor version and negotiated features in `capabilities`. This lets API polling hand off
only features actually selected by this hub. An authenticated replacement fences the previous
owner immediately; only the current owner can negotiate or process complete application frames. A same-pod
replacement closes its predecessor immediately with `1008`. Each pod also reconciles its sockets once a second
against one database snapshot, closing remote replacements, revoked agents and replaced keys with `1008`.
Enrollment deletion invalidates the registry in the same transaction, including deletion followed by re-enrollment
of the same key. Cleanup matches `(vm_id, pod, connected_at)`, so an old disconnect cannot remove its replacement.
Database failures fail closed. Registry reads perform no last-seen writes.

## Events

`workspaced.features.events-v1` defaults to false (`WORKSPACED_FEATURES_EVENTS_V1`). When enabled, hello must
announce both `control.v1` and `events.v1`, and the control flag must also be enabled. Only then does welcome
select `events.v1`; selection stays fixed for that connection. Enable it only with the owning event consumers
available. The hub accepts `event.firewall.request`, `event.files.changed`, and `event.services.status`, validating
payloads as specified in [agent-protocol.md](agent-protocol.md). Unnegotiated types get `capability_required`.

`workspaced.features.tasks-v1` defaults to false (`WORKSPACED_FEATURES_TASKS_V1`). The hub selects
`tasks.v1` only when the supervisor announces it and `events.v1` is also selected. Only then is
`event.task.due` accepted. Its unsolicited payload requires a task name matching
`[A-Za-z0-9][A-Za-z0-9_-]{0,62}`, a UTC instant ending in `Z` with zero seconds and fractional seconds,
and a prompt of at most 65,536 UTF-8 bytes before JSON escaping. `sha256` must be 64 lowercase hex
characters and match the exact prompt bytes, including task frontmatter. Invalid payloads or hash
mismatches get `invalid_payload`, without insertion or acknowledgement. Task events use the same
rate limit, durable insertion, acknowledgements and retention as the other events. Enable the task
flag only after the API task consumer is deployed and its events flag is enabled.

`WORKSPACED_FEATURES_HARNESS_EVENTS_V1` (`workspaced.features.harness-events-v1`, default false) additionally
selects `harness-events.v1` when announced and `events.v1` is selected. It enables `event.harness.completion`
and `event.harness.profile`, with strict identifier, revision and boolean validation. Unknown additive fields
remain permitted. Profile notifications are reconciliation hints, never authorization or readiness receipts.
The hub persists actual selection in `vm_connection.harness_events_v1`, fenced by connection ownership and reset
on replacement, so API safety sweeps never rely on announcement alone. Apply API migration V98 before deploying
this hub version; enable the feature on both backend modules before a canary reconnect.

Each accepted event is inserted into `vm_event` with `ON CONFLICT DO NOTHING`. In the same transaction, a new row
enqueues `NOTIFY vm_event` with its id. PostgreSQL emits it on commit; rollback emits nothing. The hub sends ack
only after the store transaction commits. A retry with the same id, VM, type and JSON payload gets another ack
without another row or notification. JSON object key order is immaterial. A changed VM, type or payload gets
`id_conflict`. A database failure gets `unavailable`, with no success ack. No transaction spans a socket send.
Consumers must also poll durable unprocessed rows; notifications can be missed.

A per-VM token bucket refills at 10 events/s with a burst of 50. Only valid, negotiated events consume tokens,
including retries. Over-limit events get a correlated `rate_limited` error with `retryAfterMs` at least 100;
they are neither persisted nor acknowledged. Buckets survive reconnects on the same pod and use monotonic time.
The map holds at most 10,000 VMs; at capacity, only buckets idle for five seconds can expire, otherwise a new VM
gets `rate_limited` with a 100 ms retry delay. A pod change or restart starts a fresh allowance.

At 03:00 UTC daily, a ShedLock-protected job deletes rows whose `processed_at` is more than seven days old.
Unprocessed rows are retained regardless of receipt age. ShedLock uses the database clock and a shared lease
named `agent-hub-event-retention`, held for at least 23 hours and at most 24 hours.

## Harness streams

`workspaced.features.streams-v1` defaults to false (`WORKSPACED_FEATURES_STREAMS_V1`). Selection requires both
the control flag and a supervisor announcing `control.v1` and `streams.v1`. With negotiation complete,
`/api/v1/internal/vms/{vm}/harness/**` opens HTTP and WebSocket streams on the existing control socket. The API
keeps its existing routes and caller authentication. VMs without negotiated support keep the worker path.

Each connection allocates even stream ids without reuse and admits at most 128 concurrent streams by default.
Both directions begin with 256 KiB of DATA credit; frames are at most 32 KiB. Each stream has its own credit wait
and bounded receive queue. Credit returns after HTTP bytes are written downstream or WebSocket fragments enter
the bounded 16 MiB message reassembler. Text, binary, subprotocol selection and valid WebSocket close codes are
preserved. Control traffic takes priority over queued DATA, and competing stream writers yield after each frame.
The writer queue is bounded; socket sends have a one-second timeout and waiting for the writer is limited to two seconds.

HTTP uploads and responses progress independently, including an early harness response during a large upload.
HTTP CLOSE 0 ends one direction; cancellation aborts both directions with CLOSE 1. Opening and idle waits time out
with CLOSE 4; upstream loss and invalid payloads use CLOSE 2 and 3, and credit violations use CLOSE 5. Opening
failures become problem responses; a refused WebSocket upgrade retains an upstream status from 400 through 599.
A transport disconnect releases all streams and closes established API sockets with a server-error status.

A local negotiated connection is preferred. Otherwise `vm_connection.pod` identifies the owner directly, using
the existing peer HTTP/WebSocket relays and `X-Agent-Hub-Forwarded` loop guard. Registry capabilities are only a
routing hint; the holding pod checks negotiation in memory. Streams neither claim a nonce nor write last-seen;
authentication remains on the control upgrade, and heartbeat writes keep their existing throttle.

`StreamConnectionTest` exercises flow control with 100 open streams and a 100 MiB producer/consumer while terminal
and small HTTP traffic progress. `StreamsRoutesTest` uses real HTTP/WebSocket routes, PostgreSQL and two hub
contexts to cover streaming upload/response, large messages, cancellation, refusal, legacy fallback, direct owner
forwarding and unchanged nonce/touch counters. Canary latency and rolling-restart recovery remain rollout checks.

## Control shutdown

On shutdown, the hub stops accepting control upgrades, concurrently sends every connection `reconnect` with a
random `afterMs` between 1,000 and 5,000, waits up to 30 seconds for clients to leave, closes remaining sockets
with `1001`, and removes this pod's registry rows. Disconnecting releases all negotiated harness streams;
supervisors reconnect without replaying them. Tunnel workers remain available for VMs without `streams.v1`.

## Configuration

| Variable                       | Default                                          | What                                        |
|--------------------------------|--------------------------------------------------|---------------------------------------------|
| `WORKSPACED_DB_HOST`           | `localhost`                                      | the API's database, same names the API uses |
| `WORKSPACED_DB_PORT`           | `5432`                                           |                                             |
| `WORKSPACED_DB_NAME`           | `workspaced`                                     |                                             |
| `WORKSPACED_DB_USERNAME`       | `workspaced`                                     |                                             |
| `WORKSPACED_DB_PASSWORD`       | none                                             | required, so no fallback reaches production |
| `WORKSPACED_VM_MANAGER_URL`    | `http://workspaced-ai-vm-manager:8080/api/v1`    | where reports are passed on                 |
| `WORKSPACED_ENROLLMENT_TTL`    | `30m`                                            | how long a token stays usable               |
| `WORKSPACED_SIGNATURE_SKEW`    | `60s`                                            | how far a timestamp may be from this clock  |
| `WORKSPACED_AGENT_HUB_WORKER_WAIT` | `10s`                                        | how long a call waits for a free worker     |
| `WORKSPACED_AGENT_HUB_MAX_WORKERS` | `64`                                         | how many workers one VM may hold open       |
| `WORKSPACED_AGENT_HUB_TOUCH_INTERVAL` | `PT1M`                                    | minimum time between last-seen writes per VM per hub; `PT0S` writes every time |
| `WORKSPACED_FEATURES_CONTROL_V1` | `false`                                    | enable negotiated control heartbeats; endpoint stays available |
| `WORKSPACED_FEATURES_EVENTS_V1` | `false` | enable negotiated event ingestion and firewall result delivery |
| `WORKSPACED_FEATURES_STATE_V1` | `false` | enable desired-state negotiation and application-report relay; also enable in VM manager |
| `WORKSPACED_FEATURES_STREAMS_V1` | `false` | enable negotiated HTTP/WebSocket harness streams |
| `WORKSPACED_AGENT_HUB_MAX_STREAMS` | `128` | maximum live streams per control connection, from 1 through 1,024 |
| `WORKSPACED_AGENT_HUB_STREAM_OPEN_TIMEOUT` | `30s` | wait for the harness response head |
| `WORKSPACED_AGENT_HUB_STREAM_IDLE_TIMEOUT` | `10m` | maximum wait for DATA or send credit |
| `POD_IP`                      | peer self address, or `local`                    | owning pod address in `vm_connection` |
| `HOSTNAME`                    | `local`                                          | pod name on every metric                   |

## Control plane metrics

Actuator exposes health and Prometheus at `/api/v1/actuator/health` and `/api/v1/actuator/prometheus`.
The Prometheus registry uses the Spring Boot-managed Micrometer version. The metrics endpoint is for internal
scraping; the public ingress continues to route only `/api/v1/agent/*`.
Every meter has the common `pod` tag from `HOSTNAME`, falling back to `local`. This keeps the replicas' counters
in separate series when Prometheus scrapes through their shared Service. The table lists additional tags.

| Micrometer name | Type | Tags | Recorded when |
|---|---|---|---|
| `agent.hub.tunnel.exchanges` | Counter | `kind=http` or `ws`; `outcome=sent` or `send_failed` | A local worker is handed an exchange head. |
| `agent.hub.nonce.claims` | Counter | None | A nonce claim succeeds, including when a later action fails. |
| `agent.hub.touch.writes` | Counter | None | A last-seen store call returns successfully. |
| `agent.hub.touch.skipped` | Counter | None | An authenticated call skips the last-seen write within the interval. |
| `agent.hub.control.connections` | Gauge | None | Current local control connections. |
| `agent.hub.streams.active` | Gauge | None | Current local negotiated harness streams. |
| `agent.hub.streams.open` | Counter | `kind=http` or `ws` | A stream is allocated on the holding pod. |
| `agent.hub.streams.errors` | Counter | `code=1` through `5` | A stream ends with a protocol error, cancellation, timeout or transport failure. |
| `agent.hub.streams.bytes` | Distribution summary | `kind=http` or `ws`; `direction=in` or `out` | DATA payload bytes per stream and direction, recorded on completion. |
| `agent.hub.control.connects` | Counter | `outcome=accepted` or `refused` | An upgrade is authenticated and established, or refused; accepted includes reconnects. |
| `agent.hub.control.messages` | Counter | `direction=in` or `out`; `type` from the fixed catalogue, otherwise `other` | A decoded control envelope arrives or an application frame is sent. |
| `agent.hub.events` | Counter | `type=event.firewall.request`, `event.files.changed` or `event.services.status`; `outcome=stored`, `duplicate`, `refused` or `rate_limited` | A supported event is committed, deduplicated or refused. |
| `agent.hub.messages.sent` | Counter | `type=firewall.result`; `outcome=sent`, `forwarded` or `no_connection` | A local frame is sent, peer delivery returns `202`, or the route finds no connection. |
| `agent.hub.control.connection.age` | Timer | None | A local connection closes, recording its transport lifetime. |

Only the pod dispatching to a local worker counts the exchange, so peer forwarding does not double-count it.
`sent` means the head was sent, not that the harness returned a successful response; `send_failed` counts a dead
worker's failed head send, including attempts retried on another worker. Waiting without a worker is not a dispatch.
The touch write counter counts only successful store calls, excluding throttled calls and failed writes; a
concurrent revocation can make a successful call update no row. Failed writes are retried on the next call.
`agent.hub.messages.sent` records `sent` on the owner and `forwarded` on the ingress pod for a peer delivery;
these are distinct routing stages, so do not sum them to count logical commands. `no_connection` can appear on
both pods when ownership is stale. Capability/validation failures do not count as sends. Event refusals are
counted only for the fixed three-type allowlist; arbitrary unknown types never become metric tags.
No meter uses a VM, workspace or user identifier as a tag.

Prometheus exposes these counters as `agent_hub_tunnel_exchanges_total`, `agent_hub_nonce_claims_total`,
`agent_hub_touch_writes_total` and `agent_hub_touch_skipped_total`. Use
`sum by (kind, outcome) (increase(agent_hub_tunnel_exchanges_total[1m]))` for
exchanges per minute, and `sum(rate(agent_hub_nonce_claims_total[1m]))` or
`sum(rate(agent_hub_touch_writes_total[1m]))` for writes per second. Each `rate` or `increase` runs per pod before
the sum, so counters do not interleave. Dashboard setup and production measurements
remain operator tasks.

## Code layout

- `agent` — the domain: `EnrollmentService` (issue, enroll, revoke), `AgentService` (check a signed request, pass the
  report on), `AgentStore` and its `JpaAgentStore`, and `Ed25519Keys`. Services take a `Clock` and
  throw domain exceptions; none of them knows HTTP.
- `agent.web` — the controllers, `ApiExceptionHandler` turning the domain exceptions into problem details, and
  `InternalRoutesFilter`.
- `control` — frame/envelope codecs, signed WebSocket negotiation, PostgreSQL ownership fencing, revocation reconciliation and graceful drain.
- `events` — JPA event inbox, transactional deduplication/notification, bounded token buckets and daily locked retention.
- `streams` — bounded multiplexing, even ids, per-stream credit, priority/fair sending and stream lifecycle metrics.
- `vmmanager` — `VmManagerClient`, the VM manager as this app uses it, and `HttpVmManagerClient` over an injected
  `HttpClient`.

Services are unit-tested against stand-ins (an in-memory store, a hand-written `VmManagerClient`, a hand-moved clock); the
HTTP client against a local fake VM manager; the routes end to end on a random port against a Testcontainers
PostgreSQL, with real Ed25519 keys generated by the JDK.

## Running locally

It needs the API's database with the API's migrations applied, and listens on 8080 like the API and the VM manager,
so give it another port to run beside them.

```sh
cd apps/agent-hub
SERVER_PORT=8082 WORKSPACED_DB_PASSWORD=… WORKSPACED_VM_MANAGER_URL=http://localhost:8081/api/v1 \
  mvn spring-boot:run
mvn fmt:format                                            # fixes what the fmt:check gate rejects
mvn verify                                                # tests (Docker needed) plus the 80% line floor
mvn -DskipTests spring-boot:build-image                   # buildpacks image, no Dockerfile
```

## VM-local secrets

`WORKSPACED_FEATURES_SECRETS_V1` (`workspaced.features.secrets-v1`) defaults to false. The hub selects
`secrets.v1` only when the supervisor announces it and `state.v1` is negotiated through the enabled
desired-state backend. State negotiation requires `control.v1` and the hub and VM manager state flags.
Before welcome, `HttpVmManagerClient` records durable ownership with
`POST /api/v1/vms/{id}/secret-ownership/capability` over the same private VM manager transport as ready,
heartbeat and desired state, with the same network restrictions and no additional HTTP credential. Only the
authenticated, selected capability is reported. Failure prevents welcome and secret delivery; retrying the
announcement preserves existing migration state and leases. A later disconnect or agent revocation cannot send
secret writes back to Vault.

The existing authenticated `POST /api/v1/internal/vms/{vmId}/messages` accepts `secrets.put`, `secrets.delete`
and `secrets.list` from its existing authorized callers. The hub validates names, UTF-8 value bounds, NUL exclusion
and returned hash lists. It routes to the current registry owner with the same caller token and one-hop loop guard.
For secrets, `200` means a correlated durable VM acknowledgement (or the `secrets.list.result` payload), whereas
`firewall.result` retains its existing `202` send semantics. No connection or no negotiated capability returns
`409`; a disconnect, timeout or remote refusal after dispatch returns `502` and can be retried. Secret replies
never enter the event inbox. Pending replies are limited to 16 per connection and expire after five seconds;
peer forwarding has a seven-second timeout. Secret values, request bodies and remote error text are never logged.

Deploy API migration `V99__workspace_secret_operation.sql` and VM manager migration
`V3__vm_secret_state.sql` before the new services, and keep feature flags consistent across backend services. Provider credentials
remain under D4, so the signed `/agent/harness` route can still require Vault after user-secret migration.
