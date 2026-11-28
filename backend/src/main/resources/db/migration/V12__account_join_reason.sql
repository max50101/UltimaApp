-- ADR-034: a join request for a device that was removed from the account ends as declined with
-- this reason, so the device can be told to use a connection link. Empty for every other request.
ALTER TABLE account_join ADD COLUMN decline_reason TEXT CHECK (decline_reason IN ('device_removed'));
