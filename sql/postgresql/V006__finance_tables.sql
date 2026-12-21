-- Rename in place. Keep object identity, foreign keys, owned sequences and data.
ALTER TABLE public.pay_consumption_accounts RENAME TO finance_consumption_accounts;
ALTER TABLE public.pay_consumption_transactions RENAME TO finance_consumption_transactions;
ALTER TABLE public.pay_channels RENAME TO finance_channels;
ALTER TABLE public.pay_money_message_notification_outbox RENAME TO finance_money_message_notification_outbox;
ALTER TABLE public.pay_money_transfer_orders RENAME TO finance_money_transfer_orders;
ALTER TABLE public.pay_orders RENAME TO finance_orders;
ALTER TABLE public.pay_red_packet_claims RENAME TO finance_red_packet_claims;
ALTER TABLE public.pay_red_packet_orders RENAME TO finance_red_packet_orders;
ALTER TABLE public.pay_refunds RENAME TO finance_refunds;
ALTER TABLE public.pay_sensitive_audit_logs RENAME TO finance_sensitive_audit_logs;
ALTER TABLE public.pay_transfers RENAME TO finance_transfers;
ALTER TABLE public.pay_wallet_freezes RENAME TO finance_wallet_freezes;
ALTER TABLE public.pay_wallet_recharge_packages RENAME TO finance_wallet_recharge_packages;
ALTER TABLE public.pay_wallet_recharges RENAME TO finance_wallet_recharges;
ALTER TABLE public.pay_wallet_transactions RENAME TO finance_wallet_transactions;
ALTER TABLE public.pay_wallets RENAME TO finance_wallets;
ALTER TABLE public.user_bank_cards RENAME TO finance_user_bank_cards;
ALTER TABLE public.wallet_withdraw_audit_logs RENAME TO finance_wallet_withdraw_audit_logs;
ALTER TABLE public.wallet_withdraw_orders RENAME TO finance_wallet_withdraw_orders;
UPDATE system_menus SET name = '财务中心', updated_at = (extract(epoch FROM now())*1000)::bigint
WHERE parent_id = 0 AND type = 1 AND path = '/pay';
