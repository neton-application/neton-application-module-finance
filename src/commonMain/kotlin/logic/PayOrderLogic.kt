package logic

import finance.payment.PaidAmountCheck

import channel.PayDisplayMode
import channel.PayEndpointForbiddenException
import channel.RefundCommand
import channel.PayPlatform
import channel.PayPlatformRegistry
import channel.PlatformNotifyRequest
import channel.PlatformNotifyResult
import channel.PlatformOrderState
import setting.PaymentSettingKeys
import setting.currentValue
import channel.PrepayResult
import model.PayChannel
import model.PayRefund
import table.PayChannelTable
import table.PayRefundTable
import dto.PageResponse
import model.PayOrder
import event.PayOrderClosedEvent
import event.PayOrderPaidEvent
import event.PayOrderRefundedEvent
import neton.core.event.DomainEventBus
import table.PayOrderTable
import table.PayWalletRechargeTable
import controller.admin.order.dto.PayOrderDetailVO
import neton.core.http.BadRequestException
import neton.core.http.NotFoundException
import neton.core.http.ValidationError
import neton.database.dsl.*
import neton.database.api.DbContext
import neton.database.dbContext
import neton.logging.Logger

/**
 * 支付订单编排。下单经渠道 client 拿支付地址；渠道异步回调 → [updateSuccess] 事务内
 * 发布 [PayOrderPaidEvent]，由订阅的业务方模块自行解锁（没有订阅者 = 纯网关行为）。
 *
 * 非 @Logic —— 需要注入 [PayChannelRegistry] 与 [DomainEventBus]，
 * 由 FinanceRuntimeBootstrap 手动装配（KSP @Logic 只支持单 logger）。
 */
