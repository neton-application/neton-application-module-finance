package controller.app.notify

import channel.PAY_NOTIFY_ROUTE
import channel.PlatformNotifyRequest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import logic.PayOrderLogic
import neton.core.annotations.AllowAnonymous
import neton.core.annotations.Body
import neton.core.annotations.Controller
import neton.core.annotations.PathVariable
import neton.core.annotations.Post
import neton.core.http.NotFoundException
import neton.core.http.HttpResponse
import neton.core.http.HttpRequest
import neton.core.http.BadRequestException
import neton.core.http.UnsupportedMediaTypeException
import logic.PaymentErrorCodes
import setting.PaymentSettingKeys

/**
 * 支付渠道异步回调入口。第三方支付服务器回调（无用户会话）→ 匿名；
 * 由渠道 client 验签，验签失败拒绝。
 *
 * 基础路径取自 [PAY_NOTIFY_ROUTE] 而不是就地写字面量：下单时发给渠道的 notify_url
 * 由 [channel.payNotifyUrlOf] 从同一个常量拼出来。两边各写一份字符串的话，
 * 改路由不会有任何编译错误，只会在生产上表现为「用户付了钱、订单一直待支付」
 * —— 渠道打过来 404，重试几次就放弃，而对账任务（[job.PAY_RECONCILE_JOB_ID]）
 * 十来分钟才查一次单，且刚下单 2 分钟内的会被跳过。
 */
@AllowAnonymous
@Controller(PAY_NOTIFY_ROUTE)
class PayChannelNotifyController(private val payOrderLogic: PayOrderLogic) {
    init { finance.FinanceAccess.check(finance.Feature.PAYMENT) }


    /**
     * 渠道回调。
     *
     * 回执格式由渠道自己给（[channel.PayPlatform.ackBody]）：答错了渠道会认为
     * 投递失败并持续重试，而各家要求并不一致，不能在这里统一硬编码。
     */
    @Post("/{channelCode}")
    suspend fun notify(
        request: HttpRequest,
        response: HttpResponse,
        @PathVariable channelCode: String,
    ) {
        if (payOrderLogic.isWechat(channelCode)) {
            val names = listOf("Wechatpay-Timestamp","Wechatpay-Nonce","Wechatpay-Serial","Wechatpay-Signature")
            val payload = PlatformNotifyRequest(body = request.text(), headers = names.associateWith { request.header(it).orEmpty() })
            val accepted = payOrderLogic.handleChannelNotify(channelCode, payload)
            if (!accepted) response.status = neton.core.http.HttpStatus.BAD_REQUEST
            response.text(if (accepted) """{"code":"SUCCESS"}""" else """{"code":"FAIL"}""", "application/json")
            return
        }
        val ok = payOrderLogic.handleChannelNotify(channelCode, PlatformNotifyRequest(params = request.notifyParams()))
        response.text(payOrderLogic.ackBody(channelCode, ok), "text/plain; charset=utf-8")
    }

    /**
     * 联调用：模拟渠道支付成功回调（真实上线由第三方回调 /{channelCode}）。
     *
     * **必须由全局设置 [PaymentSettingKeys.MOCK_PAY_ENABLED] 显式打开。** 这个端点匿名、不验签，
     * 只要给出 merchantOrderId 就能把任意订单置为已支付并触发业务解锁 ——
     * 在生产环境开着它等于把「免费领取」挂在公网上。关闭时返回 404。
     */
    @Post("/{channelCode}/mock-success")
    suspend fun mockSuccess(
        @PathVariable channelCode: String,
        @Body params: Map<String, String>
    ): Boolean {
        if (!payOrderLogic.mockEnabled()) throw NotFoundException(PaymentErrorCodes.MOCK_PAY_DISABLED)
        return payOrderLogic.handleChannelNotify(
            channelCode,
            PlatformNotifyRequest(params = params + ("status" to "success")),
        )
    }

    /**
     * 退款回调（异步退款的平台用，如微信）。
     *
     * 与支付回调同为公网入口，同样由平台验签/解密后才认。
     */
    @Post("/{channelCode}/refund")
    suspend fun refundNotify(
        request: HttpRequest,
        response: HttpResponse,
        @PathVariable channelCode: String,
    ) {
        if (payOrderLogic.isWechat(channelCode)) {
            val names = listOf("Wechatpay-Timestamp","Wechatpay-Nonce","Wechatpay-Serial","Wechatpay-Signature")
            val payload = PlatformNotifyRequest(body = request.text(), headers = names.associateWith { request.header(it).orEmpty() })
            val accepted = payOrderLogic.handleRefundNotify(channelCode, payload)
            if (!accepted) response.status = neton.core.http.HttpStatus.BAD_REQUEST
            response.text(if (accepted) """{"code":"SUCCESS"}""" else """{"code":"FAIL"}""", "application/json")
            return
        }
        val ok = payOrderLogic.handleRefundNotify(channelCode, PlatformNotifyRequest(params = request.notifyParams()))
        response.text(payOrderLogic.ackBody(channelCode, ok), "text/plain; charset=utf-8")
    }

}

private suspend fun HttpRequest.notifyParams(): Map<String, String> =
    when (contentType?.substringBefore(';')?.trim()?.lowercase()) {
        "application/x-www-form-urlencoded" -> {
            val fields = form()
            fields.names().associateWith { name ->
                fields.getAll(name).singleOrNull() ?: throw BadRequestException("PAY_NOTIFY_BODY_INVALID")
            }
        }
        "application/json" -> try {
            Json.decodeFromString<Map<String, String>>(text())
        } catch (_: SerializationException) {
            throw BadRequestException("PAY_NOTIFY_BODY_INVALID")
        }
        else -> throw UnsupportedMediaTypeException()
    }
