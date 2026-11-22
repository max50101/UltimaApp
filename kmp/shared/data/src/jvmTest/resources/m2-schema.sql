CREATE TABLE workspace (id INTEGER NOT NULL PRIMARY KEY CHECK (id = 1), name TEXT NOT NULL);
INSERT INTO workspace(id, name) VALUES (1, 'My workspace');

ALTER TABLE workspace ADD COLUMN created_locally INTEGER NOT NULL DEFAULT 1;

CREATE TABLE local_identity (
    singleton INTEGER NOT NULL PRIMARY KEY CHECK (singleton = 1),
    owner_id TEXT NOT NULL UNIQUE
);

CREATE TABLE task (
    id TEXT NOT NULL PRIMARY KEY,
    owner_id TEXT NOT NULL,
    title TEXT NOT NULL,
    notes TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('TODO', 'IN_PROGRESS', 'REVIEW', 'DONE')),
    sort_order INTEGER NOT NULL,
    area TEXT NOT NULL,
    planned_date TEXT,
    estimate_minutes INTEGER,
    revision INTEGER NOT NULL CHECK (revision > 0),
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);
CREATE INDEX task_board ON task(owner_id, deleted, status, sort_order, id);

CREATE TABLE task_outbox (
    operation_id TEXT NOT NULL PRIMARY KEY,
    owner_id TEXT NOT NULL,
    task_id TEXT NOT NULL,
    expected_revision INTEGER NOT NULL,
    payload TEXT NOT NULL,
    state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'acknowledged', 'conflict'))
);
CREATE INDEX task_outbox_pending ON task_outbox(owner_id, state);
