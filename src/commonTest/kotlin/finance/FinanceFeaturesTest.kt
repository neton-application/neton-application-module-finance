package finance

import controller.app.finance.capabilities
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

    @Test fun clientCapabilities() {
        val disabled = controller.app.finance.FinanceCapabilities(false, false, false, false, false)
        assertEquals(disabled, config("enabled" to false).capabilities())
        assertEquals(disabled, config("wallet" to false).capabilities())
        val on = config("billing" to false).capabilities()
        assertEquals(controller.app.finance.FinanceCapabilities(true, true, true, true, true), on)
        assertEquals(on.copy(recharge = false), config("payment" to false).capabilities())
        assertEquals(on.copy(recharge = false), config("recharge" to false).capabilities())
        assertEquals(on.copy(withdrawal = false), config("withdrawal" to false).capabilities())
        assertEquals(on.copy(redPacket = false), config("red_packet" to false).capabilities())
        assertEquals(on.copy(transfer = false), config("transfer" to false).capabilities())
    }

    @Test fun rechargeQuoteMatchesActivePlan() {
        val plan = model.PayWalletRechargePackage(1, "plan", 900, 100)
        assertTrue(logic.validRechargeQuote(1, 900, 100, 1000, plan))
        assertFalse(logic.validRechargeQuote(1, 900, 100, 1000, plan.copy(status = 0)))
        assertFalse(logic.validRechargeQuote(1, 900, 100, 1000, null))
        assertFalse(logic.validRechargeQuote(1, 800, 200, 1000, plan))
        assertFalse(logic.validRechargeQuote(null, 900, 100, 1000, null))
        assertTrue(logic.validRechargeQuote(null, 900, 0, 900, null))
    }
}
