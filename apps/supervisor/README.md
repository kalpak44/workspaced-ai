# supervisor

Runs on every workspace VM. It enrolls the VM with agent-hub once, using the single-use token
from cloud-init, then fetches the harness image and environment (`/agent/harness`), runs it as
the `workspaced-harness` container through the system Docker socket, reports `ready` once
`127.0.0.1:4096` answers, and sends a signed `heartbeat` every 30 s carrying the VM's memory from
`/proc/meminfo`, which Hetzner's metrics lack. A heartbeat answering
`RESTARTING` recreates the harness with fresh values; `PROVISIONING` reports `ready` again. A
container is kept only when its configuration hash and immutable image ID match the freshly
pulled image. Every VM start and requested workspace restart fetches the current image reference
from VM manager and pulls it, even when that reference is cached. A moved tag replaces the old
container; an unchanged image reuses its layers. Recovery of a stopped or missing harness follows
the same path. Pulling finishes before the old container is stopped, and a failed pull is retried
without removing that container. The persistent workspace home is mounted unchanged. Requests are
signed with an Ed25519 key that never leaves the
VM; the environment's values are never logged.

Before the first harness start, the supervisor also opens one signed WebSocket to
`{WORKSPACED_AGENT_URL}/agent/connect`. It announces `control.v1`, `events.v1`, `tasks.v1`,
`state.v1` (when desired-state application is configured), `secrets.v1`, `harness-events.v1` (when the
harness subscriber is configured), and `streams.v1` (when the harness proxy is configured), with its
version and boot id,
pings every 25 s (10 s pong timeout), and reconnects with 1 s to 60 s exponential backoff and
jitter. A hub `reconnect` hint adds its minimum delay; replacement connections reconnect normally.
When `welcome.features` includes `control.v1`, it reports immediately and then at the negotiated
interval (30 s), carrying the existing heartbeat report plus harness state and clock offset.
Without `state.v1`, the correlated result uses the same restart and firewall handler as POST replies. If the feature
is absent, the socket closes and signed POST heartbeats continue. A disconnected socket or a
result missing after 10 s also falls back to one POST for that interval; reports are not replayed.
Set `SUPERVISOR_CONTROL=off` in the supervisor process environment and restart it to disable all
control connection dialing. It is enabled by default. Tunnel workers and `/agent/harness` keep
their existing roles. At startup the harness configuration is fetched before hello, retaining
the existing password before migration can remove the backend copy. The first container start
waits at most 10 s for the initial capability decision; failed connections fall back immediately.

When `welcome.features` includes both `secrets.v1` and its prerequisite `state.v1`, the
supervisor accepts `secrets.put`, `secrets.delete` and `secrets.list`. The backend enables
this with `workspaced.features.secrets-v1` (environment `WORKSPACED_FEATURES_SECRETS_V1`),
default false. The supervisor announces `control.v1`, `events.v1`, `tasks.v1`, `state.v1`
and `secrets.v1`; secrets require negotiated state support. Without selection, the legacy environment is used unchanged
and no secret files are read or written.

User secrets live in `${SUPERVISOR_STATE_DIR}/secrets.json` (default
`/var/lib/workspaced/secrets.json`), outside the workspace home. The supervisor runs as root;
the state directory is mode 0700 and secret files are mode 0600, owned by that process.
Writes use a temporary file, file sync, atomic rename and directory sync before ack.
Deletes are idempotent. A list replies once with sorted names and lowercase SHA-256 hashes
of exact UTF-8 values, without values or the managed password. Names follow
`[A-Za-z_][A-Za-z0-9_]{0,99}`; values allow at most 65,536 UTF-8 bytes and no NUL, with at
most 50 user secrets. `OPENCODE_*`, provider credentials and the existing harness-managed
environment names are refused. Provider keys continue to arrive from the backend.

After negotiation, the password is saved before processing secret messages: the existing
`OPENCODE_PASSWORD` (or `OPENCODE_SERVER_PASSWORD`) is adopted, otherwise 32 random bytes
are generated and hex encoded. `${SUPERVISOR_STATE_DIR}/harness-password` persists it
separately from user secrets. A harness restart merges a fresh local snapshot with the
backend environment; backend variables win collisions. If the backend omits its password,
the saved password supplies `OPENCODE_PASSWORD`. The tunnel uses the running container's
password. Secret changes mark the local snapshot as requiring restart and never alter a
running container. The API continues to own the UI's existing `restartRequired` metadata.
A write during startup remains pending after that startup completes. During a reconnect,
local recovery retains the last capability decision until a new welcome replaces it.

Migration must await every `secrets.put` ack and a correlated `secrets.list.result` whose
hashes match Vault before deleting the central password or user secrets, including when
the user-secret list is empty. Hello alone does not prove password persistence. The
supervisor saves the password before enabling secret operations or replying to that list;
a password storage failure closes the connection without a migration success reply.

