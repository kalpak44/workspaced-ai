create table agent_request_nonce (id varchar(101) primary key, expires_at timestamptz not null);
create index agent_request_nonce_expiry on agent_request_nonce (expires_at);
