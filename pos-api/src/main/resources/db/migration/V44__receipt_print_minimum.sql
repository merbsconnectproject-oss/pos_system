-- Small sales need not cost a sheet of receipt paper.
--
-- The smallest bill auto-print still prints for. Below it the sale is stored
-- with its receipt as always and the cashier prints one only if the customer
-- asks. Zero, the default, prints every sale as before.
ALTER TABLE business_settings
    ADD COLUMN receipt_print_minimum_pesewas bigint NOT NULL DEFAULT 0
        CHECK (receipt_print_minimum_pesewas >= 0);
