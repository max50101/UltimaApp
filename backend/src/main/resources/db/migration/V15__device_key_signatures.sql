-- ADR-042, step 2: devices confirm each other's keys without relying on the server, and say so.
--
-- A proof is 32 bytes two devices use right after confirming each other: a tag under the secret
-- part of a connection link, or the opening of a commitment from the number exchange. The server
-- can make neither; it stores them so the other device can fetch them.
ALTER TABLE device_key ADD COLUMN proof TEXT CHECK (proof ~ '^[0-9a-f]{64}$');

-- A device that confirmed another device's keys signs them (Ed25519, 64 bytes). One signature per
-- signer and device. The signatures on a device's keys go when those keys go, and so do the ones
-- it made; the server never checks a signature, the devices do.
CREATE TABLE device_key_signature (
    device_id UUID NOT NULL REFERENCES device_key(device_id) ON DELETE CASCADE,
    signer_id UUID NOT NULL REFERENCES device(id),
    signature TEXT NOT NULL CHECK (signature ~ '^[0-9a-f]{128}$'),
    proof TEXT CHECK (proof ~ '^[0-9a-f]{64}$'),
    created_at BIGINT NOT NULL,
    PRIMARY KEY (device_id, signer_id),
    CHECK (device_id <> signer_id)
);
CREATE INDEX device_key_signature_signer ON device_key_signature(signer_id);

-- A device of the account may run the number exchange of ADR-032 only to compare the number with
-- another device: no credential is issued and its record is not touched.
ALTER TABLE account_join ADD COLUMN confirm_only BOOLEAN NOT NULL DEFAULT FALSE;
