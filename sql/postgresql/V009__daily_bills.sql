ALTER TABLE finance_orders ADD COLUMN fee_rate_bps integer CHECK(fee_rate_bps BETWEEN 0 AND 10000);
CREATE TABLE finance_daily_bills (
 id bigserial PRIMARY KEY, channel_code text NOT NULL, bill_day date NOT NULL,
 provider text NOT NULL CHECK(provider IN ('wechatpay','alipay','sandbox')),
 digest text NOT NULL, imported_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE(channel_code,bill_day)
);
CREATE TABLE finance_bill_lines (
 bill_id bigint NOT NULL REFERENCES finance_daily_bills(id), line_no int NOT NULL,
 merchant text NOT NULL, trade_no text NOT NULL, amount bigint NOT NULL, fee bigint NOT NULL,
 fee_base bigint NOT NULL, kind text NOT NULL CHECK(kind IN ('PAY','REFUND')),
 PRIMARY KEY(bill_id,line_no)
);
CREATE INDEX finance_bill_merchant ON finance_bill_lines(bill_id,merchant);
CREATE INDEX finance_order_day ON finance_orders(channel_code,success_time) WHERE status IN (1,2);

-- Each review is tied to the exact observed evidence. Changed evidence reopens the case.
CREATE TABLE finance_bill_reviews (
 id bigserial PRIMARY KEY, bill_id bigint NOT NULL REFERENCES finance_daily_bills(id),
 entry text NOT NULL, evidence text NOT NULL, decision text NOT NULL CHECK(decision IN ('REVIEWED','OPEN')),
 note text NOT NULL CHECK(length(trim(note)) BETWEEN 1 AND 500), actor bigint NOT NULL,
 reviewed_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX finance_bill_review_lookup ON finance_bill_reviews(bill_id,entry,id DESC);
CREATE VIEW finance_bill_checks AS
WITH receipts AS (
 SELECT l.*,count(*) FILTER (WHERE kind='PAY') OVER(PARTITION BY bill_id,merchant) AS copies
 FROM finance_bill_lines l
), paired AS (
 SELECT b.id AS bill_id,b.channel_code,b.bill_day,coalesce(l.merchant,o.merchant_order_id) AS merchant,
   coalesce('L'||l.line_no,'O'||o.id) AS entry, l.kind,l.trade_no,l.amount,l.fee,l.copies,
   o.id AS order_id,o.price,o.status,o.channel_order_no,
   round(l.fee_base::numeric*o.fee_rate_bps/10000)::bigint AS expected_fee,
   (to_timestamp(o.success_time/1000.0) AT TIME ZONE 'Asia/Shanghai')::date AS paid_day
 FROM finance_daily_bills b JOIN receipts l ON l.bill_id=b.id
 LEFT JOIN finance_orders o ON o.merchant_order_id=l.merchant AND o.channel_code=b.channel_code
 UNION ALL
 SELECT b.id,b.channel_code,b.bill_day,o.merchant_order_id,'O'||o.id,'PAY',NULL,NULL,NULL,0,
   o.id,o.price,o.status,o.channel_order_no,NULL,b.bill_day
 FROM finance_daily_bills b JOIN finance_orders o ON b.channel_code=o.channel_code AND o.status IN (1,2)
   AND o.success_time >= extract(epoch FROM (b.bill_day::timestamp AT TIME ZONE 'Asia/Shanghai'))*1000
   AND o.success_time < extract(epoch FROM ((b.bill_day+1)::timestamp AT TIME ZONE 'Asia/Shanghai'))*1000
 WHERE NOT EXISTS (SELECT FROM finance_bill_lines l WHERE l.bill_id=b.id AND l.kind='PAY' AND l.merchant=o.merchant_order_id)
), classified AS (
 SELECT p.*,CASE WHEN kind='REFUND' THEN 'REFUND_REVIEW'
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
