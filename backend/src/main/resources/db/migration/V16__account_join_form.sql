-- ADR-042: a join request says whether the asking device puts a certificate into its number
-- ("pinned") or reaches the server without a pinned one ("unpinned"). The server only passes it
-- on to the device that answers, which refuses early when the two could never show the same
-- number. Empty for requests of clients from before this.
ALTER TABLE account_join ADD COLUMN form TEXT CHECK (form IN ('pinned', 'unpinned'));
