CREATE TABLE finance_order_checks (
    order_id bigint PRIMARY KEY REFERENCES finance_orders(id) ON DELETE CASCADE,
    checked_at bigint NOT NULL,
    result varchar(40) NOT NULL,
    attempts bigint NOT NULL DEFAULT 1
);
CREATE INDEX finance_orders_waiting_expiry ON finance_orders(expire_time,id) WHERE status=0;
-- Only written by the explicitly enabled dev/test cashier. Independent of local settlement.
CREATE TABLE finance_sandbox_receipts (
    order_id bigint PRIMARY KEY REFERENCES finance_orders(id) ON DELETE CASCADE,
    paid_at bigint NOT NULL,
    amount bigint NOT NULL
);

UPDATE finance_orders SET expire_time=created_at+1800000
WHERE status=0 AND expire_time IS NULL AND created_at>0;

-- One row per inconsistent linked recharge. Closed unpaid orders must have no credits.
CREATE VIEW finance_recharge_discrepancies AS
SELECT r.id AS recharge_id, r.pay_order_id, r.wallet_id, o.status AS order_status,
       r.pay_status, r.pay_price, r.total_price, t.credits, t.credited, c.result, c.checked_at
FROM finance_wallet_recharges r
LEFT JOIN finance_orders o ON o.id=r.pay_order_id
LEFT JOIN finance_order_checks c ON c.order_id=o.id
LEFT JOIN LATERAL (
    SELECT count(*) AS credits, coalesce(sum(price),0) AS credited
    FROM finance_wallet_transactions
    WHERE wallet_id=r.wallet_id AND biz_type=1 AND biz_id=r.id
) t ON true
WHERE r.pay_order_id IS NOT NULL AND (
    o.id IS NULL OR o.merchant_order_id IS DISTINCT FROM 'wallet:recharge:' || r.id
    OR o.channel_code IS DISTINCT FROM r.pay_channel_code OR o.price<>r.pay_price
    OR r.total_price<>r.pay_price+r.bonus_price
    OR (o.status IN (1,2) AND (r.pay_status<>1 OR t.credits<>1 OR t.credited<>r.total_price))
    OR (o.status IN (0,3) AND (r.pay_status<>0 OR t.credits<>0))
    OR (o.status=0 AND c.result IN ('AMOUNT_MISMATCH','QUERY_FAILED','CLOSE_UNCONFIRMED'))
);
