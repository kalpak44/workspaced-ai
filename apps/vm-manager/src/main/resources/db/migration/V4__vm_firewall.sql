-- The inbound rules each VM that filters its own traffic is to apply, as a JSON array. Deleted
-- with its VM.
CREATE TABLE vm_firewall (
    vm_id UUID  PRIMARY KEY REFERENCES vm (id) ON DELETE CASCADE,
    rules JSONB NOT NULL
);
