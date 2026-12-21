-- Promote the old transaction query action in place to preserve its role grants.
UPDATE system_menus b SET parent_id = w.id, type = 2, name = '钱包流水',
    path = 'transaction', component = 'pay/wallet/transaction/index',
    icon = 'lucide:book-marked', sort = 2, visible = true, updated_at = (extract(epoch FROM now())*1000)::bigint
FROM system_menus p JOIN system_menus w ON p.parent_id = w.id JOIN system_menus r ON w.parent_id = r.id
WHERE r.parent_id = 0 AND r.path = '/pay' AND w.path = 'wallet'
  AND p.component = 'pay/wallet/balance/index' AND b.parent_id = p.id
  AND b.type = 3 AND b.permission = 'pay:wallet-transaction:query';

INSERT INTO system_menus (name, permission, type, parent_id, path, component, icon, sort, status, visible, created_at, updated_at)
SELECT x.name, x.permission, 2, w.id, x.path, x.component, x.icon, x.position, 1, true,
       (extract(epoch FROM now())*1000)::bigint, (extract(epoch FROM now())*1000)::bigint
FROM system_menus w JOIN system_menus r ON w.parent_id = r.id
CROSS JOIN (VALUES
    ('钱包流水','pay:wallet-transaction:query','transaction','pay/wallet/transaction/index','lucide:book-marked',2),
    ('充值订单','pay:wallet-recharge:query','recharge','pay/wallet/recharge/index','lucide:badge-plus',3)
) AS x(name,permission,path,component,icon,position)
WHERE r.parent_id = 0 AND r.path = '/pay' AND w.path = 'wallet' AND w.type = 1
  AND NOT EXISTS (SELECT FROM system_menus m WHERE m.parent_id = w.id AND m.component = x.component);

UPDATE system_menus m SET sort = CASE m.path WHEN 'recharge-package' THEN 4 ELSE 5 END
FROM system_menus w JOIN system_menus r ON w.parent_id = r.id
WHERE r.parent_id = 0 AND r.path = '/pay' AND w.path = 'wallet' AND m.parent_id = w.id
  AND m.type = 2 AND m.path IN ('recharge-package','freeze');

INSERT INTO system_role_menus (role_id,menu_id,created_at)
SELECT a.id,m.id,(extract(epoch FROM now())*1000)::bigint
FROM system_menus m JOIN system_menus w ON m.parent_id=w.id JOIN system_menus r ON w.parent_id=r.id
CROSS JOIN system_roles a
WHERE a.code='super_admin' AND r.parent_id=0 AND r.path='/pay' AND w.path='wallet'
  AND m.component IN ('pay/wallet/transaction/index','pay/wallet/recharge/index')
  AND NOT EXISTS (SELECT FROM system_role_menus rm WHERE rm.role_id=a.id AND rm.menu_id=m.id);
