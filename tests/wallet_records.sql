-- Disposable database for WALLET_RECORDS_SMOKE=1, never run on an existing payment database.
\ir ../sql/postgresql/V001__schema.sql
\ir ../sql/postgresql/V003__consumption_balance.sql
CREATE TABLE system_menus (name text, updated_at bigint, parent_id bigint, type int, path text);
\ir ../sql/postgresql/V006__finance_tables.sql
INSERT INTO finance_wallets(id,user_id,balance) VALUES (41,91,750);
INSERT INTO finance_wallet_transactions(id,wallet_id,biz_type,biz_id,title,price,balance)
VALUES (71,41,1,51,'fixture recharge',1000,1000),(72,41,500,9007199254740993,'fixture transfer',-250,750);
INSERT INTO finance_wallet_recharges(id,wallet_id,total_price,pay_price,bonus_price,pay_status,pay_order_id,refund_status,refund_total_price)
VALUES (51,41,1000,900,100,1,61,0,0),(52,41,100,100,0,0,62,0,0),(53,41,500,500,0,1,63,2,500);
