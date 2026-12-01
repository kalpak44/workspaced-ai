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
