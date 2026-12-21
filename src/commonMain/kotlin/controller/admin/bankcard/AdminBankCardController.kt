package controller.admin.bankcard

import finance.withdrawal.BankCardView
import logic.OperatorContext
import finance.withdrawal.UserBankCardLogic
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.annotations.PathVariable
import neton.core.annotations.Permission
import neton.core.annotations.Post
import neton.core.http.HttpContext
import neton.core.interfaces.Identity

/**
 * 后台银行卡（P4-B1）。仅打款/审核权限可解密完整卡号，且每次 reveal 都写审计日志。
 * 普通详情/列表接口永不返回完整卡号——完整卡号只在本 reveal 专用接口返回。
 */
// 路由组 admin 由包名推断 → 框架挂 /admin 前缀；@Controller 写相对路径即可。
@Controller("/wallet/bank-cards")
class AdminBankCardController(private val logic: UserBankCardLogic) {
    init { finance.FinanceAccess.check(finance.Feature.WITHDRAWAL) }


    /**
     * 查某个用户绑定的银行卡（仅掩码）。
     *
     * 和 [reveal] 分成两个权限点：看「这人绑了哪几张卡、开户行是谁」是日常客服/风控
     * 就要做的事，解密完整卡号是打款时才做的事。合成一个权限点就等于让所有能查卡的人
     * 都能拿到完整卡号——那是 P4-B1 特意避开的。
     */
    @Get("/user/{userId}")
    @Permission("pay:bank-card:query")
    suspend fun listByUser(@PathVariable userId: Long): List<BankCardView> =
        logic.listMyBankCards(userId)

    /** 人工打款/审核时解密完整卡号。返回完整卡号字符串；调用即写审计。 */
    @Post("/reveal/{id}")
    @Permission("pay:bank-card:reveal")
    suspend fun reveal(identity: Identity, ctx: HttpContext, @PathVariable id: Long): String =
        logic.adminRevealCardNo(op = OperatorContext.from(identity, ctx), id = id)

    /**
     * 解绑用户的银行卡。独立权限点：查卡是日常，替用户处置收款通道不是。
     *
     * 有未打款的提现单指着这张卡时会被拒绝（400），并带出是哪几张单子。
     * 返回 false = 卡不存在或已解绑，重复点不算错。
     */
    @Post("/unbind/{id}")
    @Permission("pay:bank-card:unbind")
    suspend fun unbind(identity: Identity, ctx: HttpContext, @PathVariable id: Long): Boolean =
        logic.adminUnbindBankCard(op = OperatorContext.from(identity, ctx), id = id)
}
