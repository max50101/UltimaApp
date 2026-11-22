ALTER TABLE inbox_file ADD COLUMN verified BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE inbox_file ADD COLUMN recipient_saved_at BIGINT;
-- READY rows have already passed the server checksum gate. Older terminal rows cannot prove it.
UPDATE inbox_file SET verified=TRUE WHERE state='READY';
