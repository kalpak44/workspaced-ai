# Agent protocol

This is the reference for the proposed control connection between the Go supervisor and the Java agent hub
(gateway). It describes the target protocol; the existing signed POST routes and single-exchange tunnel workers
remain in use until their replacement capabilities are enabled. Nothing in this document activates a feature.

The VM manager owns infrastructure policy and desired state. The API owns permissions, billing and session creation.
The gateway authenticates, routes streams and durably accepts events. Reports from a supervisor are information,
never permission to perform an operation on another VM or spend money.

## Status and decisions

The recommendations below are **Proposed**, pending human confirmation. Details marked **Wire proposal** fill gaps
in the design so independent implementations can agree on bytes; they also need review before implementation.

| Decision | Proposal |
|---|---|
| Proposed (D1) | One connection per VM. Drain with `reconnect`; consider two connections only if rolling-restart checks fail. |
| Proposed (D2) | The binary frame format below, rather than yamux or HTTP/2 over WebSocket. |
| Proposed (D3) | Include the prompt in `event.task.due`, at most 65,536 UTF-8 bytes before JSON escaping. |
| Proposed (D4) | Defer moving provider keys until after phase 6 and mapping provider bindings and ChatGPT onto `secrets.put`. Keep their current storage until then. |
| Proposed (D5) | Refuse secret writes to disconnected or stopped VMs; never queue secret values centrally. |
| Proposed (D6) | Store firewall rules in the VM manager's database. They are policy, not secrets. |
| Proposed (D7) | Heartbeats every 30 seconds. Consider 60 only after desired-state push is deployed fleet-wide and measured. |

## Connection and identity

The supervisor dials `wss://agent.workspaced.online/api/v1/agent/connect` using an HTTP `GET` WebSocket upgrade.
It accepts no inbound connection. TLS certificate verification is required. There is no query string, body or
WebSocket subprotocol. **Wire proposal:** disable WebSocket compression; one completed binary WebSocket message
contains exactly one protocol frame. WebSocket fragmentation is allowed; parse only after reassembly within limits.
Text messages are a connection protocol error. WebSocket ping, pong and close are transport frames, outside this codec.

A VM first enrolls using the existing `POST /api/v1/agent/enroll` with JSON fields `vmId` (UUID string), `token`
(one-time base64url token without padding), and `publicKey` (standard padded base64 of the raw 32-byte Ed25519 public
key). Success is `204`. Malformed keys get `400`, refused tokens `401`, already enrolled VMs `409`. Enrollment and
key revocation remain backend operations; a connection cannot enroll or change its own identity.

Every upgrade attempt carries these headers:

| Header | Required value |
|---|---|
| `X-Agent-Vm` | The enrolled VM's UUID string. This is the identity of every message and stream on the connection. |
| `X-Agent-Timestamp` | ASCII decimal Unix seconds, 1–12 digits, within 60 seconds of the gateway clock, inclusive. |
| `X-Agent-Signature-V2` | `<nonce>:<signature>` as defined below. |

The nonce is fresh for each attempt, has at least 128 bits of cryptographic randomness, and matches
`[A-Za-z0-9_-]{26,64}`. The signature is standard padded base64 of the 64-byte Ed25519 signature over the UTF-8 bytes
of this string, with literal LF bytes (`0a`) between lines and **no final LF**:

```text
GET
/api/v1/agent/connect
<exact X-Agent-Timestamp header>
e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
<nonce>
```

The fourth line is lowercase hexadecimal SHA-256 of the empty body. In the general V2 scheme, the first two lines
are the method and escaped path as sent, including `/api/v1`, excluding any query. The VM id selects the public key;
it is not another signed line. The hub requires V2 and never falls back to `X-Agent-Signature`.

The gateway verifies syntax, enrollment, clock window and signature, then atomically claims `(vmId, nonce)` in
PostgreSQL. A used nonce is refused across all gateway instances. The claim commits independently of subsequent
work and expires at signed timestamp plus the allowed skew; cleanup retains another minute of margin. Check the
clock window again after claiming, since a blocked insert must not revive an expired request. Database failure
fails closed. Malformed, stale, replayed or invalid authentication gets HTTP `401` before upgrading. An accepted
upgrade gets `101`. Each reconnect needs a new nonce and signature. Frames need no further signatures or nonce claims.

**Wire proposal:** `hello` must arrive within 10 seconds after upgrading; `welcome` must arrive within 10 seconds
of sending `hello`. No other application message or stream may precede the negotiation. Timeout closes with `1008`.
The gateway closes an established connection on VM deletion or key revocation (`1008`). It maintains at most one
active connection per VM; a newly authenticated connection replaces an older one (close the older connection with
`1008`), and registry cleanup must only remove the entry for the closing connection, never its replacement.

