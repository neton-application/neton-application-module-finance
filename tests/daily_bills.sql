-- Run with psql -v ON_ERROR_STOP=1 after V009 in an isolated test database.
BEGIN;
DO $$
DECLARE b bigint; entry_hash text;
BEGIN
 INSERT INTO finance_daily_bills(channel_code,bill_day,provider,digest) VALUES('test-p8','2025-12-01','sandbox','test') RETURNING id INTO b;
 INSERT INTO finance_orders(merchant_order_id,subject,channel_code,channel_order_no,status,price,fee_rate_bps,success_time)
 SELECT 'test-p8-'||n,'test','test-p8','trade-'||n,1,1000,60,
   extract(epoch from timestamptz '2025-12-01 00:00:01+08')*1000 FROM generate_series(1,5) n;
 INSERT INTO finance_bill_lines VALUES
 (b,1,'test-p8-1','trade-1',1000,6,1000,'PAY'),
 (b,2,'test-p8-2','trade-2',1000,7,1000,'PAY'),
 (b,3,'test-p8-3','trade-3',999,6,999,'PAY'),
 (b,4,'test-p8-4','trade-4',1000,6,1000,'PAY'),
 (b,5,'test-p8-4','trade-4',1000,6,1000,'PAY'),
 (b,6,'test-p8-6','trade-6',1000,6,1000,'PAY');
 IF (SELECT array_agg(issue ORDER BY entry) FROM finance_bill_checks WHERE bill_id=b)
   IS DISTINCT FROM ARRAY['MATCH','FEE','AMOUNT','DUPLICATE','DUPLICATE','MISSING_LOCAL','MISSING_CHANNEL']
 THEN RAISE EXCEPTION 'wrong classification'; END IF;
 SELECT evidence INTO STRICT entry_hash FROM finance_bill_checks WHERE bill_id=b AND entry='L2';
 INSERT INTO finance_bill_reviews(bill_id,entry,evidence,decision,note,actor) VALUES (b,'L2',entry_hash,'REVIEWED','test',1);
 IF NOT EXISTS(SELECT FROM finance_bill_checks WHERE bill_id=b AND entry='L2' AND decision='REVIEWED')
 THEN RAISE EXCEPTION 'missing decision'; END IF;
 UPDATE finance_orders SET price=1050 WHERE merchant_order_id='test-p8-2';
 IF NOT EXISTS(SELECT FROM finance_bill_checks WHERE bill_id=b AND entry='L2' AND decision='OPEN' AND issue='AMOUNT')
 THEN RAISE EXCEPTION 'decision should reopen'; END IF;
END $$;
ROLLBACK;
