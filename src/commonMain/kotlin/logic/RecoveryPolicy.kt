package logic

internal object RecoveryPolicy {
    fun collectible(balance: Long, frozen: Long, due: Long, paid: Long): Long {
        require(balance >= 0 && frozen >= 0 && paid in 0..due)
        return minOf((balance-frozen).coerceAtLeast(0L),due-paid)
    }
}
