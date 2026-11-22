CREATE TABLE inbox_text (
 account_id UUID NOT NULL REFERENCES account(id),
 id UUID NOT NULL,
 sender_id UUID NOT NULL REFERENCES device(id),
 sender_name TEXT NOT NULL,
 recipient_id UUID NOT NULL REFERENCES device(id),
 body TEXT,
 request_hash TEXT NOT NULL,
 created_at BIGINT NOT NULL,
 expires_at BIGINT NOT NULL,
 sequence BIGSERIAL NOT NULL,
 PRIMARY KEY(account_id,id)
);
CREATE INDEX inbox_text_delivery ON inbox_text(account_id,recipient_id,sequence);
CREATE INDEX inbox_text_expiry ON inbox_text(expires_at) WHERE body IS NOT NULL;
