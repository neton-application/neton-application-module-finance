# Finance SQL baseline

Release: 1.0.0-beta. PostgreSQL only.

- `postgresql/V001__schema.sql`: final tables, indexes, constraints and other schema objects.
- `postgresql/V002__data.sql`: initial configuration, dictionaries, menus, permissions and sequence state.
- `baseline.json`: immutable source provenance and checksums for this release.

This baseline is for a fresh database. Rebuild pre-beta test databases; do not
clear only the migration ledger, bypass checksum errors or apply these files
over an existing installation. No production database is reset by these files.
Use the distribution's normal migration command and its module dependency order.
The SQL is embedded at build time: rebuild the application before migration.

Menu IDs remain database-generated. Parent references use stable menu attributes
and role grants resolve role codes. Do not replace them with hard-coded IDs.

After publishing this baseline, never edit V001/V002. Future changes start at
V003 and remain versioned migrations. This consolidation is a one-time pre-beta
reset, not a replacement for migration history during normal upgrades.

## Payment menus

V004 registers `pay/consumption-balance/index` at `/pay/user-balance`.
The page requires `pay:consumption-balance:query`. Its separate actions use
`pay:consumption-balance:credit`, `pay:consumption-balance:gift` and
`pay:consumption-balance:revoke`. Only `super_admin` receives these grants by
default. For a read-only role, select the payment parent and the balance page
without the three action permissions.

V004 also removes the obsolete payment app and notification pages and moves
grants from redundant query buttons to their matching pages. Apply the complete
migration sequence on new installations. To verify it on an empty disposable
PostgreSQL database, run `psql -X -v ON_ERROR_STOP=1 -d <test_db> -f tests/payment_menus.sql`
from the payment checkout with the system module alongside it.

V005 promotes the existing wallet transaction query button to a page without
changing its ID or grants. Recharge order lookup uses a separate read-only
permission, `pay:wallet-recharge:query`, granted initially to super_admin.
Neither query grants payment confirmation or refund actions. Both admin GET
routes under `/admin/pay/wallet-record/` return IDs as strings. The transactions
route supports userId, walletId, bizType and bizId. The recharges route supports
userId, walletId, id, payOrderId, payStatus and refundStatus. Both take pageNo
and pageSize (maximum 100). User and wallet filters must match the same wallet.

For the data test, load `tests/wallet_records.sql` with psql in a separate empty
PostgreSQL database. Set WALLET_DB_URI to that database and WALLET_RECORDS_SMOKE=1
when running the native walletRecordsSmoke test.

## Finance cutover

The runtime module ID is `finance`. Keep `payment` as the migration key for
all versions, including V006. V001 through V005 and baseline.json are immutable.
Stop old clients before migration. V006 renames all 19 tables in place without
aliases, preserving data, object IDs and sequence ownership. The old executable
cannot run on the new schema. Verify the migration and row counts before starting
the new release. Restore the original schema and history before a downgrade.

| Before V006 | From V006 |
| --- | --- |
| `pay_consumption_accounts` | `finance_consumption_accounts` |
| `pay_consumption_transactions` | `finance_consumption_transactions` |
| `pay_channels` | `finance_channels` |
| `pay_money_message_notification_outbox` | `finance_money_message_notification_outbox` |
| `pay_money_transfer_orders` | `finance_money_transfer_orders` |
| `pay_orders` | `finance_orders` |
| `pay_red_packet_claims` | `finance_red_packet_claims` |
| `pay_red_packet_orders` | `finance_red_packet_orders` |
| `pay_refunds` | `finance_refunds` |
| `pay_sensitive_audit_logs` | `finance_sensitive_audit_logs` |
| `pay_transfers` | `finance_transfers` |
| `pay_wallet_freezes` | `finance_wallet_freezes` |
| `pay_wallet_recharge_packages` | `finance_wallet_recharge_packages` |
| `pay_wallet_recharges` | `finance_wallet_recharges` |
| `pay_wallet_transactions` | `finance_wallet_transactions` |
| `pay_wallets` | `finance_wallets` |
| `user_bank_cards` | `finance_user_bank_cards` |
| `wallet_withdraw_audit_logs` | `finance_wallet_withdraw_audit_logs` |
| `wallet_withdraw_orders` | `finance_wallet_withdraw_orders` |
