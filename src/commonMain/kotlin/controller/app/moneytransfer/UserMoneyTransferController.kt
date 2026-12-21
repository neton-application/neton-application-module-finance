package controller.app.moneytransfer

import controller.app.moneytransfer.dto.SendMoneyTransferRequest
import logic.MoneyTransferDetailVO
import logic.MoneyTransferLogic
import model.MoneyTransferOrder
import neton.core.annotations.Body
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.annotations.PathVariable
import neton.core.annotations.Post
import neton.core.annotations.Query
import neton.core.interfaces.Identity

/**
 * 用户转账（RP-2，PLATFORM-only 由产品端 gating）。鉴权=本人。
 * 无需接收确认，发送即原子到账（扣发送方 + 入账接收方 + 双边 ledger + 审计）。
 */
@Controller("/money-transfer")
class UserMoneyTransferController(private val logic: MoneyTransferLogic) {
    init { finance.FinanceAccess.check(finance.Feature.TRANSFER) }


    @Post("/send")
    suspend fun send(identity: Identity, @Body req: SendMoneyTransferRequest): MoneyTransferDetailVO {
        // #85-A2: 向后兼容——保留完整订单字段（旧客户端不破）+ 追加 orderId/deliveryStatus/messageId。
        val r = logic.transfer(identity.id.toLong(), req.toUserId, req.channelId, req.amount, req.remark)
        return MoneyTransferDetailVO.from(r.order, r.delivery.statusText, r.delivery.serverMessageIdOrNull?.toString())
    }

    @Get("/detail/{id}")
    suspend fun detail(@PathVariable id: Long): MoneyTransferDetailVO? {
        // #85-A2: 详情附带 deliveryStatus/messageId（运行时从 outbox 派生，不写订单表）。
        val order = logic.detail(id) ?: return null
        val (ds, mid) = logic.deliveryOf(id)
        return MoneyTransferDetailVO.from(order, ds, mid)
    }

    @Get("/list")
    suspend fun list(identity: Identity, @Query pageNo: Int = 1, @Query pageSize: Int = 20) =
        logic.pageMine(identity.id.toLong(), pageNo, pageSize)
}
