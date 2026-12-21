package controller.app.finance

import finance.FinanceAccess
import finance.FinanceFeatures
import kotlinx.serialization.Serializable
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.interfaces.Identity

/** Remains readable when the whole module is disabled. No settings or channel credentials. */
@Controller("/finance")
class FinanceCapabilitiesController {
    @Get("/capabilities")
    suspend fun capabilities(identity: Identity): FinanceCapabilities = FinanceAccess.current.capabilities()
}

@Serializable
data class FinanceCapabilities(
    val wallet: Boolean,
    val recharge: Boolean,
    val withdrawal: Boolean,
    val redPacket: Boolean,
    val transfer: Boolean,
)

internal fun FinanceFeatures.capabilities() =
    FinanceCapabilities(wallet, recharge, withdrawal, redPacket, transfer)