@OptIn(kotlin.time.ExperimentalTime::class)
class PayOrderLogic(
    private val log: Logger,
    private val platforms: PayPlatformRegistry = PayPlatformRegistry.sandboxOnly(),
    /**
     * 事件总线。**非可空**：写成 `DomainEventBus?` 配上 `events.publish(...)`，
     * 漏注入时发布就是静默空转，下游（如钱包到账）整条不生效且没有任何信号。
     * 空总线本身已经是无副作用的空操作，不需要再用 null 表达一次。
     */
    private val events: DomainEventBus,
    private val db: DbContext = dbContext(),
    private val allowMock: Boolean = false,
) {

    companion object {
        const val STATUS_WAITING = 0
        const val STATUS_SUCCESS = 1
        const val STATUS_REFUND = 2
        const val STATUS_CLOSED = 3

        /** 退款单状态：1=处理中（异步平台已受理）2=成功。 */
        const val REFUND_STATUS_PROCESSING = 1
        const val REFUND_STATUS_SUCCESS = 2
    }

    /**
     * 下单结果：订单 id + 渠道支付地址（客户端拉起支付）。
     *
     * 必须可序列化：它是下单接口的响应体，少了注解会被当普通对象走 toString，
     * 客户端拿到的是 `PrepayVO(orderId=7, ...)` 这样一串没法解析的文本。
     */
    @kotlinx.serialization.Serializable
    data class PrepayVO(
        val orderId: Long,
        /** 呈现方式：跳转 / 二维码 / SDK 参数，前端据此决定怎么送用户去付款。 */
        val displayMode: PayDisplayMode,
        val payload: String,
        val channelOrderNo: String,
    )

    /**
     * 解析渠道 client，并施加**模拟支付与真实渠道互斥**。
     *
     * 模拟支付开着时，真实渠道一律不可用；关着时，模拟渠道一律不可用。
     * 模拟开关只在部署明确允许的开发或测试环境生效。
     */
    private suspend fun resolveRoute(channelCode: String?): Route? {
        val code = channelCode ?: return null
        val channel = PayChannelTable.oneWhere { PayChannel::code eq code } ?: return null
        if (channel.status != 1) return null
        val platform = platforms.platform(channel.platformCode) ?: return null
        val mockEnabled = mockEnabled()
        // 用平台自报的 sandbox 属性，而不是判断具体实现类 ——
        // 否则每接一家支付公司都要回来改这里。
        return if (mockEnabled == platform.sandbox) Route(platform, channel) else null
    }

    /**
     * 用户此刻真能拿来下单的通道：启用、平台已登记，且符合模拟 / 真实互斥（与 [resolveRoute] 同一判定）。
     * 收银台只列这些 —— 否则关掉模拟支付后沙箱通道仍出现在列表里，用户选了只会下单失败。
     */
    suspend fun payableChannels(): List<PayChannel> {
        val mockEnabled = mockEnabled()
        return PayChannelTable.query { where { PayChannel::status eq 1 } }.list()
            .filter { channel ->
                val platform = platforms.platform(channel.platformCode)
                platform != null && platform.sandbox == mockEnabled && platform.readyForPrepay(channel)
            }
    }

    suspend fun mockEnabled(): Boolean = allowMock && PaymentSettingKeys.MOCK_PAY_ENABLED.currentValue()

    /** 一次支付要用的两样东西：平台知道"怎么调"，通道提供"用哪套凭据、走哪条线"。 */
    private data class Route(val platform: PayPlatform, val channel: PayChannel)

    /**
     * 调平台。网关地址被运维出站策略拒绝（[PayEndpointForbiddenException]）时在这里记下原因与地址
     * （只进服务端日志），再原样抛出：对外只有机器码 PAY_ENDPOINT_FORBIDDEN。
     */
    private suspend fun <T> platformCall(route: Route, op: String, call: suspend () -> T): T = try {
        call()
    } catch (e: PayEndpointForbiddenException) {
        log.error("pay.platform.endpoint_forbidden", mapOf(
            "op" to op, "channel" to route.channel.code, "platform" to e.platformCode,
            "reason" to e.reason.name, "detail" to e.detail,
        ))
        throw e
    }

    /** 下单：落 WAITING 订单 → 调渠道 client 拿支付地址，回写渠道单号。 */
    suspend fun submit(order: PayOrder): PrepayVO {
        if (order.merchantOrderId.startsWith(WalletRechargePaidListener.PREFIX)) {
            throw BadRequestException(PaymentErrorCodes.PAY_ORDER_RESERVED)
        }
        val route = resolveRoute(order.channelCode)
            ?: throw BadRequestException(PaymentErrorCodes.PAY_CHANNEL_UNAVAILABLE)
        requireReady(route)
        return prepay(PayOrderTable.insert(order.copy(feeRateBps = route.channel.feeRate, status = STATUS_WAITING, expireTime = deadline(order.expireTime))), route)
    }

    /** Reserve one order before calling the gateway. A sandbox checkout can be reopened safely. */
    internal suspend fun submitRecharge(id: Long, walletId: Long, channel: String, ip: String? = null): PrepayVO {
        finance.FinanceAccess.check(finance.Feature.RECHARGE)
        val route = resolveRoute(channel) ?: throw BadRequestException(PaymentErrorCodes.PAY_CHANNEL_UNAVAILABLE)
        requireReady(route)
        val merchant = WalletRechargePaidListener.merchantOrderId(id)
        val order = db.transaction {
            db.fetchAll("SELECT id FROM finance_wallet_recharges WHERE id=:id FOR UPDATE", mapOf("id" to id))
            val recharge = PayWalletRechargeTable.get(id)?.takeIf { it.walletId == walletId }
                ?: walletNotFound(PaymentErrorCodes.WALLET_RECHARGE_NOT_FOUND)
            if (recharge.payStatus == finance.wallet.PayWalletRechargeStateMachine.PAY_STATUS_CLOSED) throw neton.core.http.BadRequestException(PaymentErrorCodes.PAY_ORDER_EXPIRED)
            if (recharge.payStatus != 0) walletConflict(PaymentErrorCodes.WALLET_RECHARGE_ALREADY_PAID)
            val existing = PayOrderTable.oneWhere { PayOrder::merchantOrderId eq merchant }
            if (existing != null) {
                if (!route.platform.sandbox || existing.channelCode != channel || existing.status != STATUS_WAITING ||
                    (existing.expireTime ?: Long.MAX_VALUE) <= nowMs() || existing.price != recharge.payPrice || existing.id != recharge.payOrderId) {
                    walletConflict(PaymentErrorCodes.WALLET_RECHARGE_ORDER_MISMATCH)
                }
                return@transaction existing
            }
            if (recharge.payOrderId != null) walletConflict(PaymentErrorCodes.WALLET_RECHARGE_ORDER_MISMATCH)
            val created = PayOrderTable.insert(PayOrder(merchantOrderId = merchant, subject = "钱包充值",
                price = recharge.payPrice, channelCode = channel, userIp = ip, feeRateBps = route.channel.feeRate, status = STATUS_WAITING, expireTime = deadline(null)))
            PayWalletRechargeTable.update(recharge.copy(payOrderId = created.id, payChannelCode = channel))
            created
        }
        return prepay(order, route)
    }

    private suspend fun prepay(inserted: PayOrder, route: Route): PrepayVO {
        val prepay: PrepayResult = platformCall(route, "prepay") { route.platform.prepay(inserted, route.channel) }
        // A fast callback may already have marked the order paid.
        PayOrderTable.query {
            where { and(PayOrder::id eq inserted.id, PayOrder::status eq STATUS_WAITING) }
        }.update { set(PayOrder::channelOrderNo, prepay.platformOrderNo) }
        log.info("pay.order.submit", mapOf("id" to inserted.id, "merchantOrderId" to inserted.merchantOrderId,
            "channel" to (inserted.channelCode ?: "")))
        return PrepayVO(inserted.id, prepay.displayMode, prepay.payload, prepay.platformOrderNo)
    }

    /**
     * 渠道回调入口：验签解析 → 命中订单 → 按渠道所报状态推进（幂等）。
     *
     * 只认渠道自己解析出来的状态，不看调用方传了什么 —— 回调地址是公开的。
     */
    suspend fun handleChannelNotify(channelCode: String, request: PlatformNotifyRequest): Boolean {
        val route = resolveRoute(channelCode) ?: return false
        val result = route.platform.parseNotify(request, route.channel) ?: return false
        if (result.state == PlatformOrderState.REFUNDED && route.platform is channel.AlipayPayPlatform) {
            val original = PayOrderTable.oneWhere { PayOrder::merchantOrderId eq result.merchantOrderId } ?: return false
            if (original.channelCode != channelCode || original.channelOrderNo != result.platformOrderNo) return false
            // 支付宝通知只触发逐笔核实，不按累计退款金额记账。
            val rows = PayRefundTable.query { where { PayRefund::orderId eq original.id } }.list()
            return rows.isNotEmpty() && rows.all { it.status !in setOf(1,4,6) || syncRefund(it.id)?.status == 2 }
        }
        if (result.state != PlatformOrderState.SUCCESS) return false
        val order = PayOrderTable.oneWhere { PayOrder::merchantOrderId eq result.merchantOrderId }
            ?: throw NotFoundException(PaymentErrorCodes.PAY_ORDER_NOT_FOUND)
        if (order.channelCode != channelCode) return false
        if (!amountMatches(order, result, route.platform.sandbox, "notify")) return false
        if (route.platform.sandbox && !recordSandboxReceipt(order.merchantOrderId, channelCode)) return false
        return when (updateSuccess(order.id, result.platformOrderNo, result.paidAt ?: return false)) {
            PaidTransition.APPLIED, PaidTransition.DUPLICATE -> true
            PaidTransition.REJECTED -> false
        }
    }

    /**
     * 金额对不上不入账，记 ERROR：这不是渠道抖动，而是篡改、串单或渠道配置错，必须有人看。
     * 回调路径返回 false 让平台继续重试（不会被确认吞掉）；对账路径跳过，订单保持待支付。
     */
    private fun amountMatches(order: PayOrder, result: PlatformNotifyResult, sandbox: Boolean, via: String): Boolean {
        if (PaidAmountCheck.accepts(order.price, result.paidAmount, sandbox)) return true
        log.error("pay.order.amount_mismatch", mapOf(
            "id" to order.id, "merchantOrderId" to order.merchantOrderId, "channel" to order.channelCode,
            "orderPrice" to order.price, "paidAmount" to (result.paidAmount ?: "unknown"), "via" to via,
        ))
        return false
    }

    /** 回调应答内容，交由渠道决定；渠道不可用时给一个通用失败回执。 */
    suspend fun isWechat(code: String) = PayChannelTable.oneWhere { PayChannel::code eq code }?.platformCode == "wechatpay"

    suspend fun ackBody(channelCode: String, accepted: Boolean): String =
        resolveRoute(channelCode)?.platform?.ackBody(accepted) ?: "fail"

    suspend fun get(id: Long): PayOrder? {
        return PayOrderTable.get(id)
    }

    suspend fun getDetail(id: Long): PayOrderDetailVO? {
        val order = PayOrderTable.get(id) ?: return null
        return PayOrderDetailVO(
            id = order.id,
            merchantOrderId = order.merchantOrderId,
            subject = order.subject,
            body = order.body,
            price = order.price,
            channelCode = order.channelCode,
            channelOrderNo = order.channelOrderNo,
            status = order.status,
            userIp = order.userIp,
            expireTime = order.expireTime,
            successTime = order.successTime,
            notifyTime = order.notifyTime,
            createdAt = order.createdAt,
            updatedAt = order.updatedAt
        )
    }

    suspend fun page(
        page: Int,
        size: Int,
        channelCode: String? = null,
        merchantOrderId: String? = null,
        status: Int? = null
    ): PageResponse<PayOrder> {
        val result = PayOrderTable.query {
            where {
                and(
                    whenNotBlank(channelCode) { PayOrder::channelCode eq it },
                    whenNotBlank(merchantOrderId) { PayOrder::merchantOrderId eq it },
                    whenPresent(status) { PayOrder::status eq it }
                )
            }
            orderBy(PayOrder::id.desc())
        }.page(page, size)
        return PageResponse(result.items, result.total, page, size,
            if (size > 0) ((result.total + size - 1) / size).toInt() else 0)
    }

    /**
     * 标记支付成功并在**同一事务内**发布 [PayOrderPaidEvent]。
     * 关键监听者抛异常 → 整个事务回滚，不出现「付了钱没解锁」。
     */
    private enum class PaidTransition { APPLIED, DUPLICATE, REJECTED }

    private suspend fun lockOrder(id: Long): PayOrder? {
        check(db.inTransaction())
        if (db.fetchAll("SELECT id FROM finance_orders WHERE id=:id FOR UPDATE", mapOf("id" to id)).isEmpty()) return null
        return PayOrderTable.get(id)
    }

    private suspend fun updateSuccess(id: Long, channelOrderNo: String, successTime: Long): PaidTransition =
        db.transaction {
            val order = lockOrder(id) ?: return@transaction PaidTransition.REJECTED
            if (order.status in setOf(STATUS_SUCCESS, STATUS_REFUND)) {
                return@transaction if (order.channelOrderNo == channelOrderNo) PaidTransition.DUPLICATE
                else PaidTransition.REJECTED
            }
            if (order.status != STATUS_WAITING || channelOrderNo.isBlank()) return@transaction PaidTransition.REJECTED
            val paid = order.copy(
                status = STATUS_SUCCESS,
                channelOrderNo = channelOrderNo,
                successTime = successTime,
                notifyTime = successTime
            )
            PayOrderTable.update(paid)
            events.publish(PayOrderPaidEvent(paid))
            log.info("pay.order.success", mapOf("id" to id, "channelOrderNo" to channelOrderNo))
            PaidTransition.APPLIED
        }

    /**
     * 标记已退款并发布 [PayOrderRefundedEvent]，业务方据此回收已发放的权益。
     *
     * 与 [updateSuccess] 一样放进事务：退款和权益回收必须同生共死，
     * 否则会出现「退了钱但 VIP 还在」。原实现既没有事务也不通知任何人。
     */
    private suspend fun updateRefund(id: Long) {
        val order = lockOrder(id) ?: return
        if (order.status != STATUS_SUCCESS) return
        val refundAmount = PayRefundTable.query { where { PayRefund::orderId eq id } }.list()
            .filter { it.status == REFUND_STATUS_SUCCESS }.sumOf { it.refundPrice }
        if (refundAmount != order.price) return
        val refunded = order.copy(status = STATUS_REFUND)
        PayOrderTable.update(refunded)
        events.publish(PayOrderRefundedEvent(refunded, refundAmount))
        log.info("pay.order.refund", mapOf("id" to id))
    }

    private fun nowMs() = kotlin.time.Clock.System.now().toEpochMilliseconds()

    private fun requireReady(route: Route) {
        if (!route.platform.readyForPrepay(route.channel)) throw BadRequestException(PaymentErrorCodes.PAY_CHANNEL_UNAVAILABLE)
    }

    private fun deadline(requested: Long?): Long {
        val now = nowMs()
        if (requested != null && requested <= now) throw BadRequestException(PaymentErrorCodes.PAY_ORDER_EXPIRED)
        return requested ?: (now + 30 * 60_000L)
    }

    suspend fun recordSandboxReceipt(merchant: String, channel: String): Boolean {
        if (resolveRoute(channel)?.platform?.sandbox != true) return false
        val id = PayOrderTable.oneWhere { PayOrder::merchantOrderId eq merchant }?.id ?: return false
        return db.transaction {
            val order = lockOrder(id) ?: return@transaction false
            if (order.channelCode != channel) return@transaction false
            if (order.status == STATUS_SUCCESS) return@transaction true
            val receipt = db.fetchAll("SELECT amount FROM finance_sandbox_receipts WHERE order_id=:id",
                mapOf("id" to id)).firstOrNull()
            if (receipt != null) return@transaction order.status == STATUS_WAITING && receipt.long("amount") == order.price
            val now = nowMs()
            if (order.status != STATUS_WAITING || (order.expireTime ?: Long.MAX_VALUE) <= now) return@transaction false
            db.execute("INSERT INTO finance_sandbox_receipts(order_id,paid_at,amount) VALUES (:id,:ts,:amount) " +
                "ON CONFLICT (order_id) DO NOTHING", mapOf("id" to id, "ts" to now, "amount" to order.price))
            true
        }
    }

    private suspend fun closeLocked(id: Long, cutoff: Long): SyncResult {
        val order = lockOrder(id) ?: return SyncResult(id, "NOT_FOUND", -1)
        if (order.status != STATUS_WAITING) return SyncResult(id, "ALREADY_FINAL", order.status)
        if ((order.expireTime ?: Long.MAX_VALUE) > cutoff) return SyncResult(id, "WAITING", order.status)
        val done = order.copy(status = STATUS_CLOSED)
        PayOrderTable.update(done)
        WalletRechargePaidListener.parse(order.merchantOrderId)?.let { rechargeId ->
            db.execute("UPDATE finance_wallet_recharges SET pay_status=:closed, updated_at=:now " +
                "WHERE id=:rid AND pay_order_id=:oid AND pay_status=0 AND pay_channel_code=:channel AND pay_price=:price",
                mapOf("closed" to finance.wallet.PayWalletRechargeStateMachine.PAY_STATUS_CLOSED,
                    "now" to nowMs(), "rid" to rechargeId, "oid" to id,
                    "channel" to order.channelCode.orEmpty(), "price" to order.price))
        }
        events.publish(PayOrderClosedEvent(done))
        return SyncResult(id, "CLOSED", done.status)
    }

    private suspend fun sandboxCheck(order: PayOrder, expiry: Long?): SyncResult = db.transaction {
        val id = order.id
        val fresh = lockOrder(id) ?: return@transaction SyncResult(id, "NOT_FOUND", -1)
        if (fresh.status != STATUS_WAITING) return@transaction SyncResult(id, "ALREADY_FINAL", fresh.status)
        val receipt = db.fetchAll("SELECT amount,paid_at FROM finance_sandbox_receipts WHERE order_id=:id",
            mapOf("id" to id)).firstOrNull()
        when {
            receipt == null && expiry != null -> closeLocked(id, expiry)
            receipt == null -> SyncResult(id, "WAITING", fresh.status)
            receipt.long("amount") != fresh.price -> SyncResult(id, "AMOUNT_MISMATCH", fresh.status)
            updateSuccess(id, "SANDBOX-${fresh.channelCode}-${fresh.merchantOrderId}", receipt.long("paid_at")) ==
                PaidTransition.APPLIED -> SyncResult(id, "PAID", STATUS_SUCCESS)
            else -> SyncResult(id, "QUERY_FAILED", fresh.status)
        }
    }

    suspend fun syncOrder(id: Long): SyncResult = checked(id, null)

    private suspend fun checked(id: Long, expiry: Long?): SyncResult {
        val result = try {
            checkOrder(id, expiry)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("pay.order.check.failed", mapOf("id" to id, "type" to e::class.simpleName.orEmpty()))
            SyncResult(id, "QUERY_FAILED", STATUS_WAITING)
        }
        if (result.status !in setOf("NOT_FOUND", "ALREADY_FINAL")) {
            db.execute("INSERT INTO finance_order_checks(order_id,checked_at,result) VALUES (:id,:ts,:result) " +
                "ON CONFLICT (order_id) DO UPDATE SET attempts=finance_order_checks.attempts+1, " +
                "checked_at=excluded.checked_at,result=excluded.result WHERE finance_order_checks.checked_at<=excluded.checked_at",
                mapOf("id" to id, "ts" to nowMs(), "result" to result.status))
        }
        return result
    }

    // Least recently attempted first so a failing channel cannot starve the next page.
    private suspend fun batch(cutoff: Long, size: Int, expiry: Boolean): Int {
        val field = if (expiry) "expire_time" else "created_at"
        val rows = db.fetchAll("SELECT o.id FROM finance_orders o LEFT JOIN finance_order_checks c ON c.order_id=o.id " +
            "WHERE o.status=0 AND o.$field<=:ts ORDER BY c.checked_at NULLS FIRST,o.id LIMIT :n",
            mapOf("ts" to cutoff, "n" to size.coerceIn(1, 500)))
        return rows.count {
            val result = checked(it.long("id"), if (expiry) cutoff else null)
            result.status == (if (expiry) "CLOSED" else "PAID")
        }
    }

    suspend fun closeExpired(now: Long, batchSize: Int = 200) = batch(now, batchSize, true)

    suspend fun reconcileWaiting(now: Long, batchSize: Int = 100, settleGraceMillis: Long = 120_000L) =
        batch(now - settleGraceMillis, batchSize, false)


    /** Single order check. Unconfirmed results never authorize credit or local closure. */
    @kotlinx.serialization.Serializable
    data class SyncResult(val id: Long, val status: String, val orderStatus: Int, val message: String? = null)

    /**
     * 后台「同步支付状态」：对一笔待支付订单**向支付平台查单**，平台确认已付且金额相符才置为已支付（同一事务内发
     * [PayOrderPaidEvent]，业务方据此入账）。与定时对账 [reconcileWaiting] 同一套判定，只是不等下一轮。
     *
     * 刻意**没有**「手动标记已支付」：没有平台凭证就改订单状态，等于后台可以凭空发钱。线下收款由业务方自己的
     * 手动入账功能处理（如网关的手动充值），不经过支付订单。
     */
    private suspend fun checkOrder(id: Long, expiry: Long?): SyncResult {
        val order = PayOrderTable.get(id) ?: return SyncResult(id, "NOT_FOUND", -1)
        if (order.status != STATUS_WAITING) return SyncResult(id, "ALREADY_FINAL", order.status)
        val route = resolveRoute(order.channelCode)
            ?: return SyncResult(id, "QUERY_FAILED", order.status, "channel ${order.channelCode} is not usable")
        if (route.platform.sandbox) return sandboxCheck(order, expiry)
        val state = platformCall(route, "query") { route.platform.queryOrder(order.merchantOrderId, route.channel) }
            ?: return SyncResult(id, "QUERY_FAILED", order.status)
        if (state.merchantOrderId != order.merchantOrderId) return SyncResult(id, "QUERY_FAILED", order.status)
        if (state.state != PlatformOrderState.SUCCESS) {
            if (expiry == null) return SyncResult(id, "WAITING", order.status)
            val confirmed = ((route.platform is channel.AlipayPayPlatform || route.platform is channel.WechatPayPlatform) && state.state == PlatformOrderState.CLOSED) ||
                (state.state == PlatformOrderState.WAITING && platformCall(route, "close") {
                    route.platform.confirmClose(order.merchantOrderId, route.channel)
                })
            if (!confirmed) return SyncResult(id, "CLOSE_UNCONFIRMED", order.status)
            return db.transaction { closeLocked(id, expiry) }
        }
        if (state.paidAt == null || state.platformOrderNo.isBlank()) return SyncResult(id, "QUERY_FAILED", order.status)
        if (!amountMatches(order, state, route.platform.sandbox, "sync")) return SyncResult(id, "AMOUNT_MISMATCH", order.status)
        if (updateSuccess(order.id, state.platformOrderNo, state.paidAt) != PaidTransition.APPLIED)
            return SyncResult(id, "ALREADY_FINAL", PayOrderTable.get(id)?.status ?: -1)
        log.info("pay.order.sync.paid", mapOf("id" to order.id))
        return SyncResult(id, "PAID", PayOrderTable.get(id)?.status ?: STATUS_SUCCESS)
    }

    // 先提交退款单及冻结，再调用渠道。超时保留冻结，只查单，不盲目重发。
    suspend fun refund(
        merchantOrderId: String,
        merchantRefundId: String,
        refundAmount: Long,
        reason: String? = null,
    ): PayRefund? {
        if (!Regex("[A-Za-z0-9_-]{6,64}").matches(merchantRefundId) || (reason?.encodeToByteArray()?.size ?: 0) > 80)
            throw BadRequestException(PaymentErrorCodes.AMOUNT_INVALID)
        val record = db.transaction {
        val found = PayOrderTable.oneWhere { PayOrder::merchantOrderId eq merchantOrderId }
            ?: throw NotFoundException(PaymentErrorCodes.PAY_ORDER_NOT_FOUND)
        val order = lockOrder(found.id) ?: throw NotFoundException(PaymentErrorCodes.PAY_ORDER_NOT_FOUND)
        val existing = PayRefundTable.oneWhere { PayRefund::merchantRefundId eq merchantRefundId }
        if (existing != null) {
            if (existing.orderId != order.id || existing.refundPrice != refundAmount)
                throw BadRequestException(PaymentErrorCodes.AMOUNT_INVALID)
            return@transaction existing to false
        }
        if (order.status != STATUS_SUCCESS) {
            throw BadRequestException(PaymentErrorCodes.PAY_ORDER_NOT_PAID)
        }
        if (refundAmount <= 0 || refundAmount > order.price) {
            throw BadRequestException(
                PaymentErrorCodes.AMOUNT_INVALID,
                listOf(ValidationError("refundAmount", PaymentErrorCodes.AMOUNT_INVALID, PaymentErrorCodes.AMOUNT_INVALID)),
            )
        }

        // 异步退款的平台受理后，订单在回调到来前仍是「已支付」，此时可以再发起一笔：
        // 每笔单独看都不超过订单金额，合起来却能退超。处理中与成功的都算进已退。
        val alreadyRefunded = PayRefundTable.query { where { PayRefund::orderId eq order.id } }.list()
            .filter { it.status in setOf(1,2,4,5,6) }
            .sumOf { it.refundPrice }
        if (refundAmount > order.price - alreadyRefunded) {
            throw BadRequestException(
                PaymentErrorCodes.AMOUNT_INVALID,
                listOf(ValidationError("refundAmount", PaymentErrorCodes.AMOUNT_INVALID, PaymentErrorCodes.AMOUNT_INVALID)),
            )
        }

        val route = resolveRoute(order.channelCode)
            ?: throw BadRequestException(PaymentErrorCodes.PAY_CHANNEL_UNAVAILABLE)

        if (!route.platform.sandbox && route.platform !is channel.AlipayPayPlatform &&
            route.platform !is channel.WechatPayPlatform) return@transaction null
        val row = PayRefundTable.insert(PayRefund(orderId=order.id, merchantRefundId=merchantRefundId,
            channelCode=order.channelCode, payPrice=order.price, refundPrice=refundAmount, reason=reason))
        PayWalletLogic(log, db).refundInTx(order,row,1)
        row to true
        } ?: return null
        return if (record.second) dispatchRefund(record.first,true) else record.first
    }

    suspend fun syncRefund(id: Long): PayRefund? = PayRefundTable.get(id)?.let {
        if (it.status in setOf(1,4,6)) dispatchRefund(it,false) else it
    }

    private suspend fun dispatchRefund(row: PayRefund, submit: Boolean): PayRefund {
        val order = PayOrderTable.get(row.orderId) ?: return row
        val route = resolveRoute(row.channelCode) ?: return recordCheck(row,"UNAVAILABLE")
        val cmd = RefundCommand(order.merchantOrderId,row.merchantRefundId,row.refundPrice,row.payPrice,row.reason)
        val result = try {
            kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                if (route.platform.sandbox) {
                    if (submit) {
                        db.execute("INSERT INTO finance_sandbox_refunds(refund_id,amount) VALUES (:id,:amount) ON CONFLICT DO NOTHING",
                            mapOf("id" to row.id,"amount" to row.refundPrice))
                        return@withTimeoutOrNull null
                    }
                    val receipt = db.fetchAll("SELECT amount FROM finance_sandbox_refunds WHERE refund_id=:id",
                        mapOf("id" to row.id)).firstOrNull() ?: throw channel.RefundNotFound()
                    channel.RefundResult(row.merchantRefundId,"SANDBOX-REFUND-"+row.merchantRefundId,true,
                        order.merchantOrderId,receipt.long("amount"),order.channelOrderNo)
                } else platformCall(route,"refund") {
                    if (submit) route.platform.refund(cmd,route.channel) else route.platform.queryRefund(cmd,route.channel)
                }
            }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: channel.RefundNotFound) {
            return recordCheck(row,"NOT_FOUND")
        } catch (e: Exception) {
            return recordCheck(row,"ERROR")
        }
        if (result == null) return if (submit && route.platform.sandbox) row else recordCheck(row,"UNKNOWN")
        if (result.merchantRefundId != row.merchantRefundId || !settle(route.channel.code,result))
            return recordCheck(row,"MISMATCH")
        return PayRefundTable.get(row.id) ?: row
    }

    private suspend fun audit(id: Long, outcome: String, actor: Long? = null, note: String? = null) {
        db.execute("""INSERT INTO finance_refund_events(refund_id,outcome,actor,note,occurred_at)
            VALUES (:id,:outcome,:actor,:note,:ts)""",
            mapOf("id" to id,"outcome" to outcome,"actor" to actor,"note" to note,"ts" to nowMs()))
    }

    private suspend fun recordCheck(snapshot: PayRefund, outcome: String): PayRefund = db.transaction {
        lockOrder(snapshot.orderId)
        val row = PayRefundTable.get(snapshot.id) ?: return@transaction snapshot
        if (row.status !in setOf(1,4,6) || row.checkCount != snapshot.checkCount) return@transaction row
        val now = nowMs()
        val review = row.status == 1 && (outcome == "MISMATCH" || now - (row.createdAt ?: now) >= 1_800_000)
        val changed = row.copy(status=if (review) 6 else row.status, lastResult=outcome,
            checkCount=row.checkCount+1, checkedAt=now)
        PayRefundTable.update(changed)
        if (review) log.warn("pay.refund.review",mapOf("id" to row.id,"reason" to outcome))
        audit(row.id,outcome)
        changed
    }

    suspend fun reviewRefund(id: Long, actor: Long, action: String, note: String, version: Int): PayRefund {
        fun reject(): Nothing = throw BadRequestException("REFUND_REVIEW_INVALID")
        val before = PayRefundTable.get(id) ?: reject()
        if (before.checkCount != version || note.trim().length !in 8..500) reject()
        val release = action == "RELEASE" && before.status == 6
        val recover = action == "RECOVER" && before.status == 5
        if (!release && !recover && !(action == "KEEP" && before.status == 6)) reject()
        // Never hold database locks while calling the channel. A concurrent success wins.
        if (release) {
            val fresh = syncRefund(id) ?: reject()
            if (fresh.status != 6) return fresh
        }
        return db.transaction {
            val order = lockOrder(before.orderId) ?: reject()
            val row = PayRefundTable.get(id) ?: reject()
            if (row.status != before.status || row.checkCount != version + (if (release) 1 else 0)) reject()
            val wallet = PayWalletLogic(log,db)
            val now = nowMs()
            audit(id,action,actor,note.trim())
            val next = when {
                release -> {
                    if (!RefundPolicy.releasable(row,now)) reject()
                    // Only consecutive channel misses count, excluding operator notes.
                    val probes = db.fetchAll("""SELECT outcome FROM finance_refund_events
                        WHERE refund_id=:id AND actor IS NULL ORDER BY id DESC LIMIT 3""",mapOf("id" to id))
                    if (probes.size != 3 || probes.any { it.string("outcome") != "NOT_FOUND" }) reject()
                    wallet.refundInTx(order,row,3)
                    row.copy(status=4,releasedAt=now)
                }
                recover -> {
                    wallet.refundInTx(order,row,2,recover=true)
                    row.copy(status=2)
                }
                else -> row
            }.copy(reviewer=actor,reviewNote=note.trim(),checkCount=row.checkCount+1)
            PayRefundTable.update(next)
            if (recover) {
                updateRefund(order.id)
                if (db.fetchAll("SELECT refund_id FROM finance_refund_recoveries WHERE refund_id=:id AND paid<due",
                    mapOf("id" to id)).isNotEmpty()) log.warn("pay.refund.debt",mapOf("id" to id))
            }
            next
        }
    }

    suspend fun retryRecovery(id: Long, actor: Long, note: String, expected: Long) = db.transaction {
        if (note.trim().length !in 8..500) throw BadRequestException("REFUND_REVIEW_INVALID")
        val args = mapOf("id" to id)
        val walletId = db.fetchAll("SELECT wallet_id FROM finance_refund_recoveries WHERE refund_id=:id",args)
            .firstOrNull()?.long("wallet_id") ?: throw BadRequestException("REFUND_REVIEW_INVALID")
        db.fetchAll("SELECT id FROM finance_wallets WHERE id=:id FOR UPDATE",mapOf("id" to walletId))
        val pending = db.fetchAll("SELECT due-paid AS outstanding FROM finance_refund_recoveries WHERE refund_id=:id FOR UPDATE",args)
            .first().long("outstanding")
        if (pending <= 0 || pending != expected) throw BadRequestException("REFUND_REVIEW_INVALID")
        audit(id,"RETRY",actor,note.trim())
        PayWalletLogic(log,db).collectInTx(walletId,only=id,actor=actor)
        db.fetchAll("SELECT due-paid AS outstanding FROM finance_refund_recoveries WHERE refund_id=:id",args)
            .first().long("outstanding")
    }

    suspend fun handleRefundNotify(channelCode: String, request: PlatformNotifyRequest): Boolean {
        val route = resolveRoute(channelCode) ?: return false
        if (route.platform is channel.AlipayPayPlatform) return handleChannelNotify(channelCode,request)
        val result = route.platform.parseRefundNotify(request, route.channel) ?: return false
        return settle(channelCode,result)
    }

    private suspend fun settle(code: String, result: channel.RefundResult): Boolean = db.transaction {
        val found = PayRefundTable.oneWhere { PayRefund::merchantRefundId eq result.merchantRefundId }
            ?: return@transaction false
        val order = lockOrder(found.orderId) ?: return@transaction false
        val row = PayRefundTable.get(found.id) ?: return@transaction false
        if (order.channelCode != code || row.channelCode != code || result.order != order.merchantOrderId ||
            result.amount != row.refundPrice || result.trade.isNullOrBlank() || result.trade != order.channelOrderNo ||
            (result.total != null && result.total != order.price) || result.platformRefundId.isBlank() ||
            (row.channelRefundNo != null && row.channelRefundNo != result.platformRefundId)) return@transaction false
        val status = if (result.success) 2 else if (result.closed) 3 else 1
        if (row.status == 5) return@transaction result.success
        if (row.status == 4) {
            val late = if (result.success) 5 else if (result.closed) 3 else 4
            val outcome = if (late == 5) "LATE_SUCCESS" else if (late == 3) "CLOSED" else "LATE_PENDING"
            PayRefundTable.update(row.copy(status=late,channelRefundNo=result.platformRefundId,
                lastResult=outcome,checkCount=row.checkCount+1,checkedAt=nowMs(),
                successTime=if (result.success) result.completed ?: nowMs() else null))
            if (late == 5 || (late == 4 && row.channelRefundNo == null))
                log.warn("pay.refund.late",mapOf("id" to row.id,"reason" to outcome))
            audit(row.id,outcome)
            return@transaction true
        }
        if (row.status !in setOf(1,6)) return@transaction row.status == status
        if (status == 1) {
            val now = nowMs()
            PayRefundTable.update(row.copy(status=if (row.status == 6 || now-(row.createdAt ?: now)>=1_800_000) 6 else 1,
                lastResult="ACCEPTED",channelRefundNo=result.platformRefundId,checkedAt=now,checkCount=row.checkCount+1))
            audit(row.id,"ACCEPTED")
            return@transaction true
        }
        val outcome = if (status == 2) "SUCCESS" else "CLOSED"
        audit(row.id,outcome)
        PayWalletLogic(log,db).refundInTx(order,row,status)
        PayRefundTable.update(row.copy(status=status,channelRefundNo=result.platformRefundId,lastResult=outcome,checkedAt=nowMs(),checkCount=row.checkCount+1,
            successTime=if (status == 2) result.completed ?: nowMs() else null))
        if (status == 2) updateRefund(order.id)
        true
    }

    suspend fun reconcileRefunds() {
        for (row in db.fetchAll("SELECT id FROM finance_refunds WHERE status IN (1,6) OR (status=4 AND released_at>:since AND updated_at<:due) ORDER BY updated_at,id LIMIT 50", mapOf("since" to nowMs()-604800000L,"due" to nowMs()-3600000L))) {
            val id = row.long("id")
            try {
                db.execute("UPDATE finance_refunds SET updated_at=:ts WHERE id=:id AND status IN (1,4,6)",
                    mapOf("id" to id,"ts" to nowMs()))
                syncRefund(id)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("pay.refund.query.failed",mapOf("id" to id))
            }
        }
    }
}
