-- Preserve signed revocations independently of directory key replacement.
CREATE TABLE device_removal (
    signer_id UUID NOT NULL REFERENCES device(id),
    device_id UUID NOT NULL REFERENCES device(id),
    signing_key TEXT NOT NULL CHECK (signing_key ~ '^[0-9a-f]{64}$'),
    signature TEXT NOT NULL CHECK (signature ~ '^[0-9a-f]{128}$'),
    PRIMARY KEY (signer_id, device_id, signing_key),
    CHECK (signer_id <> device_id)
);
