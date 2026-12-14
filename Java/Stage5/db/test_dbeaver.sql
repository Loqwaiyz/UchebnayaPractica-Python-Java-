-- Выполняйте выделенные запросы по одному в подключении PracticaShop.
-- Данные получены двумя вызовами ShopCli с ключом dbeaver-stage5.

SELECT current_database() AS database_name, o.order_id, o.request_key,
       o.total_amount AS total_coin, w.balance AS balance_coin,
       (SELECT count(*) FROM practice_stage5.shop_order) AS order_count,
       (SELECT count(*) FROM practice_stage5.order_line WHERE order_id = o.order_id) AS line_count,
       (SELECT count(*) FROM practice_stage5.inventory_entry WHERE order_id = o.order_id) AS issue_count,
       (SELECT count(*) FROM practice_stage5.ledger WHERE order_id = o.order_id) AS debit_count,
       (SELECT count(*) FROM practice_stage5.audit_event WHERE order_id = o.order_id) AS audit_count
FROM practice_stage5.shop_order o
JOIN practice_stage5.wallet w USING (player_id)
WHERE o.request_key = 'dbeaver-stage5';

SELECT i.sku, l.quantity AS ordered, e.quantity AS issued,
       l.unit_price AS unit_coin, l.line_total AS line_coin, d.amount AS debit_coin,
       a.event_type
FROM practice_stage5.shop_order o
JOIN practice_stage5.order_line l USING (order_id)
JOIN practice_stage5.item i USING (item_id)
JOIN practice_stage5.inventory_entry e USING (line_id)
JOIN practice_stage5.ledger d ON d.order_id = o.order_id
JOIN practice_stage5.audit_event a ON a.order_id = o.order_id
WHERE o.request_key = 'dbeaver-stage5'
ORDER BY l.offer_id;

-- Негативная проверка в защищённом блоке. Ожидается SQLSTATE 23514 от CHECK.
-- Если ограничение отсутствует, исключение P0001 всё равно отменит изменение.
DO $$
BEGIN
    UPDATE practice_stage5.wallet SET balance = -1 WHERE player_id = 1;
    RAISE EXCEPTION 'wallet_balance_check did not reject negative balance';
END;
$$;

SELECT w.balance AS balance_coin,
       (SELECT count(*) FROM practice_stage5.inconsistent_order) AS inconsistent_orders
FROM practice_stage5.wallet w
WHERE w.player_id = 1;
