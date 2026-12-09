-- V40, for the rest of what a branch edits after it was first sent. AFTER
-- triggers, for the reason V40 gives.
--
-- None of Expense, Customer, Supplier or InstallmentPlan maps synced_at, so an
-- expense voided, a customer corrected or a supplier renamed after the first
-- push never reached the owner — while the audit entry saying it happened did,
-- and the two disagreed on the owner's screen.
CREATE TRIGGER expense_resend_on_change
    AFTER UPDATE ON expense
    FOR EACH ROW EXECUTE FUNCTION mark_row_unsent('id');

CREATE TRIGGER customer_resend_on_change
    AFTER UPDATE ON customer
    FOR EACH ROW EXECUTE FUNCTION mark_row_unsent('id');

CREATE TRIGGER supplier_resend_on_change
    AFTER UPDATE ON supplier
    FOR EACH ROW EXECUTE FUNCTION mark_row_unsent('id');

CREATE TRIGGER installment_plan_resend_on_change
    AFTER UPDATE ON installment_plan
    FOR EACH ROW EXECUTE FUNCTION mark_row_unsent('id');

-- Schedule items and plan items carry no stamp of their own: they travel with
-- their plan. So a payment applied to an instalment marks the plan unsent,
-- which is what puts the item back in the next batch.
--
-- Not while the owner's computer is bringing a branch's batch in: that plan
-- arrives already marked sent, and re-marking it would upload the branch's
-- plan again under the owner's code. Ingest says so with pos.ingesting.
CREATE OR REPLACE FUNCTION mark_parent_plan_unsent() RETURNS trigger AS $$
BEGIN
    IF current_setting('pos.ingesting', true) = 'on' THEN
        RETURN coalesce(NEW, OLD);
    END IF;
    UPDATE installment_plan SET synced_at = NULL
     WHERE id = coalesce(NEW.plan_id, OLD.plan_id) AND synced_at IS NOT NULL;
    RETURN coalesce(NEW, OLD);
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER installment_schedule_item_resends_plan
    AFTER INSERT OR UPDATE OR DELETE ON installment_schedule_item
    FOR EACH ROW EXECUTE FUNCTION mark_parent_plan_unsent();

CREATE TRIGGER installment_plan_item_resends_plan
    AFTER INSERT OR UPDATE OR DELETE ON installment_plan_item
    FOR EACH ROW EXECUTE FUNCTION mark_parent_plan_unsent();
