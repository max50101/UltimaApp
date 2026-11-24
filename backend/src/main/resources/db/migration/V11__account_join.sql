-- ADR-032: every account gets a short number that selects it when a device joins on the local
-- network, and join requests are kept until a connected device allows or declines them.

ALTER TABLE account ADD COLUMN number TEXT;

-- Existing accounts get a number now. The number is not a secret, so the database's own random
-- generator is enough here; new accounts get theirs from the server's secure generator.
DO $$
DECLARE
    target UUID;
    candidate TEXT;
BEGIN
    FOR target IN SELECT id FROM account WHERE number IS NULL ORDER BY id LOOP
        LOOP
            candidate := lpad(floor(random() * 1000000000)::BIGINT::TEXT, 9, '0');
            EXIT WHEN NOT EXISTS (SELECT 1 FROM account WHERE number = candidate);
        END LOOP;
        UPDATE account SET number = candidate WHERE id = target;
    END LOOP;
END $$;

ALTER TABLE account ALTER COLUMN number SET NOT NULL;
ALTER TABLE account ADD CONSTRAINT account_number_format CHECK (number ~ '^[0-9]{9}$');
ALTER TABLE account ADD CONSTRAINT account_number_unique UNIQUE (number);

-- A request names the account by its number, not by a reference: a request for a number that
-- belongs to no account is kept and answered exactly like one that does, so numbers cannot be
-- probed. Values are hexadecimal; the request secret is stored only as its SHA-256.
CREATE TABLE account_join (
    id UUID PRIMARY KEY,
    account_number TEXT NOT NULL CHECK (account_number ~ '^[0-9]{9}$'),
    device_id UUID NOT NULL,
    device_name TEXT NOT NULL,
    secret_hash TEXT NOT NULL UNIQUE,
    commitment TEXT NOT NULL CHECK (commitment ~ '^[0-9a-f]{64}$'),
    approver_value TEXT CHECK (approver_value ~ '^[0-9a-f]{64}$'),
    approver_device UUID REFERENCES device(id),
    new_value TEXT CHECK (new_value ~ '^[0-9a-f]{64}$'),
    state TEXT NOT NULL CHECK (state IN (
        'WAITING_FOR_APPROVER', 'WAITING_FOR_REVEAL', 'READY_TO_COMPARE', 'ALLOWED', 'DECLINED')),
    collected BOOLEAN NOT NULL DEFAULT FALSE,
    created_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL
);
CREATE INDEX account_join_number ON account_join(account_number, expires_at);
CREATE INDEX account_join_expiry ON account_join(expires_at);
