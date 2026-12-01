-- VM manager ownership survives disconnects and agent revocation; no secret values are stored.
CREATE TABLE vm_manager.vm_secret_state (
    -- Revoking an agent must not reset secret ownership to Vault.
    vm_id UUID PRIMARY KEY,
    migrated BOOLEAN NOT NULL DEFAULT false,
    names TEXT[] NOT NULL DEFAULT '{}',
    lease_token UUID,
    lease_until TIMESTAMPTZ
);
