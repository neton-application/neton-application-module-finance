-- Run via psql -X -v ON_ERROR_STOP=1 -f tests/payment_menus.sql in a disposable empty database.
BEGIN;
\ir ../../neton-application-module-system/sql/postgresql/V001__schema.sql
\ir ../../neton-application-module-system/sql/postgresql/V002__data.sql
\ir ../sql/postgresql/V001__schema.sql
\ir ../sql/postgresql/V002__data.sql
\ir ../sql/postgresql/V003__consumption_balance.sql

INSERT INTO system_roles (name, code, status) VALUES ('Fixture reader', 'fixture_reader', 1);
INSERT INTO system_menus (name, component, path, type, parent_id, status)
SELECT '通知查询', 'pay/notify/index', 'notify', 2, id, 1 FROM system_menus WHERE path='/pay';
INSERT INTO system_role_menus (role_id, menu_id, created_at)
SELECT r.id, m.id, 1 FROM system_roles r CROSS JOIN system_menus m
WHERE r.code = 'fixture_reader' AND (m.component IN ('pay/notify/index','pay/app/index')
    OR (m.type = 3 AND m.permission = 'pay:wallet:query'));

\ir ../sql/postgresql/V004__payment_menus.sql
\ir ../sql/postgresql/V004__payment_menus.sql

DO $$
BEGIN
    IF EXISTS (SELECT FROM system_menus WHERE component IN ('pay/app/index','pay/notify/index'))
       OR EXISTS (SELECT FROM system_role_menus rm LEFT JOIN system_menus m ON rm.menu_id=m.id WHERE m.id IS NULL)
       OR EXISTS (SELECT FROM system_menus b JOIN system_menus p ON p.id=b.parent_id
                  WHERE b.type=3 AND p.component LIKE 'pay/%' AND p.permission=b.permission)
    THEN RAISE EXCEPTION 'Obsolete payment entry, orphan grant or duplicate action'; END IF;

    IF (SELECT array_agg(m.permission::text ORDER BY m.permission)
        FROM system_roles r JOIN system_role_menus g ON g.role_id=r.id JOIN system_menus m ON m.id=g.menu_id
        WHERE r.code='fixture_reader') IS DISTINCT FROM ARRAY['pay:wallet:query']
    THEN RAISE EXCEPTION 'Reader grant lost, duplicated or expanded'; END IF;

    IF (SELECT array_agg(m.permission::text ORDER BY m.permission)
        FROM system_roles r JOIN system_role_menus g ON g.role_id=r.id JOIN system_menus m ON m.id=g.menu_id
        WHERE r.code='super_admin' AND m.permission LIKE 'pay:consumption-balance:%')
        IS DISTINCT FROM ARRAY['pay:consumption-balance:credit','pay:consumption-balance:gift',
                              'pay:consumption-balance:query','pay:consumption-balance:revoke']
    THEN RAISE EXCEPTION 'Missing or duplicate balance grants'; END IF;

    IF (SELECT count(*) FROM system_menus p JOIN system_menus m ON p.id=m.parent_id
        WHERE p.path='/pay' AND m.path='user-balance' AND m.component='pay/consumption-balance/index'
          AND m.type=2 AND m.visible AND m.status=1) <> 1
       OR (SELECT count(DISTINCT icon) FROM system_menus WHERE component LIKE 'pay/%' AND icon LIKE 'lucide:%') <> 9
    THEN RAISE EXCEPTION 'Balance placement or payment icons incorrect'; END IF;
END $$;
-- Preserve an existing reader of the embedded wallet history, without granting recharge access.
INSERT INTO system_role_menus (role_id, menu_id, created_at)
SELECT r.id,m.id,1 FROM system_roles r CROSS JOIN system_menus m
WHERE r.code='fixture_reader' AND m.permission='pay:wallet-transaction:query';
\ir ../sql/postgresql/V005__wallet_records.sql
\ir ../sql/postgresql/V005__wallet_records.sql
DO $$
BEGIN
    IF (SELECT array_agg(m.path::text ORDER BY m.sort) FROM system_menus m JOIN system_menus w ON m.parent_id=w.id
        WHERE w.path='wallet' AND m.type=2 AND m.status=1 AND m.visible) IS DISTINCT FROM
        ARRAY['balance','transaction','recharge','recharge-package','freeze']
    OR (SELECT count(*) FROM system_menus WHERE permission='pay:wallet-transaction:query') <> 1
    OR (SELECT array_agg(m.permission::text ORDER BY m.permission) FROM system_roles r
        JOIN system_role_menus g ON g.role_id=r.id JOIN system_menus m ON m.id=g.menu_id
        WHERE r.code='fixture_reader') IS DISTINCT FROM ARRAY['pay:wallet-transaction:query','pay:wallet:query']
    OR (SELECT count(*) FROM system_roles r JOIN system_role_menus g ON g.role_id=r.id
        JOIN system_menus m ON m.id=g.menu_id WHERE r.code='super_admin' AND m.type=2 AND
        m.permission IN ('pay:wallet-transaction:query','pay:wallet-recharge:query')) <> 2
    THEN RAISE EXCEPTION 'Invalid wallet record menus or grants'; END IF;
END $$;
ROLLBACK;
