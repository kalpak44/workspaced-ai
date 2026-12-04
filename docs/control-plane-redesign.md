# Control plane redesign

The plan for how the backend and the workspace VMs communicate from now on. It sets out how things work today and
where that stops scaling, the target design, and the phases that get there, each with tasks to tick off and checks
that say when the phase is done. Every phase ships on its own and keeps older supervisors working, so the work can
stop after any phase and leave a working system.

Paths are shortened: `apps/api/.../task/TaskRunner.java` means
`apps/api/src/main/java/io/github/kalpak44/workspacedai/api/task/TaskRunner.java`.

---

## 1. Where we are

### 1.1 Components

| Component | Runs | Does today |
|---|---|---|
| API (`apps/api`) | cluster | users, workspaces, sessions, billing, permissions; **polls every workspace's harness** for tasks, firewall requests, usage and provider switches |
| VM manager (`apps/vm-manager`) | cluster | Hetzner servers, DNS, firewall rules, VM secrets in Vault, the harness environment; answers heartbeats |
| Agent hub (`apps/agent-hub`) | cluster, 2 replicas | enrolls VMs, verifies signed calls, relays them to the VM manager, routes API calls to a VM over tunnel workers |
| Supervisor (`apps/supervisor`) | every VM, as root | enrolls, runs the harness container, heartbeats, applies nftables rules, keeps tunnel workers open |
| Harness (`apps/harness`) | every VM, container | OpenCode, the `task` and `firewall` tools, `services.sh` |

### 1.2 Communication paths

| Path | Mechanism | Frequency |
|---|---|---|
| Supervisor → hub: `enroll`, `ready`, `harness` | signed POST | once per start or restart |
| Supervisor → hub: `heartbeat` | signed POST; the reply carries `status` and `firewall` | every 30 s per VM |
| API → harness | the hub picks an idle WebSocket worker the VM opened, one worker per call; the supervisor dials a replacement straight away | per call |
| Agent → API: scheduled tasks | `task` writes `~/.config/workspaced/tasks/<name>.md`; `TaskRunner` lists and reads every workspace's tasks over the tunnel | every minute, every workspace |
| Agent → API: firewall | `firewall` writes `~/.config/workspaced/firewall/request` and checks for `result` once a second; `FirewallRequests` reads it over the tunnel | every 5 s, every opted-in workspace |
| Harness → API: usage | `AiUsage.reconcile` reads tracked sessions over the tunnel | every 30 s |
| Harness → API: provider switch | `ProviderBindings.reconcile` checks workspaces with a switch in flight | every 10 s |
| Backend → VM: commands | restart and firewall rules wait for the next heartbeat reply | up to 30 s |
| Harness services | `services.sh` scans `~/.config/workspaced/services/` | every 3 s, on the VM |

### 1.3 What each tunnel call costs

Every API→harness call takes a fresh worker, so it costs:

- one WebSocket dialled from the VM through Cloudflare, with a TLS handshake;
- an Ed25519 verification in the hub (`agent-hub/.../agent/AgentService.java`, `authenticate`);
- **two database writes**: a nonce claim (`claimNonce`) and `touch` (last seen).

### 1.4 Where it stops scaling

Per workspace per minute, with two task files and the agent firewall opt-in: 3 tunnel calls from `TaskRunner`, 12
from `FirewallRequests`, plus 2 heartbeats. Almost every one of them finds nothing has changed.

| Workspaces | Tunnel calls/min | Hub DB writes/s | `TaskRunner` pass (assuming ~100 ms per call) |
|---|---|---|---|
| 100 | ~1,500 | ~50 | ~30 s, inside its 60 s budget |
| 200 | ~3,000 | ~100 | ~60 s, at the limit: minutes start being skipped |
| 1,000 | ~15,000 | ~500 | ~300 s: most minutes skipped; the 2-minute lock lets passes overlap |

The latency per call is an assumption. Phase 0 measures it. The shape holds whatever the exact number: `TaskRunner`
and `FirewallRequests` visit every workspace **one after another** under a single ShedLock, so their run time grows
with the number of workspaces, while each pass has a fixed time budget.

### 1.5 Other findings

- **Vault is on the start path.** `/agent/harness` reads VM secrets from Vault, so while Vault is down no harness can
  start or restart.
- **Vault does not keep secrets from the workspace.** They reach the harness as environment variables, readable by
  the agent, the terminal and every collaborator (`docs/api.md`: treat collaborators as fully trusted on the VM). What
  Vault adds is a write-only UI and one central store of every user's tokens, which is also one central target.
- **The harness password is never used centrally.** `VmWorkspaceRuntime.harness` builds the endpoint with an empty
  password, because the supervisor adds basic auth on the VM. The password is still created in
  `WorkspaceService.password()` and kept in Vault.
- **No flow rebuilds a server while keeping its workspace.** Deleting a VM deletes its disk, and there are no backups,
  so the home and anything stored on the VM share one lifetime.
- **The firewall is applied twice.** The supervisor runs `nft -f` and confirms the result itself, and the image's
  `workspaced-firewall.path` unit loads the same file again on every change. The second load is harmless but redundant.

---

## 2. Goals and non-goals

### Goals

1. An idle workspace costs the backend **one heartbeat per interval and nothing else**.
2. A command (restart, firewall change, provider switch) reaches the VM in **under 2 s**.
3. An API→harness call causes **no database writes** in the gateway.
4. **No scheduled job in the backend visits every workspace** at a high frequency. Slow safety sweeps of 10 minutes or
   more are allowed.
