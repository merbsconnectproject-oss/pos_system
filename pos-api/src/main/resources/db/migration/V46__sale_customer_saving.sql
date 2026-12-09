-- What the customer's agreed rate took off the sale.
--
-- The rate is applied in the price itself, so it never reached
-- discount_total and a receipt had no way to tell the customer what their
-- account had saved them. Frozen at the sale, like the tax rate, so a reprint
-- says what was true on the day rather than what the customer's rate is now.

ALTER TABLE sale
    ADD COLUMN customer_saving BIGINT NOT NULL DEFAULT 0;

ALTER TABLE sale
    ADD CONSTRAINT sale_customer_saving_not_negative CHECK (customer_saving >= 0);

COMMENT ON COLUMN sale.customer_saving IS
    'Pesewas the customer''s discount rate took off the price, already inside '
    'subtotal. Shown on the receipt; not part of discount_total.';
