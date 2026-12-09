-- FR-SET-01: the tax rate set in Settings is charged at the till.
--
-- `tax_enabled` and `tax_rate_percent` were saved and never read, so a shop
-- that switched VAT on still sold every item without it. Tax is added on top
-- of the discounted lines and `total` stays what the customer paid, so cash-up,
-- payments and credit keep their arithmetic. The rate is frozen on the sale:
-- a receipt reprinted after the rate changes still shows what was charged.

ALTER TABLE sale
    ADD COLUMN tax_total        BIGINT       NOT NULL DEFAULT 0,
    ADD COLUMN tax_rate_percent NUMERIC(5,2) NOT NULL DEFAULT 0;

ALTER TABLE sale
    ADD CONSTRAINT sale_tax_not_negative CHECK (tax_total >= 0 AND tax_rate_percent >= 0);

COMMENT ON COLUMN sale.tax_total IS
    'FR-SET-01: tax charged on top of the discounted lines, in pesewas; included in total.';
