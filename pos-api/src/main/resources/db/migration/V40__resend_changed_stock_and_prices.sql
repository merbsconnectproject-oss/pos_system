-- A stamped row that changes must be sent again.
--
-- The push selects `synced_at is null` and stamps what it sent. Nothing ever
-- cleared the stamp: neither StockLevel nor ProductOutletPrice maps synced_at,
-- so the update a sale makes to a stock level left it marked as sent, and the
-- owner's view kept each branch's first count for ever.
--
-- Cleared here rather than in each entity, so a write from any path counts. An
-- update that sets synced_at itself is the push stamping the row, or a pull
-- marking head office's own figure as already known, and is left alone.
--
-- AFTER, never BEFORE. A BEFORE row trigger makes Postgres lock the row up front
-- by the columns the statement names, and Hibernate names every column — so an
-- ordinary update took the key-strength lock, and an audit entry written on its
-- own connection, whose foreign key needs a share lock on the same row, waited
-- for a transaction that was waiting for it. A sale hung for ever. The second
-- UPDATE below names synced_at alone and takes the weak lock.
--
-- TG_ARGV[0] is the row's key, so one function serves every table.
CREATE OR REPLACE FUNCTION mark_row_unsent() RETURNS trigger AS $$
BEGIN
    IF NEW.synced_at IS NOT NULL AND NEW.synced_at IS NOT DISTINCT FROM OLD.synced_at THEN
        EXECUTE format('UPDATE %I SET synced_at = NULL WHERE (%s) = (%s)',
                       TG_TABLE_NAME, TG_ARGV[0],
                       (SELECT string_agg('$1.' || trim(k), ', ') FROM unnest(string_to_array(TG_ARGV[0], ',')) k))
            USING NEW;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER stock_level_resend_on_change
    AFTER UPDATE ON stock_level
    FOR EACH ROW EXECUTE FUNCTION mark_row_unsent('id');

CREATE TRIGGER product_outlet_price_resend_on_change
    AFTER UPDATE ON product_outlet_price
    FOR EACH ROW EXECUTE FUNCTION mark_row_unsent('product_id, outlet_id');
