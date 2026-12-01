create table vm_connection (
    vm_id uuid primary key,
    pod text not null,
    connected_at timestamptz not null,
    supervisor_version text,
    capabilities text[] not null default '{}'
);