The supervisor also announces `state.v1`. The backend selects it only when
`workspaced.features.state-v1` (`WORKSPACED_FEATURES_STATE_V1`, default false) is enabled.
When selected, a valid `state.desired` is acknowledged on receipt, then applied by one worker:
pull the image before stopping the old harness, recreate only when the desired image,
environment or restart generation changes, confirm harness health, apply and verify the
firewall, and install task policy. A null firewall leaves the existing rules alone. Task
policy is available through `DesiredTasksEnabled`; firing still requires `tasks.v1`.
Successful application durably replaces the root-only `state-v1.json` snapshot in the state
directory before advancing `observedRevision`. Hello and control heartbeats carry that
revision, and POST heartbeats include it after a document has been applied.

`state.applied` reports success or a sanitized failure separately from the receipt ack. The
report retries with its original identity until acknowledged or superseded by newer state.
Application failures retry with exponential 1–60 s backoff; a failed pull keeps the old
harness running and leaves the observed revision unchanged. Queued documents coalesce to
the highest revision. Older revisions cannot roll back applied state, and a repeated
successful document does not pull, recreate or reload the firewall. After a supervisor
restart, the saved revision is reported immediately; the repeated document confirms health
and reloads the firewall without recreating an unchanged harness. Tunnel credentials are
recovered from that container's Docker configuration. An unexpected exit restarts the
desired harness. Heartbeat-reply commands are ignored on a connection that selected
`state.v1`; connections without it retain the legacy behavior described above.

Until `secrets.v1`, a recreated harness still obtains credentials through `/agent/harness`.
That endpoint mixes secrets and nonsecret variables, so its environment is retained and
the desired environment is overlaid on it. Removing a nonsecret variable from desired
state cannot remove a value still supplied by that endpoint; the backend must also remove
it there until the secret-only interface is available. Desired snapshots contain only the
nonsecret wire document, never the fetched credentials.

When `welcome.features` includes `streams.v1`, the hub can open HTTP and WebSocket exchanges
on this control connection. Backend negotiation requires `workspaced.features.streams-v1`
(`WORKSPACED_FEATURES_STREAMS_V1`), which defaults to false. The same proxy used by workers
pins the target to the local harness, replaces authorization with current local basic auth,
and streams response bodies without buffering the whole response. Stream logs include only
method, path without query, status, and duration. Gateway credentials and hop-by-hop headers
are stripped; redirects return to the caller. WebSocket subprotocols, message types, and
fragmented messages up to 16 MiB are preserved.

Each direction starts with 256 KiB of DATA credit. WINDOW credit is returned after request
bytes are consumed; WebSocket fragments are consumed into a bounded message reassembler.
Control frames take priority, and ready streams send one DATA frame at a time. At most 128
streams run concurrently, each with a 30-minute lifetime. Excess opens receive CLOSE 2 with
status 503; invalid operations, timeouts, and credit violations receive CLOSE 3, 4, and 5.
HTTP CLOSE 0 ends one direction; cancellation and transport disconnect stop the harness call.
Stream IDs are tracked without reuse; the connection rotates after 65,536 distinct opens to
bound this history. Worker sockets remain available for fallback; without negotiated
`streams.v1`, their existing exchange path is unchanged.

When `welcome.features` also includes `events.v1`, the supervisor watches the fixed file
interface under `/home/workspace/.config/workspaced` (`SUPERVISOR_HOME_ROOT` overrides the
home). Linux uses inotify; a lost watch or exhausted watch limit triggers a 60 s rescan and
reattachment. Other operating systems use polling. Changes settle for 1 s before admission.
Task files (`tasks/*.md`, at most 64 KiB), instructions (`instructions/*.md`), services
(`services/*.sh`) and `.env` produce `event.files.changed` refresh hints without file contents.
This phase does not schedule tasks or announce `tasks.v1`.

A new or changed `firewall/request` (at most 1 KiB of UTF-8 text) produces
`event.firewall.request`. `firewall/request.id` stores the file fingerprint, stable request
ULID and original envelope so reconnects and restarts reuse the request identity. A matching
`firewall.result` atomically writes `firewall/result`, mode 0644, uid/gid 1000, before ack.
A completion receipt in `firewall/result.id` makes duplicate results harmless after the tool
consumes the result. Stale results are refused. Linux file operations pin every directory and
use `lstat` plus `O_NOFOLLOW`; symlinks, nonregular files and oversized inputs are refused
with sanitized logs. The harness tools retain their existing request/result interface.

