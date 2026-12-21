package model

import kotlinx.serialization.Serializable
import neton.database.annotations.Table
import neton.database.annotations.Id
import neton.database.annotations.CreatedAt
import neton.database.annotations.UpdatedAt

@Serializable
@Table("finance_transfers")
data class PayTransfer(
    @Id
    val id: Long = 0,
    val channelCode: String? = null,
    val merchantTransferId: String,
    val type: Int,
    val price: Long,
    val subject: String,
    val userName: String? = null,
    val accountNo: String? = null,
    val status: Int = 1,
    val successTime: Long? = null,
    @CreatedAt
    val createdAt: Long? = null,
    @UpdatedAt
    val updatedAt: Long? = null
)
