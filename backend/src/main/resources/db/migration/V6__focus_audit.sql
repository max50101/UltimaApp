ALTER TABLE sync_entity DROP CONSTRAINT sync_entity_kind_check;
ALTER TABLE sync_entity ADD CONSTRAINT sync_entity_kind_check
    CHECK (kind IN ('task', 'timer', 'reminder', 'focus', 'focus_event'));
