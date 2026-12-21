package finance

import logic.PaymentErrorCodes
import logic.walletForbidden
import model.Menu
import neton.core.component.NetonContext
import neton.core.config.ConfigLoader

enum class Feature { PAYMENT, WALLET, BILLING, WITHDRAWAL, RECHARGE, RED_PACKET, TRANSFER }

data class FinanceFeatures(
    val payment: Boolean,
    val wallet: Boolean,
    val billing: Boolean,
    val withdrawal: Boolean,
    val jobs: Boolean,
    val recharge: Boolean,
    val redPacket: Boolean,
    val transfer: Boolean,
) {
    fun enabled(feature: Feature) = when (feature) {
        Feature.PAYMENT -> payment
        Feature.WALLET -> wallet
        Feature.BILLING -> billing
        Feature.WITHDRAWAL -> withdrawal
        Feature.RECHARGE -> recharge
        Feature.RED_PACKET -> redPacket
        Feature.TRANSFER -> transfer
    }

    fun allows(menu: Menu): Boolean {
        if (menu.path == "/pay" && menu.parentId == 0L) return payment || wallet || billing
        if (menu.type == 1 && menu.path == "wallet") return wallet
        val permission = menu.permission.orEmpty()
        val component = menu.component.orEmpty()
        if (permission.startsWith("pay:") && !allowsKey(permission.split(':')[1])) return false
        return !component.startsWith("pay/") || allowsKey(component.split('/')[1])
    }

    private fun allowsKey(key: String) = when (key) {
        "consumption-balance" -> billing
        "withdraw", "bank-card" -> withdrawal
        "wallet", "wallet-transaction", "wallet-freeze", "wallet-recharge", "wallet-recharge-package" -> wallet
        "order", "channel", "transfer", "refund" -> payment
        else -> false
    }

    companion object {
        fun read(config: Map<out String, Any?>?): FinanceFeatures {
            fun flag(key: String): Boolean {
                val value = ConfigLoader.getConfigValue(config, "finance.$key") ?: return true
                return value.toString().toBooleanStrictOrNull() ?: error("finance.$key must be true or false")
            }
            val enabled = flag("enabled")
            val payment = flag("payment") && enabled
            val wallet = flag("wallet") && enabled
            return FinanceFeatures(payment, wallet, flag("billing") && enabled,
                flag("withdrawal") && wallet, flag("jobs") && payment,
                flag("recharge") && wallet && payment,
                flag("red_packet") && wallet, flag("transfer") && wallet)
        }
    }
}

/** Immutable snapshot per server process. Neton creates controllers per request. */
object FinanceAccess {
    var current = FinanceFeatures.read(null)
        private set

    internal fun install(ctx: NetonContext) {
        current = FinanceFeatures.read(ConfigLoader.loadApplicationConfig(
            configPath = "config", environment = ConfigLoader.resolveEnvironment(ctx.args), args = ctx.args,
        ))
        logic.MenuAvailability.register("finance", current::allows)
    }

    fun check(feature: Feature) {
        if (current.enabled(feature)) return
        if (feature == Feature.BILLING) walletForbidden(PaymentErrorCodes.CONSUMPTION_DISABLED)
        walletForbidden(PaymentErrorCodes.FINANCE_DISABLED)
    }
}