The supervisor sends a WebSocket ping every 25 seconds; the gateway responds with a pong. **Wire proposal:** a pong
not received within 10 seconds means the connection is dead. Reconnect delay is exponential: base
`min(60 s, 1 s * 2^attempt)`, with uniform jitter from 0.8 to 1.2 times that base, capped at 60 seconds. Reset attempts
after a successful negotiation. A `reconnect.afterMs` is a minimum delay for that reconnect, in addition to jitter.
During a drain the gateway sends `reconnect`, waits up to 30 seconds, then closes with `1001`.

The owning pod records `vm_connection(vm_id, pod, connected_at, supervisor_version, capabilities)` and removes its
entry on disconnect. Other pods forward directly to it, retaining the existing `X-Agent-Hub-Forwarded` loop guard.
The registry is routing metadata, not authority to act on a VM. Last seen is written at most once per minute per VM,
throttled in memory; stream opens and data frames perform no database writes.

## Frame encoding

Proposed (D2): every binary WebSocket message consists of a 5-byte header and its payload. There is no length prefix,
padding, terminator or checksum; the WebSocket message boundary gives the length. Multi-byte integers are unsigned,
network byte order. JSON is UTF-8 without a BOM.

| Offset | Width | Field |
|---|---|---|
| 0 | 1 byte | Type: `0` CONTROL, `1` OPEN, `2` DATA, `3` CLOSE, `4` WINDOW. |
| 1 | 4 bytes | Stream id: big-endian uint32. Zero is reserved for CONTROL. |
| 5 | Remaining bytes | Type-specific payload. |

| Type | Stream | Payload | Direction |
|---|---|---|---|
| CONTROL | 0 only | One JSON envelope. | Either. |
| OPEN | Nonzero | One JSON request or response head below. | Gateway request, supervisor response. |
| DATA | Nonzero | HTTP body bytes or WebSocket data encoding below; at most 32,768 bytes. | Either. |
| CLOSE | Nonzero | JSON `{"code":0,"reason":""}`; optional `status` for an opening failure. | Either. |
| WINDOW | Nonzero | Exactly four bytes: positive uint32 of additional receive credit. | Either. |

Gateway stream ids are even, beginning at 2; odd ids are reserved for future supervisor-initiated streams and are
not legal to open in v1. Ids are unique for the connection and are never reused. Reconnect before exhausting uint32.
An OPEN response uses the request's stream id. Different streams may interleave, preserving order within each.

**Wire proposal:** CONTROL payloads are at most 524,288 bytes, OPEN payloads at most 65,536 bytes, and CLOSE payloads
at most 1,024 bytes. These limits include JSON escaping and envelope overhead. The CONTROL limit accommodates a
65,536-byte prompt consisting entirely of characters needing six-byte JSON escapes. Limit reassembly before
allocating more memory. The largest completed message is 524,293 bytes including its header.

Examples (hexadecimal; text after `|` denotes the actual UTF-8 bytes, not a delimiter):

```text
00 00 00 00 00 | {"v":1,"id":"01KBDYKGM00000000000000001","type":"ack",...}
02 00 00 00 02 68 69            DATA on stream 2, HTTP body "hi"
04 00 00 00 02 00 00 80 00      WINDOW on stream 2, 32768 additional bytes
03 00 00 00 02 | {"code":0,"reason":""}
```

### Stream heads and lifecycle

The following response encoding and HTTP half-close semantics are **Wire proposals**; the plan supplies only the
request head. They preserve the existing tunnel's response status, headers, streaming and WebSocket message types.
They require a codec around the current proxy, not sending the old text frames verbatim.

| OPEN field | Type | Request | Response |
|---|---|---|---|
| `kind` | `"http"` or `"ws"` | Required. | Required; must equal request. |
| `method` | String, HTTP token | Required; `GET` for `ws`. | Absent. |
| `path` | String, origin-form escaped path and optional query | Required, beginning `/`; no fragment or authority. | Absent. |
| `headers` | Object of header name to array of strings | Required, may be `{}`. | Required for HTTP; absent for WS. |
| `status` | Integer, 200–599 | Absent. | Required for HTTP final response. No interim responses in v1. |
| `protocol` | String | Absent. | Required for WS; chosen subprotocol, `""` for none. |

```json
{"kind":"http","method":"POST","path":"/api/session","headers":{"Content-Type":["application/json"]}}
```

```json
{"kind":"http","status":200,"headers":{"Content-Type":["application/json"]}}
```

