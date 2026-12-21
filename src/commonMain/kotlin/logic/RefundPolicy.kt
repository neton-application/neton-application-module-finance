package logic

import model.PayRefund

internal object RefundPolicy {
    // An operator must also confirm non-payment with the merchant. Silence alone cannot release funds.
    fun releasable(row: PayRefund, now: Long): Boolean =
        row.status == 6 && row.channelRefundNo == null && row.checkCount >= 3 &&
            row.createdAt?.let { it > 0 && now-it >= 86_400_000L } == true &&
            row.checkedAt?.let { now-it in 0L..60_000L } == true &&
            row.lastResult == "NOT_FOUND"
}
