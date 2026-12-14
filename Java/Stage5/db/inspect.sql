SET search_path TO practice_stage5;

SELECT * FROM wallet ORDER BY player_id;
SELECT * FROM shop_order ORDER BY order_id;
SELECT * FROM order_line ORDER BY order_id, offer_id;
SELECT * FROM ledger ORDER BY order_id;
SELECT * FROM audit_event ORDER BY order_id;
SELECT player_id, item_id, sum(quantity) AS quantity
FROM inventory_entry GROUP BY player_id, item_id ORDER BY player_id, item_id;

-- В корректном состоянии запрос возвращает 0 строк.
SELECT * FROM inconsistent_order ORDER BY order_id;
