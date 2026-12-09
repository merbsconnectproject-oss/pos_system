-- A product added or edited at a branch goes up to head office.
--
-- A branch's catalogue was head office's alone, so a cashier the owner had
-- allowed to add products could not, and a product made at a branch would have
-- had sales head office could not place. Now a branch's product changes travel
-- up with its trading; head office takes the newer of the two copies and sends
-- the result back down to the branches that carry it.
--
-- What head office sent is already known there: products pulled before this
-- release are marked sent, or every one would go back up on the first push.
-- A branch's own (LOCAL) products are left unsent, so they go up.
UPDATE product SET synced_at = now() WHERE origin = 'CENTRAL' AND synced_at IS NULL;

-- A changed product is sent again — the V40 rule, except while a pull or an
-- ingest is writing head office's or a branch's copy, which is not an edit made
-- here. A barcode change reaches this through the search-text refresh, which
-- updates the product row. AFTER, with a narrow UPDATE, for the reason V40 gives.
CREATE OR REPLACE FUNCTION mark_product_unsent() RETURNS trigger AS $$
BEGIN
    IF current_setting('pos.pulling', true) = 'on' OR current_setting('pos.ingesting', true) = 'on' THEN
        RETURN NULL;
    END IF;
    IF NEW.synced_at IS NOT NULL AND NEW.synced_at IS NOT DISTINCT FROM OLD.synced_at THEN
        UPDATE product SET synced_at = NULL WHERE id = NEW.id;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER product_resend_on_change
    AFTER UPDATE ON product
    FOR EACH ROW EXECUTE FUNCTION mark_product_unsent();

-- Selling units travel with their product, so a change to one re-sends it.
CREATE OR REPLACE FUNCTION mark_unit_product_unsent() RETURNS trigger AS $$
BEGIN
    IF current_setting('pos.pulling', true) = 'on' OR current_setting('pos.ingesting', true) = 'on' THEN
        RETURN NULL;
    END IF;
    UPDATE product SET synced_at = NULL
     WHERE id = coalesce(NEW.product_id, OLD.product_id) AND synced_at IS NOT NULL;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER product_selling_unit_resends_product
    AFTER INSERT OR UPDATE OR DELETE ON product_selling_unit
    FOR EACH ROW EXECUTE FUNCTION mark_unit_product_unsent();