The gateway sends OPEN, zero or more DATA frames, then CLOSE with code 0 to end its HTTP request body. This closes
only that direction. The supervisor may answer before consuming the whole request. It sends its OPEN response,
zero or more DATA frames as the harness writes them, then CLOSE code 0 to end the response. Both halves closed
releases the stream. Empty bodies still send CLOSE. No HTTP trailers are supported. A nonzero CLOSE aborts both
halves; an HTTP error status in a successful response head is an ordinary harness response, not a tunnel failure.

For `ws`, the supervisor dials the local harness and sends OPEN response before relaying messages. The request's
`Sec-WebSocket-Protocol` header lists offers; `protocol` must be one offered value or empty. Handshake refusal sends
CLOSE with code 2 and optional `status` (400–599), allowing the gateway to return that status before upgrading the
API's socket. Successful relayed WebSocket messages use DATA with this inner layout:

| DATA payload offset | Width | Meaning |
|---|---|---|
| 0 | 1 byte | Opcode: `1` text, `2` binary. |
| 1 | 1 byte | Flags: bit 0 is end of message; all other bits zero. |
| 2 | Remaining bytes | Message fragment, at most 32,766 bytes. |

Every fragment repeats the opcode; fragments of one message may interleave with other streams, never with another
message on the same stream and direction. An empty message has only opcode and end flag. Reassemble before handing
to a WebSocket implementation; text must be valid UTF-8 across the whole message. The maximum relayed message is
16 MiB. Ping and pong of the inner socket are handled locally. A WS CLOSE ends both directions and conveys an
RFC 6455 close code and reason, with the reserved codes 1005, 1006 and 1015 never transmitted.

| CLOSE `code` | Meaning |
|---|---|
| `0` | HTTP sender's body finished; half-close. |
| `1` | Caller cancelled the stream. |
| `2` | Harness could not be reached or the stream failed upstream. |
| `3` | Invalid stream operation or payload. |
| `4` | Stream timed out. |
| `5` | Flow-control violation. |
| `1000–1003`, `1007–1011`, `3000–4999` | Relayed WS close status; closes both directions. |

`code` is a required integer; `reason` a required UTF-8 string of at most 123 bytes, with no request contents or
credentials. `status` is optional and used only on code 2 before a response head. A late WINDOW or CLOSE for an
already closed stream is ignored, to tolerate in-flight completion; DATA after closing its sending half is invalid.
An unopened stream receives CLOSE code 3. Duplicate OPEN is a stream error. Unknown frame types, CONTROL on a
nonzero stream, stream frames on zero, or frames shorter than the header are connection errors (`1002`). Oversized
messages close with `1009`. No stream survives a transport disconnect; callers decide whether retry is safe.

The supervisor pins every target to `127.0.0.1:4096`, even when a path looks like a URL. It strips incoming
`Authorization`, gateway tokens, Host, hop-by-hop and `Proxy-*` headers and headers named by Connection. It sets
local basic authentication as user `opencode` using the locally stored harness password. WS handshake headers are
recomputed, preserving offered subprotocols. Responses drop hop-by-hop headers too. Do not follow redirects on the
VM; return them to the caller. Never log queries, bodies, prompts, secret values or authentication headers.

### Flow control

Each stream starts with 262,144 bytes of credit **in each direction**, including for HTTP requests before their
response head. Only DATA payload bytes consume credit, including the two inner WS bytes. OPEN, CLOSE, WINDOW and
CONTROL consume none. WINDOW adds credit to the peer's sending balance; credit is returned only after bytes have
been consumed downstream. Zero WINDOW or credit overflow beyond uint32 is a stream error (code 5).

For WebSocket messages, consuming a fragment into the bounded 16 MiB reassembler counts as consumption. Return
credit for those fragments before the complete message arrives, so messages larger than the initial window can finish.

A sender must wait when DATA exceeds remaining credit; it must not block processing CONTROL, WINDOW, or other
streams while waiting. A receiver must not buffer more than its advertised credit. A receiver grants credit at
least when half the initial window has been consumed. **Wire proposal:** prioritize control frames and schedule
ready streams fairly, one DATA frame at a time. Never hold a connection-wide write lock while awaiting credit.

## Envelope

Every CONTROL payload is exactly one JSON object. No arrays, trailing bytes, duplicate object keys, NaN or Infinity.
Unless a field is explicitly optional, it is required. Optional fields may be absent; `null` is allowed only where
specified. Unknown object fields are ignored for additive evolution. Arrays and objects may be empty where stated.

