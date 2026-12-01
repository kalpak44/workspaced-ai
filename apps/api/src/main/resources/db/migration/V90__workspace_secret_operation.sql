-- Serialize secret operations for a workspace without storing secret values.
CREATE TABLE workspace_secret_operation (
    workspace_id UUID PRIMARY KEY REFERENCES workspace(id) ON DELETE CASCADE,
    token UUID,
    expires_at TIMESTAMPTZ
);
