-- Recharge status 2 is terminal. Only backfill positively linked, unpaid rows.
UPDATE finance_wallet_recharges r SET pay_status=2, updated_at=(extract(epoch FROM now())*1000)::bigint
FROM finance_orders o
WHERE o.id=r.pay_order_id AND o.status=3 AND r.pay_status=0
  AND o.merchant_order_id='wallet:recharge:' || r.id
  AND o.channel_code=r.pay_channel_code AND o.price=r.pay_price;

CREATE OR REPLACE VIEW finance_recharge_discrepancies AS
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
    OR (o.status IN (0,3) AND (r.pay_status<>CASE WHEN o.status=3 THEN 2 ELSE 0 END OR t.credits<>0))
    OR (o.status=0 AND c.result IN ('AMOUNT_MISMATCH','QUERY_FAILED','CLOSE_UNCONFIRMED'))
);
