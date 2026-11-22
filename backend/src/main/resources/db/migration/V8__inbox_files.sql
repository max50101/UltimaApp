CREATE TABLE inbox_file (
 account_id UUID NOT NULL REFERENCES account(id),
 id UUID NOT NULL,
 sender_id UUID NOT NULL REFERENCES device(id),
 sender_name TEXT NOT NULL,
 recipient_id UUID NOT NULL REFERENCES device(id),
 file_name TEXT NOT NULL,
 size BIGINT NOT NULL CHECK(size>=0 AND size<=67108864),
 sha256 TEXT NOT NULL,
 blob_key UUID NOT NULL UNIQUE,
 upload_offset BIGINT NOT NULL DEFAULT 0 CHECK(upload_offset>=0 AND upload_offset<=size),
 state TEXT NOT NULL CHECK(state IN ('UPLOADING','READY','CANCELLED','EXPIRED')),
 created_at BIGINT NOT NULL,
 expires_at BIGINT NOT NULL,
 purged BOOLEAN NOT NULL DEFAULT FALSE,
 PRIMARY KEY(account_id,id)
);
CREATE INDEX inbox_file_delivery ON inbox_file(account_id,recipient_id,created_at DESC) WHERE state='READY';
CREATE INDEX inbox_file_reservations ON inbox_file(account_id) WHERE purged=FALSE;
CREATE INDEX inbox_file_expiry ON inbox_file(expires_at) WHERE purged=FALSE;
