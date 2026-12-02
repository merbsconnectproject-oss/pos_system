-- The day the shop starts trading for real. One row at most, written once.
--
-- Its only job is to switch off the catalogue reset for good. The guard below
-- refuses UPDATE and DELETE with no exception — not even the trading_reset
-- switch from V36 — so going live cannot be undone from the application.
CREATE TABLE shop_go_live (
    id         BOOLEAN     PRIMARY KEY DEFAULT TRUE CHECK (id),
    live_at    TIMESTAMPTZ NOT NULL,
    live_by    UUID        NOT NULL REFERENCES app_user (id)
);

CREATE OR REPLACE FUNCTION reject_go_live_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'going live is permanent';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER shop_go_live_permanent
    BEFORE UPDATE OR DELETE ON shop_go_live
    FOR EACH ROW EXECUTE FUNCTION reject_go_live_change();
