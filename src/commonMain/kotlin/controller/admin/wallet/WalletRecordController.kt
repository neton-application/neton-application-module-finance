package controller.admin.wallet

import dto.PageResponse
import kotlinx.serialization.Serializable
import logic.PayWalletLogic
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.annotations.Permission
import neton.core.annotations.Query

@Serializable
data class TransactionRow(
    val id: String, val userId: String?, val walletId: String, val bizType: Int,
    val bizId: String, val title: String, val price: Long, val balance: Long, val createdAt: Long,
)

@Serializable
data class RechargeRow(
    val id: String, val userId: String?, val walletId: String, val packageId: String?,
    val payOrderId: String?, val payChannelCode: String?, val totalPrice: Long, val payPrice: Long,
    val bonusPrice: Long, val payStatus: Int, val refundStatus: Int, val refundTotalPrice: Long,
    val createdAt: Long, val updatedAt: Long,
)

// Dedicated admin paths avoid collisions with app routes. Keep IDs as strings for JS clients.
@Controller("/pay/wallet-record")
class WalletRecordController(private val wallets: PayWalletLogic) {
    init { finance.FinanceAccess.check(finance.Feature.WALLET) }

    @Get("/transactions")
    @Permission("pay:wallet-transaction:query")
    suspend fun transactions(
        @Query pageNo: Int = 1, @Query pageSize: Int = 20,
        @Query userId: Long? = null, @Query walletId: Long? = null,
        @Query bizType: Int? = null, @Query bizId: Long? = null,
    ): PageResponse<TransactionRow> = records(pageNo, pageSize, userId, walletId,
        { page, size, wid -> wallets.pageTransactions(page, size, wid, bizType, bizId) },
        { it.walletId },
    ) { tx, uid ->
        TransactionRow(tx.id.toString(), uid, tx.walletId.toString(), tx.bizType, tx.bizId.toString(),
            tx.title, tx.price, tx.balance, tx.createdAt)
    }

    @Get("/recharges")
    @Permission("pay:wallet-recharge:query")
    suspend fun recharges(
        @Query pageNo: Int = 1, @Query pageSize: Int = 20,
        @Query userId: Long? = null, @Query walletId: Long? = null,
        @Query payStatus: Int? = null, @Query refundStatus: Int? = null,
        @Query id: Long? = null, @Query payOrderId: Long? = null,
    ): PageResponse<RechargeRow> = records(pageNo, pageSize, userId, walletId,
        { page, size, wid -> wallets.pageRecharges(page, size, wid, payStatus, refundStatus, id, payOrderId) },
        { it.walletId },
    ) { r, uid ->
        RechargeRow(r.id.toString(), uid, r.walletId.toString(), r.packageId?.toString(),
            r.payOrderId?.toString(), r.payChannelCode, r.totalPrice, r.payPrice, r.bonusPrice,
            r.payStatus, r.refundStatus, r.refundTotalPrice, r.createdAt, r.updatedAt)
    }

    private suspend fun <T, R> records(
        pageNo: Int, pageSize: Int, userId: Long?, walletId: Long?,
        load: suspend (Int, Int, Long?) -> PageResponse<T>,
        walletOf: (T) -> Long, row: (T, String?) -> R,
    ): PageResponse<R> {
        val page = pageNo.coerceAtLeast(1)
        val size = pageSize.coerceIn(1, 100)
        val ownerWallet = userId?.let { wallets.getWalletByUserId(it)?.id }
        if (userId != null && (ownerWallet == null || (walletId != null && walletId != ownerWallet))) {
            return PageResponse(emptyList(), 0, page, size, 0)
        }
        val result = load(page, size, ownerWallet ?: walletId)
        val owners = wallets.ownersForWallets(result.list.map(walletOf).distinct())
        return PageResponse(result.list.map { row(it, owners[walletOf(it)]?.toString()) },
            result.total, result.page, result.size, result.totalPages)
    }
}