| Field | Type | Meaning |
|---|---|---|
| `v` | Integer | `1`. Changes only for breaking changes to the envelope. |
| `id` | String | ULID, 26 uppercase Crockford base32 characters, first character `0–7`; unique per logical message. |
| `type` | String | Case-sensitive message name from the catalogue. |
| `ts` | String | RFC 3339 UTC instant ending `Z`, up to nanosecond precision; sender's creation time. |
| `re` | ULID string or null | Message being answered. Required on wire; null for unsolicited messages. |
| `payload` | Object | Fields for that message type; `{}` when empty. |

ULIDs use 48 bits of Unix millisecond time and 80 bits of cryptographic randomness. Retries reuse the entire
original envelope, including `id` and `ts`. Replies have their own fresh id; `re` is the original id. Correlate on
`re`, never timestamps or ordering. Immediate replies (`welcome`, `heartbeat.result`, `secrets.list.result`, `ack`,
`error`) are not acknowledged. `state.applied` is an application report requiring its own ack even when `re` names the desired-state
message. Unknown `type` gets a correlated `error` with `unknown_type` and is otherwise ignored. Do not respond to an
unknown/invalid `ack` or `error` with
another error, avoiding reply loops. Unsupported `v` gets `unsupported_version` if a valid id is available, then
closes with `1002`. Invalid JSON or an envelope with no usable id closes with `1007`.

```json
{
  "v": 1,
  "id": "01KBDYKGM00000000000000001",
  "type": "event.task.due",
  "ts": "2026-12-01T09:00:00Z",
  "re": null,
  "payload": {
    "task": "daily-summary",
    "minute": "2026-12-01T09:00:00Z",
    "prompt": "Summarize yesterday's changes.",
    "sha256": "a3b9976108ba7c19a4c02c8542b78a995be50820be9f13572ca1da980c5b27ea"
  }
}
```

The hash in an actual task event must be computed from the exact source task file bytes; the illustrative hash
above shows the encoding only. All SHA-256 fields below are 64 lowercase hexadecimal characters. Numeric revisions,
generations and byte counts are JSON integers from 0 through 9,007,199,254,740,991, never floating point or strings.

## Capabilities and negotiation

The supervisor's first envelope is `hello` with `re:null`. The gateway answers `welcome` with `re:hello.id`.
Capabilities are exact strings; unknown capabilities are ignored. `welcome.features` is the intersection of announced
capabilities, gateway support, backend support and enabled feature flags (`workspaced.features.<capability>`, off by
default; `control.v1` uses `workspaced.features.control-v1`, env `WORKSPACED_FEATURES_CONTROL_V1`; `events.v1` uses
`workspaced.features.events-v1`, env `WORKSPACED_FEATURES_EVENTS_V1`; `harness-events.v1` uses
`workspaced.features.harness-events-v1`, env `WORKSPACED_FEATURES_HARNESS_EVENTS_V1`; `secrets.v1` uses
`workspaced.features.secrets-v1`, env `WORKSPACED_FEATURES_SECRETS_V1`). A VM uses a
feature only after the backend lists it. Features remain fixed for that connection.

| Capability | Requires | Messages or frames enabled |
|---|---|---|
| `control.v1` | None | `hello`, `welcome`, `heartbeat`, `heartbeat.result`, `reconnect`, `ack`, `error`. |
| `events.v1` | `control.v1` | `event.firewall.request`, `event.files.changed`, `event.services.status`, `firewall.result`. |
| `tasks.v1` | `events.v1` | `event.task.due`; suppress the legacy task poll only for this feature. |
| `state.v1` | `control.v1` | `state.desired`, `state.applied`. |
| `secrets.v1` | `state.v1` | `secrets.put`, `secrets.delete`, `secrets.list`, `secrets.list.result`. |
| `streams.v1` | `control.v1` | OPEN, DATA, CLOSE, WINDOW; otherwise retain worker sockets. |
| `harness-events.v1` | `events.v1` | `event.harness.completion`, `event.harness.profile`. |

These dependency rules are a **Wire proposal**. A feature with unmet dependencies must not be selected. A message
whose feature was not selected gets `capability_required`. `control.v1` must be announced; if not selected, close
the new connection and use legacy signed POSTs. Unselected features use their legacy paths independently: no
streams feature means keep tunnel workers; no events feature means backend firewall polling; no tasks feature means
backend scheduling; no state feature means heartbeat-reply commands; no secrets feature means `/agent/harness`.
Avoid emitting both a new event and the legacy action for the same negotiated feature.

## Supervisor to backend messages

All rows list payload fields. `?` means optional; every other field is required. An optional field is not nullable
unless its type says so. `re` is null except for explicit replies. An acknowledged message gets `ack` with
`re:message.id`, or `error` with the same correlation.