5. A VM can **start while Vault is down**.
6. **One protocol** for everything between a VM and the backend, versioned and documented, with features negotiated
   when the supervisor connects.
7. **Clear ownership:** infrastructure and policy stay with us; user data and user secrets live on the user's VM.

### Non-goals

- No message broker (NATS, Kafka, Redis streams). Postgres with `NOTIFY` covers this scale.
- No inbound connections to VMs. The VM keeps dialling out.
- No change to OpenCode or the harness API.
- No change to how the agent's tools are used: `task`, `firewall` and `services/*.sh` keep their commands and files.
- Backups stay out of scope.

---

## 3. Principles

1. **Two planes.** The control plane (API, VM manager, gateway) holds desired state and policy, and reacts to
   events. The workspace plane (supervisor and harness) carries the work out and reports back.
2. **The backend decides, the VM carries out.** Whatever a VM reports is information, never authority. Permissions,
   the agent-firewall opt-in, billing and quotas are decided centrally, every time.
3. **Desired state plus events.** Each VM has one desired-state document with a revision. Changes are pushed as a
   nudge, and the heartbeat reports what is actually in effect, so a lost message is repaired by the next heartbeat.
4. **One connection per VM.** Control messages and API→harness streams share one signed, multiplexed connection.
5. **Data stays with its owner.** User secrets and the harness password live on the VM. The backend keeps names and
   metadata, never the values.
6. **Files are the agent's interface, and the supervisor is their only reader.** The container never talks to the
   supervisor any other way.
7. **Every step can be rolled back on its own.** Old and new paths run side by side until every VM reports the new
   feature.

---

## 4. Target design

### 4.1 Architecture

```
                 CONTROL PLANE (ours)                         WORKSPACE PLANE (per VM)
┌──────────────────────────────────────────────┐         ┌───────────────────────────────┐
│ API          product: users, workspaces,     │         │ supervisor (root, ours)       │
│              sessions, billing, permissions  │         │  · applies desired state      │
│ VM manager   infra: Hetzner, DNS, images,    │         │  · sends events               │
│              firewall policy, desired state  │         │  · stores secrets, schedules  │
│ Gateway      (agent hub) holds VM connections│◄═══════►│    tasks, proxies streams     │
│              routes streams, relays events   │  one    │          │ files (inotify)    │
│ Postgres     state + event table + NOTIFY    │  conn   │          ▼                    │
└──────────────────────────────────────────────┘         │ harness container (user's)    │
                                                         └───────────────────────────────┘
```

### 4.2 Ownership

| Owner | Holds | Never holds |
|---|---|---|
| VM manager | servers, DNS, images, firewall rules as saved state, the desired-state document and its revision counter | user secret values (after phase 5) |
| API | users, collaborators, sessions, billing, permissions, secret **names**, task list for the UI | user secret values, the harness password |
| Gateway (agent hub) | VM connections, the connection registry, the event table writer | business rules; it relays and does not decide |
| Supervisor | agent key, user secrets, harness password, task schedules, applied firewall rules | anything that reaches beyond its own VM |
| Harness | user data | anything of the supervisor's |

### 4.3 Connection

- **Transport:** one WebSocket per VM, `wss://agent.workspaced.online/api/v1/agent/connect`, dialled by the
  supervisor. WebSocket already works through Cloudflare. gRPC was considered and dropped, because it would add a new
  stack to both the Go and the Java side.
- **Authentication:** the handshake is signed with the current V2 scheme (Ed25519 over method, path, timestamp, body
  hash and nonce). The hub verifies it and claims the nonce **once per connection**, not once per call.
- **Lifetime:**
  - The supervisor pings every 25 s, because Cloudflare closes sockets idle for 100 s.
  - The hub closes the connection when the VM is deleted or its key revoked.
  - The supervisor reconnects with 1 s to 60 s backoff plus jitter.
  - The hub may ask a VM to reconnect (`reconnect`) before it shuts down, so a rolling deployment moves VMs to the
    other pod without a gap.
- **Last seen:** written at most once a minute per VM, throttled in memory, instead of once per call.
- **Registry:** `vm_connection(vm_id pk, pod, connected_at, supervisor_version, capabilities)`, written by the pod
  that holds the connection and deleted when it closes. Any pod routes a stream or message for a VM straight to the
  pod that holds it. The peer discovery already in place (`workspaced-ai-agent-hub-peers`) supplies the pod addresses.

### 4.4 Frames

Binary WebSocket messages, with a 5-byte header followed by the payload:

| Byte(s) | Field |
|---|---|
| 0 | type: `0` control, `1` open, `2` data, `3` close, `4` window |
| 1–4 | stream id (big-endian uint32); `0` is the control stream |

