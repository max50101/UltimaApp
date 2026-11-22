CREATE TABLE timer_session (
    account_id UUID NOT NULL REFERENCES account(id), id UUID NOT NULL, activity TEXT NOT NULL, task_id UUID,
    started_at BIGINT NOT NULL, status TEXT NOT NULL CHECK (status IN ('RUNNING','PAUSED','STOPPED')),
    PRIMARY KEY(account_id,id)
);
CREATE TABLE timer_segment (
    account_id UUID NOT NULL REFERENCES account(id), id UUID NOT NULL, session_id UUID NOT NULL, device_id UUID NOT NULL,
    started_at BIGINT NOT NULL, ended_at BIGINT, elapsed_ms BIGINT NOT NULL CHECK(elapsed_ms >= 0),
    estimated BOOLEAN NOT NULL, clock_changed BOOLEAN NOT NULL, updated_at BIGINT NOT NULL,
    boundary BIGINT, boundary_elapsed BIGINT, approved BOOLEAN NOT NULL DEFAULT FALSE, excluded BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY(account_id,id), FOREIGN KEY(account_id,session_id) REFERENCES timer_session(account_id,id)
);
CREATE INDEX timer_segment_session ON timer_segment(account_id,session_id);
CREATE TABLE timer_authority (
    account_id UUID PRIMARY KEY REFERENCES account(id), generation BIGINT NOT NULL DEFAULT 0,
    session_id UUID, device_id UUID, segment_id UUID
);
CREATE TABLE timer_request (
    account_id UUID NOT NULL REFERENCES account(id), operation_id UUID NOT NULL, device_id UUID NOT NULL,
    request_hash TEXT NOT NULL, result TEXT NOT NULL, PRIMARY KEY(account_id,operation_id)
);
