-- Выполняется в выделенной схеме. Обёртка install.sql задаёт search_path.
CREATE TABLE player (
    player_id bigint PRIMARY KEY CHECK (player_id > 0),
    nickname text NOT NULL UNIQUE,
    age integer NOT NULL CHECK (age BETWEEN 0 AND 120),
    region text NOT NULL CHECK (btrim(region) <> ''),
    active boolean NOT NULL DEFAULT true
);
CREATE TABLE wallet (
    player_id bigint PRIMARY KEY REFERENCES player,
    currency text NOT NULL CHECK (currency = 'COIN'),
    balance bigint NOT NULL CHECK (balance >= 0)
);
CREATE TABLE item (
    item_id bigint PRIMARY KEY CHECK (item_id > 0),
    sku text NOT NULL UNIQUE,
    title text NOT NULL CHECK (btrim(title) <> ''),
    item_type text NOT NULL CHECK (item_type IN ('permanent', 'consumable')),
    min_age integer NOT NULL CHECK (min_age BETWEEN 0 AND 120),
    UNIQUE (item_id, item_type)
);
CREATE TABLE catalog_offer (
    offer_id bigint PRIMARY KEY CHECK (offer_id > 0),
    item_id bigint NOT NULL REFERENCES item,
    region text NOT NULL CHECK (btrim(region) <> ''),
    currency text NOT NULL CHECK (currency = 'COIN'),
    base_price bigint NOT NULL CHECK (base_price BETWEEN 1 AND 1000000000),
    discount_pct integer NOT NULL CHECK (discount_pct BETWEEN 0 AND 100),
    active boolean NOT NULL DEFAULT true,
    valid_from timestamptz NOT NULL,
    valid_to timestamptz NOT NULL,
    CHECK (valid_from < valid_to),
    UNIQUE (item_id, region, currency),
    UNIQUE (offer_id, item_id)
);
CREATE TABLE shop_order (
    order_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    request_key varchar(128) NOT NULL UNIQUE CHECK (btrim(request_key) <> ''),
    request_body jsonb NOT NULL,
    player_id bigint NOT NULL REFERENCES wallet,
    currency text NOT NULL CHECK (currency = 'COIN'),
    total_amount bigint NOT NULL CHECK (total_amount BETWEEN 1 AND 99900000000000),
    status text NOT NULL CHECK (status = 'completed'),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    UNIQUE (order_id, player_id)
);
CREATE TABLE order_line (
    line_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id bigint NOT NULL REFERENCES shop_order,
    offer_id bigint NOT NULL,
    item_id bigint NOT NULL,
    quantity integer NOT NULL CHECK (quantity BETWEEN 1 AND 999),
    base_price bigint NOT NULL CHECK (base_price BETWEEN 1 AND 1000000000),
    discount_pct integer NOT NULL CHECK (discount_pct BETWEEN 0 AND 100),
    unit_price bigint NOT NULL CHECK (unit_price BETWEEN 1 AND 1000000000),
    line_total bigint GENERATED ALWAYS AS (unit_price * quantity) STORED,
    CHECK (unit_price = (base_price * (100 - discount_pct) + 50) / 100),
    FOREIGN KEY (offer_id, item_id) REFERENCES catalog_offer (offer_id, item_id),
    UNIQUE (order_id, offer_id),
    UNIQUE (order_id, item_id),
    UNIQUE (line_id, order_id, item_id, quantity)
);
CREATE TABLE inventory_entry (
    inventory_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    line_id bigint NOT NULL UNIQUE,
    order_id bigint NOT NULL,
    player_id bigint NOT NULL,
    item_id bigint NOT NULL,
    item_type text NOT NULL,
    quantity integer NOT NULL CHECK (quantity BETWEEN 1 AND 999),
    acquired_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    CHECK (item_type <> 'permanent' OR quantity = 1),
    FOREIGN KEY (line_id, order_id, item_id, quantity)
        REFERENCES order_line (line_id, order_id, item_id, quantity),
    FOREIGN KEY (order_id, player_id) REFERENCES shop_order (order_id, player_id),
    FOREIGN KEY (item_id, item_type) REFERENCES item (item_id, item_type)
);
CREATE TABLE ledger (
    ledger_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id bigint NOT NULL UNIQUE REFERENCES shop_order,
    amount bigint NOT NULL CHECK (amount < 0),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp()
);
CREATE TABLE audit_event (
    event_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id bigint NOT NULL UNIQUE REFERENCES shop_order,
    event_type text NOT NULL CHECK (event_type = 'purchase_completed'),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp()
);

