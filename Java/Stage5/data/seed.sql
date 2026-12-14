INSERT INTO player(player_id,nickname,age,region) VALUES
 (1,'PlayerOne',20,'RU'),(2,'PlayerTwo',20,'RU') ON CONFLICT DO NOTHING;
INSERT INTO wallet(player_id,currency,balance) VALUES
 (1,'COIN',1000),(2,'COIN',1000) ON CONFLICT DO NOTHING;
INSERT INTO item(item_id,sku,title,item_type,min_age) VALUES
 (1,'SWORD','Косметический меч','permanent',12),
 (2,'POTION','Зелье восстановления','consumable',0),
 (3,'ARMOR','Редкая броня','permanent',16),
 (4,'EU_ONLY','Региональный предмет','permanent',0),
 (5,'ARCHIVE','Архивный предмет','permanent',0)
ON CONFLICT DO NOTHING;
INSERT INTO catalog_offer(offer_id,item_id,region,currency,base_price,discount_pct,active,valid_from,valid_to) VALUES
 (1,1,'RU','COIN',300,10,TRUE,CURRENT_TIMESTAMP-INTERVAL '1 day',CURRENT_TIMESTAMP+INTERVAL '365 days'),
 (2,2,'RU','COIN',100,20,TRUE,CURRENT_TIMESTAMP-INTERVAL '1 day',CURRENT_TIMESTAMP+INTERVAL '365 days'),
 (3,3,'RU','COIN',800,0,TRUE,CURRENT_TIMESTAMP-INTERVAL '1 day',CURRENT_TIMESTAMP+INTERVAL '365 days'),
 (4,4,'EU','COIN',100,0,TRUE,CURRENT_TIMESTAMP-INTERVAL '1 day',CURRENT_TIMESTAMP+INTERVAL '365 days'),
 (5,5,'RU','COIN',100,0,FALSE,CURRENT_TIMESTAMP-INTERVAL '1 day',CURRENT_TIMESTAMP+INTERVAL '365 days')
ON CONFLICT DO NOTHING;