| Type | Payload fields and types | Delivery and meaning |
|---|---|---|
| `hello` | `supervisorVersion:string`, `capabilities:string[]`, `observedRevision:integer`, `bootId:string` | First message on every connection; reply is `welcome`, not a separate ack. Version is the release identifier; bootId is the Linux boot UUID and stays unchanged across reconnects in that boot. Revision 0 means no document applied. |
| `heartbeat` | `observedRevision:integer`, `harness:object`, `memory?:object|null`, `firewallReport?:object|null`, `supervisor?:object|null`, `clockOffsetMs:integer` | Every negotiated interval; no ack, persistence or replay. Next heartbeat replaces it. Report immediately after welcome, then every 30 seconds under Proposed (D7). |
| `state.applied` | `revision:integer`, `result:"ok"|"failed"`, `detail?:string` | Acknowledged. Sent after applying a desired document, or failing it; detail is a sanitized diagnostic, at most 1,024 UTF-8 bytes. Receipt acknowledgement is distinct from successful application. |
| `event.task.due` | `task:string`, `minute:UTC instant`, `prompt:string`, `sha256:string` | Acknowledged, durable outbox. Task is the filename without `.md`, matching `[A-Za-z0-9][A-Za-z0-9_-]{0,62}`. Minute has zero seconds and fractional seconds. Prompt is user content, at most 65,536 UTF-8 bytes (Proposed D3); hash covers exact task file bytes, including frontmatter. |
| `event.firewall.request` | `requestId:string`, `text:string` | Acknowledged, durable outbox. requestId is a ULID per logical request and stays stable on retry. Text is the request file, at most 1,024 UTF-8 bytes; the API parses it and rechecks opt-in and policy. |
| `event.files.changed` | `area:"tasks"|"instructions"|"services"|"variables"` | Acknowledged, may be coalesced by area before assigning an id; asks the UI to refresh. Never includes file contents. |
| `event.harness.completion` | `sessionId:string`, `messageId:string` | Acknowledged, durable outbox. Harness identifiers, each 1–100 Unicode characters, excluding NUL. Only completed assistant messages; backend reads usage itself. |
| `event.harness.profile` | `revision:integer`, `provider:string`, `live:boolean` | Acknowledged. Reports managed provider-profile readiness, not permission to activate it. Revision belongs to the provider binding, not the desired document. Provider is a runtime profile id matching `[A-Za-z0-9][A-Za-z0-9_-]{0,99}`, such as `openrouter`, `deepseek`, `openai` or `openai-chatgpt`. The API reads readiness itself; this event is only a reconciliation hint, including when `live:false`. |
| `event.services.status` | `name:string`, `state:"running"|"exited"|"stopped"`, `since:UTC instant` | Acknowledged. Service filename without `.sh`, using the task-name grammar; since is when this state began. |
| `secrets.list.result` | `names:object[]`, each `{name:string,sha256:string}` | Reply with `re:secrets.list.id`, no ack. Lowercase hexadecimal SHA-256 of each stored value's exact UTF-8 bytes; never the value. Sorted by name; at most 50 user secrets. |
| `ack` | `{}` | Reply only; no ack of an ack. |
| `error` | `code:string`, `message:string`, `retryAfterMs?:integer` | Reply only; error handling below applies in both directions. |

### Heartbeat objects

| Object | Fields |
|---|---|
| `harness` | `running:boolean`, `healthy:boolean`, `imageId:string|null`, all required. imageId is the immutable local image id; null if none is known. A stopped harness is not healthy. |
| `memory` | `totalBytes:integer`, `availableBytes:integer`, both required when present. Total must be positive, available between zero and total. Omit or send null when unavailable. |
| `firewallReport` | `state:"applied"|"failed"`, `rules:FirewallRule[]`, both required when present. These are the rules read back from the kernel; failures never count as confirmation. Omit or send null when unavailable. |
| `supervisor` | `installed:string`, `desired:string`, `state:string`, `time:UTC instant`, `failure?:string`. These match existing update status fields. The state vocabulary below is fixed for v1. |

Supervisor update states are `paused`, `current`, `failed`, `rolled_back`, `staged` and `checking`. Installed and
desired may be empty when unknown; failure is a sanitized diagnostic, never downloaded
contents. **Wire proposal:** unknown future states may be displayed as unknown, without rejecting the heartbeat.

`clockOffsetMs` is signed, in milliseconds: server time minus supervisor time, estimated from `welcome.serverTime`
and elapsed time. It may be negative; its range is the signed JSON-safe integer range. If its absolute value exceeds
30,000, suspend task firing until corrected and keep reporting it. No missed minutes are made up. The supervisor
uses the shared cron fixture contract: minute precision, Vixie day-field OR when both are restricted (leading
wildcards retain intersection semantics), skip nonexistent local times, run repeated local minutes only at their
first occurrence.

