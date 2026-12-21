package model

import kotlinx.serialization.Serializable
import neton.database.annotations.Table
import neton.database.annotations.Id
import neton.database.annotations.CreatedAt
import neton.database.annotations.UpdatedAt

@Serializable
@Table("finance_refunds")
data class PayRefund(
    @Id
    val id: Long = 0,
    val orderId: Long,
    val merchantRefundId: String,
    val channelCode: String? = null,
    val channelRefundNo: String? = null,
    val payPrice: Long,
    val refundPrice: Long,
    val reason: String? = null,
    val status: Int = 1,
    val successTime: Long? = null,
    val checkCount: Int = 0,
    val lastResult: String? = null,
    val checkedAt: Long? = null,
    val releasedAt: Long? = null,
    val reviewNote: String? = null,
    val reviewer: Long? = null,
    @CreatedAt
    val createdAt: Long? = null,
    @UpdatedAt
    val updatedAt: Long? = null
)
