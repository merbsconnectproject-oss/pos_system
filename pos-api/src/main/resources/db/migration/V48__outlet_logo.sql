-- FR-OUT-02: an outlet's own logo on its receipts.
--
-- `outlet.logo_url` has existed since V1 and nothing could fill it: there was
-- no upload, and a URL would have pointed the shop's receipts at a file
-- somewhere else. Stored as bytes like the business logo (V33), so a backup
-- carries it and the receipt renderer needs nothing outside the database.
-- Null: the outlet prints the business logo.

ALTER TABLE outlet
    ADD COLUMN logo_bytes BYTEA,
    ADD COLUMN logo_content_type VARCHAR(100);
