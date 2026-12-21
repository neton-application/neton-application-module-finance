package channel

import kotlin.test.*
import kotlinx.coroutines.runBlocking
import model.PayChannel
import model.PayOrder
import neton.core.http.HttpHeaders
import neton.http.client.*
import neton.http.testkit.ScriptedHttpClient
import neton.security.crypto.RsaSha256
import kotlin.time.Clock

class WechatPayPlatformTest {
    private val client = ScriptedHttpClient()
    private val platform = WechatPayPlatform(client, payNotifyUrlOf("https://payments.example.com"))
    private val cfg = PayChannel(code="wx",platformCode="wechatpay",
        config = """{"appId":"app1","mchId":"10001","privateKey":"${AlipayTestKeys.PRIVATE_KEY}","publicKey":"${AlipayTestKeys.PUBLIC_KEY}","publicKeyId":"PUB_KEY_ID_1","serialNo":"A123","apiV3Key":"01234567890123456789012345678901"}""")

    private fun headers(body: String, ts: Long = Clock.System.now().epochSeconds) = mapOf(
        "Wechatpay-Timestamp" to ts.toString(),"Wechatpay-Nonce" to "test",
        "Wechatpay-Serial" to "PUB_KEY_ID_1","Wechatpay-Signature" to
            RsaSha256.signBase64(AlipayTestKeys.PRIVATE_KEY, "$ts\ntest\n$body\n".encodeToByteArray()))

    @Test
    fun callbackRequiresSignedFreshBodyAndMatchingMerchant() = runBlocking {
        val encrypted = "WdAfUJ/bBusB/++gGtC5hjAu5Abt8f65cISoly8xG6Ag5O5mXAEQuFxQjLnLt1EkK+HDzWOSTbvU6eElSZ0hGonS9VxGI3EyBQuLzG0pksztX+vLxXMGSAn73z7DERxF8ZNplN8BHUMlZYzMHl6vsiiVkXdSDrmTrkbLKLYgAMS1M+Ze1UsodpUau/y7WsRFhidZxY83/8VE5bi6499HFuZw66R4Pi1RGtKR7bATztpJUeoJ7pucTgT3GxU/hv2UHXkDyo9gzlNCanovr4CicN4="
        val raw = """{"event_type":"TRANSACTION.SUCCESS","resource":{"algorithm":"AEAD_AES_256_GCM","associated_data":"transaction","nonce":"123456789012","ciphertext":"$encrypted"}}"""
        val req = PlatformNotifyRequest(body=raw,headers=headers(raw))
        val result = assertNotNull(platform.parseNotify(req,cfg))
        assertEquals("wallet:recharge:15",result.merchantOrderId)
        assertEquals(1000L,result.paidAmount)
        assertNull(platform.parseNotify(req.copy(body=raw+" "),cfg))
        assertNull(platform.parseNotify(req.copy(headers=headers(raw,1)),cfg))
        assertNull(platform.parseNotify(req,cfg.copy(config=cfg.config.replace("10001","10002"))))
        val corrupt = raw.replace("123456789012","000000000000")
        assertNull(platform.parseNotify(req.copy(body=corrupt,headers=headers(corrupt)),cfg))
    }

    @Test
    fun h5AndCloseRequireVerifiedResponses() = runBlocking {
        val api="https://api.mch.weixin.qq.com/v3/pay/transactions/"
        val h5="""{"h5_url":"https://wx.tenpay.com/pay"}"""
        client.on(HttpClientMethod.Post,api+"h5") {
            assertTrue(it.headers["Authorization"]!!.startsWith("WECHATPAY2-SHA256-RSA2048 "))
            HttpClientResponse(200,HttpHeaders.from(headers(h5)),h5)
        }
        val order = PayOrder(merchantOrderId="wallet:recharge:15",subject="充值",price=1000,userIp="192.0.2.1")
        assertEquals("https://wx.tenpay.com/pay",platform.prepay(order,cfg).payload)
        val path=api+"out-trade-no/WALLET_R_15"
        client.on(HttpClientMethod.Post,"$path/close") { HttpClientResponse(204,HttpHeaders.from(headers("")),"") }
        val raw="""{"appid":"app1","mchid":"10001","out_trade_no":"WALLET_R_15","trade_state":"CLOSED"}"""
        client.on(HttpClientMethod.Get,"$path?mchid=10001") { HttpClientResponse(200,HttpHeaders.from(headers(raw)),raw) }
        assertTrue(platform.confirmClose(order.merchantOrderId,cfg))
        assertFails { platform.wire("WALLET_R_15") }
        assertTrue(logic.PayChannelSecrets.isSecret("apiV3Key"))
    }

    @Test
    fun refundNoticeRequiresValidSignatureMerchantAndState() = runBlocking {
        val encrypted = "WdAfUJ/bBusB/++gGtC5hjAu5Abt8f65cISoly8xG6Ag5O5mXAEQuFxQjLnLt1EkK+HDzWOSTbvU6eElSZ0nDY7D/mdqJGQnFFzCzARegtrrT/26unNeGAfg2ADSABNf8ahfnpIZBTYvEoneA0ns82WSmmUFWqbus02dc/hVaMSwIfpQg1o8apQetuurF5A4rA0i3dBMhYcEpPf98cF3F+FprLw5Pm0ETpHSuKAExdstTP5Hs97HFhfmGh01huGUAweOwFWGo4ORIIgI4kru7WNYKiXkHmQMEp/vCA7B8mYZ4EWXFvmgvtVhpjjKpATZgKO9A0ZQ5eTEV0DbcN0wHC0nxvkxm+DTRQjKeg=="
        val body = """{"event_type":"REFUND.SUCCESS","resource":{"algorithm":"AEAD_AES_256_GCM","associated_data":"refund","nonce":"123456789012","ciphertext":"$encrypted"}}"""
        val req = PlatformNotifyRequest(body=body,headers=headers(body))
        val r = assertNotNull(platform.parseRefundNotify(req,cfg))
        assertEquals("wallet:recharge:15", r.order)
        assertEquals(900L,r.amount)
        assertEquals(1000L,r.total)
        assertEquals("RF0015",r.merchantRefundId)
        assertTrue(r.success)
        assertNull(platform.parseRefundNotify(req.copy(body=body+" "),cfg))
        assertNull(platform.parseRefundNotify(req,cfg.copy(config=cfg.config.replace("10001","10002"))))
        val closed = body.replace("REFUND.SUCCESS","REFUND.CLOSED")
        assertNull(platform.parseRefundNotify(req.copy(body=closed,headers=headers(closed)),cfg))
    }

    @Test
    fun onlyAuthenticatedRefundMissIsEvidence() = runBlocking {
        val path = "https://api.mch.weixin.qq.com/v3/refund/domestic/refunds/"
        val raw = """{"code":"RESOURCE_NOT_EXISTS","message":"missing"}"""
        val cmd = RefundCommand("wallet:recharge:15","RF0015",1000,1000)
        client.on(HttpClientMethod.Get,path+"RF0015") {
            HttpClientResponse(404,HttpHeaders.from(headers(raw)),raw)
        }
        assertFailsWith<RefundNotFound> { platform.queryRefund(cmd,cfg) }
        client.on(HttpClientMethod.Get,path+"RF0016") {
            HttpClientResponse(404,HttpHeaders.EMPTY,raw)
        }
        assertFalse(assertFails { platform.queryRefund(cmd.copy(merchantRefundId="RF0016"),cfg) } is RefundNotFound)
    }
}