## Backend to supervisor messages

| Type | Payload fields and types | Delivery and meaning |
|---|---|---|
| `welcome` | `serverTime:UTC instant`, `heartbeatSeconds:integer`, `features:string[]` | Reply to hello; no ack. ServerTime is stamped immediately before sending. heartbeatSeconds is 30 under Proposed (D7); positive integer seconds. |
| `heartbeat.result` | `status:string|null`, `firewall:FirewallRule[]|null` | Reply with `re:heartbeat.id`, no ack; sent only when `state.v1` is not negotiated. Status has today's heartbeat meanings (`READY`, `RESTARTING`, `PROVISIONING`); null means unavailable. Firewall contains the inbound rules to apply; null leaves existing rules in place. Preserves legacy heartbeat-reply commands until desired-state push is negotiated. |
| `state.desired` | Desired-state document below | Acknowledged. Send after each hello when `state.v1` is selected, and whenever the document changes. `re:null`; `state.applied` reports the eventual result separately. |
| `firewall.result` | `requestId:string`, `text:string` | Acknowledged only after atomically writing `~/.config/workspaced/firewall/result`. Correlates by requestId; `re:null`. Send success only after `state.applied` confirms the revision containing the requested rules. |
| `secrets.put` | `name:string`, `value:string` | Acknowledged only after durable local storage; never log the value or envelope. Idempotently set this value. Change reaches the harness on its next restart. |
| `secrets.delete` | `name:string` | Acknowledged after durable deletion; already absent is success. |
| `secrets.list` | `{}` | Reply is `secrets.list.result`; no separate ack. Only for migration verification, not UI listing. |
| `reconnect` | `afterMs:integer` | Unacknowledged drain hint; close and reconnect after at least this nonnegative delay. **Wire proposal:** maximum 60,000 ms. |
| `ack` | `{}` | Reply to acknowledged supervisor messages. |
| `error` | `code:string`, `message:string`, `retryAfterMs?:integer` | Reply to refused supervisor messages. |

**Wire proposal:** `firewall.result.requestId` repeats the request's ULID. Firewall result text is at most
65,536 UTF-8 bytes. Secret names match
`[A-Za-z_][A-Za-z0-9_]{0,99}`. User secret values are strings of at most 65,536 UTF-8 bytes; no NUL bytes. A VM holds
at most 50 user secrets; provider keys and the harness password remain managed separately under Proposed (D4).
Existing reserved environment names and `OPENCODE_*` names cannot be overwritten by user-secret operations.
Backend validation remains authoritative; the supervisor also validates before writing.

Secrets are stored root-only in `/var/lib/workspaced/secrets.json` (0600), outside the workspace home. A successful
ack requires atomic replacement and durable persistence. No secret values enter desired state, event tables,
metrics or logs. API-facing writes to a stopped/disconnected VM return `409` and “start the workspace first” under
Proposed (D5). An uncertain connected write returns a retryable failure, not a claim that storage succeeded; a retry
sets the same value again. There is no durable central queue of secret values.

The supervisor generates and stores its harness password locally. Existing VMs adopt the password already obtained
from `/agent/harness` (`OPENCODE_PASSWORD`, or the legacy `OPENCODE_SERVER_PASSWORD`). Before accepting any
secret operation, including an empty migration list, the supervisor must durably persist that password. After
migration the backend omits both password names and user secrets; provider credentials remain on their existing
path under D4. Until secrets migration is enabled, system secrets still arrive through that route. Merge
local secrets into the harness environment on restart; desired harness environment wins a name clash.

Example correlated acknowledgement:

```json
{"v":1,"id":"01KBDYKGM00000000000000002","type":"ack","ts":"2026-12-01T09:00:00Z","re":"01KBDYKGM00000000000000001","payload":{}}
```

## Desired-state document

The document is a complete snapshot, not a patch. The VM manager owns a monotonically increasing revision per VM;
the API requests changes through its API. Firewall state lives in its database under Proposed (D6).

