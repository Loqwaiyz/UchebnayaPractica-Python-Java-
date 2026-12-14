-- Однократный перенос в пустую схему после install.sql, до загрузки seed.sql.
-- Все исторические идентификаторы, остатки и временные отметки сохраняются.
BEGIN;
SET LOCAL search_path TO practice_stage5;
SET LOCAL lock_timeout = '5s';
LOCK TABLE practice_v2.player, practice_v2.wallet, practice_v2.item,
    practice_v2.catalog_offer, practice_v2.shop_order, practice_v2.order_line,
    practice_v2.inventory_entry, practice_v2.ledger, practice_v2.audit_event IN SHARE MODE;
LOCK TABLE player, wallet, item, catalog_offer, shop_order, order_line,
    inventory_entry, ledger, audit_event IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM player) OR EXISTS (SELECT FROM item) THEN
        RAISE EXCEPTION 'practice_stage5 must be empty';
    END IF;
END;
$$;

INSERT INTO player (player_id, nickname, age, region, active)
SELECT player_id, nickname, age, region, active FROM practice_v2.player;
INSERT INTO wallet (player_id, currency, balance)
SELECT player_id, currency, balance FROM practice_v2.wallet;
INSERT INTO item (item_id, sku, title, item_type, min_age)
SELECT item_id, sku, title, item_type, min_age FROM practice_v2.item;
INSERT INTO catalog_offer (offer_id, item_id, region, currency, base_price, discount_pct, active, valid_from, valid_to)
SELECT offer_id, item_id, region, currency, base_price, discount_pct, active, valid_from, valid_to
FROM practice_v2.catalog_offer;
INSERT INTO shop_order (order_id, request_key, request_body, player_id, currency, total_amount, status, created_at)
OVERRIDING SYSTEM VALUE
SELECT order_id, request_key, request_body, player_id, currency, total_amount, status, created_at
FROM practice_v2.shop_order;
INSERT INTO order_line (line_id, order_id, offer_id, item_id, quantity, base_price, discount_pct, unit_price)
OVERRIDING SYSTEM VALUE
SELECT line_id, order_id, offer_id, item_id, quantity, base_price, discount_pct, unit_price
FROM practice_v2.order_line;
INSERT INTO inventory_entry (inventory_id, line_id, order_id, player_id, item_id, item_type, quantity, acquired_at)
OVERRIDING SYSTEM VALUE
SELECT e.inventory_id, e.line_id, l.order_id, e.player_id, e.item_id, i.item_type, e.quantity, e.acquired_at
FROM practice_v2.inventory_entry e
JOIN practice_v2.order_line l USING (line_id)
JOIN practice_v2.item i ON i.item_id = e.item_id;
INSERT INTO ledger (ledger_id, order_id, amount, created_at) OVERRIDING SYSTEM VALUE
SELECT ledger_id, order_id, amount, created_at FROM practice_v2.ledger;
INSERT INTO audit_event (event_id, order_id, event_type, created_at) OVERRIDING SYSTEM VALUE
SELECT event_id, order_id, event_type, created_at FROM practice_v2.audit_event;

SET CONSTRAINTS ALL IMMEDIATE;
DO $$
DECLARE
    entity text;
    id_column text;
    next_id bigint;
BEGIN
    FOR entity, id_column IN VALUES ('shop_order', 'order_id'), ('order_line', 'line_id'),
        ('inventory_entry', 'inventory_id'), ('ledger', 'ledger_id'), ('audit_event', 'event_id')
    LOOP
        EXECUTE format('SELECT greatest(0, coalesce(max(%I), 0)) + 1 FROM %I', id_column, entity) INTO next_id;
        EXECUTE format('ALTER TABLE %I ALTER COLUMN %I RESTART WITH %s', entity, id_column, next_id);
    END LOOP;
END;
$$;
COMMIT;
