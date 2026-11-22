ALTER TABLE inbox_text ADD COLUMN received_at BIGINT;
CREATE TABLE shared_file_grant (
 id UUID PRIMARY KEY,
 owner_id UUID NOT NULL REFERENCES account(id),
 file_id UUID NOT NULL,
 recipient_id UUID NOT NULL REFERENCES account(id),
 revoked BOOLEAN NOT NULL DEFAULT FALSE,
 saved_at BIGINT,
 created_at BIGINT NOT NULL,
 FOREIGN KEY(owner_id,file_id) REFERENCES inbox_file(account_id,id),
 UNIQUE(owner_id,file_id,recipient_id)
);
CREATE INDEX shared_file_recipient ON shared_file_grant(recipient_id,id);
CREATE TABLE file_receive_code (
 code_hash TEXT PRIMARY KEY,
 account_id UUID NOT NULL REFERENCES account(id),
 device_id UUID NOT NULL REFERENCES device(id),
 expires_at BIGINT NOT NULL,
 grant_id UUID REFERENCES shared_file_grant(id)
);
CREATE INDEX file_receive_code_live ON file_receive_code(account_id,expires_at);

CREATE TABLE shared_file_receipt (
 grant_id UUID NOT NULL REFERENCES shared_file_grant(id),
 device_id UUID NOT NULL REFERENCES device(id),
 saved_at BIGINT NOT NULL,
 PRIMARY KEY(grant_id,device_id)
);
