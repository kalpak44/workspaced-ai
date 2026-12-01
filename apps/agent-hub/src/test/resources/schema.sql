create table enrollment_token (vm_id uuid primary key, token_hash bytea not null, expires_at timestamptz not null, created_at timestamptz not null default now());
create table agent (vm_id uuid primary key, public_key bytea not null, enrolled_at timestamptz not null default now(), last_seen_at timestamptz);
create table agent_request_nonce (id varchar(101) primary key, expires_at timestamptz not null);
create index agent_request_nonce_expiry on agent_request_nonce (expires_at);
create table vm_connection (
    vm_id uuid primary key,
    pod text not null,
    connected_at timestamptz not null,
    supervisor_version text,
    capabilities text[] not null default '{}',
    harness_events_v1 boolean not null default false
);

CREATE TABLE vm_event (
    id text PRIMARY KEY,
    vm_id uuid NOT NULL,
    type text NOT NULL,
    payload jsonb NOT NULL,
    received_at timestamptz NOT NULL,
    processed_at timestamptz
);
CREATE INDEX vm_event_processed_at ON vm_event (processed_at);
CREATE INDEX vm_event_vm_received_at ON vm_event (vm_id, received_at);

-- ShedLock's table: one row per scheduled job, held by whichever API instance is running it.
-- Plain TIMESTAMP, as ShedLock documents: it writes UTC wall-clock times from the database's own
-- clock, which a TIMESTAMPTZ column would shift by the session's time zone.
CREATE TABLE shedlock (
    name       VARCHAR(64)  PRIMARY KEY,
    lock_until TIMESTAMP    NOT NULL,
    locked_at  TIMESTAMP    NOT NULL,
    locked_by  VARCHAR(255) NOT NULL
);
