-- Channel success and collection from the wallet have independent lifecycles.
CREATE TABLE finance_refund_recoveries (
 refund_id bigint PRIMARY KEY REFERENCES finance_refunds(id),
 recharge_id bigint NOT NULL UNIQUE REFERENCES finance_wallet_recharges(id),
 wallet_id bigint NOT NULL REFERENCES finance_wallets(id),
 due bigint NOT NULL CHECK(due>0),
 paid bigint NOT NULL DEFAULT 0 CHECK(paid>=0 AND paid<=due),
 opened_at bigint NOT NULL, updated_at bigint NOT NULL
);
CREATE INDEX finance_recovery_fifo ON finance_refund_recoveries(wallet_id,opened_at,refund_id) WHERE paid<due;
ALTER TABLE finance_refund_events
 ADD COLUMN amount bigint,
 ADD COLUMN ledger_id bigint UNIQUE REFERENCES finance_wallet_transactions(id),
 ADD COLUMN credit_id bigint REFERENCES finance_wallet_transactions(id);
CREATE UNIQUE INDEX finance_recovery_once_per_credit ON finance_refund_events(refund_id,credit_id)
 WHERE credit_id IS NOT NULL;
CREATE UNIQUE INDEX finance_refund_ack_once ON finance_refund_events(refund_id,outcome)
 WHERE outcome IN ('ACK_REVIEW','ACK_LATE','ACK_DEBT','ACK_PENDING');

CREATE VIEW finance_refund_alerts AS
WITH active AS (
 SELECT r.id,r.merchant_refund_id,r.channel_code,r.last_result,
 CASE WHEN d.paid<d.due THEN 'DEBT' WHEN r.status=5 THEN 'LATE'
      WHEN r.status=6 THEN 'REVIEW' ELSE 'PENDING' END AS category,
 coalesce(d.due,0) AS due,coalesce(d.paid,0) AS paid,
 coalesce(d.opened_at,r.success_time,r.released_at,r.created_at) AS since
 FROM finance_refunds r LEFT JOIN finance_refund_recoveries d ON d.refund_id=r.id
 WHERE r.status IN (5,6) OR (r.status=4 AND r.channel_refund_no IS NOT NULL) OR d.paid<d.due
)
SELECT a.*,e.actor AS acknowledged_by FROM active a
LEFT JOIN finance_refund_events e ON e.refund_id=a.id AND e.outcome='ACK_'||a.category;
