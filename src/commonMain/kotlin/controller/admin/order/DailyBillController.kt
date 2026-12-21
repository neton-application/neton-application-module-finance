package controller.admin.order

import kotlinx.serialization.Serializable
import neton.core.annotations.*
import neton.core.http.BadRequestException
import neton.core.interfaces.Identity
import neton.database.dbContext

@Serializable
data class BillSummary(
    val id: String, val day: String, val channel: String, val amount: Long, val fee: Long,
    val lines: Long, val open: Long, val expectedFee: Long?, val differences: Long,
)

@Serializable
data class BillEntry(
    val entry: String, val merchant: String, val issue: String, val price: Long?, val amount: Long?,
    val expectedFee: Long?, val fee: Long?, val decision: String, val note: String?,
    val actor: String?, val evidence: String, val revision: String,
)

@Serializable
data class BillReview(
    val id: String, val entry: String, val evidence: String, val revision: String,
    val decision: String, val note: String,
)

@Controller("/pay/bill")
class DailyBillController {
    init { finance.FinanceAccess.check(finance.Feature.PAYMENT) }

    @Get("/list")
    @Permission("pay:order:query")
    suspend fun list(@Query page: Int = 1): List<BillSummary> = dbContext().fetchAll(
        """SELECT b.id,to_char(b.bill_day,'YYYY-MM-DD') AS day,b.channel_code,
             coalesce(sum(c.amount),0)::bigint AS amount,coalesce(sum(c.fee),0)::bigint AS fee,
             count(c.amount) AS lines,count(*) FILTER (WHERE c.issue<>'MATCH') AS differences,
             CASE WHEN count(c.entry)=count(c.expected_fee) THEN sum(c.expected_fee)::bigint END AS expected_fee,
             count(*) FILTER (WHERE c.issue<>'MATCH' AND c.decision='OPEN') AS pending
           FROM finance_daily_bills b LEFT JOIN finance_bill_checks c ON b.id=c.bill_id
           GROUP BY b.id ORDER BY b.bill_day DESC,b.id DESC LIMIT 20 OFFSET :start""",
        mapOf("start" to (page.coerceIn(1,100000)-1)*20)
    ).map { r ->
        BillSummary(r.long("id").toString(),r.string("day"),r.string("channel_code"),r.long("amount"),
            r.long("fee"),r.long("lines"),r.long("pending"),r.longOrNull("expected_fee"),r.long("differences"))
    }

    @Get("/entries")
    @Permission("pay:order:query")
    suspend fun entries(@Query id: Long, @Query page: Int = 1): List<BillEntry> = dbContext().fetchAll(
        """SELECT * FROM finance_bill_checks WHERE bill_id=:id
           ORDER BY (issue='MATCH'),decision,entry LIMIT 25 OFFSET :start""",
        mapOf("id" to id,"start" to (page.coerceIn(1,100000)-1)*25)
    ).map { r ->
        BillEntry(r.string("entry"),r.string("merchant"),r.string("issue"),r.longOrNull("price"),
            r.longOrNull("amount"),r.longOrNull("expected_fee"),r.longOrNull("fee"),r.string("decision"),
            r.stringOrNull("note"),r.longOrNull("actor")?.toString(),r.string("evidence"),r.long("revision").toString())
    }

    @Post("/review")
    @Permission("pay:order:sync")
    suspend fun review(identity: Identity, @Body request: BillReview) {
        val id = request.id.toLongOrNull() ?: throw BadRequestException("BILL_INVALID")
        val rev = request.revision.toLongOrNull() ?: throw BadRequestException("BILL_INVALID")
        if (request.decision !in setOf("REVIEWED","OPEN") || request.note.trim().length !in 1..500)
            throw BadRequestException("BILL_INVALID")
        val db = dbContext()
        db.transaction {
            db.fetchAll("SELECT id FROM finance_daily_bills WHERE id=:id FOR UPDATE",mapOf("id" to id))
            val written = db.fetchAll(
                """INSERT INTO finance_bill_reviews(bill_id,entry,evidence,decision,note,actor)
                   SELECT bill_id,entry,evidence,:action,:note,:actor FROM finance_bill_checks
                   WHERE bill_id=:id AND entry=:entry AND evidence=:evidence AND revision=:rev
                     AND issue<>'MATCH' AND decision<>:action RETURNING id""",
                mapOf("id" to id,"action" to request.decision,"entry" to request.entry,
                    "evidence" to request.evidence,"rev" to rev,"note" to request.note.trim(),"actor" to identity.id.toLong())
            )
            if (written.isEmpty()) throw BadRequestException("BILL_RELOAD")
        }
    }
}