| Field | Type | Required | Meaning |
|---|---|---|---|
| `revision` | Positive integer | Yes | Version of this full document; zero is reserved for no observed state. |
| `harness` | Object | Yes | Harness configuration below. |
| `harness.image` | Nonempty string | Yes | Image reference, preferably digest-pinned. Pull before stopping the old harness. |
| `harness.environment` | Object of string to string | Yes | Complete nonsecret environment. Names follow the environment-name grammar; no secret values. |
| `harness.restartGeneration` | Nonnegative integer | Yes | Increment to request recreation even if image/environment are unchanged. |
| `firewall` | Object or null | Yes | Null leaves applied rules alone. Object replaces all rules. |
| `firewall.rules` | `FirewallRule[]` | If object | Empty closes all inbound ports. At most 50 rules. |
| `tasks` | Object | Yes | Scheduling policy. |
| `tasks.enabled` | Boolean | Yes | Whether local task firing is allowed; still requires `tasks.v1`. |

| FirewallRule field | Type | Required | Meaning |
|---|---|---|---|
| `protocol` | `"tcp"`, `"udp"` or `"icmp"` | Yes | Inbound protocol. |
| `port` | String or null | For tcp/udp | Decimal port 1–65535 or inclusive `first-last` range, ascending. Omitted or null for icmp. |
| `sourceIps` | String array | Yes | At most 20 IP addresses or CIDRs. Empty matches no source, so a rule that should admit everyone names `0.0.0.0/0` and `::/0` explicitly; this fails closed. CIDRs with host bits set are invalid. |

```json
{
  "revision": 42,
  "harness": {
    "image": "ghcr.io/kalpak44/workspaced-ai-harness:example-release",
    "environment": {"USER_TIMEZONE": "Europe/Sofia", "WORKSPACED_AI_PROVIDER": "openrouter"},
    "restartGeneration": 3
  },
  "firewall": {"rules": [{"protocol": "tcp", "port": "443", "sourceIps": ["0.0.0.0/0", "::/0"]}]},
  "tasks": {"enabled": true}
}
```

Acknowledge valid receipt, then apply: pull the image; recreate if image, environment or restartGeneration changed;
apply and verify firewall; install task policy. Do not advance observedRevision until every required operation
succeeds. There is no distributed atomic rollback of container and firewall changes: on partial failure retain the
previous observed revision, report `state.applied` failed, and retry convergence. A failed image pull keeps the old
harness running. Every later heartbeat reports the last fully applied revision.

**Wire proposal:** do not roll back on older revisions. The same revision must always describe the same document.
Repeated receipt after successful application is acknowledged and reports success without another restart. Failed
revisions may be retried. Coalesce queued documents to the latest revision, but finish or safely stop an in-progress
application before applying another. A `state.applied` message uses `re:state.desired.id` when responding to that
receipt; its ack uses `re:state.applied.id`. The backend handles reports by revision even after reconnect.

If observedRevision stays behind the desired revision for more than two heartbeat intervals, resend the current
snapshot. This repairs a lost push without commands in heartbeat replies. Desired-state receipt ack alone never
means a restart or firewall change has completed.

## Delivery, persistence and deduplication

Delivery is at least once for acknowledged messages, with no total ordering across reconnects. Neither ack nor
WebSocket delivery means an event's business action completed. A reconnect always negotiates again before replay.

The supervisor's durable outbox is `/var/lib/workspaced/outbox/`, root-only, limited to 1,000 events or 1,048,576
bytes of encoded envelopes, whichever is reached first. Persist before sending durable events. Delete only after
correlated ack. Replay identical envelopes after reconnect; do not generate a fresh id for the same event.
Acknowledged state reports and refresh/status events are retried while connected and may be coalesced or rebuilt
from current state after reconnect; task, firewall and harness-completion events must survive restart.

When full, evict the oldest `event.files.changed` first, then replaceable service/profile status events, preserving
task and firewall events longest. **Wire proposal:** if no replaceable event remains, reject new admission and log
only its type and overflow condition; never silently evict an already persisted task or firewall event. Limits mean
this is bounded at-least-once delivery for admitted events, not a guarantee under unlimited disk/event pressure.

**Wire proposal:** wait 10 seconds for ack/reply, then retry with exponential delay from 1 to 60 seconds plus the
connection jitter above. Never retry faster than `retryAfterMs`. Retain the same id and payload while retrying.
Apply this to state reports, backend commands and events that require ack; stop connection-local retry when the
connection closes. Backend state is repaired by revisions, firewall results by durable request handling, and secret
writes only by the active caller's retry; do not persist a secret command centrally.

For every `event.*`, the gateway validates identity, capability, payload and rate limit, then inserts:

```text
vm_event(id primary key, vm_id, type, payload jsonb, received_at, processed_at)
```