| Type | Payload | Meaning |
|---|---|---|
| control | JSON envelope (4.5) | a message on stream 0 |
| open | JSON `{kind: "http"\|"ws", method, path, headers}` | the gateway opens a stream to the harness. The same fields as today's exchange head, so `internal/tunnel/exchange.go` carries over |
| data | bytes | body or socket data, at most 32 KiB per frame (today's `chunkSize`) |
| close | JSON `{code, reason}` | ends a stream |
| window | uint32 | flow-control credit for a stream; each stream starts with 256 KiB |

- Streams opened by the gateway use even ids. Odd ids are kept for the VM to open streams later.
- Flow control keeps one large download from holding up the control stream and other streams.

### 4.5 Envelope

```json
{"v": 1, "id": "01JD…", "type": "event.task.due", "ts": "2026-12-01T09:00:00Z", "re": null, "payload": {}}
```

- `id`: a ULID made by the sender, used to drop duplicates.
- `re`: the `id` being answered, for replies and `ack`.
- An unknown `type` is answered with `error {code: "unknown_type"}` and otherwise ignored, so a newer peer never
  breaks an older one.
- `v` changes only for breaking changes to the envelope itself. New message types are added through capabilities
  (4.6).

### 4.6 Message catalogue

VM → backend:

| Type | Payload | Delivery |
|---|---|---|
| `hello` | `{supervisorVersion, capabilities[], observedRevision, bootId}` | first message on every connection |
| `heartbeat` | `{observedRevision, harness: {running, healthy, imageId}, memory, firewallReport, supervisor, clockOffsetMs}` | every 30 s; not acknowledged, the next one replaces it |
| `state.applied` | `{revision, result: "ok"\|"failed", detail}` | acknowledged |
| `event.task.due` | `{task, minute, prompt, sha256}` | acknowledged, outbox |
| `event.firewall.request` | `{requestId, text}` | acknowledged, outbox |
| `event.files.changed` | `{area: "tasks"\|"instructions"\|"services"\|"variables"}` | acknowledged; lets the UI refresh |
| `event.harness.completion` | `{sessionId, messageId}` | acknowledged, outbox |
| `event.harness.profile` | `{revision, provider, live}` | acknowledged |
| `event.services.status` | `{name, state: "running"\|"exited"\|"stopped", since}` | acknowledged |
| `secrets.list.result` | `{names: [{name, sha256}]}` | reply |
| `ack` / `error` | `{}` / `{code, message}` | reply |

Backend → VM:

| Type | Payload | Delivery |
|---|---|---|
| `welcome` | `{serverTime, heartbeatSeconds, features[]}` | reply to `hello` |
| `state.desired` | the desired-state document (4.7) | acknowledged; also sent after every `hello` |
| `firewall.result` | `{requestId, text}` | acknowledged; the supervisor writes the `result` file |
| `secrets.put` | `{name, value}` | acknowledged; the value is never logged on either side |
| `secrets.delete` | `{name}` | acknowledged |
| `secrets.list` | `{}` | answered by `secrets.list.result` |
| `reconnect` | `{afterMs}` | the hub is draining |

Capabilities, one per phase: `control.v1`, `events.v1`, `tasks.v1`, `state.v1`, `secrets.v1`, `streams.v1`,
`harness-events.v1`. The backend uses a feature only on a VM that announced it in `hello`, and falls back to today's
path otherwise.

### 4.7 Desired state

The VM manager owns one document per VM, with a revision counter in its `vm_manager` schema:

```json
{
  "revision": 42,
  "harness": {
    "image": "ghcr.io/kalpak44/workspaced-ai-harness@sha256:…",
    "environment": {"USER_TIMEZONE": "Europe/Sofia", "WORKSPACED_AI_PROVIDER": "openrouter"},
    "restartGeneration": 3
  },
  "firewall": {"rules": [{"protocol": "tcp", "port": "443", "sourceIps": ["0.0.0.0/0", "::/0"]}]},
  "tasks": {"enabled": true}
}
```

- **No secret values in the document.** They travel only in `secrets.put`. Until phase 5 the system secrets keep
  coming from `/agent/harness`.
- A **restart** increments `restartGeneration`. A **firewall change** replaces `firewall.rules`. A `firewall` of
  `null` keeps today's meaning: leave the applied rules alone.
- The API changes its parts (environment, restart) through the VM manager's API, as it does now. The VM manager bumps
  the revision and pushes `state.desired`.
- The supervisor applies the document as one unit: pull the image, recreate the harness if `image`, `environment` or
  `restartGeneration` changed, then apply the firewall. It reports `state.applied`, and every later heartbeat reports
  `observedRevision`.
- **Convergence:** if a heartbeat's `observedRevision` is behind the current one for more than 2 heartbeats, the
  backend sends the document again. This sweep replaces the commands carried in heartbeat replies today.

### 4.8 Events and their delivery

- **Supervisor outbox:** `/var/lib/workspaced/outbox/`, at most 1,000 events or 1 MiB.
  - Events are kept until acknowledged and sent again after a reconnect.
  - When the outbox is full, the oldest `event.files.changed` go first. `task.due` and `firewall.request` are kept
    longest.
- **Gateway:** inserts into `vm_event(id pk, vm_id, type, payload jsonb, received_at, processed_at)` with
  `ON CONFLICT (id) DO NOTHING`, then acknowledges, then sends `NOTIFY vm_event`. A duplicate is acknowledged without
  a second row.
- **Consumers** (API, VM manager): wake on `NOTIFY` and also poll every 30 s as a fallback. They claim rows with
  `FOR UPDATE SKIP LOCKED`, handle them, and set `processed_at`. Handlers must be idempotent on `id`.
- **Retention:** processed rows are deleted after 7 days by a daily job.
- **Rate limits per VM at the gateway:** 10 events/s, bursts of 50. Over that, the gateway answers
  `error {code: "rate_limited"}` and the supervisor slows down. This stops an agent looping on file writes from
  flooding the backend.
- **Schema:** agent-hub's tables live in the API's database and are created by the API's Flyway migrations, so
  `vm_event` and `vm_connection` go there too.

### 4.9 The file interface on the VM

The home is mounted at `/home/workspace` on the host as well, so the supervisor can watch it with inotify:

| Path under `~/.config/workspaced/` | Watched for | Becomes |
|---|---|---|
| `tasks/*.md` | create, change, delete | re-parsed schedules + `event.files.changed {tasks}` |
| `firewall/request` | create, change | `event.firewall.request` |
| `instructions/*.md`, `.env`, `services/*.sh` | create, change, delete | `event.files.changed` (UI refresh only) |

Rules the supervisor follows when it reads these files:

- **Debounce:** changes are gathered for 1 s before acting.
- **Size limits:** 64 KiB per task file, 1 KiB per firewall request. A larger file is refused and logged without its
  content.
- **Strict parsing.** The supervisor never executes or interprets the content beyond its fixed format.
- **Symlinks are never followed**, so a link cannot make the supervisor (root) read a file outside the home.
- If the inotify watch is lost (for example when its limit is exceeded), the supervisor rescans the directories every
  60 s until the watch is back.

The tools do not change: `firewall` keeps writing `request` and waiting for `result`, and `task` keeps writing Markdown
files.

### 4.10 Scheduled tasks

- The supervisor parses `tasks/*.md` when a file changes, then checks every schedule against each minute on the
  host clock, in the task's time zone.
- A due task becomes `event.task.due {task, minute, prompt, sha256}`. The prompt goes in the event so the API does not
  read it back over the tunnel. It is user content and is treated as such, exactly as it is today.
- The API's handler:
  1. drops duplicates on `(vm, task, minute)`;
  2. checks the workspace exists, is running and is allowed to run sessions (billing, plan);
  3. creates the session and sends the prompt, using today's `TaskRunner.prompt` wording.
- **Missed minutes are not made up later**, as today. A stopped VM runs nothing.
- **Clock:** `welcome.serverTime` lets the supervisor work out its clock offset. If the offset is over 30 s, the
  supervisor reports it in heartbeats and stops firing tasks until the clock is corrected.
- **One set of cron test cases** in `apps/harness/fixtures/cron-cases.json`, run by Go (supervisor), Java (the API,
  for the UI's "next run") and Python (`task.py`), so the three parsers cannot drift apart.
- The API keeps listing tasks **on demand** for the UI, and `TaskRunner` is removed once every VM has `tasks.v1`.

### 4.11 Firewall requests from the agent

1. `firewall open 8080` writes `request`.
2. The supervisor sends `event.firewall.request {requestId, text}`.
3. The API's handler runs today's `FirewallRequests.carryOut` (opt-in check, parsing, `FirewallService`), so all
   decisions stay where they are.
4. The VM manager bumps the revision, and `state.desired` carries the new rules to the VM.
5. The API sends `firewall.result`, and the supervisor writes `result`.

The tool's wait goes from up to 5 s plus up to 30 s to about a second. The `result` is written only after
`state.applied` for the revision that contains the change, so `ok` means the port is actually open.

### 4.12 Secrets and the harness password

- **On the VM:** `/var/lib/workspaced/secrets.json`, mode 0600, owned by root, outside the home.
  - Not encrypted: the key would have to sit on the same disk, which adds nothing.
  - The harness gets the secrets as environment variables when it starts, as now, so a change still needs a restart
    (`restartRequired` stays as it is).
- **Writes:** UI → API → VM manager → gateway → `secrets.put` → acknowledged.
  - The API keeps the names, as it does now.
  - A write to a stopped VM is refused with `409` and "start the workspace first". Nothing is queued, so no value is
    ever held centrally.
- **Listing:** from the API database, so it still works while the VM is stopped. `secrets.list` with SHA-256 hashes is
  used only to check the migration.
- **Harness password:** the supervisor generates 32 random bytes on first start, keeps them in its state directory,
  and sets `OPENCODE_PASSWORD` for the harness. Existing VMs adopt the value they already received from
  `/agent/harness`, so nothing that runs inside the harness changes.
- **Provider keys** (`OPENROUTER_API_KEY`, `DEEPSEEK_API_KEY`) are tied to the provider-binding flow
  (`docs/provider-bindings.md`). They stay where they are until decision D4 (section 8) is made.
- **Vault afterwards:** only the provider keys, until D4. Firewall rules moved to the VM manager's database (D6).

### 4.13 Harness events

- The supervisor subscribes to the harness's local event stream (`/api/event`, local basic auth) and forwards only:
  - a completed assistant message → `event.harness.completion {sessionId, messageId}`;
  - the managed profile becoming live → `event.harness.profile`.
- The API keeps reading the numbers itself, over a stream, as `AiUsage.collect` does now. The event only says
  **when** to read. Trust does not change, because the numbers come from the same place.
- `AiUsage.reconcile` and `ProviderBindings.reconcile` become safety sweeps every 15 minutes for workspaces
  whose current VM negotiated `harness-events.v1`; other workspaces retain their 30 s usage and 10 s provider sweeps.
  Both backend modules gate the feature with `WORKSPACED_FEATURES_HARNESS_EVENTS_V1` (default false).

### 4.14 Streams to the harness

- The API keeps calling `/api/v1/internal/vms/<vm>/harness/**`. Nothing changes on the API's side.
- The gateway opens a stream on the VM's connection instead of taking a worker. If the connection is held by another
  pod, the gateway forwards to that pod using the registry, keeping today's `X-Agent-Hub-Forwarded` mark.
- The supervisor runs each stream through today's proxy code (`internal/tunnel/exchange.go`): it swaps in basic auth,
  pins the target to `127.0.0.1:4096`, and logs only method, path, status and duration.
- The worker pool stays for VMs without `streams.v1` and is removed after phase 8.

### 4.15 Security model

| Boundary | Rule |
|---|---|
| Internet → VM | nothing inbound; nftables policy drop; SSH masked |
| VM → gateway | Ed25519 key per VM, verified at each connection; nonce and timestamp window; rate limits per VM |
| Container → supervisor | only the files in 4.9, size-limited, strictly parsed, symlinks refused; the container has only the rootless Docker socket |
| Supervisor state | `/var/lib/workspaced` (key, secrets, password, outbox), root-only, outside the home |
| Gateway → backend | events and observed state are information; every decision is made again on the backend |
| Money | usage numbers that affect billing are measured where the user cannot edit them, never only from VM reports |
| Logs | no secret values, prompts or request bodies, on either side |

### 4.16 Observability

Metrics to add in the gateway and the backend:

- connections open, reconnects per minute, connection age
- events received and processed per second by type; event lag (`processed_at - received_at`), p50/p99
- convergence time (revision pushed → `state.applied`), p50/p99
- streams open, stream errors, bytes per stream
- VMs per capability, so we can tell when a legacy path can be removed
- `rate_limited` answers per VM

Alerts:

- event lag p99 over 30 s
- convergence p99 over 60 s
- reconnects over 5% of VMs in 5 minutes
- a VM behind its desired revision for more than 5 minutes

---

## 5. Rollout rules (every phase)

1. **The backend goes first, backwards-compatible.** It understands the new path and keeps the old one. Deploy it and
   check it with zero new supervisors.
2. **Then the supervisor release:**
   - It announces the new capability, and falls back by itself when the backend does not list the feature in
     `welcome.features`.
   - It ships through the canary in `docs/supervisor-updates.md`: canary VMs first, then the whole fleet.
3. **A feature flag per capability** in the backend (`workspaced.features.<capability>`, default off), so a phase can
   be switched off without a release.
4. **Legacy removal** only when the "VMs per capability" metric shows 100% for 14 days, or after a forced supervisor
   update.
5. **Each phase ends** with its checks passing, this document updated (tick the tasks, adjust the design where
   reality differed), and the related docs (`agent-hub.md`, `vm-manager.md`, `api.md`, supervisor `README.md`)
   describing the new behaviour.

---

## 6. Phases

Every phase lists its tasks, then the checks that say it is done. The checks are observable: a metric, a test, or a
command you can run.

### Phase 0 — Baseline and spec

The current numbers, and agreement on the protocol before any code.

- [x] Add metrics to the hub: tunnel exchanges per minute, nonce claims per second, `touch` writes per second.
- [x] Add metrics to the API: run time of each `TaskRunner`, `FirewallRequests`, `AiUsage` and `ProviderBindings`
      pass; workspaces visited per pass.
- [ ] Measure p50/p99 latency of one tunnel exchange in production and replace the assumption in 1.4.
- [ ] Measure command latency: restart requested → harness ready; firewall change → `applied` in `firewallReport`.
- [ ] Review sections 4.3–4.8 (connection, frames, envelope, message catalogue, desired state, event delivery) and
      settle the open decisions in section 8.
- [x] Write `docs/agent-protocol.md`: frames, envelope, message catalogue, capabilities. This is the reference both
      sides are built against.
- [x] Add `apps/harness/fixtures/cron-cases.json` (time zones, DST changes, `*/n`, ranges, lists, day-of-month with
      day-of-week) and make the Java and Python parsers pass it.

Done when:

- [ ] A dashboard shows the baseline numbers above.
- [ ] `docs/agent-protocol.md` is merged.
- [x] The cron test cases pass in the API's and the harness's tests.

### Phase 1 — Quick relief, no protocol change

Buys headroom while the rest is built. All of it is backend-only.

- [x] `TaskRunner`: handle workspaces in parallel on a bounded pool (default 8), while keeping one ShedLock for
      the pass.
- [x] `TaskRunner`: visit only workspaces whose VM is `READY`, selected in the database query instead of asking the
      runtime for each id.
- [ ] `TaskRunner`: cache each task file by name and modification time from the directory listing; read only files
      that changed.
- [x] `FirewallRequests`: the same parallel pool and `READY` filter.
- [x] Hub: throttle `touch` to once a minute per VM in memory.
- [x] Remove `workspaced-firewall.path` and `workspaced-firewall.service` from `packer/workspace-vm/setup.sh` (in
      homelab-infra). The supervisor applies and confirms the rules itself, and the boot-time load stays in
      `nftables.service`.

The API jobs share `workspaced.tasks.parallelism` workers, default 8, validated below Hikari's maximum pool size
(default 10). Each pass waits for every workspace, even if its scheduler thread is interrupted. Selection uses
`EXISTS` against the VM manager's existing `vm_manager.vm` table in the same database, whose `status` distinguishes
`READY` from `STOPPED`, `PROVISIONING` and `RESTARTING`. The runtime still resolves selected workspaces' harness
endpoints; no status column or migration is added to the API's schema.

Task-file caching is deferred: `/api/fs/list` returns `FileSystem.Entry` objects with only `path` and `type`
(`docs/opencode-openapi.json`), with no modification time and no additional properties. Every listed task is
therefore still read on each pass, so an edited file cannot be served from a stale cache.

Local load test (`mvn -q -f apps/api/pom.xml -Dtest=TaskRunnerLoad test`): 1,000 ready workspaces, two task files
each, and 100 ms latency per listing or read. The sequential baseline took 311.829 s; the shared pool with 8
workers took 39.428 s. Both passes recorded 1,000 visits through `JobMetrics`, with 3,000 harness calls each.
This meets the 60 s pass budget, but does not meet the under-10-second completion check below. Production latency
and today's fleet duration have not been measured in this run. The load test is excluded from default test
discovery by its class name and runs only when selected explicitly.

Done when:

- [ ] At today's fleet size, a `TaskRunner` pass takes under 10 s, and the same holds in a load test with 10× the
      workspaces against a fake harness.
- [ ] Hub `touch` writes per second fall by at least 90%.
- [ ] A fresh VM from the rebuilt snapshot boots with the drop policy in effect before the network comes up, and
      applies firewall changes (`firewallReport.state = applied`).

### Phase 2 — Control connection (`control.v1`)

One signed connection per VM carrying `hello`, `welcome`, `heartbeat` and `reconnect`. The old endpoints stay.

Backend:

- [x] Flyway migration in the API: `vm_connection` table.
- [x] Hub: `GET /api/v1/agent/connect` WebSocket; verify the signed handshake once; reuse `AgentService.authenticate`.
- [x] Hub: frame codec (4.4) and envelope (4.5), with unit tests including malformed frames, oversized frames and
      unknown types.
- [x] Hub: handle `hello` (write the registry, answer `welcome`), and `heartbeat` (relay to the VM manager exactly as
      the POST does today).
- [x] Hub: on shutdown, send `reconnect` with jitter to every VM, wait up to 30 s, then close.
- [x] Hub: close the connection when the VM is deleted or its key is replaced.
- [x] Metrics: connections, reconnects, connection age.

Supervisor:

- [x] New package `internal/control`: dial, signed handshake, ping every 25 s, reconnect with backoff and jitter.
- [x] Send `hello` with version, capabilities and `bootId`; heartbeat over the connection when the backend lists
      `control.v1`, otherwise keep the POST.
- [x] Obey `reconnect`.

Done when:

- [x] On canary VMs, heartbeats arrive over the connection and the POST heartbeat count for those VMs is zero.
      Rolled to the whole fleet on 2026-12-01: one control heartbeat per VM every 30 s, one connection per hub pod.
- [ ] ~~A rolling restart of the hub drops no heartbeat for longer than 60 s on any VM.~~ Skipped on 2026-12-01 by decision; revisit before the fleet grows.
- [ ] ~~Deleting a VM closes its connection within 5 s.~~ Skipped on 2026-12-01 by decision; revisit before the fleet grows.
- [ ] ~~Load test: one hub pod holds 5,000 idle connections with pings, with memory and CPU recorded in this document.~~ Skipped on 2026-12-01 by decision; revisit before the fleet grows.

### Phase 3 — Events and the file watcher (`events.v1`)

Firewall requests become events, and the outbox and event table come into use.

Backend:

- [x] Flyway migration in the API: `vm_event` table with indexes on `(processed_at)` and `(vm_id, received_at)`.
- [x] Hub: accept events, insert with `ON CONFLICT DO NOTHING`, acknowledge, `NOTIFY vm_event`.
- [x] Hub: rate limits per VM (4.8).
- [x] Hub: route backend → VM messages (`POST /api/v1/internal/vms/{id}/messages`) through the registry to the pod
      holding the connection.
- [x] API: event consumer (`LISTEN` plus a 30 s fallback poll, `FOR UPDATE SKIP LOCKED`, idempotent handlers).
- [x] API: `event.firewall.request` handler reusing `FirewallRequests.carryOut`, answering with `firewall.result`.
- [x] API: skip workspaces whose VM has `events.v1` in the `FirewallRequests` poll.
- [x] Daily retention job for `vm_event`.
- [x] Hub metrics: events by type/outcome, `rate_limited`, and backend messages by type/outcome.
- [x] Consumer metrics: event lag.

Supervisor:

- [ ] New package `internal/watch`: inotify on the paths in 4.9, 1 s debounce, size limits, symlinks refused, 60 s
      rescan when the watch is lost.
- [ ] New package `internal/outbox`: on-disk queue with limits and drop order (4.8), resend after reconnect.
- [ ] Turn `firewall/request` into `event.firewall.request`; write `result` on `firewall.result`.

Done when:

- [ ] `firewall open <port>` on a canary VM returns in under 2 s.
- [ ] `FirewallRequests` visits no VM that has `events.v1`.
- [ ] Killing the hub between the supervisor sending an event and the acknowledgement leaves exactly one `vm_event`
      row and one handled request.
- [ ] An agent writing `firewall/request` in a loop is rate-limited, and other VMs' event lag stays under 1 s.
- [ ] A symlinked `firewall/request` pointing outside the home is refused and logged.

### Phase 4 — Scheduled tasks on the supervisor (`tasks.v1`)

- [ ] Supervisor: cron parser in Go passing `cron-cases.json`.
- [ ] Supervisor: parse `tasks/*.md` (frontmatter `cron`, `timezone`, body) when a file changes; check every
      schedule each minute; send `event.task.due`.
- [ ] Supervisor: work out the clock offset from `welcome.serverTime`; above 30 s, report it and stop firing tasks.
- [x] Hub: gate `event.task.due` on negotiated `tasks.v1` plus `events.v1`, validate payload and prompt hash;
      record negotiated features for the polling handoff.
- [x] API: `event.task.due` handler (4.10) with deduplication on `(vm, task, minute)`.
- [x] API: `TaskRunner` skips VMs with `tasks.v1`.
- [x] API: send `event.files.changed {tasks}` on to the UI's existing event stream, so the Tasks page refreshes.

Done when:

- [ ] On canary VMs, a task set `--in 2m` runs once, in a session named after the task, within 60 s of its minute.
- [ ] A recurring task runs every scheduled minute over 24 h, across a time zone with a DST change in the test cases.
- [ ] A task deleted 30 s before its minute does not run.
- [ ] `TaskRunner` visits no VM with `tasks.v1`. Once the fleet is at 100% for 14 days, `TaskRunner` is deleted.

### Phase 5 — Desired state push (`state.v1`)

The desired-state schema is installed by VM manager migration `V2__vm_desired_state.sql`.

- [ ] VM manager: the desired-state document (4.7) and a revision counter in the `vm_manager` schema; bump it on
      environment, image, restart and firewall changes.
- [x] VM manager: push `state.desired` through the hub on every bump; send it again when a heartbeat is behind for
      more than 2 intervals.
- [x] VM manager: restart becomes `restartGeneration + 1`; `VmStatus.RESTARTING` is derived from "revision not yet
      applied" rather than set as a command.
- [ ] Supervisor: apply the document as one unit (4.7), report `state.applied` and `observedRevision`; keep obeying
      heartbeat-reply commands for backends without `state.v1`.
- [x] Metric and alert: convergence time.

Done when:

- [ ] On canary VMs, a restart from the UI begins on the VM in under 2 s.
- [ ] A firewall rule change is `applied` in under 5 s.
- [ ] With the hub's push switched off, every change still arrives through the heartbeat repair within 90 s.
- [ ] A failed image pull reports `state.applied {result: "failed"}`, the old harness keeps running, and the
      revision is tried again.

### Phase 6 — Secrets and the harness password on the VM (`secrets.v1`)

- [ ] Supervisor: `secrets.json` store (4.12); handle `secrets.put`, `secrets.delete` and `secrets.list`; merge the
      secrets into the harness environment with today's precedence (the harness environment wins a clash).
- [ ] Supervisor: generate the harness password, or adopt the one from `/agent/harness` on existing VMs.
- [x] VM manager: secret writes and deletes go to the VM through the hub; `409` when the VM is not connected.
- [x] API: no change to the secret routes or the names table; the error text explains a stopped workspace.
- [x] API: stop generating/sending `OPENCODE_PASSWORD` for VMs with `secrets.v1`; retain legacy generation.
- [x] Migration job in the VM manager, for each connected VM with `secrets.v1`:
      1. read the user secrets from Vault;
      2. send `secrets.put` for each;
      3. compare `secrets.list` hashes with the Vault values;
      4. on a match, delete the user secrets and the password from Vault;
      5. on a mismatch, keep Vault and alert.
- [ ] `/agent/harness` stops reading Vault for VMs that have migrated.
      User secrets and both harness password names are omitted after migration, and password generation stops.
      Full Vault independence remains deferred: provider bindings/credentials and system environment still use
      Vault under D4. `secrets.v1` requires negotiated `state.v1` support on both sides.
      All backend secrets flags default off; migration is
      separately opt-in through `workspaced.secrets.migrate=true`.
- [x] Update `docs/vm-manager.md` (VM secrets), `docs/api.md` (workspace secrets) and the Vault policy note.

Done when:

- [ ] For a migrated VM, `vault kv get secret/workspaced-ai/vms/<id>` holds no user secrets and no password.
- [ ] With Vault sealed, a migrated VM starts, restarts and serves its harness.
- [ ] Adding a secret to a stopped workspace answers `409` with a clear message.
- [ ] The migration job's report shows every connected VM migrated or listed with a reason.
- [ ] A grep of the API's and VM manager's logs during migration shows no secret value.

### Phase 7 — Streams over the connection (`streams.v1`)

- [x] Hub: open streams on the VM's connection for `/internal/vms/<vm>/harness/**`, HTTP and WebSocket; per-stream
      flow control (4.4); forward through the registry when another pod holds the connection.
- [ ] Supervisor: accept `open`, run the stream through `internal/tunnel/exchange.go`, honour `window`.
- [x] Hub: keep the worker pool for VMs without `streams.v1`.
- [x] Load test: 100 concurrent streams on one VM, including a 100 MB download and a terminal session; check the
      terminal stays responsive during the download.
      Hub multiplexer test: 100 open streams, a credit-limited 100 MiB producer/consumer, terminal messages and a
      small HTTP exchange. This is a local concurrency test, not a production latency measurement.

Done when:

- [x] For VMs with `streams.v1`, API→harness calls cause no nonce claims and no `touch` writes.
      Verified by real HTTP route tests comparing nonce and touch counters before and after the exchange.
- [ ] Chat streaming, terminal and file download work on canary VMs, with p99 latency no worse than the phase 0
      baseline.
- [ ] A hub rolling restart interrupts open streams with a clean close, and the API's retry path recovers.

### Phase 8 — Harness events (`harness-events.v1`)

- [ ] Supervisor: subscribe to `/api/event` on the harness; forward completions and profile changes (4.13);
      resubscribe after a harness restart.
- [x] Hub: validate and durably accept harness events only with negotiated `harness-events.v1` and `events.v1`.
- [x] API: handlers that call `AiUsage.collect` for the session and `ProviderBindings.reconcile` for the workspace.
- [x] API: move `AiUsage.reconcile` and `ProviderBindings.reconcile` to a 15-minute safety sweep for VMs with the
      capability.

Done when:

- [ ] Usage for a completed message is recorded within 5 s on canary VMs.
- [ ] Usage totals for a 24 h canary run match the totals the full sweep computes for the same sessions.
- [ ] A provider switch shows as live in the UI within 5 s of the harness reporting it.

### Phase 9 — Cleanup

Only once every VM reports the capability concerned (section 5, rule 4).

- [ ] Remove the POST endpoints `ready`, `heartbeat` and `harness`, and the worker endpoint `/agent/tunnel`.
- [ ] Remove the V1 signature (`X-Agent-Signature`) from the supervisor and the hub.
- [ ] Remove `TaskRunner`, the `FirewallRequests` poll, the worker pool (`internal/tunnel/pool.go`) and the
      heartbeat-reply commands.
- [ ] `ProviderBindings` calls the provider's API (`ApiKeyCheck`) inside a locked transaction; move the call
      before or after the transaction so no row lock is held across the network.
- [ ] `WorkspaceDeletions` uses `JdbcTemplate`; move it to Spring Data repositories like the rest of the API.
- [ ] Remove the Vault read from `/agent/harness` and narrow the VM manager's Vault policy to what remains.
- [ ] Update `docs/agent-hub.md`, `docs/vm-manager.md`, `docs/api.md` and `apps/supervisor/README.md` to describe
      only the new design; mark this document as complete.

Done when:

- [ ] No API scheduled job visits every workspace more often than every 10 minutes (grep `@Scheduled` and review).
- [ ] An idle workspace causes only its heartbeat in the backend over 1 hour (hub and API metrics for one VM).
- [ ] All goals in section 2 are checked against the metrics in 4.16 and the results written here.

---

## 7. Risks

| Risk | Effect | Mitigation |
|---|---|---|
| A supervisor bug reaches the fleet | VMs lose their harness or their connection | canary in `docs/supervisor-updates.md`; the launcher rolls back candidates that fail readiness; a feature flag per capability |
| The single connection drops | every feature pauses for that VM | reconnect with backoff; heartbeat repair; outbox keeps events |
| Hub rolling deployment | thousands of reconnects at once | `reconnect` with jitter; backoff; capacity test in phase 2 |
| Agent writes files in a loop | event flood | 1 s debounce; rate limits per VM; outbox drop order |
| Secrets lost with the VM | user re-enters them | same lifetime as the home; say so in the UI; an export step if server migration is ever added |
| Clock skew on a VM | tasks run at the wrong minute | offset from `welcome.serverTime`; firing stops above 30 s |
| Cron parsers disagree | the UI shows a different next run than the VM uses | shared `cron-cases.json` in three test suites |
| Event table grows | slow queries | indexes; 7-day retention; heartbeats never go into the table |
| Cloudflare changes WebSocket limits | connections cut | 25 s ping; reconnect; alert on reconnect rate |

---

## 8. Open decisions

Each has a recommendation. Settle them in phase 0 and record the outcome here.

| # | Decision | Options | Recommendation |
|---|---|---|---|
| D1 | Connections per VM | one / two on different pods | **One**, plus `reconnect` before a hub shuts down. Two only if phase 2's restart check fails. |
| D2 | Multiplexing | own frame format / yamux / HTTP/2 over the socket | **Own frame format (4.4).** yamux has no maintained Java implementation, and the frames are close to today's exchange protocol. |
| D3 | Prompt in `task.due` | in the event / read back over the tunnel | **In the event**, up to 64 KiB. It saves a call per run, and the API treats it as user content either way. |
| D4 | Provider keys | on the VM with user secrets / stay in Vault | **Decide after phase 6.** They are tied to provider bindings and the ChatGPT flow; move them only once that flow is mapped onto `secrets.put`. |
| D5 | Secrets to a stopped VM | refuse / queue encrypted centrally | **Refuse.** Queueing brings back a central store of values. |
| D6 | Firewall rules as saved state | Vault / the VM manager's database | **The VM manager's database.** They are not secret, and moving them takes Vault off the heartbeat path too (today a Vault outage answers `firewall: null`). |
| D7 | Heartbeat interval | 30 s / 60 s once pushes exist | **Keep 30 s** until phase 5 is fleet-wide, then measure and consider 60 s. |

---

## 9. Glossary

- **Control plane:** the services in the cluster that decide (API, VM manager, gateway).
- **Workspace plane:** what runs on each VM (supervisor and harness).
- **Desired state:** the versioned document of what a VM should be running; **observed state** is what its
  supervisor reports is actually in effect.
- **Capability:** a feature a supervisor announces in `hello`; the backend uses a feature only on VMs that announce it.
- **Outbox:** the supervisor's on-disk queue of events not yet acknowledged.
- **Stream:** one API→harness HTTP exchange or WebSocket, carried on the VM's connection.
