package model

import kotlinx.serialization.Serializable
import neton.database.annotations.Table
import neton.database.annotations.Id
import neton.database.annotations.CreatedAt
import neton.database.annotations.UpdatedAt

@Serializable
@Table("finance_wallet_recharge_packages")
data class PayWalletRechargePackage(
    @Id
    val id: Long = 0,
    val name: String,
    val payPrice: Long,
    val bonusPrice: Long = 0,
    val status: Int = 1,
    @CreatedAt
    val createdAt: Long? = null,
    @UpdatedAt
    val updatedAt: Long? = null
)
