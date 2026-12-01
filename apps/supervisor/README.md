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

After the first ready report, the supervisor also opens one signed WebSocket to
`{WORKSPACED_AGENT_URL}/agent/connect`. It announces `control.v1` with its version and boot id,
pings every 25 s (10 s pong timeout), and reconnects with 1 s to 60 s exponential backoff and
jitter. A hub `reconnect` hint adds its minimum delay; replacement connections reconnect normally.
When `welcome.features` includes `control.v1`, it reports immediately and then at the negotiated
interval (30 s), carrying the existing heartbeat report plus harness state and clock offset.
The correlated result uses the same restart and firewall handler as POST replies. If the feature
is absent, the socket closes and signed POST heartbeats continue. A disconnected socket or a
result missing after 10 s also falls back to one POST for that interval; reports are not replayed.
Set `SUPERVISOR_CONTROL=off` in the supervisor process environment and restart it to disable all
control connection dialing. It is enabled by default. Tunnel workers and `/agent/harness` keep
their existing roles.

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
  `enrolled` marker that makes a restart skip enrollment.
- `/var/run/docker.sock` (`SUPERVISOR_DOCKER_SOCKET`) — the system Docker daemon that runs the
  harness. The harness itself only gets the rootless socket `/run/workspace-docker/docker.sock`.

On bootstrapped VMs, systemd runs `/usr/local/lib/workspaced/supervisor-launcher --launch`.
The launcher and native worker need the host Docker socket and keep the existing state files.
Legacy VMs use the Docker unit until the controlled bootstrap replaces it. The Docker image
also carries `/bootstrap.sh` for pinned Packer image builds.

Test with `go test -race ./...`; build with `docker build --build-arg VERSION=<full-sha> .`.
