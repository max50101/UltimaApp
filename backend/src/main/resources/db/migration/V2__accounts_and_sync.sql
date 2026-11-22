CREATE TABLE account (
    id UUID PRIMARY KEY, name TEXT NOT NULL, cursor BIGINT NOT NULL DEFAULT 0
);
CREATE TABLE device (
    id UUID PRIMARY KEY, account_id UUID NOT NULL REFERENCES account(id), name TEXT NOT NULL,
    credential_hash TEXT NOT NULL UNIQUE, revoked BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX device_account ON device(account_id);
CREATE TABLE pairing (
    id UUID PRIMARY KEY, account_id UUID NOT NULL REFERENCES account(id), code_hash TEXT NOT NULL UNIQUE,
    expires_at BIGINT NOT NULL, bootstrap BOOLEAN NOT NULL DEFAULT FALSE, approved BOOLEAN NOT NULL DEFAULT FALSE,
    requested_device UUID, requested_name TEXT, consumed BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE TABLE sync_entity (
    account_id UUID NOT NULL REFERENCES account(id), kind TEXT NOT NULL CHECK (kind IN ('task','timer','reminder')),
    id UUID NOT NULL, revision BIGINT NOT NULL, payload TEXT NOT NULL, deleted BOOLEAN NOT NULL,
    device_id UUID NOT NULL, operation_id UUID NOT NULL, cursor BIGINT NOT NULL,
    PRIMARY KEY (account_id, kind, id)
);
CREATE TABLE sync_change (
    account_id UUID NOT NULL REFERENCES account(id), cursor BIGINT NOT NULL, kind TEXT NOT NULL, id UUID NOT NULL,
    revision BIGINT NOT NULL, payload TEXT NOT NULL, deleted BOOLEAN NOT NULL, device_id UUID NOT NULL, operation_id UUID NOT NULL,
    PRIMARY KEY (account_id, cursor)
);
CREATE TABLE operation_result (
    account_id UUID NOT NULL REFERENCES account(id), operation_id UUID NOT NULL, device_id UUID NOT NULL,
    request_hash TEXT NOT NULL, result TEXT NOT NULL, PRIMARY KEY (account_id, operation_id)
);
CREATE TABLE request_limit (
    scope TEXT PRIMARY KEY, started_at BIGINT NOT NULL, attempts INTEGER NOT NULL
);
