ALTER TABLE finance_refunds
 ADD COLUMN check_count integer NOT NULL DEFAULT 0,
 ADD COLUMN last_result text,
 ADD COLUMN checked_at bigint,
 ADD COLUMN released_at bigint,
 ADD COLUMN review_note text,
 ADD COLUMN reviewer bigint;
CREATE INDEX finance_refund_watch ON finance_refunds(updated_at,id) WHERE status IN (1,4,6);
CREATE TABLE finance_refund_events(
 id bigserial PRIMARY KEY, refund_id bigint NOT NULL REFERENCES finance_refunds(id),
 outcome text NOT NULL, actor bigint, note text, occurred_at bigint NOT NULL
);
CREATE INDEX finance_refund_history ON finance_refund_events(refund_id,id DESC);
INSERT INTO system_menus(name,permission,type,parent_id,sort,status,visible,created_at,updated_at)
SELECT '退款复核及解冻','pay:refund:review',3,id,3,1,true,0,0 FROM system_menus
WHERE type=2 AND permission='pay:refund:query'
 AND NOT EXISTS(SELECT FROM system_menus WHERE permission='pay:refund:review');
INSERT INTO system_role_menus(role_id,menu_id,created_at)
SELECT r.id,m.id,0 FROM system_roles r CROSS JOIN system_menus m
WHERE r.code='super_admin' AND m.permission='pay:refund:review'
 AND NOT EXISTS(SELECT FROM system_role_menus WHERE role_id=r.id AND menu_id=m.id);
