package controller.admin.order

import model.PayOrder
import logic.PayOrderLogic
import controller.admin.order.dto.PayOrderSubmitRequest
import controller.admin.order.dto.PayOrderDetailVO
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.annotations.Permission
import neton.core.annotations.Post
import neton.core.annotations.Body
import neton.core.annotations.PathVariable
import neton.core.annotations.Query

@Controller("/pay/order")
class PayOrderController(private val payOrderLogic: PayOrderLogic) {
    init { finance.FinanceAccess.check(finance.Feature.PAYMENT) }


    @Get("/get/{id}")
    @Permission("pay:order:query")
    suspend fun get(@PathVariable id: Long, @Query sync: Boolean? = null): PayOrder? {
        return payOrderLogic.get(id)
    }

    @Get("/get-detail/{id}")
    @Permission("pay:order:query")
    suspend fun getDetail(@PathVariable id: Long): PayOrderDetailVO? {
        return payOrderLogic.getDetail(id)
    }

    @Post("/submit")
    @Permission("pay:order:create")
    suspend fun submit(http: neton.core.http.HttpRequest, @Body request: PayOrderSubmitRequest): logic.PayOrderLogic.PrepayVO {
        val order = PayOrder(
            merchantOrderId = request.merchantOrderId,
            subject = request.subject,
            body = request.body,
            price = request.price,
            channelCode = request.channelCode,
            userIp = channel.payerIp(http.clientAddress),
            expireTime = request.expireTime
        )
        return payOrderLogic.submit(order)
    }

    /** 同步支付状态：向支付平台查单，平台确认已付才入账（见 [PayOrderLogic.syncOrder]）。 */
    @Post("/sync/{id}")
    @Permission("pay:order:sync")
    suspend fun sync(@PathVariable id: Long): PayOrderLogic.SyncResult = payOrderLogic.syncOrder(id)

    @Get("/page")
    @Permission("pay:order:query")
    suspend fun page(
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 20,
        @Query channelCode: String? = null,
        @Query merchantOrderId: String? = null,
        @Query status: Int? = null
    ) = payOrderLogic.page(pageNo, pageSize, channelCode, merchantOrderId, status)
}
