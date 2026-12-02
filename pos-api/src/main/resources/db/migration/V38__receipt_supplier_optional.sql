-- A delivery may be booked in without naming a supplier: stock bought at a
-- market, carried in by the owner, or simply not worth a supplier record. The
-- storekeeper used to have to invent one to get past the form.
--
-- Receipts against a purchase order still carry its supplier — the service
-- takes it from the order — so order matching is unaffected.
ALTER TABLE goods_receipt ALTER COLUMN supplier_id DROP NOT NULL;
