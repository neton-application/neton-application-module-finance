package controller.admin.transfer

import model.PayTransfer
import table.PayTransferTable
import neton.database.dsl.*

import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.annotations.PathVariable
import neton.core.annotations.Permission
import neton.core.annotations.Query

@Controller("/pay/transfer")
class PayTransferController {
    init { finance.FinanceAccess.check(finance.Feature.PAYMENT) }


    @Get("/get/{id}")
    @Permission("pay:transfer:query")
    suspend fun get(@PathVariable id: Long): PayTransfer? {
        return PayTransferTable.get(id)
    }

    @Get("/page")
    @Permission("pay:transfer:query")
    suspend fun page(
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 20,
        @Query channelCode: String? = null,
        @Query merchantTransferId: String? = null,
        @Query status: Int? = null
    ) = PayTransferTable.query {
        where {
            and(
                whenNotBlank(channelCode) { PayTransfer::channelCode eq it },
                whenNotBlank(merchantTransferId) { PayTransfer::merchantTransferId eq it },
                whenPresent(status) { PayTransfer::status eq it }
            )
        }
        orderBy(PayTransfer::id.desc())
    }.page(pageNo, pageSize)
}
