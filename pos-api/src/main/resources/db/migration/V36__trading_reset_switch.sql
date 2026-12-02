-- Catalogue reset: start a shop afresh before it trades for real.
--
-- The append-only guards on sales, shifts, cash, stock movements, price history,
-- goods receipts and purchase-order lines refuse every DELETE, which is right
-- for a shop that is trading and wrong for one wiping its trial data. Each guard
-- now lets a DELETE through only while `pos.trading_reset` is 'on' — a setting
-- CatalogueResetServiceImpl sets with set_config(..., true), so it lasts for
-- that one transaction and no other connection ever sees it. UPDATE is still
-- refused everywhere, and everything else about each guard is unchanged.

CREATE OR REPLACE FUNCTION trading_reset_in_progress() RETURNS boolean AS $$
    SELECT coalesce(current_setting('pos.trading_reset', true), '') = 'on';
$$ LANGUAGE sql STABLE;

CREATE OR REPLACE FUNCTION reject_price_history_mutation() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' AND trading_reset_in_progress() THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'product_price_history is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION reject_movement_mutation() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' AND trading_reset_in_progress() THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'inventory_movement is append-only: correct with a reversing movement';
END;
$$ LANGUAGE plpgsql;

-- RETURN OLD on the reset path matters here: the original returned NEW, which
-- is NULL on a DELETE, so a draft receipt's delete was silently skipped.
CREATE OR REPLACE FUNCTION reject_confirmed_receipt_change() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' AND trading_reset_in_progress() THEN
        RETURN OLD;
    END IF;
    IF OLD.confirmed_at IS NOT NULL THEN
        RAISE EXCEPTION 'a confirmed goods receipt cannot be changed: reverse it instead';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION reject_sale_mutation() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF trading_reset_in_progress() THEN
            RETURN OLD;
        END IF;
        RAISE EXCEPTION 'a sale is never deleted: void it instead';
    END IF;
    IF OLD.status = 'VOIDED' THEN
        RAISE EXCEPTION 'a voided sale cannot be changed again';
    END IF;
    IF NEW.status = OLD.status THEN
        RAISE EXCEPTION 'a completed sale cannot be edited: void it instead';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION reject_shift_reopen() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF trading_reset_in_progress() THEN
            RETURN OLD;
        END IF;
        RAISE EXCEPTION 'a shift is never deleted';
    END IF;
    IF OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'a closed shift cannot be reopened: post a correcting cash movement';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION reject_cash_movement_mutation() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' AND trading_reset_in_progress() THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'cash_movement is append-only: correct with another movement';
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION reject_sent_order_line_change() RETURNS trigger AS $$
DECLARE
    state purchase_order_status;
BEGIN
    IF TG_OP = 'DELETE' AND trading_reset_in_progress() THEN
        RETURN OLD;
    END IF;

    SELECT status INTO state FROM purchase_order
     WHERE id = coalesce(NEW.purchase_order_id, OLD.purchase_order_id);

    -- Null when the parent is being deleted in the same statement: a draft
    -- cascading away takes its lines with it, and that is not an edit.
    IF state IS NOT NULL AND state <> 'DRAFT' THEN
        RAISE EXCEPTION
            'an order already sent to the supplier cannot be changed: cancel it and raise another';
    END IF;

    RETURN coalesce(NEW, OLD);
END;
$$ LANGUAGE plpgsql;
