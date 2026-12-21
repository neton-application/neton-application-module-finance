package finance

import kotlin.test.*
import model.Menu

class FinanceFeaturesTest {
    private fun config(vararg flags: Pair<String, Any>) =
        FinanceFeatures.read(mapOf("finance" to mapOf(*flags)))

    private fun button(key: String) = Menu(name = key, type = 3, permission = "pay:$key:query")

    @Test fun productPolicy() {
        val f = config("billing" to false)
        assertFalse(f.allows(button("consumption-balance")))
        assertFalse(f.allows(Menu(name = "余额", type = 2, component = "pay/consumption-balance/index")))
        assertTrue(f.allows(button("wallet-transaction")))
        assertTrue(f.jobs)
        assertTrue(f.enabled(Feature.RECHARGE))
        assertTrue(config("billing" to true).allows(button("consumption-balance")))
    }

    @Test fun independentDomains() {
        val noWallet = config("wallet" to false)
        assertTrue(noWallet.billing)
        assertFalse(noWallet.withdrawal)
        assertFalse(noWallet.enabled(Feature.RECHARGE))
        assertFalse(noWallet.allows(button("bank-card")))
        assertTrue(noWallet.allows(button("order")))
        val noPay = config("payment" to false)
        assertFalse(noPay.jobs)
        assertTrue(noPay.wallet)
        assertFalse(noPay.enabled(Feature.RECHARGE))
        assertFalse(noPay.allows(button("channel")))
        assertTrue(config("jobs" to false).payment)
        assertFalse(config("jobs" to false).jobs)
        assertFalse(config("withdrawal" to false).allows(button("withdraw")))
    }

    @Test fun masterSwitchAndValidation() {
        val off = config("enabled" to false)
        Feature.entries.forEach { assertFalse(off.enabled(it)) }
        assertFalse(off.jobs)
        assertFalse(off.allows(Menu(name = "财务", type = 1, path = "/pay")))
        assertTrue(off.allows(Menu(name = "other", type = 3, permission = "system:role:query")))
        assertFailsWith<IllegalStateException> { config("billing" to "no") }
    }
}
