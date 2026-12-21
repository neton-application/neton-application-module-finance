package channel

import kotlinx.serialization.json.*
import model.PayChannel
import model.PayOrder
import neton.core.http.HttpHeaders
import neton.http.client.*
import neton.security.crypto.AesGcm
import neton.security.crypto.RsaSha256
import neton.security.random.SecureRandom
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant

/** Direct merchant H5, WeChat Pay public key mode. No configurable gateway or unsigned success. */
class WechatPayPlatform(
    private val http: HttpClient,
    private val notify: (PayChannel) -> String,
) : AbstractPayPlatform() {
    override val platformCode = "wechatpay"
    private val wallet = "wallet:recharge:"
    private val reserved = "WALLET_R_"

    internal fun wire(id: String): String {
        require(!id.startsWith(reserved))
        val value = if (id.startsWith(wallet)) reserved + id.removePrefix(wallet) else id
        require(Regex("[A-Za-z0-9_*|-]{6,32}").matches(value))
        return value
    }

    private fun config(c: PayChannel): JsonObject = configOf(c).also {
        for (name in listOf("appId","mchId","serialNo","publicKeyId")) {
            require(Regex("[A-Za-z0-9_]{1,80}").matches(it.require(name,c)))
        }
        require(it.require("apiV3Key",c).encodeToByteArray().size == 32)
        it.require("privateKey",c)
        it.require("publicKey",c)
    }

    override fun readyForPrepay(channel: PayChannel) = runCatching {
        config(channel)
        notify(channel).startsWith("https://")
    }.getOrDefault(false)

    private fun verify(cfg: JsonObject, body: String, header: (String) -> String?): Boolean {
        val ts = header("Wechatpay-Timestamp") ?: return false
        val nonce = header("Wechatpay-Nonce") ?: return false
        val signature = header("Wechatpay-Signature") ?: return false
        val now = Clock.System.now().epochSeconds
        if (header("Wechatpay-Serial") != cfg.str("publicKeyId") || ts.toLongOrNull() !in (now-300)..(now+300)) return false
        return RsaSha256.verifyBase64(cfg.str("publicKey")!!, "$ts\n$nonce\n$body\n".encodeToByteArray(), signature)
    }

    private suspend fun call(c: PayChannel, path: String, payload: JsonObject? = null): JsonObject {
        val cfg = config(c)
        val method = if (payload == null) "GET" else "POST"
        val nonce = SecureRandom.hex(16)
        val ts = Clock.System.now().epochSeconds
        val body = payload?.toString().orEmpty()
        val signature = RsaSha256.signBase64(cfg.require("privateKey", c),
            "$method\n$path\n$ts\n$nonce\n$body\n".encodeToByteArray())
        val auth = """WECHATPAY2-SHA256-RSA2048 mchid="${cfg.str("mchId")}",nonce_str="$nonce",signature="$signature",timestamp="$ts",serial_no="${cfg.str("serialNo")}""""
        val response = http.request(HttpClientRequest(
            method = if (payload == null) HttpClientMethod.Get else HttpClientMethod.Post,
            url = "https://api.mch.weixin.qq.com$path",
            headers = HttpHeaders.from(mapOf("Accept" to "application/json", "User-Agent" to "NetonFinance/1",
                "Authorization" to auth, "Wechatpay-Serial" to cfg.require("publicKeyId",c))),
            body = payload?.let { HttpClientBody.Text(body, "application/json") },
        ))
        if (response.statusCode == 404 && method == "GET" && path.startsWith("/v3/refund/domestic/refunds/") &&
            verify(cfg, response.body) { response.headers[it] } &&
            json.parseToJsonElement(response.body).jsonObject.str("code") == "RESOURCE_NOT_EXISTS")
            throw RefundNotFound()
        check(response.statusCode == (if (path.endsWith("/close")) 204 else 200))
        check(verify(cfg, response.body) { response.headers[it] })
        return if (response.statusCode == 204) buildJsonObject {} else json.parseToJsonElement(response.body).jsonObject
    }

    override suspend fun prepay(order: PayOrder, channel: PayChannel): PrepayResult {
        require(readyForPrepay(channel) && order.price in 1..Int.MAX_VALUE.toLong())
        val cfg = config(channel)
        val id = wire(order.merchantOrderId)
        val result = call(channel, "/v3/pay/transactions/h5", buildJsonObject {
            put("appid", cfg.str("appId"))
            put("mchid", cfg.str("mchId"))
            put("description", order.subject)
            put("out_trade_no", id)
            put("notify_url", notify(channel))
            order.expireTime?.let { put("time_expire", Instant.fromEpochSeconds(it / 1000).toString()) }
            putJsonObject("amount") { put("total", order.price); put("currency", "CNY") }
            putJsonObject("scene_info") {
                put("payer_client_ip", requireNotNull(order.userIp))
                putJsonObject("h5_info") { put("type", "Wap") }
            }
        })
        val url = result.require("h5_url",channel)
        require(url.startsWith("https://wx.tenpay.com/") || url.startsWith("https://pay.wechatpay.cn/"))
        return PrepayResult(PayDisplayMode.REDIRECT_URL, url, id)
    }

    private fun parse(cfg: JsonObject, data: JsonObject): PlatformNotifyResult? {
        if (data.str("appid") != cfg.str("appId") || data.str("mchid") != cfg.str("mchId")) return null
        val raw = data.str("out_trade_no") ?: return null
        val id = if (raw.startsWith(reserved)) wallet + raw.removePrefix(reserved) else raw
        if (wire(id) != raw) return null
        val state = when (data.str("trade_state")) {
            "SUCCESS" -> PlatformOrderState.SUCCESS
            "NOTPAY" -> PlatformOrderState.WAITING
            "CLOSED" -> PlatformOrderState.CLOSED
            else -> return null
        }
        if (state != PlatformOrderState.SUCCESS) return PlatformNotifyResult(id, raw, state)
        val amount = data["amount"]?.jsonObject ?: return null
        if (amount.str("currency") != "CNY") return null
        return PlatformNotifyResult(id, data.str("transaction_id") ?: return null, state,
            Instant.parse(data.str("success_time") ?: return null).toEpochMilliseconds(),
            amount["total"]?.jsonPrimitive?.longOrNull ?: return null)
    }

    override suspend fun queryOrder(merchantOrderId: String, channel: PayChannel): PlatformNotifyResult? {
        val cfg = config(channel)
        val path = "/v3/pay/transactions/out-trade-no/${wire(merchantOrderId)}?mchid=${cfg.str("mchId")}"
        return parse(cfg,call(channel,path))?.takeIf { it.merchantOrderId == merchantOrderId }
    }

    override suspend fun confirmClose(merchantOrderId: String, channel: PayChannel): Boolean {
        val cfg = config(channel)
        call(channel, "/v3/pay/transactions/out-trade-no/${wire(merchantOrderId)}/close",
            buildJsonObject { put("mchid", cfg.str("mchId")) })
        return queryOrder(merchantOrderId, channel)?.state == PlatformOrderState.CLOSED
    }

    private fun decrypt(request: PlatformNotifyRequest, channel: PayChannel, refund: Boolean): JsonObject? =
        runCatching {
            val cfg = config(channel)
            check(verify(cfg,request.body) { request.headers[it] })
            val event = json.parseToJsonElement(request.body).jsonObject
            val type = event.str("event_type")
            check(if (refund) type in setOf("REFUND.SUCCESS","REFUND.CLOSED","REFUND.ABNORMAL")
                else type == "TRANSACTION.SUCCESS")
            val resource = event.getValue("resource").jsonObject
            check(resource.str("algorithm") == "AEAD_AES_256_GCM")
            val plain = AesGcm.decrypt(cfg.require("apiV3Key",channel).encodeToByteArray(),
                resource.require("nonce",channel).encodeToByteArray(),
                Base64.decode(resource.require("ciphertext",channel)),
                resource.str("associated_data")?.encodeToByteArray()) ?: return null
            val data = json.parseToJsonElement(plain.decodeToString()).jsonObject
            if (refund) check(type == "REFUND." + data.str("refund_status") && data.str("mchid") == cfg.str("mchId"))
            data
        }.getOrNull()

    override suspend fun parseNotify(request: PlatformNotifyRequest, channel: PayChannel) =
        decrypt(request, channel, false)?.let { parse(config(channel), it) }?.takeIf { it.state == PlatformOrderState.SUCCESS }

    internal fun refundResult(data: JsonObject): RefundResult? {
        val raw = data.str("out_trade_no") ?: return null
        val id = if (raw.startsWith(reserved)) wallet + raw.removePrefix(reserved) else raw
        if (wire(id) != raw) return null
        val money = data["amount"]?.jsonObject ?: return null
        if ((money.str("currency") ?: "CNY") != "CNY") return null
        val state = data.str("refund_status") ?: data.str("status")
        if (state !in setOf("SUCCESS","CLOSED","PROCESSING","ABNORMAL")) return null
        return RefundResult(data.str("out_refund_no") ?: return null, data.str("refund_id") ?: return null,
            state == "SUCCESS", id, money.str("refund")?.toLongOrNull() ?: return null,
            data.str("transaction_id") ?: return null, state == "CLOSED",
            money.str("total")?.toLongOrNull() ?: return null,
            data.str("success_time")?.let { Instant.parse(it).toEpochMilliseconds() })
    }

    override suspend fun parseRefundNotify(request: PlatformNotifyRequest, channel: PayChannel) =
        decrypt(request, channel, true)?.let { refundResult(it) }

    override suspend fun refund(command: RefundCommand, channel: PayChannel) =
        refundResult(call(channel, "/v3/refund/domestic/refunds", buildJsonObject {
            put("out_trade_no", wire(command.merchantOrderId))
            put("out_refund_no", command.merchantRefundId)
            put("notify_url", notify(channel).trimEnd('/') + "/refund")
            command.reason?.let { put("reason", it) }
            putJsonObject("amount") {
                put("refund", command.refundAmount)
                put("total", requireNotNull(command.originalAmount))
                put("currency", "CNY")
            }
        }))

    override suspend fun queryRefund(command: RefundCommand, channel: PayChannel) =
        refundResult(call(channel, "/v3/refund/domestic/refunds/" + command.merchantRefundId))

}

internal fun payerIp(address: String): String = address.trim().let {
    when {
        it.startsWith("[") -> it.substringAfter('[').substringBefore(']')
        it.count { c -> c == ':' } == 1 -> it.substringBefore(':')
        else -> it
    }
}