CREATE INDEX ix_order_player ON shop_order (player_id, order_id);
CREATE INDEX ix_line_offer ON order_line (offer_id, item_id);
CREATE INDEX ix_inventory_player_item ON inventory_entry (player_id, item_id);
CREATE INDEX ix_inventory_item_type ON inventory_entry (item_id, item_type);
CREATE UNIQUE INDEX ux_permanent_ownership
    ON inventory_entry (player_id, item_id) WHERE item_type = 'permanent';

CREATE VIEW inconsistent_order AS
SELECT o.order_id
FROM shop_order o
CROSS JOIN LATERAL (
    SELECT count(*) AS line_count, count(e.inventory_id) AS issue_count,
           sum(l.line_total) AS total,
           jsonb_agg(jsonb_build_object(
               'offer_id', l.offer_id, 'quantity', l.quantity,
               'expected_unit_price', l.unit_price) ORDER BY l.offer_id) AS lines
    FROM order_line l LEFT JOIN inventory_entry e USING (line_id)
    WHERE l.order_id = o.order_id
) details
WHERE details.line_count NOT BETWEEN 1 AND 100
   OR details.issue_count <> details.line_count
   OR details.total IS DISTINCT FROM o.total_amount
   OR o.request_body IS DISTINCT FROM jsonb_build_object(
       'player_id', o.player_id, 'currency', o.currency, 'lines', details.lines)
   OR NOT EXISTS (SELECT FROM ledger d WHERE d.order_id = o.order_id AND d.amount = -o.total_amount)
   OR NOT EXISTS (SELECT FROM audit_event a WHERE a.order_id = o.order_id);

CREATE FUNCTION verify_order() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    IF EXISTS (SELECT FROM inconsistent_order WHERE order_id = NEW.order_id) THEN
        RAISE EXCEPTION 'incomplete or inconsistent order %', NEW.order_id
            USING ERRCODE = '23514', CONSTRAINT = 'complete_order';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER complete_order
    AFTER INSERT ON shop_order DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION verify_order();
CREATE CONSTRAINT TRIGGER complete_order_lines
    AFTER INSERT ON order_line DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION verify_order();

CREATE FUNCTION protect_purchase_history() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'purchase history is append-only' USING ERRCODE = '55000';
END;
$$;
CREATE TRIGGER protect_history BEFORE UPDATE OR DELETE OR TRUNCATE ON shop_order
    FOR EACH STATEMENT EXECUTE FUNCTION protect_purchase_history();
CREATE TRIGGER protect_history BEFORE UPDATE OR DELETE OR TRUNCATE ON order_line
    FOR EACH STATEMENT EXECUTE FUNCTION protect_purchase_history();
CREATE TRIGGER protect_history BEFORE UPDATE OR DELETE OR TRUNCATE ON inventory_entry
    FOR EACH STATEMENT EXECUTE FUNCTION protect_purchase_history();
CREATE TRIGGER protect_history BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger
    FOR EACH STATEMENT EXECUTE FUNCTION protect_purchase_history();
CREATE TRIGGER protect_history BEFORE UPDATE OR DELETE OR TRUNCATE ON audit_event
    FOR EACH STATEMENT EXECUTE FUNCTION protect_purchase_history();
