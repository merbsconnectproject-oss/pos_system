-- A store that holds a product carries it.
--
-- V22 seeded product_outlet from stock_level once. Nothing wrote to it after
-- that until the catalogue learned to assign stores, so every product first
-- stocked since then is on a shelf its store's catalogue does not list.
INSERT INTO product_outlet (product_id, outlet_id)
SELECT DISTINCT product_id, outlet_id FROM stock_level
ON CONFLICT DO NOTHING;