Events are persisted before sending in `${SUPERVISOR_STATE_DIR}/outbox` (default
`/var/lib/workspaced/outbox`), with root-only directories and 0600 files. The queue holds at
most 1,000 encoded envelopes or 1 MiB, deleting an event only after correlated ack or explicit
capacity eviction of a replaceable event. On overflow, the oldest file refresh goes first,
then service/profile status; admitted task and firewall events are retained and further
admission fails visibly when no replaceable event remains. Reconnects replay identical
envelopes. Missing acks retry after 10 s with exponential 1–60 s jittered backoff;
`rate_limited.retryAfterMs` is a minimum delay and remains in effect across reconnects.
Terminal refusals remain on disk and are logged without content, with retries suppressed
for that connection. Without negotiated `events.v1`, no watcher, outbox or firewall-result
writes start, and backend polling continues.

When `welcome.features` includes both `events.v1` and `harness-events.v1`, the supervisor
subscribes to the local harness's `/api/event` using basic auth. It reconnects after a drop
or harness restart with 1–60 s exponential backoff, rereading the running harness's password.
Streams rotate after 5 minutes to bound silent reads; each SSE event is limited to 1 MiB.
Native `session.step.ended` events produce `event.harness.completion` with only `sessionId`
and `messageId`. Message content, usage numbers, and all other stream events are discarded.
The last 4,096 completed message identifiers are deduplicated across control reconnects in
the supervisor process. An admission failure retains the current completion for retry.

After the existing container identity and managed profile readiness checks succeed, the
verified binding revision and configured provider produce `event.harness.profile` with
`live:true`. This uses the supervisor's readiness proof because the native stream has no
managed binding revision event; a provider switch is observed within 1 s of readiness.
The `openai-chatgpt` provider name is preserved, although readiness checks its underlying
`openai` profile. Both event types use the acknowledged outbox; completions are protected
from capacity eviction. Queued harness events remain on disk when the capability is absent.
Without negotiation, no harness subscription or profile event starts. The backend flag is
`workspaced.features.harness-events-v1` (`WORKSPACED_FEATURES_HARNESS_EVENTS_V1`), off by default.
The harness stream is volatile and misses events while disconnected, so backend safety
sweeps remain necessary.

The release is selected by VM manager's `WORKSPACED_HARNESS_IMAGE`, keeping it coordinated with the
deployed API. A pinned release moves forward when that deployment updates the reference; `:latest`
is checked against the registry on each start/restart too. A bootstrapped supervisor also checks independently pinned native supervisor metadata at startup
and workspace restart. The stable host launcher verifies checksums and rolls back candidates
that fail readiness. See [supervisor updates](../../docs/supervisor-updates.md) for release trust,
canary settings, one-time bootstrap, alerts and recovery.

Once the harness first reports ready, the supervisor also keeps a pool of signed WebSocket
workers open to `{WORKSPACED_AGENT_URL}/agent/tunnel`, since the VM accepts no inbound
connection: 4 idle (`SUPERVISOR_TUNNEL_IDLE`, 0 turns it off) and at most 64 in all
(`SUPERVISOR_TUNNEL_MAX`), pinged every 25 s and redialled with 1 s to 60 s backoff. Each worker
carries one HTTP request or WebSocket from the API to the harness (`SUPERVISOR_HARNESS_URL`,
default `http://127.0.0.1:4096`) and is replaced the moment it is taken. Response bodies go out
one frame per read, so the event stream is not buffered. The hub's `Authorization` is replaced by
basic auth with the running harness's `OPENCODE_PASSWORD` (or `OPENCODE_SERVER_PASSWORD`), so the
password never leaves the VM; only method, path without query, status and duration are logged.

Files:

- `/etc/workspaced/agent.env` (`SUPERVISOR_CONFIG`) — `WORKSPACED_VM_ID`, `WORKSPACED_AGENT_URL`,
  `WORKSPACED_ENROLLMENT_TOKEN`. The token line is removed once enrollment succeeds.
- `/var/lib/workspaced` (`SUPERVISOR_STATE_DIR`) — `agent.key` (Ed25519 seed, 0600) and the
  `enrolled` marker that makes a restart skip enrollment; `state-v1.json` (0600) records
  the last successfully applied nonsecret desired document and revision.
- `/var/run/docker.sock` (`SUPERVISOR_DOCKER_SOCKET`) — the system Docker daemon that runs the
  harness. The harness itself only gets the rootless socket `/run/workspace-docker/docker.sock`.

On bootstrapped VMs, systemd runs `/usr/local/lib/workspaced/supervisor-launcher --launch`.
The launcher and native worker need the host Docker socket and keep the existing state files.
Legacy VMs use the Docker unit until the controlled bootstrap replaces it. The Docker image
also carries `/bootstrap.sh` for pinned Packer image builds.

Test with `go test -race ./...`; build with `docker build --build-arg VERSION=<full-sha> .`.
