-- psql -v ON_ERROR_STOP=1 on a disposable database after V008
BEGIN;
DO $$
DECLARE w bigint; r bigint; o bigint;
BEGIN
  INSERT INTO finance_wallets(user_id) VALUES(-70001) RETURNING id INTO w;
  INSERT INTO finance_wallet_recharges(wallet_id,total_price,pay_price,bonus_price)
    VALUES(w,1100,1000,100) RETURNING id INTO r;
  INSERT INTO finance_orders(merchant_order_id,subject,price,status,channel_code)
    VALUES('wallet:recharge:'||r,'reconciliation test',1000,1,'test') RETURNING id INTO o;
  UPDATE finance_wallet_recharges SET pay_order_id=o,pay_channel_code='test',pay_status=1 WHERE id=r;
  IF NOT EXISTS(SELECT FROM finance_recharge_discrepancies WHERE recharge_id=r)
    THEN RAISE EXCEPTION 'missing credit not detected'; END IF;
  INSERT INTO finance_wallet_transactions(wallet_id,biz_type,biz_id,title,price)
    VALUES(w,1,r,'credit',1100);
  IF EXISTS(SELECT FROM finance_recharge_discrepancies WHERE recharge_id=r)
    THEN RAISE EXCEPTION 'correct settlement flagged'; END IF;
  UPDATE finance_wallet_transactions SET price=1000 WHERE wallet_id=w;
  IF NOT EXISTS(SELECT FROM finance_recharge_discrepancies WHERE recharge_id=r)
    THEN RAISE EXCEPTION 'missing bonus not detected'; END IF;
  UPDATE finance_wallet_transactions SET price=1100 WHERE wallet_id=w;
  UPDATE finance_orders SET price=1001 WHERE id=o;
  IF NOT EXISTS(SELECT FROM finance_recharge_discrepancies WHERE recharge_id=r)
    THEN RAISE EXCEPTION 'wrong order amount not detected'; END IF;
  DELETE FROM finance_wallet_transactions WHERE wallet_id=w;
  UPDATE finance_orders SET price=1000,status=3 WHERE id=o;
  UPDATE finance_wallet_recharges SET pay_status=0 WHERE id=r;
  IF NOT EXISTS(SELECT FROM finance_recharge_discrepancies WHERE recharge_id=r)
    THEN RAISE EXCEPTION 'closed payment still shown as pending'; END IF;
  UPDATE finance_wallet_recharges SET pay_status=2 WHERE id=r;
  IF EXISTS(SELECT FROM finance_recharge_discrepancies WHERE recharge_id=r)
    THEN RAISE EXCEPTION 'closed recharge flagged'; END IF;
END $$;
ROLLBACK;
