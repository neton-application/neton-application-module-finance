package job

import kotlinx.coroutines.CancellationException
import neton.core.component.NetonContext
import neton.database.dbContext
import neton.jobs.JobContext
import neton.jobs.JobExecutor
import neton.logging.Logger
import kotlin.time.Clock

fun interface RefundMessenger {
    suspend fun send(user: Long, key: String, content: String): Long
}

internal fun refundNoticeText(ledger: Long, amount: Long, remaining: Long): String {
    fun yuan(n: Long) = "¥${n / 100}.${(n % 100).toString().padStart(2,'0')}"
    val state = if (remaining == 0L) "充值退款追缴已结清" else "充值退款追缴进度"
    val next = if (remaining == 0L) "" else "，尚需追缴${yuan(remaining)}，后续入账将自动抵扣"
    return "$state。本次扣回${yuan(amount)}$next。详情请查看钱包账变明细，流水 #$ledger。"
}

class RefundNoticeJob(private val log: Logger, private val services: NetonContext) : JobExecutor {
    override suspend fun run(ctx: JobContext) {
        val db = dbContext()
        val now = Clock.System.now().toEpochMilliseconds()
        val params = mapOf("ts" to now)
        // Only unresolved stages are eligible. Reading or claiming a notice is not resolution.
        db.execute("""INSERT INTO finance_refund_notice_stages(refund_id,category,started_at)
            SELECT id,category,:ts FROM finance_refund_alerts
            ON CONFLICT DO NOTHING""", params)
        db.execute(ADMIN_NOTICES, params)

        val messenger = services.getOrNull(RefundMessenger::class) ?: return
        // Lease one head per wallet owner. A lost response reuses the IM server's durable key.
        val rows = db.fetchAll("""WITH heads AS (
            SELECT n.ledger_id FROM finance_refund_notices n
            WHERE n.sent_at IS NULL AND n.next_attempt<=:ts
              AND NOT EXISTS(SELECT FROM finance_refund_notices p WHERE p.user_id=n.user_id
                AND p.sent_at IS NULL AND p.ledger_id<n.ledger_id)
            ORDER BY n.next_attempt,n.ledger_id LIMIT 20 FOR UPDATE SKIP LOCKED
        ) UPDATE finance_refund_notices n SET next_attempt=CAST(:ts AS bigint)+60000, attempts=attempts+1
          FROM heads h WHERE h.ledger_id=n.ledger_id RETURNING n.*""", params)
        for (row in rows) {
            val id = row.long("ledger_id")
            try {
                val content = refundNoticeText(id,row.long("amount"),row.long("remaining"))
                val message = messenger.send(row.long("user_id"),"finance:refund:ledger:$id",content)
                db.execute("""UPDATE finance_refund_notices SET message_id=:msg,sent_at=:ts
                    WHERE ledger_id=:id AND sent_at IS NULL""",
                    mapOf("msg" to message,"ts" to Clock.System.now().toEpochMilliseconds(),"id" to id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("refund.notice.retry ledger=$id error=${e::class.simpleName}")
                db.execute("""UPDATE finance_refund_notices SET next_attempt=CAST(:ts AS bigint)+60000*least(attempts,60)
                    WHERE ledger_id=:id AND sent_at IS NULL AND attempts=:attempt""",
                    mapOf("ts" to now,"id" to id,"attempt" to row.long("attempts")))
            }
        }
    }

    companion object {
        // The unique delivery receipt and the admin inbox write commit as one statement.
        internal const val ADMIN_NOTICES = """
        WITH recipients AS (
          SELECT DISTINCT u.id FROM system_users u
          JOIN system_user_roles ur ON ur.user_id=u.id
          JOIN system_roles r ON r.id=ur.role_id
          JOIN system_role_menus rm ON rm.role_id=r.id
          JOIN system_menus m ON m.id=rm.menu_id
          WHERE u.status=1 AND u.deleted=0 AND r.status=1 AND m.status=1
            AND m.permission='pay:refund:review'
        ), active AS (
          SELECT a.id AS refund_id,a.category,a.merchant_refund_id,s.started_at,
            CASE a.category WHEN 'DEBT' THEN '余额不足，待追缴'
              WHEN 'LATE' THEN '解冻后退款成功，待复核'
              WHEN 'PENDING' THEN '解冻后渠道受理，待核实' ELSE '退款异常，待复核' END AS reason
          FROM finance_refund_alerts a JOIN finance_refund_notice_stages s ON s.refund_id=a.id AND s.category=a.category
        ), progress AS (
          UPDATE finance_refund_notices SET admin_sent_at=:ts
          WHERE ledger_id IN (SELECT ledger_id FROM finance_refund_notices
              WHERE admin_sent_at IS NULL ORDER BY ledger_id LIMIT 100 FOR UPDATE SKIP LOCKED)
            AND EXISTS (SELECT FROM recipients)
          RETURNING *
        ), notices AS (
          SELECT refund_id,category AS kind,'退款单 '||merchant_refund_id||' '||reason AS body FROM active
          UNION ALL SELECT refund_id,category||'_TIMEOUT','退款单 '||merchant_refund_id||' 超过30分钟未处理，'||reason
            FROM active WHERE started_at<=CAST(:ts AS bigint)-1800000
          UNION ALL SELECT n.refund_id,'LEDGER_'||n.ledger_id,
            '退款单 '||f.merchant_refund_id||CASE WHEN n.remaining=0 THEN ' 追缴已结清' ELSE ' 追缴进度' END
            ||'，本次扣回 '||round(n.amount/100.0,2)||' 元，待追缴 '||round(n.remaining/100.0,2)||' 元'
            FROM progress n JOIN finance_refunds f ON f.id=n.refund_id
        ), added AS (
          INSERT INTO finance_refund_admin_deliveries(refund_id,kind,admin_id,sent_at)
            SELECT n.refund_id,n.kind,r.id,:ts FROM notices n CROSS JOIN recipients r
            ON CONFLICT DO NOTHING RETURNING *
        )
        INSERT INTO system_notify_messages(user_id,template_code,template_nickname,template_content,created_at,updated_at)
          SELECT a.admin_id,'finance.refund','财务中心',n.body||'。请查看财务中心 → 退款订单。',:ts,:ts
            FROM added a JOIN notices n USING(refund_id,kind)
        """
    }
}
