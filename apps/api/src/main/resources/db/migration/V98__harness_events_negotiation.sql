-- Announced capabilities do not prove that a connection selected harness event delivery.
ALTER TABLE vm_connection ADD COLUMN harness_events_v1 BOOLEAN NOT NULL DEFAULT FALSE;