Use `ON CONFLICT (id) DO NOTHING`; acknowledge only **after commit**. A duplicate with the same authenticated VM,
type and payload gets ack and no second row. An id already owned by another VM, or reused with changed content,
gets `id_conflict`; never acknowledge it as this VM's event. Enqueue `NOTIFY vm_event` with the row id as payload
in the insert transaction; PostgreSQL delivers it only on commit, and a rollback delivers nothing. Send ack after the transaction commits. Notification delivery and ack
arrival have no ordering guarantee. Duplicates and conflicts enqueue no notification. Notification is a wakeup,
not the durable event itself. It may be lost without losing work.

API and VM manager consumers wake on NOTIFY and poll unprocessed rows every 30 seconds as fallback. Claim with
`FOR UPDATE SKIP LOCKED`; use idempotent handlers keyed by event id and commit effects with processed_at where
possible. An external side effect needs its own stable idempotency key before marking processed. Each type has
one owning consumer; notifications and locks alone do not broadcast an event to multiple independent consumers.
Delete only processed rows older than seven days in a daily retention job. Unprocessed rows do not expire.

Task execution additionally deduplicates `(vm, task, minute)`, even if duplicate file notifications produced different
envelope ids. Recheck that the workspace exists, is running and has permission/budget for sessions before creating
one. Missed scheduler minutes are not caught up; delivery retries of an event already produced are distinct from
synthesizing missed minutes. Firewall actions are idempotent by requestId; a new request for the same text has a new
requestId. Write a matching result only for the corresponding request, so a delayed result cannot overwrite a
newer request's result. A successful firewall result waits for confirmed desired-state application.

Processed-row retention also bounds id-only deduplication. **Wire proposal:** retain task-minute/firewall-request
business idempotency records for at least as long as events can be replayed. Long-offline outboxes must not cause
old operations to be treated as new merely because the seven-day processed-row retention elapsed. This retention
policy needs confirmation before implementing the consumer schema.

## Rate limits and errors

The gateway applies a token bucket per authenticated VM: refill 10 events/second, capacity 50. Only `event.*`
messages consume tokens; heartbeat, ack, error, state reports and stream traffic do not. Over-limit events are not
inserted or acknowledged. Answer a correlated `rate_limited` error; keep the event in the outbox and slow down.
**Wire proposal:** return `retryAfterMs` of at least 100 ms. The hub keeps buckets in memory per pod across
reconnects, capped at 10,000 VMs. At capacity, only buckets idle for at least five seconds can be discarded
(their full burst has refilled); otherwise new buckets are refused with `rate_limited` and `retryAfterMs:100`.
A pod restart or a move to another pod starts a fresh bucket; this is not a fleet-wide rate limit. Metric tags
contain only bounded categories, never a VM, workspace or user id.

Errors are JSON envelopes of type `error`, in either direction, with the offending message id in `re`:

```json
{"v":1,"id":"01KBDYKGM00000000000000003","type":"error","ts":"2026-12-01T09:00:01Z","re":"01KBDYKGM00000000000000001","payload":{"code":"rate_limited","message":"Event rate exceeded","retryAfterMs":1000}}
```

| Code | Meaning | Sender action |
|---|---|---|
| `unknown_type` | Envelope type is not understood. | Do not retry unchanged; ignore this type for the connection. |
| `unsupported_version` | Envelope version is unsupported. | Stop the new protocol; retain legacy fallback and report incompatibility. |
| `invalid_payload` | Missing/invalid field or logical size limit exceeded. | Do not retry unchanged; retain a sanitized failure indication. |
| `capability_required` | Feature was not negotiated. | Use the legacy path for this feature. |
| `rate_limited` | Event bucket exhausted. | Retain and retry after retryAfterMs/backoff. |
| `unavailable` | Temporary backend or local storage failure. | Retain and retry with backoff; no success ack. |
| `id_conflict` | Id reused for different content or VM. | Stop this message and report a protocol error; do not mint a new id to evade deduplication. |
| `apply_failed` | A command cannot be durably performed. | Surface failure; desired-state execution failures use `state.applied` failed instead. |

The codes beyond `unknown_type` and `rate_limited` and their retry policy are **Wire proposals**. `message` is required,
sanitized text at most 1,024 UTF-8 bytes; clients branch on code, not prose. `retryAfterMs`, when present, is a
nonnegative integer, at most 60,000. Unknown error codes are terminal for that message on this connection, without
closing other streams. Transient errors never cause durable outbox removal; terminal refusals require a visible
failure or quarantined record rather than a silent success. Never echo the rejected payload.

Malformed stream traffic uses CLOSE on that stream where possible. Malformed connection framing uses a transport
close, not an envelope on an unparseable stream. Application errors and unknown message types do not break unrelated
streams. Disconnect discards stream state and in-memory acknowledgement waits, retaining only durable outbox and
locally applied revision state. Reconnect, negotiate capabilities, repair desired state, then replay admitted events.
