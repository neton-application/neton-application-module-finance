-- A stage starts on first observation, never from the original payment date.
CREATE TABLE finance_refund_notice_stages(
 refund_id bigint REFERENCES finance_refunds(id), category text NOT NULL,
 started_at bigint NOT NULL, PRIMARY KEY(refund_id,category)
);
CREATE TABLE finance_refund_admin_deliveries(
 refund_id bigint REFERENCES finance_refunds(id), kind text NOT NULL,
 admin_id bigint NOT NULL, sent_at bigint NOT NULL,
 PRIMARY KEY(refund_id,kind,admin_id)
);
CREATE TABLE finance_refund_notices(
 ledger_id bigint PRIMARY KEY REFERENCES finance_wallet_transactions(id),
 refund_id bigint NOT NULL REFERENCES finance_refunds(id),
 user_id bigint NOT NULL, amount bigint NOT NULL CHECK(amount>0),
 remaining bigint NOT NULL CHECK(remaining>=0), created_at bigint NOT NULL,
 next_attempt bigint NOT NULL DEFAULT 0, attempts integer NOT NULL DEFAULT 0,
 admin_sent_at bigint, message_id bigint, sent_at bigint
);
CREATE INDEX finance_refund_notice_due ON finance_refund_notices(next_attempt,ledger_id) WHERE sent_at IS NULL;
CREATE INDEX finance_refund_notice_sequence ON finance_refund_notices(user_id,ledger_id) WHERE sent_at IS NULL;
CREATE INDEX finance_refund_admin_due ON finance_refund_notices(ledger_id) WHERE admin_sent_at IS NULL;
