-- Every VM the manager knows of, shared by all its instances. Hetzner's labels stay the record of
-- which servers exist; this keeps what they cannot hold: status and the last heartbeat.
CREATE TABLE vm (
    id           UUID        PRIMARY KEY,
    workspace_id UUID        NOT NULL,
    user_id      UUID        NOT NULL,
    server_type  TEXT        NOT NULL,
    server_id    BIGINT      NOT NULL,
    status       TEXT        NOT NULL,
    ipv4         TEXT,
    ipv6         TEXT,
    created_at   TIMESTAMPTZ NOT NULL,
    last_seen_at TIMESTAMPTZ
);

CREATE INDEX vm_workspace_id ON vm (workspace_id);

-- What each VM last reported with a heartbeat, which may reach any instance. Deleted with its VM.
CREATE TABLE vm_report (
    vm_id                  UUID PRIMARY KEY REFERENCES vm (id) ON DELETE CASCADE,
    supervisor_installed   TEXT,
    supervisor_desired     TEXT,
    supervisor_state       TEXT,
    supervisor_time        TIMESTAMPTZ,
    supervisor_failure     TEXT,
    memory_total_bytes     BIGINT,
    memory_available_bytes BIGINT,
    memory_reported_at     TIMESTAMPTZ,
    firewall_state         TEXT,
    firewall_rules         JSONB,
    firewall_reported_at   TIMESTAMPTZ,
    restarting_since       TIMESTAMPTZ
);

-- ShedLock's table: one row per scheduled job, held by whichever instance is running it.
-- Plain TIMESTAMP, as ShedLock documents: it writes UTC wall-clock times from the database's own
-- clock, which a TIMESTAMPTZ column would shift by the session's time zone.
CREATE TABLE shedlock (
    name       VARCHAR(64)  PRIMARY KEY,
    lock_until TIMESTAMP    NOT NULL,
    locked_at  TIMESTAMP    NOT NULL,
    locked_by  VARCHAR(255) NOT NULL
);
