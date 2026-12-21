package controller.admin.channel

import controller.admin.channel.dto.CreatePayChannelRequest
import controller.admin.channel.dto.UpdatePayChannelRequest
import logic.PayChannelLogic
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.annotations.Permission
import neton.core.annotations.Post
import neton.core.annotations.Put
import neton.core.annotations.Delete
import neton.core.annotations.Body
import neton.core.annotations.PathVariable
import neton.core.annotations.Query

@Controller("/pay/channel")
class PayChannelController(
    private val channelLogic: PayChannelLogic
) {
    init { finance.FinanceAccess.check(finance.Feature.PAYMENT) }


    @Post("/create")
    @Permission("pay:channel:create")
    suspend fun create(@Body request: CreatePayChannelRequest): Long = channelLogic.create(request)

    @Put("/update")
    @Permission("pay:channel:update")
    suspend fun update(@Body request: UpdatePayChannelRequest) = channelLogic.update(request)

    @Delete("/delete/{id}")
    @Permission("pay:channel:delete")
    suspend fun delete(@PathVariable id: Long) = channelLogic.delete(id)

    @Get("/get-by-app-and-code")
    @Permission("pay:channel:query")
    suspend fun getByCode(@Query code: String) = channelLogic.getByCode(code)?.let(channelLogic::forAdmin)

    @Get("/get-enable-code-list")
    @Permission("pay:channel:query")
    suspend fun getEnableCodeList() = channelLogic.getEnableCodeList()

    @Get("/page")
    @Permission("pay:channel:query")
    suspend fun page(
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 20,
        @Query code: String? = null,
        @Query status: Int? = null
    ) = channelLogic.page(pageNo, pageSize, code, status)
}
