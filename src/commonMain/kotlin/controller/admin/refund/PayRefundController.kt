package controller.admin.refund

import model.PayRefund
import neton.core.interfaces.Identity
import neton.database.dbContext
import neton.core.http.BadRequestException
import logic.PayRefundLogic
import neton.core.annotations.Controller
import kotlinx.serialization.Serializable
import logic.PayOrderLogic
import neton.core.annotations.Body
import neton.core.annotations.Get
import neton.core.annotations.Post
import neton.core.annotations.PathVariable
import neton.core.annotations.Permission
import neton.core.annotations.Query

@Controller("/pay/refund")
class PayRefundController(
    private val payRefundLogic: PayRefundLogic,
    private val payOrderLogic: PayOrderLogic,
) {
    init { finance.FinanceAccess.check(finance.Feature.PAYMENT) }


    @Get("/get/{id}")
    @Permission("pay:refund:query")
    suspend fun get(@PathVariable id: Long): PayRefund? {
        return payRefundLogic.get(id)
    }

    @Get("/page")
    @Permission("pay:refund:query")
    suspend fun page(
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 20,
        @Query channelCode: String? = null,
        @Query merchantRefundId: String? = null,
        @Query status: Int? = null
    ) = payRefundLogic.page(pageNo, pageSize, channelCode, merchantRefundId, status)

    /**
     * 后台发起退款。
     *
     * 返回 null 表示**该平台不支持退款**（四方普遍如此），此时只能线下退款后
     * 用冲正登记 —— 这与"调用失败"是两回事，前者重试没有意义。
     */
    @Post("/sync/{id}")
    @Permission("pay:refund:sync")
    suspend fun sync(@PathVariable id: Long) = payOrderLogic.syncRefund(id)

    @Post("/review/{id}")
    @Permission("pay:refund:review")
    suspend fun review(identity: neton.core.interfaces.Identity, @PathVariable id: Long, @Body body: RefundReview) =
        payOrderLogic.reviewRefund(id, identity.id.toLong(), body.action, body.note, body.version)

    @Get("/alerts")
    @Permission("pay:refund:review")
    suspend fun alerts(@Query page: Int = 1): List<RefundAlert> = dbContext().fetchAll(
        """SELECT *, count(*) OVER() AS total FROM finance_refund_alerts
           ORDER BY (acknowledged_by IS NULL) DESC, since,id LIMIT 20 OFFSET :start""",
        mapOf("start" to (page.coerceIn(1,100000)-1)*20)
    ).map { r -> RefundAlert(r.long("id"),r.string("merchant_refund_id"),r.string("category"),
        r.long("due"),r.long("paid"),r.long("since"),r.longOrNull("acknowledged_by"),r.long("total")) }

    @Get("/history")
    @Permission("pay:refund:review")
    suspend fun history(@Query id: Long, @Query page: Int = 1): List<RefundRecord> = dbContext().fetchAll(
        """SELECT e.*,d.due,d.paid FROM finance_refund_events e
           LEFT JOIN finance_refund_recoveries d ON d.refund_id=e.refund_id
           WHERE e.refund_id=:id ORDER BY e.id DESC LIMIT 20 OFFSET :start""",
        mapOf("id" to id,"start" to (page.coerceIn(1,100000)-1)*20)
    ).map { r -> RefundRecord(r.long("id"),r.string("outcome"),r.longOrNull("actor"),r.stringOrNull("note"),
        r.long("occurred_at"),r.longOrNull("amount"),r.longOrNull("ledger_id"),r.longOrNull("credit_id"),
        r.longOrNull("due"),r.longOrNull("paid")) }

    @Post("/ack/{id}")
    @Permission("pay:refund:review")
    suspend fun acknowledge(identity: Identity, @PathVariable id: Long, @Body body: AlertDecision) {
        if (body.note.trim().length !in 8..500) throw BadRequestException("REFUND_REVIEW_INVALID")
        val written = dbContext().fetchAll("""INSERT INTO finance_refund_events(refund_id,outcome,actor,note,occurred_at)
            SELECT id,'ACK_'||category,:actor,:note,(extract(epoch FROM now())*1000)::bigint FROM finance_refund_alerts
            WHERE id=:id AND category=:category AND acknowledged_by IS NULL ON CONFLICT DO NOTHING RETURNING id""",
            mapOf("id" to id,"actor" to identity.id.toLong(),"note" to body.note.trim(),"category" to body.category))
        if (written.isEmpty()) throw BadRequestException("REFUND_REVIEW_INVALID")
    }

    @Post("/retry/{id}")
    @Permission("pay:refund:review")
    suspend fun retry(identity: Identity, @PathVariable id: Long, @Body body: AlertDecision): Long =
        payOrderLogic.retryRecovery(id,identity.id.toLong(),body.note,body.outstanding)

    @Post("/create")
    @neton.core.annotations.Permission("pay:refund:create")
    suspend fun create(@Body request: CreateRefundRequest) = payOrderLogic.refund(
        merchantOrderId = request.merchantOrderId,
        merchantRefundId = request.merchantRefundId,
        refundAmount = request.refundAmount,
        reason = request.reason,
    )

}

@Serializable
data class CreateRefundRequest(
    val merchantOrderId: String,
    /** 退款单号，**幂等锚点**：同号重复提交只会退一次。 */
    val merchantRefundId: String,
    /** 退款金额（分），可小于订单金额即部分退款。 */
    val refundAmount: Long,
    val reason: String? = null,
)

@Serializable
data class RefundReview(val action: String, val note: String, val version: Int)

@Serializable
data class AlertDecision(val category: String, val note: String, val outstanding: Long)

@Serializable
data class RefundAlert(val id: Long, val number: String, val category: String, val due: Long, val paid: Long,
    val since: Long, val actor: Long?, val total: Long)

@Serializable
data class RefundRecord(val id: Long, val outcome: String, val actor: Long?, val note: String?, val time: Long,
    val amount: Long?, val ledger: Long?, val credit: Long?, val due: Long?, val paid: Long?)
