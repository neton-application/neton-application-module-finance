package controller.app.order

import model.PayOrder
import logic.PayOrderLogic
import controller.admin.order.dto.PayOrderSubmitRequest
import neton.core.annotations.Body
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.annotations.Post
import neton.core.annotations.PathVariable

@Controller("/pay/order")
class PayOrderController(private val payOrderLogic: PayOrderLogic) {
    init { finance.FinanceAccess.check(finance.Feature.PAYMENT) }


    @Get("/get/{id}")
    suspend fun get(@PathVariable id: Long): PayOrder? {
        return payOrderLogic.get(id)
    }

    @Post("/submit")
    suspend fun submit(http: neton.core.http.HttpRequest, @Body request: PayOrderSubmitRequest): PayOrderLogic.PrepayVO {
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
}
