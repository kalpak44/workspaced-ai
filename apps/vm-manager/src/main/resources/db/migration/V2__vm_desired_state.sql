-- The desired-state document each VM is pushed, and how far the VM has applied it. Deleted with its VM.
CREATE TABLE vm_desired_state (
    vm_id             UUID        PRIMARY KEY REFERENCES vm (id) ON DELETE CASCADE,
    document          JSONB       NOT NULL,
    negotiated        BOOLEAN     NOT NULL,
    observed_revision BIGINT      NOT NULL,
    applied_revision  BIGINT      NOT NULL,
    pushed_at         TIMESTAMPTZ,
    last_sent_at      TIMESTAMPTZ,
    behind_since      TIMESTAMPTZ
);
