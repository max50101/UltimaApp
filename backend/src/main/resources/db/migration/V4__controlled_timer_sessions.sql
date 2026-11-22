ALTER TABLE timer_session ADD COLUMN controlled BOOLEAN NOT NULL DEFAULT FALSE;
-- Existing authoritative sessions are identifiable through current ownership or a closed boundary.
UPDATE timer_session s SET controlled=TRUE
WHERE EXISTS (SELECT 1 FROM timer_authority a WHERE a.account_id=s.account_id AND a.session_id=s.id)
   OR EXISTS (SELECT 1 FROM timer_segment e WHERE e.account_id=s.account_id AND e.session_id=s.id AND e.boundary IS NOT NULL);
CREATE INDEX paused_timer_sessions ON timer_session(account_id,status,started_at DESC,id DESC);
