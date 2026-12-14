-- ADR-042: the directory of the devices' public keys. Each device has an Ed25519 key for signing
-- and an X25519 key for agreement, 32 bytes each, kept as 64 lowercase hexadecimal digits like the
-- other fixed-size values here. Only public keys are stored; the private halves never leave the
-- device. The directory is not a source of trust: clients confirm a key by themselves.
--
-- A table of its own instead of two columns on device: a device has both keys or none, and a
-- device that signs in again (ADR-034) loses its row until it uploads new keys.
CREATE TABLE device_key (
    device_id UUID PRIMARY KEY REFERENCES device(id),
    signing_key TEXT NOT NULL CHECK (signing_key ~ '^[0-9a-f]{64}$'),
    agreement_key TEXT NOT NULL CHECK (agreement_key ~ '^[0-9a-f]{64}$'),
    updated_at BIGINT NOT NULL
);
