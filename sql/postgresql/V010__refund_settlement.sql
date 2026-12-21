CREATE UNIQUE INDEX finance_refund_number ON finance_refunds(merchant_refund_id);
CREATE INDEX finance_refund_pending ON finance_refunds(updated_at,id) WHERE status=1;
CREATE INDEX finance_refund_day ON finance_refunds(channel_code,success_time) WHERE status=2;
CREATE TABLE finance_sandbox_refunds(refund_id bigint PRIMARY KEY REFERENCES finance_refunds(id),amount bigint NOT NULL CHECK(amount>0));
ALTER TABLE finance_bill_lines ADD COLUMN refund_no text;
CREATE INDEX finance_bill_refund ON finance_bill_lines(bill_id,refund_no) WHERE kind='REFUND';
INSERT INTO system_menus(name,permission,type,parent_id,sort,status,visible,created_at,updated_at)
SELECT a.title,a.perm,3,m.id,a.pos,1,true,0,0 FROM system_menus m CROSS JOIN
(VALUES ('申请退款','pay:refund:create',1),('退款查单','pay:refund:sync',2)) a(title,perm,pos)
WHERE m.type=2 AND m.permission='pay:refund:query' AND NOT EXISTS(SELECT FROM system_menus WHERE permission=a.perm);
INSERT INTO system_role_menus(role_id,menu_id,created_at)
SELECT r.id,m.id,0 FROM system_roles r CROSS JOIN system_menus m
WHERE r.code='super_admin' AND m.permission IN ('pay:refund:create','pay:refund:sync')
AND NOT EXISTS(SELECT FROM system_role_menus WHERE role_id=r.id AND menu_id=m.id);
CREATE OR REPLACE VIEW finance_bill_checks AS
WITH receipts AS (
 SELECT l.*,count(*) OVER(PARTITION BY bill_id,kind,CASE WHEN kind='PAY' THEN merchant ELSE refund_no END) AS copies
 FROM finance_bill_lines l
), paired AS (
 SELECT b.id AS bill_id,b.channel_code,b.bill_day,coalesce(l.merchant,o.merchant_order_id) AS merchant,
   coalesce('L'||l.line_no,'O'||o.id) AS entry, l.kind,l.trade_no,l.amount,l.fee,l.copies,
   o.id AS order_id,CASE WHEN l.kind='REFUND' THEN -r.refund_price ELSE o.price END AS price,
   CASE WHEN l.kind='REFUND' AND r.status IS DISTINCT FROM 2 THEN 0::smallint ELSE o.status END AS status,o.channel_order_no,
   round(l.fee_base::numeric*o.fee_rate_bps/10000)::bigint AS expected_fee,
   (to_timestamp((CASE WHEN l.kind='REFUND' THEN r.success_time ELSE o.success_time END)/1000.0) AT TIME ZONE 'Asia/Shanghai')::date AS paid_day
 FROM finance_daily_bills b JOIN receipts l ON l.bill_id=b.id
 LEFT JOIN finance_orders o ON o.merchant_order_id=l.merchant AND o.channel_code=b.channel_code
 LEFT JOIN finance_refunds r ON l.kind='REFUND' AND r.order_id=o.id AND r.channel_code=b.channel_code AND r.merchant_refund_id=l.refund_no
 UNION ALL
 SELECT b.id,b.channel_code,b.bill_day,o.merchant_order_id,'R'||r.id,'REFUND',NULL,NULL,NULL,0,
   o.id,-r.refund_price,o.status,o.channel_order_no,NULL,b.bill_day
 FROM finance_daily_bills b JOIN finance_refunds r ON b.channel_code=r.channel_code AND r.status=2
   AND r.success_time >= extract(epoch FROM (b.bill_day::timestamp AT TIME ZONE 'Asia/Shanghai'))*1000
   AND r.success_time < extract(epoch FROM ((b.bill_day+1)::timestamp AT TIME ZONE 'Asia/Shanghai'))*1000
 JOIN finance_orders o ON o.id=r.order_id
 WHERE NOT EXISTS (SELECT FROM finance_bill_lines l WHERE l.bill_id=b.id AND l.kind='REFUND'
   AND l.refund_no=r.merchant_refund_id AND l.merchant=o.merchant_order_id)
 UNION ALL
 SELECT b.id,b.channel_code,b.bill_day,o.merchant_order_id,'O'||o.id,'PAY',NULL,NULL,NULL,0,
   o.id,o.price,o.status,o.channel_order_no,NULL,b.bill_day
 FROM finance_daily_bills b JOIN finance_orders o ON b.channel_code=o.channel_code AND o.status IN (1,2)
   AND o.success_time >= extract(epoch FROM (b.bill_day::timestamp AT TIME ZONE 'Asia/Shanghai'))*1000
   AND o.success_time < extract(epoch FROM ((b.bill_day+1)::timestamp AT TIME ZONE 'Asia/Shanghai'))*1000
 WHERE NOT EXISTS (SELECT FROM finance_bill_lines l WHERE l.bill_id=b.id AND l.kind='PAY' AND l.merchant=o.merchant_order_id)
), classified AS (
 SELECT p.*,CASE WHEN kind='REFUND' AND price IS NULL THEN 'REFUND_REVIEW'
   WHEN copies>1 THEN 'DUPLICATE' WHEN amount IS NULL THEN 'MISSING_CHANNEL'
   WHEN order_id IS NULL THEN 'MISSING_LOCAL' WHEN status NOT IN (1,2) THEN 'UNSETTLED'
   WHEN trade_no IS DISTINCT FROM channel_order_no THEN 'TRADE_NO'
   WHEN paid_day IS DISTINCT FROM bill_day THEN 'DATE'
   WHEN amount<>price THEN 'AMOUNT' WHEN expected_fee IS NULL THEN 'RATE_UNKNOWN'
   WHEN expected_fee<>fee THEN 'FEE' ELSE 'MATCH' END AS issue FROM paired p
), observed AS (
 SELECT c.*,md5(row_to_json(c)::text) AS evidence FROM classified c
)
SELECT x.*,coalesce(r.id,0) AS revision,coalesce(r.decision,'OPEN') AS decision,r.note,r.actor
FROM observed x LEFT JOIN LATERAL (
 SELECT * FROM finance_bill_reviews v WHERE v.bill_id=x.bill_id AND v.entry=x.entry ORDER BY id DESC LIMIT 1
) r ON r.evidence=x.evidence;
