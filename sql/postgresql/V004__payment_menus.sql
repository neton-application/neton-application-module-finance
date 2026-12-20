-- Keep the published baseline intact. Only operate on the built-in /pay tree.
-- Preserve grants when a button repeats the exact permission of its page.
WITH duplicate AS (
    SELECT b.id, p.id AS page_id
    FROM system_menus b JOIN system_menus p ON p.id = b.parent_id
    JOIN system_menus d ON d.id = p.parent_id
    LEFT JOIN system_menus root ON root.id = d.parent_id
    WHERE b.type = 3 AND p.type = 2 AND b.permission = p.permission
      AND ((d.path = '/pay' AND d.parent_id = 0 AND p.component = 'pay/withdraw/index'
            AND b.name = '提现详情')
        OR (root.path = '/pay' AND root.parent_id = 0 AND d.path = 'wallet'
            AND ((p.component = 'pay/wallet/balance/index' AND b.name IN ('钱包查询','钱包详情','财务总览'))
              OR (p.component = 'pay/wallet/freeze/index' AND b.name = '冻结查询'))))
      AND NOT EXISTS (SELECT 1 FROM system_menus child WHERE child.parent_id = b.id)
), grants AS (
    INSERT INTO system_role_menus (role_id, menu_id, created_at)
    SELECT rm.role_id, d.page_id, min(rm.created_at)
    FROM duplicate d JOIN system_role_menus rm ON rm.menu_id = d.id
    WHERE NOT EXISTS (SELECT 1 FROM system_role_menus r WHERE r.role_id = rm.role_id AND r.menu_id = d.page_id)
    GROUP BY rm.role_id, d.page_id
), removed AS (
    DELETE FROM system_role_menus WHERE menu_id IN (SELECT id FROM duplicate)
)
DELETE FROM system_menus WHERE id IN (SELECT id FROM duplicate);

-- The former app and notification resources have no API. Drop their role links too.
WITH RECURSIVE retired AS (
    SELECT m.id FROM system_menus m JOIN system_menus root ON root.id = m.parent_id
    WHERE root.parent_id = 0 AND root.path = '/pay' AND root.type = 1
      AND m.type = 2 AND m.component IN ('pay/app/index','pay/notify/index')
    UNION ALL
    SELECT b.id FROM system_menus b JOIN retired r ON b.parent_id = r.id WHERE b.type = 3
), removed AS (
    DELETE FROM system_role_menus WHERE menu_id IN (SELECT id FROM retired)
)
DELETE FROM system_menus WHERE id IN (SELECT id FROM retired);

INSERT INTO system_menus (name,permission,type,parent_id,path,component,icon,sort,status,visible,created_at,updated_at)
SELECT '用户余额','pay:consumption-balance:query',2,
       (SELECT id FROM system_menus WHERE parent_id = 0 AND path = '/pay' AND type = 1),
       'user-balance','pay/consumption-balance/index','lucide:coins',5,1,true,
       (extract(epoch FROM now())*1000)::bigint,(extract(epoch FROM now())*1000)::bigint
WHERE NOT EXISTS (
    SELECT 1 FROM system_menus m JOIN system_menus root ON m.parent_id = root.id
    WHERE root.parent_id = 0 AND root.path = '/pay' AND m.type = 2
      AND m.component = 'pay/consumption-balance/index'
);

UPDATE system_menus m SET name = '用户余额', path = 'user-balance',
    permission = 'pay:consumption-balance:query', visible = true, status = 1
FROM system_menus root WHERE m.parent_id = root.id AND root.parent_id = 0 AND root.path = '/pay'
    AND m.type = 2 AND m.component = 'pay/consumption-balance/index';

INSERT INTO system_menus (name,permission,type,parent_id,sort,status,visible,created_at,updated_at)
SELECT a.name,a.permission,3,m.id,a.sort,1,true,
       (extract(epoch FROM now())*1000)::bigint,(extract(epoch FROM now())*1000)::bigint
FROM system_menus m JOIN system_menus root ON root.id = m.parent_id
CROSS JOIN (VALUES ('手动入账','pay:consumption-balance:credit',1),
                   ('赠送额度','pay:consumption-balance:gift',2),
                   ('撤回额度','pay:consumption-balance:revoke',3)) AS a(name,permission,sort)
WHERE root.parent_id = 0 AND root.path = '/pay' AND m.type = 2
  AND m.component = 'pay/consumption-balance/index'
  AND NOT EXISTS (SELECT 1 FROM system_menus b WHERE b.parent_id = m.id AND b.permission = a.permission);

INSERT INTO system_role_menus (role_id,menu_id,created_at)
SELECT r.id,m.id,(extract(epoch FROM now())*1000)::bigint
FROM system_roles r CROSS JOIN system_menus m
JOIN system_menus p ON (m.id = p.id OR m.parent_id = p.id)
JOIN system_menus root ON root.id = p.parent_id
WHERE r.code = 'super_admin' AND root.parent_id = 0 AND root.path = '/pay'
  AND p.type = 2 AND p.component = 'pay/consumption-balance/index'
  AND (m.id = p.id OR (m.type = 3 AND m.permission IN
    ('pay:consumption-balance:credit','pay:consumption-balance:gift','pay:consumption-balance:revoke')))
  AND NOT EXISTS (SELECT 1 FROM system_role_menus rm WHERE rm.role_id = r.id AND rm.menu_id = m.id);

WITH RECURSIVE tree AS (
    SELECT id, path::text AS route FROM system_menus WHERE parent_id = 0 AND type = 1 AND path = '/pay'
    UNION ALL
    SELECT m.id, t.route || '/' || m.path FROM system_menus m JOIN tree t ON t.id = m.parent_id WHERE m.type IN (1,2)
)
UPDATE system_menus m SET sort = coalesce(i.position,m.sort), icon = 'lucide:' || i.glyph, updated_at = (extract(epoch FROM now())*1000)::bigint
FROM tree t JOIN (VALUES
    ('/pay','circle-dollar-sign',NULL),('/pay/channel','credit-card',1),('/pay/order','receipt-text',2),
    ('/pay/refund','undo-2',3),('/pay/transfer','arrow-right-left',4),('/pay/withdraw','banknote-arrow-down',7),
    ('/pay/user-balance','coins',5),('/pay/wallet','wallet',6),('/pay/wallet/balance','wallet-cards',1),
    ('/pay/wallet/recharge-package','package-plus',2),('/pay/wallet/freeze','snowflake',3)
) AS i(route,glyph,position) ON i.route = t.route
WHERE m.id = t.id AND (m.icon IS DISTINCT FROM 'lucide:' || i.glyph OR m.sort <> i.position);
