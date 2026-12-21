package model

import kotlinx.serialization.Serializable
import neton.database.annotations.Table
import neton.database.annotations.Id
import neton.database.annotations.CreatedAt
import neton.database.annotations.UpdatedAt

@Serializable
@Table("finance_orders")
data class PayOrder(
    @Id
    val id: Long = 0,
    val merchantOrderId: String,
    val subject: String,
    val body: String? = null,
    val price: Long,
    val channelCode: String? = null,
    val channelOrderNo: String? = null,
    /** 0=待支付 1=已支付 2=已退款 3=已关闭。默认待支付 —— 金额记录默认成"已付款"是危险的。 */
    val status: Int = 0,
    val userIp: String? = null,
    val expireTime: Long? = null,
    val successTime: Long? = null,
    val notifyTime: Long? = null,
    val feeRateBps: Int? = null,
    @CreatedAt
    val createdAt: Long? = null,
    @UpdatedAt
    val updatedAt: Long? = null
)
